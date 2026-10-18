package com.star.model.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 消息幂等去重表
 *
 * <p>用数据库唯一约束做原子判重：INSERT IGNORE 返回 1 = 首次消费，返回 0 = 已消费过。
 * 相比 Redis SETNX，去重属于<b>正确性要求</b>，不该依赖一个可能挂掉的缓存，所以放数据库更稳。</p>
 *
 * <p>⚠️ 注意：业务执行失败时必须把这条记录删掉，否则重投的消息会被判重跳过，
 * 导致"失败后再也跑不起来"。</p>
 *
 * @TableName consumed_message
 */
@TableName(value = "consumed_message")
@Data
public class ConsumedMessage {

    /** 消息唯一 ID（投递时写入 MessageProperties.messageId） */
    @TableId
    private String messageId;

    /** 队列名 */
    private String queueName;

    /** 首次消费时间，用于归档清理 */
    private LocalDateTime consumedAt;
}
