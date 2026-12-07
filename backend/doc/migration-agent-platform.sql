-- ============================================================================
-- 通用 Agent 平台 —— 已建库的增量迁移脚本
--
-- 适用场景：数据库里已经有旧版本的 20 张表（全新部署直接跑 schema.sql 即可，
-- 那边已经包含这些定义，不需要再执行本脚本）。
--
-- 幂等性：每条语句都先判断存在性，重复执行不报错（MySQL 8 没有
-- ADD COLUMN IF NOT EXISTS，因此用 information_schema 判断）。
-- ============================================================================

-- ---------- 1. 新增 agent 表（Agent 定义） ----------
CREATE TABLE IF NOT EXISTS `agent`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `user_id` bigint NULL DEFAULT NULL COMMENT '创建人（sys_user.id）；NULL=历史/系统内置，仅 admin 可维护',
  `name` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'Agent 名称（对话页顶部展示）',
  `avatar` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '头像字符（emoji，不用图片资源，省一套静态文件）',
  `description` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '简介（列表与对话页开场白展示）',
  `system_prompt` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '该 Agent 的角色提示（注入位置：内置提示之后、技能之前）',
  `permission` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '只读' COMMENT '能力上限（合法值见 Permissions）；运行时与使用者自身权限取 min（fail-closed）',
  `allowed_skills` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '允许注入的技能 id，JSON 数组如 [1,3]；NULL/空数组=不注入任何技能',
  `allowed_tools` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '允许的工具名，JSON 数组；NULL=按权限全量放行，空数组=一个都不给',
  `default_model` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '默认模型名（对话页可再切换；空=跟随使用者当前提供商）',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'draft' COMMENT '状态：draft 草稿（不可对话）/ published 已发布 / archived 已下架',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_user_status`(`user_id` ASC, `status` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '通用 Agent 定义表' ROW_FORMAT = Dynamic;

-- ---------- 2. 新增 agent_grant 表（发布 = 授权给谁用） ----------
CREATE TABLE IF NOT EXISTS `agent_grant`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `agent_id` bigint NOT NULL COMMENT '被授权的 Agent（agent.id）',
  `user_id` bigint NOT NULL COMMENT '被授权使用者（sys_user.id）',
  `granted_by` bigint NULL DEFAULT NULL COMMENT '授权操作人（sys_user.id）',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '授权时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_agent_user`(`agent_id` ASC, `user_id` ASC) USING BTREE,
  INDEX `idx_user`(`user_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'Agent 使用授权表' ROW_FORMAT = Dynamic;

-- ---------- 3. chat_session 增加 agent_id 列 ----------
-- 用存储过程包一层，避免重复执行时报 1060 (Duplicate column name)。
DROP PROCEDURE IF EXISTS `harness_add_agent_id`;
DELIMITER $$
CREATE PROCEDURE `harness_add_agent_id`()
BEGIN
  IF NOT EXISTS (
      SELECT 1 FROM information_schema.COLUMNS
       WHERE TABLE_SCHEMA = DATABASE()
         AND TABLE_NAME = 'chat_session'
         AND COLUMN_NAME = 'agent_id'
  ) THEN
    ALTER TABLE `chat_session`
      ADD COLUMN `agent_id` bigint NULL DEFAULT NULL
      COMMENT '所属 Agent（agent.id）；NULL=管理模式的普通会话（老功能）'
      AFTER `server_id`;
  END IF;
  IF NOT EXISTS (
      SELECT 1 FROM information_schema.STATISTICS
       WHERE TABLE_SCHEMA = DATABASE()
         AND TABLE_NAME = 'chat_session'
         AND INDEX_NAME = 'idx_agent_updated'
  ) THEN
    ALTER TABLE `chat_session`
      ADD INDEX `idx_agent_updated`(`agent_id` ASC, `deleted_at` ASC, `updated_at` ASC) USING BTREE;
  END IF;
END$$
DELIMITER ;

CALL `harness_add_agent_id`();
DROP PROCEDURE IF EXISTS `harness_add_agent_id`;

-- ============================================================
-- 追加：Agent 与来源会话的关联（删会话时联动清理 Agent）
-- ------------------------------------------------------------
-- 为什么需要：从会话转出的 Agent，其知识库与 README 都源自那个会话。
-- 不留关联会导致两个问题：
--   1) 删掉源会话后，Agent 仍在列表里、内容还是旧的，用户找不到来源；
--   2) 删会话时无法提示「会连带删除这个 Agent」——服务端不知道有这个 Agent。
--
-- 幂等写法：老库可能已经执行过，重复执行应当跳过而非报错。
-- ============================================================

SET @col_exists := (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent' AND COLUMN_NAME = 'source_session_id'
);
SET @ddl := IF(@col_exists = 0,
  'ALTER TABLE `agent` ADD COLUMN `source_session_id` bigint NULL DEFAULT NULL COMMENT ''来源会话 id（从会话转出时记录；手工新建为 NULL）。删会话会连带删该 Agent''',
  'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @idx_exists := (
  SELECT COUNT(*) FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent' AND INDEX_NAME = 'idx_source_session'
);
SET @ddl2 := IF(@idx_exists = 0,
  'ALTER TABLE `agent` ADD INDEX `idx_source_session`(`source_session_id`)',
  'SELECT 1');
PREPARE stmt2 FROM @ddl2;
EXECUTE stmt2;
DEALLOCATE PREPARE stmt2;
