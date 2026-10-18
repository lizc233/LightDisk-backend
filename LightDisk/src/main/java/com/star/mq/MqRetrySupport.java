package com.star.mq;

import com.star.config.RabbitMQConfig;
import com.star.monitor.MqReliabilityMetrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 消费端有界重试 + 死信转投
 *
 * <p><b>为什么不用 basicNack(requeue=true) 循环重试：</b>
 * requeue 是 Broker 侧行为，没有次数概念。数据库长时间不可用时，消息会在
 *「队列 → 消费者 → 队列」之间无限弹射，形成重试风暴拖垮 Broker 和应用。</p>
 *
 * <p><b>为什么不用 x-death 计数：</b>
 * x-death 头只在消息被 <i>dead-lettered</i> 时才由 Broker 写入，
 * 而 nack(requeue=true) 只是重新入队、不会累加 x-death —— 用它计数永远读到 0。
 * 所以这里<b>自己在消息头维护计数</b>：失败时重新发布一条带 x-retry-count 的新消息，
 * 原消息 ack 掉。计数准确、可观测，且不依赖 Redis 等外部组件。</p>
 *
 * <p><b>⚠️ 死信的关键：</b>只有 <code>basicNack(requeue=false)</code> 才会让 Broker 把消息
 * 投递到 DLX；<code>basicAck</code> 会让消息直接消失，<b>不会进 DLQ</b>。
 * 这里走显式转发（把失败上下文一并带进 DLQ），再 ack 原消息，效果等价且信息更全。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MqRetrySupport {

    /** 自定义重试计数头（同时写入消息头与消息体，避免任一环节丢失） */
    public static final String HEADER_RETRY = "x-retry-count";

    private final RabbitTemplate rabbitTemplate;
    private final MqReliabilityMetrics metrics;

    /**
     * 读取该消息已重试的次数。
     *
     * <p>三个来源取最大值：自定义消息头 → 消息体字段 → Broker 的 x-death（兜底）。
     * 同时写头与体是因为重投要经过 JSON 序列化，只信其中一个都可能丢。</p>
     */
    @SuppressWarnings("unchecked")
    public int retryCount(Message message, Map<String, Object> payload) {
        int fromHeader = 0;
        if (message != null) {
            fromHeader = toInt(message.getMessageProperties().getHeader(HEADER_RETRY));
        }
        int fromBody = payload == null ? 0 : toInt(payload.get(HEADER_RETRY));
        int fromDeath = deathCount(message);
        return Math.max(Math.max(fromHeader, fromBody), fromDeath);
    }

    /**
     * 失败处理：未达上限则重投一条带计数的新消息；达到上限则转投死信队列。
     *
     * @param originRoutingKey 原业务路由键（重投用）
     * @param payload          原消息体（会被复制一份并写入重试计数，不污染调用方的 Map）
     * @param messageId        消息唯一 ID（重投保持不变，去重表据此识别为同一条消息）
     * @param alreadyTried     已重试次数，取 {@link #retryCount(Message, Map)} 的结果
     * @param cause            失败原因
     * @return true = 已完成重投/转死信，调用方直接 ack 原消息即可；
     *         false = 转发本身也失败了，调用方应 nack(requeue=true) 兜底
     */
    public boolean retryOrDeadLetter(String originRoutingKey, Map<String, Object> payload,
                                     String messageId, int alreadyTried, Throwable cause) {
        int next = alreadyTried + 1;
        if (next > RabbitMQConfig.MAX_RETRY) {
            return deadLetter(originRoutingKey, payload, messageId, alreadyTried, cause);
        }
        metrics.incrRetried();

        // 复制一份，把计数写进消息体（消息头也写，双保险）
        Map<String, Object> body = payload == null
                ? new LinkedHashMap<String, Object>() : new LinkedHashMap<String, Object>(payload);
        body.put(HEADER_RETRY, next);

        try {
            final int count = next;
            rabbitTemplate.convertAndSend(
                    RabbitMQConfig.EXCHANGE_NAME, originRoutingKey, body,
                    message -> {
                        message.getMessageProperties().setMessageId(messageId);
                        message.getMessageProperties().setHeader(HEADER_RETRY, count);
                        return message;
                    },
                    new CorrelationData(messageId));
            log.warn("【MQ】第 {}/{} 次重投: routingKey={}, messageId={}, err={}",
                    count, RabbitMQConfig.MAX_RETRY, originRoutingKey, messageId, msgOf(cause));
            return true;
        } catch (Exception e) {
            log.error("【MQ】重投失败，交由 Broker requeue 兜底: messageId={}", messageId, e);
            return false;
        }
    }

    /** 转投死信队列：把失败上下文一并写进消息体，便于人工排查与重投 */
    private boolean deadLetter(String originRoutingKey, Map<String, Object> payload,
                               String messageId, int retried, Throwable cause) {
        metrics.incrDeadLetter();
        Map<String, Object> envelope = new LinkedHashMap<String, Object>();
        envelope.put("originExchange", RabbitMQConfig.EXCHANGE_NAME);
        envelope.put("originRoutingKey", originRoutingKey);
        envelope.put("messageId", messageId);
        envelope.put("payload", payload);
        envelope.put("retryCount", retried);
        envelope.put("reason", msgOf(cause));
        envelope.put("failedAt", LocalDateTime.now().toString());
        try {
            rabbitTemplate.convertAndSend(RabbitMQConfig.DLX_EXCHANGE, "dl.all", envelope,
                    new CorrelationData(messageId));
            log.error("【MQ】重试已达上限 {} 次，转死信队列 {}: messageId={}, err={}",
                    retried, RabbitMQConfig.QUEUE_DLQ, messageId, msgOf(cause));
            return true;
        } catch (Exception e) {
            log.error("【MQ】转死信失败，消息将丢失，请检查 Broker: messageId={}", messageId, e);
            // 已尽力，返回 true 避免调用方再 requeue 造成风暴
            return true;
        }
    }

    /** 兜底读 Broker 的 x-death 计数（仅当消息真的被 dead-lettered 过才有值） */
    @SuppressWarnings("unchecked")
    private int deathCount(Message message) {
        if (message == null) {
            return 0;
        }
        Object death = message.getMessageProperties().getHeader("x-death");
        if (!(death instanceof List)) {
            return 0;
        }
        int max = 0;
        for (Object item : (List<Object>) death) {
            if (item instanceof Map) {
                max = Math.max(max, toInt(((Map<String, Object>) item).get("count")));
            }
        }
        return max;
    }

    private static int toInt(Object v) {
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        if (v != null) {
            try {
                return Integer.parseInt(v.toString());
            } catch (NumberFormatException ignore) {
                return 0;
            }
        }
        return 0;
    }

    private static String msgOf(Throwable t) {
        return t == null ? "unknown" : String.valueOf(t.getMessage());
    }
}
