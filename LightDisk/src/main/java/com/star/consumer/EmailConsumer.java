package com.star.consumer;

import com.star.config.RabbitMQConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

import com.rabbitmq.client.Channel;
import com.star.mapper.ConsumedMessageMapper;
import com.star.mq.MqRetrySupport;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * 异步邮件发送消费者
 * 验证码、密码重置等邮件通过 RabbitMQ 异步发送
 * 失败可重试，不阻塞主业务流程
 *
 * <p>与转码消费者同样处理：有界重试（最多 RabbitMQConfig.MAX_RETRY 次）+ 超限转死信。
 * 去重仅在消息带 messageId 时启用（老消息没有，就只做重试）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmailConsumer {

    private static final String ROUTING_KEY = "email.send";

    @Autowired(required = false)
    private JavaMailSender mailSender;

    private final MqRetrySupport retrySupport;
    private final ConsumedMessageMapper consumedMessageMapper;

    @RabbitListener(queues = RabbitMQConfig.QUEUE_EMAIL_SEND)
    public void handleEmailSend(Map<String, Object> payload, Message message, Channel channel) throws Exception {
        long tag = message.getMessageProperties().getDeliveryTag();
        String rawId = message.getMessageProperties().getMessageId();
        boolean dedupable = rawId != null && !rawId.trim().isEmpty();
        String messageId = dedupable ? rawId : "auto-" + UUID.randomUUID();

        if (dedupable && !claim(messageId)) {
            log.warn("【邮件发送】重复投递，直接确认: messageId={}", messageId);
            channel.basicAck(tag, false);
            return;
        }
        try {
            log.info("【邮件发送】收到消息: {}", payload);

            String to = (String) payload.get("to");
            String subject = (String) payload.get("subject");
            String content = (String) payload.get("content");

            if (mailSender == null) {
                log.warn("【邮件发送】邮件服务未配置（lightdisk.mail.enabled=false），跳过发送");
                log.info("【邮件发送】模拟发送: to={}, subject={}", to, subject);
                channel.basicAck(tag, false);
                return;
            }

            SimpleMailMessage mailMessage = new SimpleMailMessage();
            mailMessage.setTo(to);
            mailMessage.setSubject(subject);
            mailMessage.setText(content);
            mailMessage.setFrom(payload.getOrDefault("from", "noreply@lightdisk.com").toString());

            mailSender.send(mailMessage);
            log.info("【邮件发送】成功: to={}", to);

            channel.basicAck(tag, false);

        } catch (Exception e) {
            // 失败要撤销判重标记，否则重投会被判重跳过
            if (dedupable) {
                try {
                    consumedMessageMapper.deleteByMessageId(messageId);
                } catch (Exception ignore) {
                    // 忽略
                }
            }
            int tried = retrySupport.retryCount(message, payload);
            boolean handled = retrySupport.retryOrDeadLetter(ROUTING_KEY, payload, messageId, tried, e);
            if (handled) {
                channel.basicAck(tag, false);
            } else {
                channel.basicNack(tag, false, true);
            }
        }
    }

    /** 抢占消费权（表不存在时降级为不去重，不能因为去重组件挂掉就吞掉消息） */
    private boolean claim(String messageId) {
        try {
            return consumedMessageMapper.insertIgnore(
                    messageId, RabbitMQConfig.QUEUE_EMAIL_SEND, LocalDateTime.now()) > 0;
        } catch (Exception e) {
            log.warn("【邮件发送】去重表不可用，降级为不去重: messageId={}, err={}", messageId, e.getMessage());
            return true;
        }
    }
}
