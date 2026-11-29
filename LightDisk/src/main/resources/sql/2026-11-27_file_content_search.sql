-- TXT / DOC / DOCX 正文索引。索引跟随物理文件复用，避免秒传文件重复解析。
CREATE TABLE IF NOT EXISTS `file_content_index` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `storage_id` BIGINT NOT NULL,
    `content` MEDIUMTEXT NULL,
    `status` VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    `content_length` INT NOT NULL DEFAULT 0,
    `error_message` VARCHAR(500) NULL,
    `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_file_content_storage` (`storage_id`),
    KEY `idx_file_content_status` (`status`),
    CONSTRAINT `fk_file_content_storage`
        FOREIGN KEY (`storage_id`) REFERENCES `storage_file` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='物理文件正文索引';
