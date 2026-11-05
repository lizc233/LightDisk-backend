-- ============================================================
-- 校园资料社区（论坛）建表脚本
-- 设计要点：
--   1. 帖子附件只存 file_id，指向已有 file 表 → storage_file，
--      全站同一份资料只保留一份物理文件（复用 MD5 去重）
--   2. 计数字段冗余在 forum_post 上，Redis 承接写热点后异步回写
--   3. forum_favorite 同时承担「收藏」与「转存记录」两种语义
-- 执行顺序：先执行本脚本，再启动后端
-- ============================================================

CREATE TABLE IF NOT EXISTS `forum_post` (
  `id`             BIGINT       NOT NULL AUTO_INCREMENT COMMENT '帖子ID',
  `user_id`        BIGINT       NOT NULL COMMENT '作者ID',
  `title`          VARCHAR(120) NOT NULL COMMENT '标题',
  `content`        MEDIUMTEXT   NULL COMMENT '正文',
  `category`       VARCHAR(32)  NOT NULL DEFAULT '其他' COMMENT '分类：课程资料/考研/竞赛/求助/其他',
  `course_code`    VARCHAR(64)  NULL COMMENT '课程码，如 CS101，用于画像与检索',
  `post_type`      TINYINT      NOT NULL DEFAULT 0 COMMENT '0-普通 1-求助 2-转发',
  `quote_post_id`  BIGINT       NULL COMMENT '转发引用的原帖ID',
  `status`         TINYINT      NOT NULL DEFAULT 1 COMMENT '1-正常 0-已删除',
  `like_count`     INT          NOT NULL DEFAULT 0 COMMENT '点赞数',
  `comment_count`  INT          NOT NULL DEFAULT 0 COMMENT '评论数',
  `favorite_count` INT          NOT NULL DEFAULT 0 COMMENT '收藏数（= 转存人数）',
  `view_count`     INT          NOT NULL DEFAULT 0 COMMENT '浏览数',
  `created_at`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_created` (`created_at`),
  KEY `idx_user` (`user_id`, `created_at`),
  KEY `idx_cat` (`category`, `created_at`),
  KEY `idx_type` (`post_type`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='社区帖子';

CREATE TABLE IF NOT EXISTS `forum_attachment` (
  `id`         BIGINT      NOT NULL AUTO_INCREMENT COMMENT '附件ID',
  `post_id`    BIGINT      NOT NULL COMMENT '帖子ID',
  `file_id`    BIGINT      NOT NULL COMMENT '指向 file 表（用户网盘文件记录）',
  `file_name`  VARCHAR(255) NOT NULL COMMENT '冗余文件名，避免列表联表',
  `file_size`  BIGINT      NOT NULL DEFAULT 0 COMMENT '冗余文件大小',
  `file_type`  VARCHAR(32) NULL COMMENT '扩展名',
  `sort_order` INT         NOT NULL DEFAULT 0 COMMENT '排序',
  `created_at` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_post` (`post_id`, `sort_order`),
  KEY `idx_file` (`file_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='帖子附件（引用关系，不存物理文件）';

CREATE TABLE IF NOT EXISTS `forum_comment` (
  `id`         BIGINT     NOT NULL AUTO_INCREMENT COMMENT '评论ID',
  `post_id`    BIGINT     NOT NULL COMMENT '帖子ID',
  `user_id`    BIGINT     NOT NULL COMMENT '评论者',
  `parent_id`  BIGINT     NOT NULL DEFAULT 0 COMMENT '0-一级评论，否则为回复目标评论ID（只做两层）',
  `content`    TEXT       NOT NULL COMMENT '内容',
  `status`     TINYINT    NOT NULL DEFAULT 1 COMMENT '1-正常 0-已删除',
  `created_at` DATETIME   NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_post_created` (`post_id`, `created_at`),
  KEY `idx_parent` (`parent_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='帖子评论（时间序，两层）';

CREATE TABLE IF NOT EXISTS `forum_like` (
  `id`         BIGINT   NOT NULL AUTO_INCREMENT,
  `post_id`    BIGINT   NOT NULL COMMENT '帖子ID',
  `user_id`    BIGINT   NOT NULL COMMENT '点赞用户',
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_post_user` (`post_id`, `user_id`),
  KEY `idx_user` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='帖子点赞（唯一键天然幂等）';

CREATE TABLE IF NOT EXISTS `forum_favorite` (
  `id`         BIGINT       NOT NULL AUTO_INCREMENT,
  `post_id`    BIGINT       NOT NULL COMMENT '帖子ID',
  `user_id`    BIGINT       NOT NULL COMMENT '收藏人',
  `file_ids`   VARCHAR(512) NULL COMMENT '转存后在我的网盘生成的 file.id 列表（无附件则为空）',
  `created_at` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_post_user` (`post_id`, `user_id`),
  KEY `idx_user` (`user_id`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='帖子收藏 / 资料转存记录';
