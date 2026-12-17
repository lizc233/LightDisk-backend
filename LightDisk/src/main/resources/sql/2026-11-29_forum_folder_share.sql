-- 社区文件夹分享：顶层附件区分文件/文件夹，文件夹内部保存发布时快照。
ALTER TABLE `forum_attachment`
    MODIFY COLUMN `file_id` BIGINT NULL COMMENT '兼容旧数据：源 file.id，快照读取优先使用 storage_id',
    ADD COLUMN `item_type` TINYINT NOT NULL DEFAULT 1 COMMENT '1-文件 2-文件夹' AFTER `post_id`,
    ADD COLUMN `storage_id` BIGINT NULL COMMENT '文件附件的物理存储快照' AFTER `file_id`,
    ADD COLUMN `source_folder_id` BIGINT NULL COMMENT '文件夹发布时的源 folder.id，仅用于审计' AFTER `storage_id`,
    ADD COLUMN `child_file_count` INT NOT NULL DEFAULT 0 COMMENT '文件夹内文件数' AFTER `file_type`,
    ADD COLUMN `child_folder_count` INT NOT NULL DEFAULT 0 COMMENT '文件夹内子目录数' AFTER `child_file_count`,
    ADD KEY `idx_storage` (`storage_id`);

-- 让历史单文件附件也具备稳定的物理存储引用。
UPDATE `forum_attachment` a
INNER JOIN `file` f ON f.id = a.file_id
SET a.storage_id = f.storage_id
WHERE a.item_type = 1 AND a.storage_id IS NULL;

CREATE TABLE IF NOT EXISTS `forum_attachment_node` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `attachment_id` BIGINT NOT NULL COMMENT '所属文件夹附件',
    `node_type` TINYINT NOT NULL COMMENT '1-文件夹 2-文件',
    `relative_path` VARCHAR(1000) NOT NULL COMMENT '相对于分享根文件夹的路径',
    `node_name` VARCHAR(255) NOT NULL,
    `storage_id` BIGINT NULL COMMENT '文件节点对应 storage_file.id',
    `file_size` BIGINT NOT NULL DEFAULT 0,
    `sort_order` INT NOT NULL DEFAULT 0,
    `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (`id`),
    KEY `idx_attachment_order` (`attachment_id`, `sort_order`),
    KEY `idx_node_storage` (`storage_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='社区文件夹附件发布快照';

ALTER TABLE `forum_favorite`
    ADD COLUMN `saved_folder_id` BIGINT NULL COMMENT '收藏资料包在用户网盘中的根文件夹ID' AFTER `file_ids`;
