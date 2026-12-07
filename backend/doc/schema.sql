/*
 Navicat Premium Data Transfer

 Source Server         : localhost
 Source Server Type    : MySQL
 Source Server Version : 80029
 Source Host           : localhost:3306
 Source Schema         : deepseek_harness

 Target Server Type    : MySQL
 Target Server Version : 80029
 File Encoding         : 65001

Date: 06/12/2026 17:34:55
*/

SET NAMES utf8mb4;
SET FOREIGN_KEY_CHECKS = 0;

-- ----------------------------
-- Table structure for agent_memory
-- ----------------------------
-- ----------------------------
-- Table structure for agent
-- ----------------------------
-- 「通用 Agent」定义：把「用哪些技能、能给多大权限、默认哪个模型」固化成一条可发布的配置。
-- 与 skill 的区别：skill 是「给某个人的模型加一段指令」，agent 是「交付给某个人使用的一个成品」。
CREATE TABLE IF NOT EXISTS `agent`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `user_id` bigint NULL DEFAULT NULL COMMENT '创建人（sys_user.id）；NULL=历史/系统内置，仅 admin 可维护',
  `source_session_id` bigint NULL DEFAULT NULL COMMENT '来源会话 id（从会话转出时记录；手工新建为 NULL）。删会话会连带删该 Agent',
  `workspace_dir` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT 'Agent 主目录（知识库）绝对路径；NULL=用全局约定 {dataDir}/agent_workspaces/agent-{id}',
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
  INDEX `idx_user_status`(`user_id` ASC, `status` ASC) USING BTREE,
  INDEX `idx_source_session`(`source_session_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '通用 Agent 定义表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for agent_grant
-- ----------------------------
-- 「发布」= 给人授权。只有出现在本表里的用户才能打开该 Agent 的对话页，
-- 且必须是 published 状态；两者缺一不可（见 AgentAccessService）。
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

-- ----------------------------
-- Table structure for agent_memory
-- ----------------------------
CREATE TABLE IF NOT EXISTS `agent_memory`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `user_id` bigint NULL DEFAULT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
  `scope` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'default' COMMENT '归属范围（单用户固定 default）',
  `category` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'habit' COMMENT '分类：preference 偏好 / habit 习惯 / env 环境约定 / tool 工具链',
  `content` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '记忆内容（一句可读的偏好；刻意不用 TEXT，避免退化成第二份聊天记录）',
  `content_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '归一化后 SHA-256（折叠空白+转小写），用于去重',
  `hits` int NOT NULL DEFAULT 1 COMMENT '被重复记录/确认的次数（页面展示与注入排序依据）',
  `enabled` tinyint NOT NULL DEFAULT 1 COMMENT '是否参与注入：1 是 / 0 否',
  `source_session_id` bigint NULL DEFAULT NULL COMMENT '首次来源会话 id（页面可跳转核查）',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  `last_used_at` datetime NULL DEFAULT NULL COMMENT '最近一次注入到上下文的时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_scope_hash`(`scope` ASC, `content_hash` ASC) USING BTREE,
  UNIQUE INDEX `uk_user_scope_hash`(`user_id` ASC, `scope` ASC, `content_hash` ASC) USING BTREE,
  INDEX `idx_enabled`(`enabled` ASC, `hits` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '全局记忆表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for app_config
-- ----------------------------
CREATE TABLE IF NOT EXISTS `app_config`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `user_id` bigint NULL DEFAULT NULL COMMENT '归属用户（sys_user.id）；NULL=历史全局配置，仅作兜底',
  `model` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'deepseek-v4-flash' COMMENT '当前模型',
  `preset` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '标准' COMMENT '预设',
  `permission` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '自动（Ask）' COMMENT '权限',
  `thinking` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '深度思考' COMMENT '推理等级',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_user`(`user_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '应用配置表（按用户隔离）' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for chat_message
-- ----------------------------
CREATE TABLE IF NOT EXISTS `chat_message`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `session_id` bigint NOT NULL COMMENT '所属会话 id（chat_session.id）',
  `role` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '消息角色：user / assistant / tool',
  `content` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '消息内容（markdown；tool 消息为工具执行结果）',
  `model` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '模型标识（仅 assistant 消息）',
  `reasoning` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '思考过程 JSON：{summary, steps[]}（思考内容可能很长，使用 MEDIUMTEXT）',
  `tools` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '工具调用展示 JSON 数组（含工具结果详情，使用 MEDIUMTEXT）',
  `tool_calls` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT 'OpenAI tool_calls JSON（含工具参数，可能很大，使用 MEDIUMTEXT）',
  `tool_call_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT 'tool 消息关联的 tool_call id',
  `stats` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '会话统计 JSON',
  `deliverables` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '交付文件 JSON 数组',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_session_id_id`(`session_id` ASC, `id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '消息表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for chat_session
-- ----------------------------
CREATE TABLE IF NOT EXISTS `chat_session`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `uuid` varchar(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '会话唯一标识（URL 中使用，由后端生成）',
  `user_id` bigint NULL DEFAULT NULL COMMENT '归属人 id（sys_user.id；NULL=升级前的历史无主会话，不对普通用户可见）',
  `workspace_id` bigint NULL DEFAULT NULL COMMENT '所属工作区 id（workspace.id）',
  `title` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '' COMMENT '会话标题（空字符串表示未命名）',
  `permission` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '会话级权限覆盖（空=跟随全局配置）',
  `server_id` bigint NULL DEFAULT NULL COMMENT '会话绑定的远程服务器 id（remote_server.id；空=未绑定，ssh 工具拒绝执行）',
  `agent_id` bigint NULL DEFAULT NULL COMMENT '所属 Agent（agent.id）；NULL=管理模式的普通会话（老功能）',
  `deleted_at` datetime NULL DEFAULT NULL COMMENT '软删除时间（NULL=未删除）：移入「最近删除」，可恢复或彻底删除',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_uuid`(`uuid` ASC) USING BTREE,
  INDEX `idx_workspace_id`(`workspace_id` ASC) USING BTREE,
  INDEX `idx_deleted_updated`(`deleted_at` ASC, `updated_at` ASC) USING BTREE,
  INDEX `idx_user_deleted_updated`(`user_id` ASC, `deleted_at` ASC, `updated_at` ASC) USING BTREE,
  INDEX `idx_agent_updated`(`agent_id` ASC, `deleted_at` ASC, `updated_at` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '会话表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for mcp_server
-- ----------------------------
CREATE TABLE IF NOT EXISTS `mcp_server`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `user_id` bigint NULL DEFAULT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
  `name` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '显示名称',
  `transport` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'stdio' COMMENT '传输方式：stdio / http',
  `command` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT 'stdio 启动命令（如 npx）',
  `args` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT 'stdio 参数 JSON 数组',
  `env` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '附加环境变量 JSON 对象',
  `url` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT 'http 端点地址（Streamable HTTP）',
  `headers` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT 'http 请求头 JSON 对象',
  `enabled` tinyint NOT NULL DEFAULT 1 COMMENT '是否启用：1 是 / 0 否',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_user`(`user_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'MCP Server 配置表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for model_provider
-- ----------------------------
CREATE TABLE IF NOT EXISTS `model_provider`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `user_id` bigint NULL DEFAULT NULL COMMENT '归属用户（sys_user.id）；NULL=历史全局配置，仅作兜底',
  `provider_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '内置预设 key 或 custom',
  `name` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '展示名称',
  `base_url` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'OpenAI 兼容接口地址',
  `api_key` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '' COMMENT 'API Key（留空时回退到环境变量 DEEPSEEK_API_KEY）',
  `model` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '默认模型名',
  `context_window` bigint NULL DEFAULT NULL COMMENT '上下文窗口 token 数（空=1000000）',
  `thinking` tinyint NOT NULL DEFAULT 1 COMMENT '是否开启思考参数(thinking)：1 是 / 0 否',
  `enabled` tinyint NOT NULL DEFAULT 1 COMMENT '是否启用：1 是 / 0 否',
  `active` tinyint NOT NULL DEFAULT 0 COMMENT '是否当前对话生效：1 是 / 0 否（同一用户内仅一个）',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_user_active`(`user_id` ASC, `active` ASC, `enabled` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '模型提供商表（按用户隔离）' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for object_storage
-- ----------------------------
CREATE TABLE IF NOT EXISTS `object_storage`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `user_id` bigint NULL DEFAULT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
  `endpoint` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT 'S3 兼容 endpoint，如 https://oss-cn-hangzhou.aliyuncs.com',
  `region` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '区域（可空）',
  `access_key` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT 'AccessKey',
  `secret_key` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT 'SecretKey',
  `bucket` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT 'Bucket',
  `path_style` tinyint NOT NULL DEFAULT 1 COMMENT '访问风格：1=路径风格(path-style，MinIO/自建)，0=虚拟主机风格(virtual-hosted，阿里云OSS/腾讯COS/AWS)',
  `path_prefix` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'attachments' COMMENT '对象 key 前缀',
  `public_base` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '公开访问前缀（可选）；留空则附件经后端代理下载',
  `enabled` tinyint NOT NULL DEFAULT 0 COMMENT '是否启用：1 是 / 0 否',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_user`(`user_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '对象存储配置表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for remote_policy
-- ----------------------------
CREATE TABLE IF NOT EXISTS `remote_policy`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `user_id` bigint NULL DEFAULT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
  `mode` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '逐条确认' COMMENT '策略：逐条确认 / 只读自动 / 统一允许',
  `updated_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_user`(`user_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '远程命令审批策略表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for remote_server
-- ----------------------------
CREATE TABLE IF NOT EXISTS `remote_server`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `user_id` bigint NULL DEFAULT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
  `name` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '展示名（如 prod-web）',
  `host` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '主机地址',
  `port` int NOT NULL DEFAULT 22 COMMENT 'SSH 端口',
  `username` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '登录用户名',
  `auth_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'password' COMMENT '认证方式：password / key',
  `password_cipher` varchar(2000) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '密码密文（AES-GCM；绝不回传明文）',
  `key_path` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '私钥文件路径（auth_type=key）',
  `host_key_fp` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '已确认的 host key 指纹（SHA256:...）',
  `remark` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '备注/用途说明',
  `enabled` tinyint NOT NULL DEFAULT 1 COMMENT '是否启用：1 是 / 0 否',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_enabled`(`enabled` ASC) USING BTREE,
  INDEX `idx_user`(`user_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '远程服务器配置表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for skill
-- ----------------------------
CREATE TABLE IF NOT EXISTS `skill`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `user_id` bigint NULL DEFAULT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
  `name` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '技能名称',
  `description` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '简介',
  `instruction` text CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '注入给模型的指令文本',
  `enabled` tinyint NOT NULL DEFAULT 0 COMMENT '是否启用（注入对话）：1 是 / 0 否',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_user`(`user_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '技能表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for ssh_audit_log
-- ----------------------------
CREATE TABLE IF NOT EXISTS `ssh_audit_log`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `session_id` bigint NULL DEFAULT NULL COMMENT '会话 id',
  `server_id` bigint NULL DEFAULT NULL COMMENT '目标服务器 id',
  `server_name` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '服务器名快照（配置被删/改名后仍可追溯）',
  `command` varchar(4000) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '实际执行的命令（已脱敏，如 -p***）',
  `risk_level` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'read' COMMENT '风险等级：read / change / dangerous',
  `executor` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'agent' COMMENT '执行者：agent / manual / denied',
  `exit_code` int NULL DEFAULT NULL COMMENT '退出码（未执行完/手动执行/被拒为空）',
  `output_digest` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '输出摘要（截断后的头尾片段）',
  `manual_output` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '用户手动执行后回填的终端输出摘要',
  `duration_ms` int NULL DEFAULT NULL COMMENT '执行耗时（毫秒）',
  `note` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '备注（失败原因/拒绝原因/命中规则）',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `finished_at` datetime NULL DEFAULT NULL COMMENT '完成时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_session`(`session_id` ASC, `id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '远程命令审计表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for sys_user
-- ----------------------------
CREATE TABLE IF NOT EXISTS `sys_user`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `username` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '登录名（唯一，大小写不敏感）',
  `password_hash` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '口令 BCrypt 摘要（永不回传明文）',
  `display_name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '显示名（空则展示 username）',
  `role` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'user' COMMENT '角色：admin 管理员 / user 普通用户',
  `status` tinyint NOT NULL DEFAULT 1 COMMENT '状态：1 启用 / 0 停用（停用后登录直接拒绝）',
  `remark` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '备注（管理员填写，如用途说明）',
  `last_login_at` datetime NULL DEFAULT NULL COMMENT '最近一次登录成功时间',
  `token_version` int NOT NULL DEFAULT 0 COMMENT '令牌版本：改密/重置口令时 +1，使已签发的旧令牌立即失效',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_username`(`username` ASC) USING BTREE,
  INDEX `idx_role_status`(`role` ASC, `status` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '系统用户表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for team_artifact
-- ----------------------------
CREATE TABLE IF NOT EXISTS `team_artifact`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `group_id` bigint NOT NULL COMMENT '所属群 id（team_group.id）',
  `task_id` bigint NULL DEFAULT NULL COMMENT '产出该产物的任务 id（team_task.id）',
  `role_key` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '产出成员标识',
  `name` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '文件名（展示用）',
  `path` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '相对群工作目录的路径',
  `size_bytes` bigint NOT NULL DEFAULT 0 COMMENT '文件大小（字节）',
  `content` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '文本正文（二进制产物为 NULL，仅保留文件）',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_group`(`group_id` ASC, `id` ASC) USING BTREE,
  INDEX `idx_task`(`task_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '交付产物表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for team_group
-- ----------------------------
CREATE TABLE IF NOT EXISTS `team_group`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `user_id` bigint NULL DEFAULT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
  `uuid` varchar(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '群唯一标识（URL 中使用，由后端生成）',
  `title` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '' COMMENT '群标题（空字符串表示未命名，首条消息自动命名）',
  `goal` varchar(2000) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '目标（建群可填，组长规划时补全）',
  `root_path` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '群共享工作目录（绝对路径，全部成员共用）',
  `plan_json` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '组长拟定的计划 JSON（goal + milestones）',
  `plan_updated_at` datetime NULL DEFAULT NULL COMMENT '计划最后更新时间',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'active' COMMENT '群状态：active 进行中 / archived 已封存',
  `server_id` bigint NULL DEFAULT NULL COMMENT '群绑定的远程服务器 id（远程操作环节用；空=未绑定）',
  `deleted_at` datetime NULL DEFAULT NULL COMMENT '软删除时间；NULL=未删除。删除群先进「最近删除」，可恢复或彻底删除',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_team_uuid`(`uuid` ASC) USING BTREE,
  INDEX `idx_user`(`user_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '团队协作群表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for team_member
-- ----------------------------
CREATE TABLE IF NOT EXISTS `team_member`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `group_id` bigint NOT NULL COMMENT '所属群 id（team_group.id）',
  `role_key` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '角色标识（manager / r1 / r2 …）',
  `role_kind` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'worker' COMMENT '成员类别：manager 组长 / worker 帮手',
  `display_name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '展示名称（如「路线规划师」）',
  `emoji` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '头像字符（emoji）',
  `duty` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '一句话职责（列表与派活上下文展示）',
  `role_prompt` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '工作要点（作为该成员的系统提示，可空）',
  `session_id` bigint NULL DEFAULT NULL COMMENT '该成员专属的隐藏会话 id（chat_session.id）',
  `workspace_id` bigint NULL DEFAULT NULL COMMENT '工作区 id（workspace.id）：指向群工作目录，全群共用',
  `model` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '该成员使用的模型（空=跟随全局当前提供商）',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'idle' COMMENT '运行状态：idle 空闲 / working 干活中 / error 上次失败',
  `enabled` tinyint NOT NULL DEFAULT 1 COMMENT '是否参与调度：1 是 / 0 否（用户可停用某个成员）',
  `sort_order` int NOT NULL DEFAULT 0 COMMENT '展示顺序',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_group_role`(`group_id` ASC, `role_key` ASC) USING BTREE,
  INDEX `idx_group`(`group_id` ASC, `sort_order` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '群成员表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for team_message
-- ----------------------------
CREATE TABLE IF NOT EXISTS `team_message`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `group_id` bigint NOT NULL COMMENT '所属群 id（team_group.id）',
  `role` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '消息角色：user / manager / agent / system / plan',
  `sender_role_key` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '发言成员标识（manager / agent 消息）',
  `sender_name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '发言者展示名',
  `content` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '消息内容（markdown）',
  `task_id` bigint NULL DEFAULT NULL COMMENT '关联任务 id（成员的成果消息挂在其任务上）',
  `meta` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '附加信息 JSON（产物清单 / 任务状态 / 计划快照等）',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_group_id`(`group_id` ASC, `id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '群消息表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for team_task
-- ----------------------------
CREATE TABLE IF NOT EXISTS `team_task`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `group_id` bigint NOT NULL COMMENT '所属群 id（team_group.id）',
  `round` int NOT NULL DEFAULT 1 COMMENT '迭代轮次（用户每次提新意见 +1）',
  `batch_no` int NOT NULL DEFAULT 0 COMMENT '批次号：同一批并行的任务共享同一个值',
  `role_key` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '执行成员标识',
  `milestone` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '该任务服务于哪个里程碑（组长规划时的标题）',
  `instruction` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '派活指令（组长生成）',
  `summary` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '执行结论（成员回填）',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'pending' COMMENT '状态：pending / running / done / failed / cancelled',
  `error` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '失败原因（status=failed 时）',
  `duration_ms` int NULL DEFAULT NULL COMMENT '执行耗时（毫秒）',
  `session_id` bigint NULL DEFAULT NULL COMMENT '执行该任务的隐藏会话 id（便于追溯）',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `finished_at` datetime NULL DEFAULT NULL COMMENT '完成时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_group`(`group_id` ASC, `id` ASC) USING BTREE,
  INDEX `idx_status`(`group_id` ASC, `status` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '派活任务表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for token_usage
-- ----------------------------
CREATE TABLE IF NOT EXISTS `token_usage`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `session_id` bigint NULL DEFAULT NULL COMMENT '所属会话 id（chat_session.id）',
  `session_uuid` varchar(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '会话 uuid 快照（会话被彻底删除后仍可追溯）',
  `message_id` bigint NULL DEFAULT NULL COMMENT '产出该用量的 assistant 消息 id（chat_message.id）',
  `user_id` bigint NULL DEFAULT NULL COMMENT '发起人 id（sys_user.id；未登录的历史数据为 NULL）',
  `username` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '发起人登录名快照（用户改名/删除后仍可追溯）',
  `model` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '实际调用的模型名',
  `provider_name` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '模型提供商展示名（便于区分同模型不同渠道）',
  `prompt_tokens` int NOT NULL DEFAULT 0 COMMENT '输入 token 数',
  `completion_tokens` int NOT NULL DEFAULT 0 COMMENT '输出 token 数',
  `cache_hit_tokens` int NOT NULL DEFAULT 0 COMMENT '缓存命中的输入 token 数',
  `total_tokens` int NOT NULL DEFAULT 0 COMMENT '总 token 数（输入+输出）',
  `duration_ms` bigint NOT NULL DEFAULT 0 COMMENT '该轮模型调用耗时（毫秒）',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_created`(`created_at` ASC) USING BTREE,
  INDEX `idx_session`(`session_id` ASC, `id` ASC) USING BTREE,
  INDEX `idx_user_created`(`user_id` ASC, `created_at` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'Token 消耗明细表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for vision_config
-- ----------------------------
CREATE TABLE IF NOT EXISTS `vision_config`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `user_id` bigint NULL DEFAULT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
  `enabled` tinyint NOT NULL DEFAULT 0 COMMENT '是否启用图片识别工具：1 是 / 0 否',
  `provider_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'qwen' COMMENT '预设 key（qwen/openai/...）或 custom',
  `name` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '通义千问 VL' COMMENT '展示名称',
  `base_url` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'OpenAI 兼容接口地址',
  `api_key` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '' COMMENT 'API Key（留空时回退到对话提供商/环境变量）',
  `model` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '多模态模型名，如 qwen-vl-max',
  `max_image_mb` int NOT NULL DEFAULT 10 COMMENT '单张图片大小上限（MB）',
  `max_images` int NOT NULL DEFAULT 6 COMMENT '单次识别图片数量上限',
  `timeout_seconds` int NOT NULL DEFAULT 120 COMMENT '单次识别请求超时（秒）',
  `allow_remote` tinyint NOT NULL DEFAULT 0 COMMENT '是否允许识别公网图片 URL：1 是 / 0 否',
  `extra_prompt` varchar(2000) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '附加识别指令（可选，追加到每次识别提示词后）',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_user`(`user_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '图片识别配置表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for workspace
-- ----------------------------
CREATE TABLE IF NOT EXISTS `workspace`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `user_id` bigint NULL DEFAULT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
  `name` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '工作区名称',
  `path` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL COMMENT '工作区根目录（绝对路径，工具执行范围）',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_user`(`user_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '工作区表（按用户隔离）' ROW_FORMAT = Dynamic;

SET FOREIGN_KEY_CHECKS = 1;
