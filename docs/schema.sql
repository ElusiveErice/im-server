-- IM M0 数据库结构
-- 目标库：im_m0（utf8mb4 / utf8mb4_0900_ai_ci）
-- 执行方式一：mysql -u im -p im_m0 < docs/schema.sql
-- 执行方式二：Navicat 里打开本文件，全选执行
--
-- 统一约定：所有时间字段存毫秒时间戳（BIGINT），与 docs/api.md 的字段类型一致，
--          避免 DATETIME 与时区、精度来回换算。

-- 业务用户（聊天账号）。注意：这和 MySQL 的数据库账号 im 完全是两回事。
CREATE TABLE IF NOT EXISTS `user` (
  `id`            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `username`      VARCHAR(32)     NOT NULL,
  `password_hash` CHAR(60)        NOT NULL COMMENT 'bcrypt 哈希，固定 60 字符',
  `created_at`    BIGINT          NOT NULL COMMENT '毫秒时间戳',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_username` (`username`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='业务用户';

-- 会话。一对一会话 id 由两个 userId 拼成，小的在前，如 '1:2'。
-- user_a/user_b 是冗余列，只为"按人查会话"能走索引，不靠 LIKE '%:2'。
CREATE TABLE IF NOT EXISTS `conversation` (
  `id`         VARCHAR(32)     NOT NULL COMMENT '会话 id，如 1:2',
  `user_a`     BIGINT UNSIGNED NOT NULL COMMENT '参与者，较小的 userId',
  `user_b`     BIGINT UNSIGNED NOT NULL COMMENT '参与者，较大的 userId',
  `last_seq`   BIGINT          NOT NULL DEFAULT 0 COMMENT '该会话已分配的最大 seq',
  `created_at` BIGINT          NOT NULL COMMENT '毫秒时间戳',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_pair` (`user_a`, `user_b`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='一对一会话';

-- 消息。
-- uk_conv_seq    保证同一会话内 seq 唯一，是"不重不漏"的保险丝
-- uk_conv_client 保证同一会话内 client_msg_id 唯一，负责断线重发的幂等
CREATE TABLE IF NOT EXISTS `message` (
  `id`              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `conversation_id` VARCHAR(32)     NOT NULL,
  `sender_id`       BIGINT UNSIGNED NOT NULL,
  `content`         VARCHAR(2000)   NOT NULL COMMENT '单条上限 2000 字',
  `seq`             BIGINT          NOT NULL COMMENT '会话内连续递增',
  `client_msg_id`   VARCHAR(64)     NOT NULL COMMENT '客户端生成的 UUID，用于幂等',
  `created_at`      BIGINT          NOT NULL COMMENT '毫秒时间戳',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_conv_seq`    (`conversation_id`, `seq`),
  UNIQUE KEY `uk_conv_client` (`conversation_id`, `client_msg_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='消息';