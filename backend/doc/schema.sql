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
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='工作区表';

-- 会话表
-- title 为空字符串表示未命名：首次对话时由后端自动用用户的第一条消息命名
-- uuid 由后端代码生成并写入（SessionService.create 中 UUID.randomUUID()），不使用数据库默认值
-- permission 为会话级权限覆盖（空=跟随全局 app_config.permission；合法值：自动（Ask）/只读/全部允许/禁止）
CREATE TABLE IF NOT EXISTS chat_session (
    id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    uuid         VARCHAR(36)  NOT NULL COMMENT '会话唯一标识（URL 中使用，由后端生成）',
    workspace_id BIGINT       NULL COMMENT '所属工作区 id（workspace.id）',
    title        VARCHAR(100) NOT NULL DEFAULT '' COMMENT '会话标题（空字符串表示未命名）',
    permission   VARCHAR(32)  NULL COMMENT '会话级权限覆盖（空=跟随全局配置）',
    server_id    BIGINT       NULL COMMENT '会话绑定的远程服务器 id（remote_server.id；空=未绑定，ssh 工具拒绝执行）',
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_uuid (uuid),
    KEY idx_workspace_id (workspace_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='会话表';

-- 消息表：reasoning / tools / stats / deliverables 以 JSON 字符串存储
-- role：user=用户 / assistant=助手 / tool=工具执行结果
-- tool_calls 存于含工具调用的 assistant 消息（OpenAI tool_calls JSON），用于重建历史；
-- tools 为最终展示用工具卡片 JSON 数组；tool_call_id 用于 tool 消息关联
--
-- 列类型说明（重要）：全部长文本列一律使用 MEDIUMTEXT。
-- tool_calls / stats / deliverables 早期为 TEXT（64KB），当模型调用 write_file 写入大文件时，
-- 工具参数与结果轻易越过该上限，导致整条 insert 失败（Data too long for column），
-- 而落库异常会打断工具调用循环 —— 用户看到的就是「工具调用到一半莫名中断」。
-- 现有库请执行文件末尾的「迁移语句」把这三列升级为 MEDIUMTEXT。
CREATE TABLE IF NOT EXISTS chat_message (
    id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    session_id   BIGINT       NOT NULL COMMENT '所属会话 id（chat_session.id）',
    role         VARCHAR(16)  NOT NULL COMMENT '消息角色：user / assistant / tool',
    content      MEDIUMTEXT   NOT NULL COMMENT '消息内容（markdown；tool 消息为工具执行结果）',
    model        VARCHAR(64)  NULL COMMENT '模型标识（仅 assistant 消息）',
    reasoning    MEDIUMTEXT   NULL COMMENT '思考过程 JSON：{summary, steps[]}（思考内容可能很长，使用 MEDIUMTEXT）',
    tools        MEDIUMTEXT   NULL COMMENT '工具调用展示 JSON 数组（含工具结果详情，使用 MEDIUMTEXT）',
    tool_calls   MEDIUMTEXT   NULL COMMENT 'OpenAI tool_calls JSON（含工具参数，可能很大，使用 MEDIUMTEXT）',
    tool_call_id VARCHAR(64)  NULL COMMENT 'tool 消息关联的 tool_call id',
    stats        MEDIUMTEXT   NULL COMMENT '会话统计 JSON',
    deliverables MEDIUMTEXT   NULL COMMENT '交付文件 JSON 数组',
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    KEY idx_session_id (session_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='消息表';

-- 应用配置表（当前只保留一行全局配置，首次访问由应用自动创建）
CREATE TABLE IF NOT EXISTS app_config (
    id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    model      VARCHAR(64)  NOT NULL DEFAULT 'deepseek-v4-flash' COMMENT '当前模型',
    preset     VARCHAR(32)  NOT NULL DEFAULT '标准' COMMENT '预设',
    permission VARCHAR(32)  NOT NULL DEFAULT '自动（Ask）' COMMENT '权限',
    thinking   VARCHAR(32)  NOT NULL DEFAULT '深度思考' COMMENT '推理等级',
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='应用配置表';

-- 模型提供商表（设置-模型：多提供商管理，active 为当前对话实际使用的提供商）
-- context_window 为该模型的上下文窗口 token 数（空=使用默认 1000000，见 ProviderService.DEFAULT_CONTEXT_WINDOW，用于历史截断与上下文占用展示）
CREATE TABLE IF NOT EXISTS model_provider (
    id             BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    provider_key   VARCHAR(64)   NOT NULL COMMENT '内置预设 key 或 custom',
    name           VARCHAR(100)  NOT NULL COMMENT '展示名称',
    base_url       VARCHAR(500)  NOT NULL COMMENT 'OpenAI 兼容接口地址',
    api_key        VARCHAR(1000) NOT NULL DEFAULT '' COMMENT 'API Key（留空时回退到环境变量 DEEPSEEK_API_KEY）',
    model          VARCHAR(200)  NOT NULL COMMENT '默认模型名',
    context_window BIGINT        NULL COMMENT '上下文窗口 token 数（空=1000000）',
    thinking       TINYINT       NOT NULL DEFAULT 1 COMMENT '是否开启思考参数(thinking)：1 是 / 0 否',
    enabled        TINYINT       NOT NULL DEFAULT 1 COMMENT '是否启用：1 是 / 0 否',
    active         TINYINT       NOT NULL DEFAULT 0 COMMENT '是否当前对话生效：1 是 / 0 否（同时仅一个）',
    created_at     DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    KEY idx_active (active, enabled)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='模型提供商表';

-- MCP Server 表（设置-MCP：stdio / http 两类传输）
-- args / env / headers 以 JSON 字符串存储
CREATE TABLE IF NOT EXISTS mcp_server (
    id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    name       VARCHAR(100) NOT NULL COMMENT '显示名称',
    transport  VARCHAR(16)  NOT NULL DEFAULT 'stdio' COMMENT '传输方式：stdio / http',
    command    VARCHAR(500) NULL COMMENT 'stdio 启动命令（如 npx）',
    args       TEXT         NULL COMMENT 'stdio 参数 JSON 数组',
    env        TEXT         NULL COMMENT '附加环境变量 JSON 对象',
    url        VARCHAR(500) NULL COMMENT 'http 端点地址（Streamable HTTP）',
    headers    TEXT         NULL COMMENT 'http 请求头 JSON 对象',
    enabled    TINYINT      NOT NULL DEFAULT 1 COMMENT '是否启用：1 是 / 0 否',
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='MCP Server 配置表';

-- 技能表（设置-Skill：启用后指令随系统提示注入对话）
CREATE TABLE IF NOT EXISTS skill (
    id          BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    name        VARCHAR(100)  NOT NULL COMMENT '技能名称',
    description VARCHAR(1000) NULL COMMENT '简介',
    instruction TEXT          NULL COMMENT '注入给模型的指令文本',
    enabled     TINYINT       NOT NULL DEFAULT 0 COMMENT '是否启用（注入对话）：1 是 / 0 否',
    created_at  DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='技能表';

-- 图片识别配置表（设置-图片识别：多模态识别模型，单行配置）
-- 默认对接阿里云百炼（DashScope）OpenAI 兼容接口的 qwen-vl 系列多模态模型
CREATE TABLE IF NOT EXISTS vision_config (
    id             BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    enabled        TINYINT       NOT NULL DEFAULT 0 COMMENT '是否启用图片识别工具：1 是 / 0 否',
    provider_key   VARCHAR(64)   NOT NULL DEFAULT 'qwen' COMMENT '预设 key（qwen/openai/...）或 custom',
    name           VARCHAR(100)  NOT NULL DEFAULT '通义千问 VL' COMMENT '展示名称',
    base_url       VARCHAR(500)  NOT NULL COMMENT 'OpenAI 兼容接口地址',
    api_key        VARCHAR(1000) NOT NULL DEFAULT '' COMMENT 'API Key（留空时回退到对话提供商/环境变量）',
    model          VARCHAR(200)  NOT NULL COMMENT '多模态模型名，如 qwen-vl-max',
    max_image_mb   INT           NOT NULL DEFAULT 10 COMMENT '单张图片大小上限（MB）',
    max_images     INT           NOT NULL DEFAULT 6 COMMENT '单次识别图片数量上限',
    timeout_seconds INT          NOT NULL DEFAULT 120 COMMENT '单次识别请求超时（秒）',
    allow_remote   TINYINT       NOT NULL DEFAULT 0 COMMENT '是否允许识别公网图片 URL：1 是 / 0 否',
    extra_prompt   VARCHAR(2000) NULL COMMENT '附加识别指令（可选，追加到每次识别提示词后）',
    created_at     DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='图片识别配置表';

-- 对象存储配置表（设置-对象存储：S3 兼容，用于「上传附件」，单行配置）
CREATE TABLE IF NOT EXISTS object_storage (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    endpoint    VARCHAR(500) NULL COMMENT 'S3 兼容 endpoint，如 https://oss-cn-hangzhou.aliyuncs.com',
    region      VARCHAR(100) NULL COMMENT '区域（可空）',
    access_key  VARCHAR(500) NULL COMMENT 'AccessKey',
    secret_key  VARCHAR(500) NULL COMMENT 'SecretKey',
    bucket      VARCHAR(200) NULL COMMENT 'Bucket',
    path_style  TINYINT      NOT NULL DEFAULT 1 COMMENT '访问风格：1=路径风格(path-style，MinIO/自建)，0=虚拟主机风格(virtual-hosted，阿里云OSS/腾讯COS/AWS)',
    path_prefix VARCHAR(200) NOT NULL DEFAULT 'attachments' COMMENT '对象 key 前缀',
    public_base VARCHAR(500) NULL COMMENT '公开访问前缀（可选）；留空则附件经后端代理下载',
    enabled     TINYINT      NOT NULL DEFAULT 0 COMMENT '是否启用：1 是 / 0 否',
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='对象存储配置表';
-- 全局记忆表（设置-记忆：跨会话的长期用户偏好，由模型经 memory_save 写入 + 人工可修正）
--
-- 为什么独立成表而不并入 app_config：app_config 是「低频人工写入的单行短枚举配置」，
-- 记忆是「高频自动写入的列表数据」。共用一行时，ConfigService.update 的
-- 「读出整行 → 改字段 → updateById 整行回写」会把期间新写入的记忆一起覆盖掉。
--
-- content_hash = 内容归一化（折叠空白 + 转小写）后的 SHA-256，配合 uk_scope_hash 实现
-- 「重复出现则累加 hits」而不是新增重复行。单用户场景 scope 固定 'default'：它只用于
-- 隔离去重范围，不参与任何逻辑分支。
CREATE TABLE IF NOT EXISTS agent_memory (
    id                BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    scope             VARCHAR(64)  NOT NULL DEFAULT 'default' COMMENT '归属范围（单用户固定 default）',
    category          VARCHAR(32)  NOT NULL DEFAULT 'habit' COMMENT '分类：preference 偏好 / habit 习惯 / env 环境约定 / tool 工具链',
    content           VARCHAR(500) NOT NULL COMMENT '记忆内容（一句可读的偏好；刻意不用 TEXT，避免退化成第二份聊天记录）',
    content_hash      CHAR(64)     NOT NULL COMMENT '归一化后 SHA-256（折叠空白+转小写），用于去重',
    hits              INT          NOT NULL DEFAULT 1 COMMENT '被重复记录/确认的次数（页面展示与注入排序依据）',
    enabled           TINYINT      NOT NULL DEFAULT 1 COMMENT '是否参与注入：1 是 / 0 否',
    source_session_id BIGINT       NULL COMMENT '首次来源会话 id（页面可跳转核查）',
    created_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    last_used_at      DATETIME     NULL COMMENT '最近一次注入到上下文的时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_scope_hash (scope, content_hash),
    KEY idx_enabled (enabled, hits)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='全局记忆表';

-- 远程服务器配置表（设置-服务器：SSH 远程操作的目标机器）
-- password_cipher 为 AES-256-GCM 密文（见 CryptoService），主密钥不落库；
-- 该字段永不通过任何接口返回，接口只回 passwordConfigured 布尔值。
-- host_key_fp 为首次连接时由用户确认的 host key 指纹；host/port/username 变更后会被清空并要求重新确认。
CREATE TABLE IF NOT EXISTS remote_server (
    id              BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    name            VARCHAR(100)  NOT NULL COMMENT '展示名（如 prod-web）',
    host            VARCHAR(200)  NOT NULL COMMENT '主机地址',
    port            INT           NOT NULL DEFAULT 22 COMMENT 'SSH 端口',
    username        VARCHAR(100)  NOT NULL COMMENT '登录用户名',
    auth_type       VARCHAR(16)   NOT NULL DEFAULT 'password' COMMENT '认证方式：password / key',
    password_cipher VARCHAR(2000) NULL COMMENT '密码密文（AES-GCM；绝不回传明文）',
    key_path        VARCHAR(500)  NULL COMMENT '私钥文件路径（auth_type=key）',
    host_key_fp     VARCHAR(200)  NULL COMMENT '已确认的 host key 指纹（SHA256:...）',
    remark          VARCHAR(500)  NULL COMMENT '备注/用途说明',
    enabled         TINYINT       NOT NULL DEFAULT 1 COMMENT '是否启用：1 是 / 0 否',
    created_at      DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at      DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    KEY idx_enabled (enabled)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='远程服务器配置表';

-- 远程命令审计表：命令执行「前」先插入（exit_code 为空），执行后回填。
-- 之所以先写：命令可能把服务器搞挂/连接中断，事后没有机会补记录，先写才能查到「最后执行到哪一条」。
-- executor 区分 agent（agent 执行并捕获输出）/ manual（用户自行执行，无输出）/ denied（用户拒绝）：
-- 「exit_code 为空」在本表有两种完全不同的含义，不区分就无法事后复盘。
-- 会话结束时的操作总结由代码读本表确定性生成，不依赖模型自述。
CREATE TABLE IF NOT EXISTS ssh_audit_log (
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    session_id    BIGINT       NULL COMMENT '会话 id',
    server_id     BIGINT       NULL COMMENT '目标服务器 id',
    server_name   VARCHAR(100) NULL COMMENT '服务器名快照（配置被删/改名后仍可追溯）',
    command       VARCHAR(4000) NOT NULL COMMENT '实际执行的命令（已脱敏，如 -p***）',
    risk_level    VARCHAR(16)  NOT NULL DEFAULT 'read' COMMENT '风险等级：read / change / dangerous',
    executor      VARCHAR(16)  NOT NULL DEFAULT 'agent' COMMENT '执行者：agent / manual / denied',
    exit_code     INT          NULL COMMENT '退出码（未执行完/手动执行/被拒为空）',
    output_digest VARCHAR(1000) NULL COMMENT '输出摘要（截断后的头尾片段）',
    manual_output VARCHAR(1000) NULL COMMENT '用户手动执行后回填的终端输出摘要',
    duration_ms   INT          NULL COMMENT '执行耗时（毫秒）',
    note          VARCHAR(1000) NULL COMMENT '备注（失败原因/拒绝原因/命中规则）',
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    finished_at   DATETIME     NULL COMMENT '完成时间',
    PRIMARY KEY (id),
    KEY idx_session (session_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='远程命令审计表';

-- 远程命令审批策略表（设置-服务器：全局单行配置）
--
-- 为什么独立成表而不并入 app_config：app_config 是「已存在」的表，给它加列意味着
-- 没执行迁移语句的旧库会在 SQL 层直接报错，而 app_config 正是对话顶栏（模型/权限等 pill）
-- 的数据源，读失败会让整个对话界面不可用。独立成表天然向后兼容：表不存在时应用按
-- 最保守的「逐条确认」工作，不阻断任何既有功能。
--
-- mode 取值：逐条确认（默认）/ 只读自动 / 统一允许。
-- 注意：放宽的只是「要不要多问用户一句」；命中禁止规则的命令与主机指纹校验不受任何策略影响。
CREATE TABLE IF NOT EXISTS remote_policy (
    id         BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    mode       VARCHAR(32) NOT NULL DEFAULT '逐条确认' COMMENT '策略：逐条确认 / 只读自动 / 统一允许',
    updated_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='远程命令审批策略表';

-- =============================================================
-- 迁移语句（仅历史库需要执行；新建库由上面的 CREATE TABLE 直接建好）
-- =============================================================
-- 历史库补列：会话绑定远程服务器（远程操作技能）
-- 幂等：列已存在时 MySQL 会报 Duplicate column name，可安全忽略后重复执行其余语句。
-- ALTER TABLE chat_session
--     ADD COLUMN server_id BIGINT NULL COMMENT '会话绑定的远程服务器 id（remote_server.id）'
--         AFTER permission,
--     ADD KEY idx_server_id (server_id);

-- 历史库补表：服务器命令执行统一配置（远程命令审批策略）
-- 幂等：CREATE TABLE IF NOT EXISTS，重复执行无副作用。不执行时应用按最保守的「逐条确认」工作。
-- CREATE TABLE IF NOT EXISTS remote_policy (
--     id         BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
--     mode       VARCHAR(32) NOT NULL DEFAULT '逐条确认' COMMENT '策略：逐条确认 / 只读自动 / 统一允许',
--     updated_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
--     PRIMARY KEY (id)
-- ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='远程命令审批策略表';

-- =============================================================
-- 迁移语句（仅历史库需要执行；新建库由上面的 CREATE TABLE 直接建好）
-- =============================================================
-- 把 chat_message 的三个长文本列从 TEXT(64KB) 升级为 MEDIUMTEXT(16MB)。
--
-- 背景：这三列最容易存放大内容 —— tool_calls 带着模型调用 write_file 时的完整文件内容，
-- stats / deliverables 随长会话增长。一旦越界，MySQL 会抛 Data too long for column 并整条 insert 失败，
-- 进而打断工具调用循环（表现为对话「工具调用到一半莫名中断」）。
--
-- 幂等：已是 MEDIUMTEXT 时执行无副作用（MySQL 会跳过无变化的列类型变更）。
-- ALTER TABLE chat_message
--     MODIFY COLUMN tool_calls MEDIUMTEXT NULL COMMENT 'OpenAI tool_calls JSON（含工具参数，可能很大，使用 MEDIUMTEXT）',
--     MODIFY COLUMN stats MEDIUMTEXT NULL COMMENT '会话统计 JSON',
--     MODIFY COLUMN deliverables MEDIUMTEXT NULL COMMENT '交付文件 JSON 数组';

-- 迁移后可用以下语句确认列类型已生效：
-- SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS
--  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'chat_message'
--    AND COLUMN_NAME IN ('content','reasoning','tools','tool_calls','stats','deliverables');
