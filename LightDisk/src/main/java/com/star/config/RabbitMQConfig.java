package com.star.config;

import com.star.monitor.MqReliabilityMetrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ 配置
 *
 * <p>Exchange: lightdisk.direct (Direct Exchange)</p>
 *
 * <p>路由规则:
 * <ul>
 *   <li>share.visited  → 分享被访问通知</li>
 *   <li>email.send     → 异步邮件发送</li>
 *   <li>file.uploaded  → 文件上传后处理（预留）</li>
 *   <li>operation.log  → 操作日志异步写入（预留）</li>
 * </ul>
 *
 * <p><b>可靠性三块拼图（消息从生产者 → Broker → 消费者的完整闭环）：</b>
 * <ol>
 *   <li><b>生产者端</b>：publisher confirm（异步回调）+ mandatory/returns（路由失败可感知）。
 *       默认 convertAndSend 是 fire-and-forget，Broker 收到后并非立刻 fsync，中间有几百毫秒
 *       窗口，此刻断电消息永久丢失而生产者毫不知情 —— 这段只有 confirm 能补。</li>
 *   <li><b>Broker 端</b>：交换机/队列/消息全持久化 + 手动 ack。</li>
 *   <li><b>消费端</b>：有界重试（自己维护 <code>x-retry-count</code> 计数），超限转 DLQ。
 *       ⚠️ 两点容易搞错：
 *       <ul>
 *         <li>计数不能用 Broker 的 <code>x-death</code>——它只在消息真正被 dead-lettered
 *             时才写入，<code>nack(requeue=true)</code> 只是重新入队、不累加，读它永远是 0。</li>
 *         <li><code>basicAck</code> 会让消息直接消失且<b>不会</b>进 DLQ，
 *             只有 <code>basicNack(requeue=false)</code> 才触发死信。
 *             所以超限后是显式把失败上下文转发到 DLX，再 ack 原消息。</li>
 *       </ul></li>
 * </ol>
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class RabbitMQConfig {

    // ==================== Exchange ====================

    public static final String EXCHANGE_NAME = "lightdisk.direct";

    /** 死信交换机：业务队列被拒绝的消息统一转投到这里 */
    public static final String DLX_EXCHANGE = "lightdisk.dlx";

    @Bean
    public DirectExchange directExchange() {
        return new DirectExchange(EXCHANGE_NAME, true, false);
    }

    /** 死信交换机（topic，便于按业务细分 routing key） */
    @Bean
    public TopicExchange dlxExchange() {
        return new TopicExchange(DLX_EXCHANGE, true, false);
    }

    // ==================== Queue 定义 ====================

    /** 分享访问通知队列 */
    public static final String QUEUE_SHARE_VISITED = "lightdisk.share.visited";

    /** 邮件发送队列 */
    public static final String QUEUE_EMAIL_SEND = "lightdisk.email.send";

    /** 文件正文索引队列 */
    public static final String FILE_UPLOADED = "lightdisk.file.uploaded";

    public static final String ROUTING_FILE_UPLOADED = "file.uploaded";

    /** 操作日志队列（预留） */
    public static final String OPERATION_LOG = "lightdisk.operation.log";

    /** 视频转码队列 */
    public static final String QUEUE_VIDEO_TRANSCODE = "lightdisk.video.transcode";

    /** 死信队列：失败消息的收容所，避免"消息蒸发" */
    public static final String QUEUE_DLQ = "lightdisk.dlq";

    /** 死信统一路由键 */
    public static final String ROUTING_DLQ = "dl.#";

    /**
     * 有界重试上限：{@code x-retry-count} 达到该值后不再重投，显式转发到 DLX 进 DLQ。
     * 即"1 次首次投递 + 最多 3 次重投 = 4 次执行机会"，之后进死信等人工处理。
     * 临时故障可以重试，永久故障不能无限循环。
     *
     * <p>注意：本项目<b>不再使用</b> basicNack(requeue=true) 循环重试——它没有次数概念，
     * 数据库长时间不可用时消息会在「队列 → 消费者 → 队列」间无限弹射，形成重试风暴。</p>
     */
    public static final int MAX_RETRY = 3;

    // ==================== Queue Bean ====================

    /**
     * 业务队列模板：持久化 + 挂死信交换机。
     *
     * <p>⚠️ 部署注意：RabbitMQ 不允许用不同参数重复声明已存在的队列，否则启动报
     * PRECONDITION_FAILED。首次升级需先在管理后台删除旧的业务队列（消息会丢，
     * 选业务低峰操作），或改为新建带版本号的队列名。</p>
     */
    private static Queue businessQueue(String name) {
        return QueueBuilder.durable(name)
                .deadLetterExchange(DLX_EXCHANGE)
                .deadLetterRoutingKey("dl.all")
                .build();
    }

    @Bean
    public Queue shareVisitedQueue() {
        return businessQueue(QUEUE_SHARE_VISITED);
    }

    @Bean
    public Queue emailSendQueue() {
        return businessQueue(QUEUE_EMAIL_SEND);
    }

    @Bean
    public Queue fileUploadedQueue() {
        return businessQueue(FILE_UPLOADED);
    }

    @Bean
    public Queue operationLogQueue() {
        return businessQueue(OPERATION_LOG);
    }

    @Bean
    public Queue videoTranscodeQueue() {
        return businessQueue(QUEUE_VIDEO_TRANSCODE);
    }

    /** 死信队列本身不再挂 DLX，避免死循环 */
    @Bean
    public Queue deadLetterQueue() {
        return QueueBuilder.durable(QUEUE_DLQ).build();
    }

    // ==================== Binding ====================

    @Bean
    public Binding bindShareVisited(DirectExchange exchange, Queue shareVisitedQueue) {
        return BindingBuilder.bind(shareVisitedQueue).to(exchange).with("share.visited");
    }

    @Bean
    public Binding bindEmailSend(DirectExchange exchange, Queue emailSendQueue) {
        return BindingBuilder.bind(emailSendQueue).to(exchange).with("email.send");
    }

    @Bean
    public Binding bindFileUploaded(DirectExchange exchange, Queue fileUploadedQueue) {
        return BindingBuilder.bind(fileUploadedQueue).to(exchange).with(ROUTING_FILE_UPLOADED);
    }

    @Bean
    public Binding bindOperationLog(DirectExchange exchange, Queue operationLogQueue) {
        return BindingBuilder.bind(operationLogQueue).to(exchange).with("operation.log");
    }

    @Bean
    public Binding bindVideoTranscode(DirectExchange exchange, Queue videoTranscodeQueue) {
        return BindingBuilder.bind(videoTranscodeQueue).to(exchange).with("video.transcode");
    }

    /** 死信交换机 → 死信队列（topic 通配，业务队列统一发 dl.all） */
    @Bean
    public Binding bindDeadLetter(TopicExchange dlxExchange, Queue deadLetterQueue) {
        return BindingBuilder.bind(deadLetterQueue).to(dlxExchange).with(ROUTING_DLQ);
    }

    // ==================== 消息转换器（JSON） ====================

    @Bean
    public MessageConverter jsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    /**
     * RabbitTemplate：挂生产者确认与路由失败回调。
     *
     * <p>⚠️ confirm 只能告诉你"失败了"，<b>不会替你重发</b>。真正的可靠投递要靠
     *「本地消息表 + 定时重投」：发之前先落一条待发消息，confirm 成功后再标记已发送。</p>
     */
    @Bean
    public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory,
                                         MessageConverter converter,
                                         MqReliabilityMetrics metrics) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(converter);
        // 路由不到队列时回调 ReturnsCallback（否则消息被静默丢弃）
        template.setMandatory(true);

        template.setConfirmCallback((correlationData, ack, cause) -> {
            String id = correlationData == null ? "<none>" : correlationData.getId();
            if (ack) {
                metrics.incrConfirmOk();
            } else {
                metrics.incrConfirmFail();
                log.error("【MQ】消息未到达 Broker（未落盘，生产者却以为发出去了）: id={}, cause={}", id, cause);
            }
        });

        template.setReturnsCallback(returned -> {
            metrics.incrReturnFail();
            log.error("【MQ】消息被 Broker 退回（路由失败，静默丢弃）: exchange={}, routingKey={}, replyText={}",
                    returned.getExchange(), returned.getRoutingKey(), returned.getReplyText());
        });

        return template;
    }
}
