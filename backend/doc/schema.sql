-- =============================================================
-- DeepSeek Harness MySQL 初始化脚本
-- 数据库：deepseek_harness（UTF-8）
-- 执行方式：mysql -u root -p deepseek_harness < schema.sql
-- 说明：无种子数据。工作区/会话/消息由用户在前端创建；
--       app_config 首次访问时由应用自动写入一行默认配置（deepseek-v4-flash）。
-- =============================================================

-- 工作区表
-- path 为文件/命令类工具的根目录（绝对路径），为空时工具不可用于文件操作
CREATE TABLE IF NOT EXISTS workspace (
    id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    name       VARCHAR(100) NOT NULL COMMENT '工作区名称',
    path       VARCHAR(500) NULL COMMENT '工作区根目录（绝对路径，工具执行范围）',
    active     TINYINT      NOT NULL DEFAULT 0 COMMENT '是否当前工作区：1 是 / 0 否',
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='工作区表';

-- 已有数据库迁移（仅对已按旧结构建表的环境执行）：
-- ALTER TABLE workspace ADD COLUMN path VARCHAR(500) NULL COMMENT '工作区根目录（绝对路径，工具执行范围）' AFTER name;

-- 会话表
-- title 为空字符串表示未命名：首次对话时由后端自动用用户的第一条消息命名
-- uuid 由后端代码生成并写入（SessionService.create 中 UUID.randomUUID()），不使用数据库默认值
CREATE TABLE IF NOT EXISTS chat_session (
    id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    uuid         VARCHAR(36)  NOT NULL COMMENT '会话唯一标识（URL 中使用，由后端生成）',
    workspace_id BIGINT       NULL COMMENT '所属工作区 id（workspace.id）',
    title        VARCHAR(100) NOT NULL DEFAULT '' COMMENT '会话标题（空字符串表示未命名）',
    active       TINYINT      NOT NULL DEFAULT 0 COMMENT '是否当前会话：1 是 / 0 否',
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_uuid (uuid),
    KEY idx_workspace_id (workspace_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='会话表';

-- ------------------------------------------------------------------
-- 已有数据库迁移（仅对已按旧结构建表的环境执行）：
-- ALTER TABLE chat_session ADD COLUMN uuid VARCHAR(36) NULL COMMENT '会话唯一标识（URL 中使用）' AFTER id;
-- UPDATE chat_session SET uuid = UUID() WHERE uuid IS NULL;
-- ALTER TABLE chat_session MODIFY COLUMN uuid VARCHAR(36) NOT NULL COMMENT '会话唯一标识（URL 中使用）';
-- ALTER TABLE chat_session ADD UNIQUE KEY uk_uuid (uuid);
-- ------------------------------------------------------------------

-- 消息表：reasoning / tools / stats / deliverables 以 JSON 字符串存储
-- role：user=用户 / assistant=助手 / tool=工具执行结果
-- tool_calls 存于含工具调用的 assistant 消息（OpenAI tool_calls JSON），用于重建历史；
-- tools 为最终展示用工具卡片 JSON 数组；tool_call_id 用于 tool 消息关联
CREATE TABLE IF NOT EXISTS chat_message (
    id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    session_id   BIGINT       NOT NULL COMMENT '所属会话 id（chat_session.id）',
    role         VARCHAR(16)  NOT NULL COMMENT '消息角色：user / assistant / tool',
    content      MEDIUMTEXT   NOT NULL COMMENT '消息内容（markdown；tool 消息为工具执行结果）',
    model        VARCHAR(64)  NULL COMMENT '模型标识（仅 assistant 消息）',
    reasoning    MEDIUMTEXT   NULL COMMENT '思考过程 JSON：{summary, steps[]}（思考内容可能很长，使用 MEDIUMTEXT）',
    tools        MEDIUMTEXT   NULL COMMENT '工具调用展示 JSON 数组（含工具结果详情，使用 MEDIUMTEXT）',
    tool_calls   TEXT         NULL COMMENT 'OpenAI tool_calls JSON（含工具调用的 assistant 消息）',
    tool_call_id VARCHAR(64)  NULL COMMENT 'tool 消息关联的 tool_call id',
    stats        TEXT         NULL COMMENT '会话统计 JSON',
    deliverables TEXT         NULL COMMENT '交付文件 JSON 数组',
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    KEY idx_session_id (session_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='消息表';

-- 已有数据库迁移（仅对已按旧结构建表的环境执行）：
-- ALTER TABLE chat_message ADD COLUMN tool_calls TEXT NULL COMMENT 'OpenAI tool_calls JSON' AFTER tools;
-- ALTER TABLE chat_message ADD COLUMN tool_call_id VARCHAR(64) NULL COMMENT 'tool 消息关联的 tool_call id' AFTER tool_calls;
-- 思考/工具详情可能超过 TEXT(64KB) 上限导致插入失败，已加宽为 MEDIUMTEXT：
-- ALTER TABLE chat_message MODIFY COLUMN reasoning MEDIUMTEXT NULL COMMENT '思考过程 JSON：{summary, steps[]}';
-- ALTER TABLE chat_message MODIFY COLUMN tools MEDIUMTEXT NULL COMMENT '工具调用展示 JSON 数组';

-- 应用配置表（当前只保留一行全局配置，首次访问由应用自动创建）
CREATE TABLE IF NOT EXISTS app_config (
    id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    model      VARCHAR(64)  NOT NULL DEFAULT 'deepseek-v4-flash' COMMENT '当前模型',
    preset     VARCHAR(32)  NOT NULL DEFAULT '标准' COMMENT '预设',
    permission VARCHAR(32)  NOT NULL DEFAULT '自动（Ask）' COMMENT '权限',
    thinking   VARCHAR(32)  NOT NULL DEFAULT '深度思考' COMMENT '推理等级',
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='应用配置表';
