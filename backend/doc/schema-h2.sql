-- ============================================================================
-- DeepSeek Harness —— H2 兜底模式建表脚本
--
-- 只在 harness.db.type = h2（环境变量 HARNESS_DB_TYPE=h2）时执行，
-- 由 application-h2.yml 的 spring.sql.init.schema-locations 指定。
--
-- 【与 doc/schema.sql 的关系】
--   表、列、唯一键、索引与 schema.sql 保持一致，但**语法必须写成纯 ANSI**：
--   H2 解析不了 ENGINE=InnoDB / CHARACTER SET / COLLATE / ROW_FORMAT /
--   INDEX ... USING BTREE / ON UPDATE CURRENT_TIMESTAMP / 反引号 这些 MySQL 专有子句。
--   因此这是一份独立脚本，不是那份的简单改编。
--
-- 【类型映射约定】
--   MySQL mediumtext / text  → CLOB
--       （H2 的 CLOB 没有长度上限，实际写入量由 MessageColumnLimits 的
--         MAX_FIELD_BYTES=1MB 封顶，语义与 mediumtext 的「足够大」一致）
--   MySQL tinyint            → SMALLINT（实体里是 Integer，JDBC 映射最稳）
--   MySQL datetime           → TIMESTAMP
--   MySQL AUTO_INCREMENT     → AUTO_INCREMENT（H2 在 MODE=MySQL 下同样支持）
--   MySQL ON UPDATE CURRENT_TIMESTAMP → 无对应语法，改为由应用层写入
--       （代码里所有 update 都会显式 set updated_at，见各 Service）
--
-- 【必须与 schema.sql 同步】
--   两份脚本描述同一个库。改 schema.sql 的表结构时，这里必须同步改，
--   否则 H2 模式下会出现「缺列 → 插入报错」。启动自检（DbStartupReport）
--   会打印实际建出的表数量，便于发现漏建。
-- ============================================================================

-- ----------------------------
-- agent：通用 Agent 定义
-- ----------------------------
CREATE TABLE IF NOT EXISTS agent (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT,
  source_session_id BIGINT,
  workspace_dir VARCHAR(1000),
  name VARCHAR(100) NOT NULL,
  avatar VARCHAR(16),
  description VARCHAR(1000),
  system_prompt CLOB,
  permission VARCHAR(32) DEFAULT '只读' NOT NULL,
  allowed_skills CLOB,
  allowed_tools CLOB,
  default_model VARCHAR(200),
  status VARCHAR(16) DEFAULT 'draft' NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_agent PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_agent_user_status ON agent (user_id, status);
CREATE INDEX IF NOT EXISTS idx_agent_source_session ON agent (source_session_id);

-- ----------------------------
-- agent_grant：Agent 使用授权
--   uk_agent_user 是「重复授权幂等」的唯一依据：Service 层靠捕获
--   唯一键冲突来实现「已存在则跳过」（见 AgentAccessService#grant）。
-- ----------------------------
CREATE TABLE IF NOT EXISTS agent_grant (
  id BIGINT NOT NULL AUTO_INCREMENT,
  agent_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  granted_by BIGINT,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_agent_grant PRIMARY KEY (id)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_agent_grant_agent_user ON agent_grant (agent_id, user_id);
CREATE INDEX IF NOT EXISTS idx_agent_grant_user ON agent_grant (user_id);

-- ----------------------------
-- agent_memory：全局记忆
--   uk_user_scope_hash 与 uk_scope_hash 都建：后者是 user_id 为 NULL 的
--   历史数据去重兜底（NULL 在唯一索引里互不相等，故单列拆出来）。
-- ----------------------------
CREATE TABLE IF NOT EXISTS agent_memory (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT,
  scope VARCHAR(64) DEFAULT 'default' NOT NULL,
  category VARCHAR(32) DEFAULT 'habit' NOT NULL,
  content VARCHAR(500) NOT NULL,
  content_hash CHAR(64) NOT NULL,
  hits INT DEFAULT 1 NOT NULL,
  enabled SMALLINT DEFAULT 1 NOT NULL,
  source_session_id BIGINT,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  last_used_at TIMESTAMP,
  CONSTRAINT pk_agent_memory PRIMARY KEY (id)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_agent_memory_scope_hash ON agent_memory (scope, content_hash);
CREATE UNIQUE INDEX IF NOT EXISTS uk_agent_memory_user_scope_hash ON agent_memory (user_id, scope, content_hash);
CREATE INDEX IF NOT EXISTS idx_agent_memory_enabled ON agent_memory (enabled, hits);

-- ----------------------------
-- app_config：应用配置（按用户隔离）
-- ----------------------------
CREATE TABLE IF NOT EXISTS app_config (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT,
  model VARCHAR(64) DEFAULT 'deepseek-v4-flash' NOT NULL,
  preset VARCHAR(32) DEFAULT '标准' NOT NULL,
  permission VARCHAR(32) DEFAULT '自动（Ask）' NOT NULL,
  thinking VARCHAR(32) DEFAULT '深度思考' NOT NULL,
  CONSTRAINT pk_app_config PRIMARY KEY (id)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_app_config_user ON app_config (user_id);

-- ----------------------------
-- chat_message：消息
-- ----------------------------
CREATE TABLE IF NOT EXISTS chat_message (
  id BIGINT NOT NULL AUTO_INCREMENT,
  session_id BIGINT NOT NULL,
  role VARCHAR(16) NOT NULL,
  content CLOB NOT NULL,
  model VARCHAR(64),
  reasoning CLOB,
  tools CLOB,
  tool_calls CLOB,
  tool_call_id VARCHAR(64),
  stats CLOB,
  deliverables CLOB,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_chat_message PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_chat_message_session ON chat_message (session_id, id);

-- ----------------------------
-- chat_session：会话
-- ----------------------------
CREATE TABLE IF NOT EXISTS chat_session (
  id BIGINT NOT NULL AUTO_INCREMENT,
  uuid VARCHAR(36) NOT NULL,
  user_id BIGINT,
  workspace_id BIGINT,
  title VARCHAR(100) DEFAULT '' NOT NULL,
  permission VARCHAR(32),
  server_id BIGINT,
  agent_id BIGINT,
  deleted_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_chat_session PRIMARY KEY (id)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_chat_session_uuid ON chat_session (uuid);
CREATE INDEX IF NOT EXISTS idx_chat_session_workspace ON chat_session (workspace_id);
CREATE INDEX IF NOT EXISTS idx_chat_session_deleted_updated ON chat_session (deleted_at, updated_at);
CREATE INDEX IF NOT EXISTS idx_chat_session_user_deleted_updated ON chat_session (user_id, deleted_at, updated_at);
CREATE INDEX IF NOT EXISTS idx_chat_session_agent_updated ON chat_session (agent_id, deleted_at, updated_at);

-- ----------------------------
-- mcp_server：MCP Server 配置
-- ----------------------------
CREATE TABLE IF NOT EXISTS mcp_server (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT,
  name VARCHAR(100) NOT NULL,
  transport VARCHAR(16) DEFAULT 'stdio' NOT NULL,
  command VARCHAR(500),
  args CLOB,
  env CLOB,
  url VARCHAR(500),
  headers CLOB,
  enabled SMALLINT DEFAULT 1 NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_mcp_server PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_mcp_server_user ON mcp_server (user_id);

-- ----------------------------
-- model_provider：模型提供商
-- ----------------------------
CREATE TABLE IF NOT EXISTS model_provider (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT,
  provider_key VARCHAR(64) NOT NULL,
  name VARCHAR(100) NOT NULL,
  base_url VARCHAR(500) NOT NULL,
  api_key VARCHAR(1000) DEFAULT '' NOT NULL,
  model VARCHAR(200) NOT NULL,
  context_window BIGINT,
  thinking SMALLINT DEFAULT 1 NOT NULL,
  enabled SMALLINT DEFAULT 1 NOT NULL,
  active SMALLINT DEFAULT 0 NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_model_provider PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_model_provider_user_active ON model_provider (user_id, active, enabled);

-- ----------------------------
-- object_storage：对象存储配置
-- ----------------------------
CREATE TABLE IF NOT EXISTS object_storage (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT,
  endpoint VARCHAR(500),
  region VARCHAR(100),
  access_key VARCHAR(500),
  secret_key VARCHAR(500),
  bucket VARCHAR(200),
  path_style SMALLINT DEFAULT 1 NOT NULL,
  path_prefix VARCHAR(200) DEFAULT 'attachments' NOT NULL,
  public_base VARCHAR(500),
  enabled SMALLINT DEFAULT 0 NOT NULL,
  CONSTRAINT pk_object_storage PRIMARY KEY (id)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_object_storage_user ON object_storage (user_id);

-- ----------------------------
-- remote_policy：远程命令审批策略
-- ----------------------------
CREATE TABLE IF NOT EXISTS remote_policy (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT,
  mode VARCHAR(32) DEFAULT '逐条确认' NOT NULL,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_remote_policy PRIMARY KEY (id)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_remote_policy_user ON remote_policy (user_id);

-- ----------------------------
-- remote_server：远程服务器
-- ----------------------------
CREATE TABLE IF NOT EXISTS remote_server (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT,
  name VARCHAR(100) NOT NULL,
  host VARCHAR(200) NOT NULL,
  port INT DEFAULT 22 NOT NULL,
  username VARCHAR(100) NOT NULL,
  auth_type VARCHAR(16) DEFAULT 'password' NOT NULL,
  password_cipher VARCHAR(2000),
  key_path VARCHAR(500),
  host_key_fp VARCHAR(200),
  remark VARCHAR(500),
  enabled SMALLINT DEFAULT 1 NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_remote_server PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_remote_server_enabled ON remote_server (enabled);
CREATE INDEX IF NOT EXISTS idx_remote_server_user ON remote_server (user_id);

-- ----------------------------
-- skill：技能
-- ----------------------------
CREATE TABLE IF NOT EXISTS skill (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT,
  name VARCHAR(100) NOT NULL,
  description VARCHAR(1000),
  instruction CLOB,
  enabled SMALLINT DEFAULT 0 NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_skill PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_skill_user ON skill (user_id);

-- ----------------------------
-- ssh_audit_log：远程命令审计
-- ----------------------------
CREATE TABLE IF NOT EXISTS ssh_audit_log (
  id BIGINT NOT NULL AUTO_INCREMENT,
  session_id BIGINT,
  server_id BIGINT,
  server_name VARCHAR(100),
  command VARCHAR(4000) NOT NULL,
  risk_level VARCHAR(16) DEFAULT 'read' NOT NULL,
  executor VARCHAR(16) DEFAULT 'agent' NOT NULL,
  exit_code INT,
  output_digest VARCHAR(1000),
  manual_output VARCHAR(1000),
  duration_ms INT,
  note VARCHAR(1000),
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  finished_at TIMESTAMP,
  CONSTRAINT pk_ssh_audit_log PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_ssh_audit_log_session ON ssh_audit_log (session_id, id);

-- ----------------------------
-- sys_user：系统用户
--   uk_username 是登录查询的唯一依据；用户的角色/状态由 role/status 两列判定。
-- ----------------------------
CREATE TABLE IF NOT EXISTS sys_user (
  id BIGINT NOT NULL AUTO_INCREMENT,
  username VARCHAR(64) NOT NULL,
  password_hash VARCHAR(100) NOT NULL,
  display_name VARCHAR(64),
  role VARCHAR(16) DEFAULT 'user' NOT NULL,
  status SMALLINT DEFAULT 1 NOT NULL,
  remark VARCHAR(255),
  last_login_at TIMESTAMP,
  token_version INT DEFAULT 0 NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_sys_user PRIMARY KEY (id)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_sys_user_username ON sys_user (username);
CREATE INDEX IF NOT EXISTS idx_sys_user_role_status ON sys_user (role, status);

-- ----------------------------
-- team_artifact：群交付产物
-- ----------------------------
CREATE TABLE IF NOT EXISTS team_artifact (
  id BIGINT NOT NULL AUTO_INCREMENT,
  group_id BIGINT NOT NULL,
  task_id BIGINT,
  role_key VARCHAR(32),
  name VARCHAR(200) NOT NULL,
  path VARCHAR(500) NOT NULL,
  size_bytes BIGINT DEFAULT 0 NOT NULL,
  content CLOB,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_team_artifact PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_team_artifact_group ON team_artifact (group_id, id);
CREATE INDEX IF NOT EXISTS idx_team_artifact_task ON team_artifact (task_id);

-- ----------------------------
-- team_group：团队协作群
-- ----------------------------
CREATE TABLE IF NOT EXISTS team_group (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT,
  uuid VARCHAR(36) NOT NULL,
  title VARCHAR(100) DEFAULT '' NOT NULL,
  goal VARCHAR(2000),
  root_path VARCHAR(500),
  plan_json CLOB,
  plan_updated_at TIMESTAMP,
  status VARCHAR(16) DEFAULT 'active' NOT NULL,
  server_id BIGINT,
  deleted_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_team_group PRIMARY KEY (id)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_team_group_uuid ON team_group (uuid);
CREATE INDEX IF NOT EXISTS idx_team_group_user ON team_group (user_id);

-- ----------------------------
-- team_member：群成员
-- ----------------------------
CREATE TABLE IF NOT EXISTS team_member (
  id BIGINT NOT NULL AUTO_INCREMENT,
  group_id BIGINT NOT NULL,
  role_key VARCHAR(32) NOT NULL,
  role_kind VARCHAR(16) DEFAULT 'worker' NOT NULL,
  display_name VARCHAR(64) NOT NULL,
  emoji VARCHAR(16),
  duty VARCHAR(200),
  role_prompt CLOB,
  session_id BIGINT,
  workspace_id BIGINT,
  model VARCHAR(200),
  status VARCHAR(16) DEFAULT 'idle' NOT NULL,
  enabled SMALLINT DEFAULT 1 NOT NULL,
  sort_order INT DEFAULT 0 NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_team_member PRIMARY KEY (id)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_team_member_group_role ON team_member (group_id, role_key);
CREATE INDEX IF NOT EXISTS idx_team_member_group_sort ON team_member (group_id, sort_order);

-- ----------------------------
-- team_message：群消息
-- ----------------------------
CREATE TABLE IF NOT EXISTS team_message (
  id BIGINT NOT NULL AUTO_INCREMENT,
  group_id BIGINT NOT NULL,
  role VARCHAR(16) NOT NULL,
  sender_role_key VARCHAR(32),
  sender_name VARCHAR(64),
  content CLOB NOT NULL,
  task_id BIGINT,
  meta CLOB,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_team_message PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_team_message_group ON team_message (group_id, id);

-- ----------------------------
-- team_task：派活任务
-- ----------------------------
CREATE TABLE IF NOT EXISTS team_task (
  id BIGINT NOT NULL AUTO_INCREMENT,
  group_id BIGINT NOT NULL,
  "round" INT DEFAULT 1 NOT NULL,
  batch_no INT DEFAULT 0 NOT NULL,
  role_key VARCHAR(32) NOT NULL,
  milestone VARCHAR(200),
  instruction CLOB NOT NULL,
  summary CLOB,
  status VARCHAR(16) DEFAULT 'pending' NOT NULL,
  error VARCHAR(1000),
  duration_ms INT,
  session_id BIGINT,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  finished_at TIMESTAMP,
  CONSTRAINT pk_team_task PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_team_task_group ON team_task (group_id, id);
CREATE INDEX IF NOT EXISTS idx_team_task_status ON team_task (group_id, status);

-- ----------------------------
-- token_usage：Token 消耗明细
-- ----------------------------
CREATE TABLE IF NOT EXISTS token_usage (
  id BIGINT NOT NULL AUTO_INCREMENT,
  session_id BIGINT,
  session_uuid VARCHAR(36),
  message_id BIGINT,
  user_id BIGINT,
  username VARCHAR(64),
  model VARCHAR(200),
  provider_name VARCHAR(100),
  prompt_tokens INT DEFAULT 0 NOT NULL,
  completion_tokens INT DEFAULT 0 NOT NULL,
  cache_hit_tokens INT DEFAULT 0 NOT NULL,
  total_tokens INT DEFAULT 0 NOT NULL,
  duration_ms BIGINT DEFAULT 0 NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_token_usage PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_token_usage_created ON token_usage (created_at);
CREATE INDEX IF NOT EXISTS idx_token_usage_session ON token_usage (session_id, id);
CREATE INDEX IF NOT EXISTS idx_token_usage_user_created ON token_usage (user_id, created_at);

-- ----------------------------
-- vision_config：图片识别配置
-- ----------------------------
CREATE TABLE IF NOT EXISTS vision_config (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT,
  enabled SMALLINT DEFAULT 0 NOT NULL,
  provider_key VARCHAR(64) DEFAULT 'qwen' NOT NULL,
  name VARCHAR(100) DEFAULT '通义千问 VL' NOT NULL,
  base_url VARCHAR(500) NOT NULL,
  api_key VARCHAR(1000) DEFAULT '' NOT NULL,
  model VARCHAR(200) NOT NULL,
  max_image_mb INT DEFAULT 10 NOT NULL,
  max_images INT DEFAULT 6 NOT NULL,
  timeout_seconds INT DEFAULT 120 NOT NULL,
  allow_remote SMALLINT DEFAULT 0 NOT NULL,
  extra_prompt VARCHAR(2000),
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_vision_config PRIMARY KEY (id)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_vision_config_user ON vision_config (user_id);

-- ----------------------------
-- workspace：工作区
-- ----------------------------
CREATE TABLE IF NOT EXISTS workspace (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT,
  name VARCHAR(100) NOT NULL,
  path VARCHAR(500),
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_workspace PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_workspace_user ON workspace (user_id);