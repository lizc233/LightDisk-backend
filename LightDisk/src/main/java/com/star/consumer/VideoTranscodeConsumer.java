package com.star.consumer;

import com.rabbitmq.client.Channel;
import com.star.config.RabbitMQConfig;
import com.star.mapper.ConsumedMessageMapper;
import com.star.monitor.MqReliabilityMetrics;
import com.star.mq.MqRetrySupport;
import com.star.service.IVideoTranscodeService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 视频转码消费者
 *
 * <p>上传视频后投递 {@code video.transcode} 路由键，由本消费者触发
 * FFmpeg 多清晰度 HLS 转码。</p>
 *
 * <p><b>消费端可靠性三件事：</b>
 * <ol>
 *   <li><b>幂等去重</b>：靠 consumed_message 表的主键冲突拦截 Broker 的重复投递，
 *       避免同一条消息重复跑一遍 FFmpeg（白烧 CPU）。业务失败时会撤销标记，
 *       保证重投还能真正再跑一次。</li>
 *   <li><b>有界重试</b>：失败后重投一条带计数的新消息，最多 3 次（RabbitMQConfig.MAX_RETRY），
 *       不再用无界的 basicNack(requeue=true)。</li>
 *   <li><b>死信收容</b>：达到上限后连同失败上下文转投 lightdisk.dlq，
 *       从"消息蒸发"变成"可审计可恢复"。</li>
 * </ol>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VideoTranscodeConsumer {

    private static final String ROUTING_KEY = "video.transcode";

    private final IVideoTranscodeService videoTranscodeService;
    private final ConsumedMessageMapper consumedMessageMapper;
    private final MqRetrySupport retrySupport;
    private final MqReliabilityMetrics metrics;

    @RabbitListener(queues = RabbitMQConfig.QUEUE_VIDEO_TRANSCODE)
    public void handleTranscode(Map<String, Object> payload, Message message, Channel channel) throws Exception {
        long tag = message.getMessageProperties().getDeliveryTag();
        String messageId = resolveMessageId(message, payload);

        // ① 幂等判重：INSERT IGNORE 返回 0 = 这条消息已被消费过
        if (!claim(messageId)) {
            metrics.incrDuplicate();
            log.warn("【转码消费】重复投递，直接确认: messageId={}", messageId);
            channel.basicAck(tag, false);
            return;
        }

        Long taskId = null;
        try {
            Object raw = payload.get("taskId");
            if (raw instanceof Number) {
                taskId = ((Number) raw).longValue();
            } else if (raw != null) {
                taskId = Long.valueOf(raw.toString());
            }
            if (taskId == null) {
                log.warn("【转码消费】消息缺少 taskId，直接确认丢弃: {}", payload);
                channel.basicAck(tag, false);
                return;
            }
            log.info("【转码消费】开始处理 taskId={}, messageId={}", taskId, messageId);
            videoTranscodeService.execute(taskId);
            channel.basicAck(tag, false);
            log.info("【转码消费】处理结束 taskId={}", taskId);
        } catch (Exception e) {
            // ② 业务失败必须撤销判重标记，否则重投会被判重跳过，永远跑不起来
            releaseClaim(messageId);
            int tried = retrySupport.retryCount(message, payload);
            boolean handled = retrySupport.retryOrDeadLetter(ROUTING_KEY, payload, messageId, tried, e);
            if (handled) {
                // 已重投或已转死信，原消息确认掉
                channel.basicAck(tag, false);
            } else {
                // 转发本身失败（Broker 异常），交回 Broker 兜底
                channel.basicNack(tag, false, true);
            }
        }
    }

    /**
     * 抢占消费权：利用主键唯一约束做原子判重。
     * 去重表不可用（表未建 / DB 抖动）时降级为"不去重"，
     * 不能因为去重组件挂掉就把消息吞了。
     */
    private boolean claim(String messageId) {
        try {
            return consumedMessageMapper.insertIgnore(
                    messageId, RabbitMQConfig.QUEUE_VIDEO_TRANSCODE, LocalDateTime.now()) > 0;
        } catch (Exception e) {
            log.warn("【转码消费】去重表不可用，降级为不去重: messageId={}, err={}", messageId, e.getMessage());
            return true;
        }
    }

    private void releaseClaim(String messageId) {
        try {
            consumedMessageMapper.deleteByMessageId(messageId);
        } catch (Exception ignore) {
            // 撤销失败不影响主流程，最坏情况是这条消息被判重跳过（已有日志可查）
        }
    }

    /** 消息 ID：改造前投递的老消息没有 messageId，兜底生成一个稳定的 */
    private String resolveMessageId(Message message, Map<String, Object> payload) {
        String id = message.getMessageProperties().getMessageId();
        if (id != null && !id.trim().isEmpty()) {
            return id;
        }
        return "legacy-" + RabbitMQConfig.QUEUE_VIDEO_TRANSCODE + "-" + payload.get("taskId");
    }
}
