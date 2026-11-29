package com.star.consumer;

import com.rabbitmq.client.Channel;
import com.star.config.RabbitMQConfig;
import com.star.mapper.ConsumedMessageMapper;
import com.star.monitor.MqReliabilityMetrics;
import com.star.mq.MqRetrySupport;
import com.star.service.FileContentIndexService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
public class FileContentIndexConsumer {

    private final FileContentIndexService indexService;
    private final ConsumedMessageMapper consumedMessageMapper;
    private final MqRetrySupport retrySupport;
    private final MqReliabilityMetrics metrics;

    @RabbitListener(queues = RabbitMQConfig.FILE_UPLOADED)
    public void handle(Map<String, Object> payload, Message message, Channel channel) throws Exception {
        long tag = message.getMessageProperties().getDeliveryTag();
        Long storageId = toLong(payload.get("storageId"));
        String messageId = resolveMessageId(message, storageId);
        if (!claim(messageId)) {
            metrics.incrDuplicate();
            channel.basicAck(tag, false);
            return;
        }

        try {
            if (storageId == null) {
                channel.basicAck(tag, false);
                return;
            }
            indexService.buildIndex(storageId);
            channel.basicAck(tag, false);
        } catch (Exception e) {
            releaseClaim(messageId);
            int tried = retrySupport.retryCount(message, payload);
            boolean handled = retrySupport.retryOrDeadLetter(
                    RabbitMQConfig.ROUTING_FILE_UPLOADED, payload, messageId, tried, e);
            if (handled) {
                channel.basicAck(tag, false);
            } else {
                channel.basicNack(tag, false, true);
            }
        }
    }

    private boolean claim(String messageId) {
        try {
            return consumedMessageMapper.insertIgnore(
                    messageId, RabbitMQConfig.FILE_UPLOADED, LocalDateTime.now()) > 0;
        } catch (Exception e) {
            log.warn("正文索引去重表不可用，降级为幂等重建: messageId={}, err={}",
                    messageId, e.getMessage());
            return true;
        }
    }

    private void releaseClaim(String messageId) {
        try {
            consumedMessageMapper.deleteByMessageId(messageId);
        } catch (Exception ignored) {
            // 索引以 storage_id 唯一，重复执行仍然幂等。
        }
    }

    private Long toLong(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        return value == null ? null : Long.valueOf(value.toString());
    }

    private String resolveMessageId(Message message, Long storageId) {
        String id = message.getMessageProperties().getMessageId();
        return id == null || id.trim().isEmpty()
                ? "legacy-file-index-" + storageId : id;
    }
}
