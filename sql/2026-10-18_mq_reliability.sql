-- =============================================================
-- MQ 可靠性升级脚本（幂等，可重复执行）
-- 执行：mysql -uroot -p lightdisk --default-character-set=utf8mb4 < sql/2026-10-18_mq_reliability.sql
-- =============================================================

-- 1. 消息幂等去重表
--    message_id 做主键，利用数据库唯一约束做原子判重（INSERT IGNORE 返回 0 即已消费过）。
--    去重是正确性要求，不放在 Redis —— 缓存挂掉会导致重复执行 FFmpeg，白烧 CPU。
CREATE TABLE IF NOT EXISTS consumed_message (
  message_id  VARCHAR(64) NOT NULL COMMENT '消息唯一ID（投递时写入 MessageProperties.messageId）',
  queue_name  VARCHAR(64) NOT NULL COMMENT '队列名',
  consumed_at DATETIME    NOT NULL COMMENT '首次消费时间，用于归档清理',
  PRIMARY KEY (message_id),
  KEY idx_consumed_at (consumed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='消息幂等去重表';

-- =============================================================
-- 2. 死信交换机 / 死信队列：由应用启动时的 RabbitMQConfig 自动声明，无需建表。
--
--    ⚠️ 升级注意（PRECONDITION_FAILED）：
--    本次改造给业务队列新增了 x-dead-letter-exchange 参数。RabbitMQ 不允许用
--    不同参数重复声明一个已存在的队列，启动会报：
--      PRECONDITION_FAILED - inequivalent arg 'x-dead-letter-exchange' for queue ...
--    处理办法（二选一，选业务低峰操作）：
--      a) 在 RabbitMQ 管理后台删除旧业务队列（lightdisk.video.transcode / lightdisk.email.send
--         / lightdisk.share.visited / lightdisk.file.uploaded / lightdisk.operation.log），
--         重启应用后会自动以新参数重建（队列里待处理的消息会丢失）；
--      b) 或者把 RabbitMQConfig 里的队列常量改成带版本号的新名字（如 lightdisk.video.transcode.v2），
--         新旧并存平滑过渡。
--
--    验证：启动后管理后台应能看到
--      exchange: lightdisk.dlx (topic, D)
--      queue:    lightdisk.dlq (D, DLX)
--      业务队列 Features 里带 "DLX"
-- =============================================================
