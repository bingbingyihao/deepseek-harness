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
    user_id    BIGINT       NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
    name       VARCHAR(100) NOT NULL COMMENT '工作区名称',
    path       VARCHAR(500) NULL COMMENT '工作区根目录（绝对路径，工具执行范围）',
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    -- 归属人维度的主查询：WHERE user_id = ?
    KEY idx_user (user_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='工作区表（按用户隔离）';

-- 会话表
-- title 为空字符串表示未命名：首次对话时由后端自动用用户的第一条消息命名
-- uuid 由后端代码生成并写入（SessionService.create 中 UUID.randomUUID()），不使用数据库默认值
-- permission 为会话级权限覆盖（空=跟随全局 app_config.permission；合法值：自动（Ask）/只读/全部允许/禁止）
--
-- user_id 为会话归属人（sys_user.id）：用户端只能看到自己的会话，管理员在后台也只能看到自己的。
-- 允许 NULL 是刻意的——升级前已存在的会话没有归属人，把它们一律划给某个人等于篡改历史；
-- 这类「无主会话」对任何普通用户都不可见（条件 user_id = ? 匹配不到 NULL），
-- 管理员可在后台按键值显式查看并认领（见 AdminSessionController#assignOwner）。
CREATE TABLE IF NOT EXISTS chat_session (
    id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    uuid         VARCHAR(36)  NOT NULL COMMENT '会话唯一标识（URL 中使用，由后端生成）',
    user_id      BIGINT       NULL COMMENT '归属人 id（sys_user.id；NULL=升级前的历史无主会话，不对普通用户可见）',
    workspace_id BIGINT       NULL COMMENT '所属工作区 id（workspace.id）',
    title        VARCHAR(100) NOT NULL DEFAULT '' COMMENT '会话标题（空字符串表示未命名）',
    permission   VARCHAR(32)  NULL COMMENT '会话级权限覆盖（空=跟随全局配置）',
    server_id    BIGINT       NULL COMMENT '会话绑定的远程服务器 id（remote_server.id；空=未绑定，ssh 工具拒绝执行）',
    deleted_at   DATETIME     NULL COMMENT '软删除时间（NULL=未删除）：移入「最近删除」，可恢复或彻底删除',
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_uuid (uuid),
    KEY idx_workspace_id (workspace_id),
    -- 列表默认只看未删除的会话（deleted_at IS NULL）并按活跃时间倒序，
    -- 这条联合索引让「过滤 + 排序」一次走完，不必再对全表排序。
    KEY idx_deleted_updated (deleted_at, updated_at),
    -- 归属人维度的主查询：WHERE user_id = ? AND deleted_at IS NULL ORDER BY updated_at DESC。
    -- user_id 必须在最左：否则归属过滤无法走索引，只能全表扫完再逐行过滤。
    KEY idx_user_deleted_updated (user_id, deleted_at, updated_at)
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
    -- (session_id, id) 联合索引而不是两个单列索引：会话内分页的查询条件是
    -- `session_id = ? AND id < ? ORDER BY id DESC`，联合索引能直接有序扫描并顺势截断，
    -- 免掉单列索引还要回表排序的 filesort；而单列 session_id 是它的前缀，
    -- 所有按会话过滤的查询照旧走得上，因此不需要单独再建一个。
    KEY idx_session_id_id (session_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='消息表';

-- 应用配置表（按用户隔离：每个用户一行；user_id 为 NULL 的是升级前的历史全局行，只作兜底）
CREATE TABLE IF NOT EXISTS app_config (
    id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id    BIGINT       NULL COMMENT '归属用户（sys_user.id）；NULL=历史全局配置，仅作兜底',
    model      VARCHAR(64)  NOT NULL DEFAULT 'deepseek-v4-flash' COMMENT '当前模型',
    preset     VARCHAR(32)  NOT NULL DEFAULT '标准' COMMENT '预设',
    permission VARCHAR(32)  NOT NULL DEFAULT '自动（Ask）' COMMENT '权限',
    thinking   VARCHAR(32)  NOT NULL DEFAULT '深度思考' COMMENT '推理等级',
    PRIMARY KEY (id),
    UNIQUE KEY uk_user (user_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='应用配置表（按用户隔离）';

-- 模型提供商表（设置-模型：多提供商管理，active 为当前对话实际使用的提供商）
-- context_window 为该模型的上下文窗口 token 数（空=使用默认 1000000，见 ProviderService.DEFAULT_CONTEXT_WINDOW，用于历史截断与上下文占用展示）
CREATE TABLE IF NOT EXISTS model_provider (
    id             BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id        BIGINT        NULL COMMENT '归属用户（sys_user.id）；NULL=历史全局配置，仅作兜底',
    provider_key   VARCHAR(64)   NOT NULL COMMENT '内置预设 key 或 custom',
    name           VARCHAR(100)  NOT NULL COMMENT '展示名称',
    base_url       VARCHAR(500)  NOT NULL COMMENT 'OpenAI 兼容接口地址',
    api_key        VARCHAR(1000) NOT NULL DEFAULT '' COMMENT 'API Key（留空时回退到环境变量 DEEPSEEK_API_KEY）',
    model          VARCHAR(200)  NOT NULL COMMENT '默认模型名',
    context_window BIGINT        NULL COMMENT '上下文窗口 token 数（空=1000000）',
    thinking       TINYINT       NOT NULL DEFAULT 1 COMMENT '是否开启思考参数(thinking)：1 是 / 0 否',
    enabled        TINYINT       NOT NULL DEFAULT 1 COMMENT '是否启用：1 是 / 0 否',
    active         TINYINT       NOT NULL DEFAULT 0 COMMENT '是否当前对话生效：1 是 / 0 否（同一用户内仅一个）',
    created_at     DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    -- 「同一用户内最多一个 active」：原来是全局唯一，按用户隔离后必须带上 user_id，
    -- 否则索引无法支撑「查我的活跃项」这类查询
    KEY idx_user_active (user_id, active, enabled)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='模型提供商表（按用户隔离）';

-- MCP Server 表（设置-MCP：stdio / http 两类传输）
-- args / env / headers 以 JSON 字符串存储
CREATE TABLE IF NOT EXISTS mcp_server (
    id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id     BIGINT       NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
    name       VARCHAR(100) NOT NULL COMMENT '显示名称',
    transport  VARCHAR(16)  NOT NULL DEFAULT 'stdio' COMMENT '传输方式：stdio / http',
    command    VARCHAR(500) NULL COMMENT 'stdio 启动命令（如 npx）',
    args       TEXT         NULL COMMENT 'stdio 参数 JSON 数组',
    env        TEXT         NULL COMMENT '附加环境变量 JSON 对象',
    url        VARCHAR(500) NULL COMMENT 'http 端点地址（Streamable HTTP）',
    headers    TEXT         NULL COMMENT 'http 请求头 JSON 对象',
    enabled    TINYINT      NOT NULL DEFAULT 1 COMMENT '是否启用：1 是 / 0 否',
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    KEY idx_user (user_id)
    -- 归属人维度的主查询：WHERE user_id = ?
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='MCP Server 配置表';

-- 技能表（设置-Skill：启用后指令随系统提示注入对话）
CREATE TABLE IF NOT EXISTS skill (
    id          BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id      BIGINT        NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
    name        VARCHAR(100)  NOT NULL COMMENT '技能名称',
    description VARCHAR(1000) NULL COMMENT '简介',
    instruction TEXT          NULL COMMENT '注入给模型的指令文本',
    enabled     TINYINT       NOT NULL DEFAULT 0 COMMENT '是否启用（注入对话）：1 是 / 0 否',
    created_at  DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    KEY idx_user (user_id)
    -- 归属人维度的主查询：WHERE user_id = ?
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='技能表';

-- 图片识别配置表（设置-图片识别：多模态识别模型，单行配置）
-- 默认对接阿里云百炼（DashScope）OpenAI 兼容接口的 qwen-vl 系列多模态模型
CREATE TABLE IF NOT EXISTS vision_config (
    id             BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id         BIGINT        NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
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
    PRIMARY KEY (id),
    UNIQUE KEY uk_user (user_id)
    -- 每个用户一行（user_id 为 NULL 的历史行不受唯一键约束，MySQL 允许多个 NULL）
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='图片识别配置表';

-- 对象存储配置表（设置-对象存储：S3 兼容，用于「上传附件」，单行配置）
CREATE TABLE IF NOT EXISTS object_storage (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id      BIGINT       NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
    endpoint    VARCHAR(500) NULL COMMENT 'S3 兼容 endpoint，如 https://oss-cn-hangzhou.aliyuncs.com',
    region      VARCHAR(100) NULL COMMENT '区域（可空）',
    access_key  VARCHAR(500) NULL COMMENT 'AccessKey',
    secret_key  VARCHAR(500) NULL COMMENT 'SecretKey',
    bucket      VARCHAR(200) NULL COMMENT 'Bucket',
    path_style  TINYINT      NOT NULL DEFAULT 1 COMMENT '访问风格：1=路径风格(path-style，MinIO/自建)，0=虚拟主机风格(virtual-hosted，阿里云OSS/腾讯COS/AWS)',
    path_prefix VARCHAR(200) NOT NULL DEFAULT 'attachments' COMMENT '对象 key 前缀',
    public_base VARCHAR(500) NULL COMMENT '公开访问前缀（可选）；留空则附件经后端代理下载',
    enabled     TINYINT      NOT NULL DEFAULT 0 COMMENT '是否启用：1 是 / 0 否',
    PRIMARY KEY (id),
    UNIQUE KEY uk_user (user_id)
    -- 每个用户一行（user_id 为 NULL 的历史行不受唯一键约束，MySQL 允许多个 NULL）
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
    user_id            BIGINT       NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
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
    KEY idx_enabled (enabled, hits),
    UNIQUE KEY uk_user_scope_hash (user_id, scope, content_hash)
    -- 去重键必须带 user_id：否则两人记同一句话会被误合并
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='全局记忆表';

-- 远程服务器配置表（设置-服务器：SSH 远程操作的目标机器）
-- password_cipher 为 AES-256-GCM 密文（见 CryptoService），主密钥不落库；
-- 该字段永不通过任何接口返回，接口只回 passwordConfigured 布尔值。
-- host_key_fp 为首次连接时由用户确认的 host key 指纹；host/port/username 变更后会被清空并要求重新确认。
CREATE TABLE IF NOT EXISTS remote_server (
    id              BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id          BIGINT        NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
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
    KEY idx_enabled (enabled),
    KEY idx_user (user_id)
    -- 归属人维度的主查询：WHERE user_id = ?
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
    user_id     BIGINT      NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
    mode       VARCHAR(32) NOT NULL DEFAULT '逐条确认' COMMENT '策略：逐条确认 / 只读自动 / 统一允许',
    updated_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_user (user_id)
    -- 每个用户一行（user_id 为 NULL 的历史行不受唯一键约束，MySQL 允许多个 NULL）
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='远程命令审批策略表';
-- =============================================================
-- 团队协作（协作群聊）相关表
-- 设计说明见 docs/team-collab-agents.md
-- =============================================================
--
-- 形态说明（与早期版本的关键区别）：
--   1. 群是一间「作战室」：一个共享工作目录 + 一位组长 + 若干帮手，不再是开发流水线；
--   2. 角色是数据不是代码：帮手由组长规划时点名创建，本目录不再有固定的 8 个角色；
--   3. 没有 per-role 沙箱：全部成员共用群工作目录，因而也没有「产物中转复制」这张表的语义；
--   4. 进度是组长自己拟的计划（plan_json），不是代码里的固定阶段枚举。

-- 群表：一个群 = 一个共享工作目录 + 一套由组长拟定的计划
--
-- 为什么独立成表而不是复用 chat_session：会话是「一问一答」的线性单元，
-- 而群是「多角色围绕同一目标反复迭代」的容器，且需要计划、状态、封存、导出等会话没有的字段。
-- 群里的每个成员各自持有一个隐藏 chat_session（见 team_member.session_id），
-- 这样每个成员的模型调用与工具执行都走既有链路，不需要为群聊重做一套执行器。
--
-- root_path 为该群的共享工作目录（绝对路径）：所有成员都在这一个目录里读写文件。
-- plan_json 为组长拟定的计划（{"goal":"...","milestones":[{"title":"","status":""}]}），
-- 空表示还没规划过，用户的下一条消息会触发首次规划。
-- status：active 进行中 / archived 已封存（只读）。
CREATE TABLE IF NOT EXISTS team_group (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id          BIGINT       NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
    uuid            VARCHAR(36)  NOT NULL COMMENT '群唯一标识（URL 中使用，由后端生成）',
    title           VARCHAR(100) NOT NULL DEFAULT '' COMMENT '群标题（空字符串表示未命名，首条消息自动命名）',
    goal            VARCHAR(2000) NULL COMMENT '目标（建群可填，组长规划时补全）',
    root_path       VARCHAR(500) NULL COMMENT '群共享工作目录（绝对路径，全部成员共用）',
    plan_json       MEDIUMTEXT   NULL COMMENT '组长拟定的计划 JSON（goal + milestones）',
    plan_updated_at DATETIME     NULL COMMENT '计划最后更新时间',
    status          VARCHAR(16)  NOT NULL DEFAULT 'active' COMMENT '群状态：active 进行中 / archived 已封存',
    server_id       BIGINT       NULL COMMENT '群绑定的远程服务器 id（远程操作环节用；空=未绑定）',
    created_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_team_uuid (uuid),
    KEY idx_user (user_id)
    -- 归属人维度的主查询：WHERE user_id = ?
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='团队协作群表';

-- 群成员表：一行 = 群里的一个成员（组长或帮手）
--
-- 角色由组长在规划时点名创建，因此展示名 / 头像 / 职责 / 工作要点都落在这里，
-- 代码里不再有固定的角色清单（早期版本写死 8 个开发角色，导致写论文时也在派「部署师」）。
--
-- role_key：组长固定 manager；帮手由后端生成 r1/r2…（只含小写字母与数字，天然无注入面）。
-- session_id 指向该成员专属的隐藏会话：模型调用、工具执行、上下文管理全部复用既有链路。
-- workspace_id 指向群共享工作目录（workspace.id）——所有人同一张桌子，不再有 per-role 沙箱。
--
-- 身份不由模型决定：派活时用哪个 role_key、对应哪个 session_id / workspace_id，
-- 全部由后端按本表查得，绝不接受模型输出里的路径或会话 id（防群消息注入引导越权）。
CREATE TABLE IF NOT EXISTS team_member (
    id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    group_id     BIGINT       NOT NULL COMMENT '所属群 id（team_group.id）',
    role_key     VARCHAR(32)  NOT NULL COMMENT '角色标识（manager / r1 / r2 …）',
    role_kind    VARCHAR(16)  NOT NULL DEFAULT 'worker' COMMENT '成员类别：manager 组长 / worker 帮手',
    display_name VARCHAR(64)  NOT NULL COMMENT '展示名称（如「路线规划师」）',
    emoji        VARCHAR(16)  NULL COMMENT '头像字符（emoji）',
    duty         VARCHAR(200) NULL COMMENT '一句话职责（列表与派活上下文展示）',
    role_prompt  MEDIUMTEXT   NULL COMMENT '工作要点（作为该成员的系统提示，可空）',
    session_id   BIGINT       NULL COMMENT '该成员专属的隐藏会话 id（chat_session.id）',
    workspace_id BIGINT       NULL COMMENT '工作区 id（workspace.id）：指向群工作目录，全群共用',
    model        VARCHAR(200) NULL COMMENT '该成员使用的模型（空=跟随全局当前提供商）',
    status       VARCHAR(16)  NOT NULL DEFAULT 'idle' COMMENT '运行状态：idle 空闲 / working 干活中 / error 上次失败',
    enabled      TINYINT      NOT NULL DEFAULT 1 COMMENT '是否参与调度：1 是 / 0 否（用户可停用某个成员）',
    sort_order   INT          NOT NULL DEFAULT 0 COMMENT '展示顺序',
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_group_role (group_id, role_key),
    KEY idx_group (group_id, sort_order)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='群成员表';

-- 群消息表：整个群的统一上下文（用户 / 组长 / 成员 / 系统事件 / 计划卡）
--
-- role 取值：user 用户 / manager 组长 / agent 成员 / system 系统事件 / plan 计划卡
-- sender_role_key 为发言成员（manager / agent 消息必填；user / system 为空）
-- meta 存 JSON：如产物清单、任务 id、失败原因、计划快照等结构化附加信息
CREATE TABLE IF NOT EXISTS team_message (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    group_id        BIGINT       NOT NULL COMMENT '所属群 id（team_group.id）',
    role            VARCHAR(16)  NOT NULL COMMENT '消息角色：user / manager / agent / system / plan',
    sender_role_key VARCHAR(32)  NULL COMMENT '发言成员标识（manager / agent 消息）',
    sender_name     VARCHAR(64)  NULL COMMENT '发言者展示名',
    content         MEDIUMTEXT   NOT NULL COMMENT '消息内容（markdown）',
    task_id         BIGINT       NULL COMMENT '关联任务 id（成员的成果消息挂在其任务上）',
    meta            MEDIUMTEXT   NULL COMMENT '附加信息 JSON（产物清单 / 任务状态 / 计划快照等）',
    created_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    KEY idx_group_id (group_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='群消息表';

-- 派活记录表：一次派活 = 一条任务
--
-- 为什么要独立成表而不是只看消息：用户需要知道「谁在干什么、干到哪了、为什么失败」，
-- 消息流是自然语言叙述，不适合做状态查询；且前端任务面板要按状态刷新。
--
-- batch_no 标记「同一批并行开跑」：组长的计划允许一次派多个互不依赖的活，
-- 它们共享同一个 batch_no，前端据此把它们渲染成一组「正在并行处理」。
-- status：pending 待执行 / running 执行中 / done 完成 / failed 失败 / cancelled 已取消
-- round 为「第几轮迭代」（用户每提一次新意见就 +1）
CREATE TABLE IF NOT EXISTS team_task (
    id          BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    group_id    BIGINT        NOT NULL COMMENT '所属群 id（team_group.id）',
    round       INT           NOT NULL DEFAULT 1 COMMENT '迭代轮次（用户每次提新意见 +1）',
    batch_no    INT           NOT NULL DEFAULT 0 COMMENT '批次号：同一批并行的任务共享同一个值',
    role_key    VARCHAR(32)   NOT NULL COMMENT '执行成员标识',
    milestone   VARCHAR(200)  NULL COMMENT '该任务服务于哪个里程碑（组长规划时的标题）',
    instruction MEDIUMTEXT    NOT NULL COMMENT '派活指令（组长生成）',
    summary     MEDIUMTEXT    NULL COMMENT '执行结论（成员回填）',
    status      VARCHAR(16)   NOT NULL DEFAULT 'pending' COMMENT '状态：pending / running / done / failed / cancelled',
    error       VARCHAR(1000) NULL COMMENT '失败原因（status=failed 时）',
    duration_ms INT           NULL COMMENT '执行耗时（毫秒）',
    session_id  BIGINT        NULL COMMENT '执行该任务的隐藏会话 id（便于追溯）',
    created_at  DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    finished_at DATETIME      NULL COMMENT '完成时间',
    PRIMARY KEY (id),
    KEY idx_group (group_id, id),
    KEY idx_status (group_id, status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='派活任务表';

-- 交付产物表：成员在群工作目录里产出、被登记为交付物的文件
--
-- 现在全群共用一个工作目录，成员之间天然能看到彼此的文件，
-- 因此不再需要「从沙箱复制到共享区」那一步：登记时只记录文件在群目录内的相对路径。
--
-- path 为相对群工作目录的路径；content 存文本产物正文（二进制只留文件，不存正文）。
CREATE TABLE IF NOT EXISTS team_artifact (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    group_id    BIGINT       NOT NULL COMMENT '所属群 id（team_group.id）',
    task_id     BIGINT       NULL COMMENT '产出该产物的任务 id（team_task.id）',
    role_key    VARCHAR(32)  NULL COMMENT '产出成员标识',
    name        VARCHAR(200) NOT NULL COMMENT '文件名（展示用）',
    path        VARCHAR(500) NOT NULL COMMENT '相对群工作目录的路径',
    size_bytes  BIGINT       NOT NULL DEFAULT 0 COMMENT '文件大小（字节）',
    content     MEDIUMTEXT   NULL COMMENT '文本正文（二进制产物为 NULL，仅保留文件）',
    created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    KEY idx_group (group_id, id),
    KEY idx_task (task_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='交付产物表';

-- =============================================================
-- 用户登录与后台管理
-- =============================================================

-- 系统用户表
--
-- 为什么口令列叫 password_hash 而不是 password：这一列只存 BCrypt 摘要（含盐），
-- 永远不回传、不进日志、不参与任何查询条件。改名是为了让「这里不该出现明文」
-- 在 schema 层面就一眼可见。
--
-- username 用 utf8mb4_unicode_ci 的 UNIQUE：该排序规则大小写不敏感，
-- 因此 'Admin' 与 'admin' 视为同一个账号，避免出现两个看起来一样的登录名。
CREATE TABLE IF NOT EXISTS sys_user (
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    username      VARCHAR(64)  NOT NULL COMMENT '登录名（唯一，大小写不敏感）',
    password_hash VARCHAR(100) NOT NULL COMMENT '口令 BCrypt 摘要（永不回传明文）',
    display_name  VARCHAR(64)  NULL COMMENT '显示名（空则展示 username）',
    role          VARCHAR(16)  NOT NULL DEFAULT 'user' COMMENT '角色：admin 管理员 / user 普通用户',
    status        TINYINT      NOT NULL DEFAULT 1 COMMENT '状态：1 启用 / 0 停用（停用后登录直接拒绝）',
    remark        VARCHAR(255) NULL COMMENT '备注（管理员填写，如用途说明）',
    last_login_at DATETIME     NULL COMMENT '最近一次登录成功时间',
    token_version INT          NOT NULL DEFAULT 0 COMMENT '令牌版本：改密/重置口令时 +1，使已签发的旧令牌立即失效',
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_username (username),
    KEY idx_role_status (role, status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='系统用户表';

-- Token 消耗明细表（后台「token 消耗记录」的数据源）
--
-- 为什么单独成表，而不是去 chat_message.stats 里解析 JSON：
--   stats 存的是**给人看的展示串**（"12.3k"、"1.8s"、"0%"），token 数已经被格式化过，
--   拿来做汇总等于把展示层当数据层用；而且它是 MEDIUMTEXT，无法建索引、无法按时间聚合。
--   这里存**原始整数**，可按会话/用户/模型/日期任意维度聚合。
--
-- 为什么一次模型调用一行（而非一条消息一行）：
--   一条 assistant 消息背后可能是几十轮工具调用，每轮都独立计费；
--   按轮存才能算清「这条消息花了多少」，也才能在后台看到调用次数。
CREATE TABLE IF NOT EXISTS token_usage (
    id                BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    session_id        BIGINT       NULL COMMENT '所属会话 id（chat_session.id）',
    session_uuid      VARCHAR(36)  NULL COMMENT '会话 uuid 快照（会话被彻底删除后仍可追溯）',
    message_id        BIGINT       NULL COMMENT '产出该用量的 assistant 消息 id（chat_message.id）',
    user_id           BIGINT       NULL COMMENT '发起人 id（sys_user.id；未登录的历史数据为 NULL）',
    username          VARCHAR(64)  NULL COMMENT '发起人登录名快照（用户改名/删除后仍可追溯）',
    model             VARCHAR(200) NULL COMMENT '实际调用的模型名',
    provider_name     VARCHAR(100) NULL COMMENT '模型提供商展示名（便于区分同模型不同渠道）',
    prompt_tokens     INT          NOT NULL DEFAULT 0 COMMENT '输入 token 数',
    completion_tokens INT          NOT NULL DEFAULT 0 COMMENT '输出 token 数',
    cache_hit_tokens  INT          NOT NULL DEFAULT 0 COMMENT '缓存命中的输入 token 数',
    total_tokens      INT          NOT NULL DEFAULT 0 COMMENT '总 token 数（输入+输出）',
    duration_ms       BIGINT       NOT NULL DEFAULT 0 COMMENT '该轮模型调用耗时（毫秒）',
    created_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录时间',
    PRIMARY KEY (id),
    -- 后台列表默认按时间倒序 + 可按会话过滤，这条联合索引让两者一次走完
    KEY idx_created (created_at),
    KEY idx_session (session_id, id),
    KEY idx_user_created (user_id, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='Token 消耗明细表';

-- 初始管理员账号不在这里插：BCrypt 摘要必须由代码用真实编码器生成，
-- 手写在 SQL 里的哈希无法保证与默认口令匹配（写错就是一个登不进去的账号）。
--
-- 见 SysUserSeeder：启动时若「一个管理员都没有」，自动创建一个**用户名与口令都随机**的
-- 管理员，并把二者打印到启动日志（仅打印一次）。
-- 用户名形如 adm-x7k2m9qp（前缀 adm- 便于在用户列表里辨识），不再是固定的 admin——
-- 固定用户名会让攻击者只需爆破口令一个维度。

-- =============================================================
-- 迁移语句（仅历史库需要执行；新建库由上面的 CREATE TABLE 直接建好）
-- =============================================================
-- 历史库补表：用户登录与后台管理（token 消耗记录）
-- 幂等：CREATE TABLE IF NOT EXISTS，重复执行无副作用。
-- 历史库不执行时：登录与后台管理不可用，其余功能不受影响。
-- 建表语句见上方 sys_user / token_usage 两段，直接复制执行即可。
--
-- 历史库补列：令牌版本（改密后让已签发令牌立即失效）
-- 幂等：列已存在时 MySQL 会报 Duplicate column name，可安全忽略后重复执行其余语句。
-- 不执行时：登录可用，但「改密后旧令牌仍可用」——建议执行。
-- ALTER TABLE sys_user
--     ADD COLUMN token_version INT NOT NULL DEFAULT 0
--         COMMENT '令牌版本：改密/重置口令时 +1，使已签发的旧令牌立即失效';

-- 历史库补列：会话归属人
-- 版本背景：早期「用户端不区分使用人」，chat_session 只有一张全局清单。
-- 现在用户端按归属人隔离（每人只看自己的会话），历史库必须补这一列。
--
-- 幂等：列已存在时 MySQL 会报 Duplicate column name / Duplicate key name，
-- 可安全忽略该错误后重复执行其余语句。
-- 不执行时：属主过滤的 SQL 会报 Unknown column 'user_id'，会话列表直接 500 —— 必须执行。
--
-- 执行后，升级前的老会话 user_id 为 NULL，对任何普通用户都不可见（这是刻意的，
-- 见建表处注释）。若希望把它们归给某个账号，用下面第二条语句（把 <用户名> 换成真实登录名）。
-- ALTER TABLE chat_session
--     ADD COLUMN user_id BIGINT NULL
--         COMMENT '归属人 id（sys_user.id；NULL=升级前的历史无主会话，不对普通用户可见）'
--         AFTER uuid,
--     ADD KEY idx_user_deleted_updated (user_id, deleted_at, updated_at);
--
-- 认领历史无主会话（可选，按需执行一次）：
-- UPDATE chat_session SET user_id = (SELECT id FROM sys_user WHERE username = '<用户名>')
--  WHERE user_id IS NULL;

-- 历史库补列：会话绑定远程服务器（远程操作技能）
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

-- 历史库补索引：chat_message 的会话内分页（session_id = ? AND id < ? ORDER BY id DESC）。
-- 幂等：同一索引重复创建会报 Duplicate key name，可安全忽略后重复执行其余语句。
-- 说明：建好联合索引后，原单列索引 idx_session_id 已冗余（它是联合索引的最左前缀），
-- 可择机删除以省写放大：ALTER TABLE chat_message DROP INDEX idx_session_id;
-- ALTER TABLE chat_message ADD KEY idx_session_id_id (session_id, id);

-- 历史库补列 + 索引：会话软删除（移入「最近删除」而不是立刻物理删除）
-- 幂等：列已存在时 MySQL 会报 Duplicate column name / Duplicate key name，
-- 可安全忽略该错误后重复执行其余语句。
-- ALTER TABLE chat_session
    -- ADD COLUMN deleted_at DATETIME NULL COMMENT '软删除时间（NULL=未删除）：移入「最近删除」，可恢复或彻底删除',
    -- ADD KEY idx_deleted_updated (deleted_at, updated_at);

-- 迁移后可用以下语句确认列类型已生效：
-- SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS
--  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'chat_message'
--    AND COLUMN_NAME IN ('content','reasoning','tools','tool_calls','stats','deliverables');

-- ============================================================
-- 迁移：应用配置与模型提供商改为「按用户隔离」
-- ============================================================
-- 幂等：列/索引已存在时 MySQL 会报 Duplicate column name / Duplicate key name，
-- 可安全忽略该错误后重复执行其余语句。
--
-- 升级前这两张表各只有「全局一份」数据。迁移后 user_id 留 NULL，
-- 表示「历史全局配置」，读取时按 (user_id = ? OR user_id IS NULL) 兜底匹配，
-- 保证升级后原有配置仍然生效、界面不会突然变空；
-- 用户各自保存一次后就会写出一条属于自己的记录，此后只认自己那条。
--
-- 若希望「只有 admin 继承旧配置、普通用户从默认值开始」，
-- 迁移时可把老行直接归给 admin（把 <admin_id> 替换为实际 id）：
-- UPDATE app_config SET user_id = <admin_id> WHERE user_id IS NULL;
-- UPDATE model_provider SET user_id = <admin_id> WHERE user_id IS NULL;
--
-- ALTER TABLE app_config
--     ADD COLUMN user_id BIGINT NULL COMMENT '归属用户（sys_user.id）；NULL=历史全局配置，仅作兜底',
--     ADD UNIQUE KEY uk_user (user_id);
--
-- ALTER TABLE model_provider
--     ADD COLUMN user_id BIGINT NULL COMMENT '归属用户（sys_user.id）；NULL=历史全局配置，仅作兜底',
--     ADD KEY idx_user_active (user_id, active, enabled);
-- 注意：历史库原有的 idx_active (active, enabled) 在新语义下（每个用户一个 active）
-- 已不再匹配查询条件，确认 idx_user_active 生效后可择机删除：
-- ALTER TABLE model_provider DROP INDEX idx_active;

-- ============================================================
-- 迁移：【用户隔离】给其余 9 张表补 user_id（feat/user-isolation）
-- ============================================================
-- 幂等：列/索引已存在时 MySQL 会报 Duplicate column name / Duplicate key name，
-- 可安全忽略该错误后重复执行其余语句。
--
-- 语义：NULL = 历史数据（本分支之前写入的行）。查询时统一用两种语义区分：
--   · 「我的」（写操作前校验归属）：user_id = ?
--   · 「我能用的」（运行期兜底）：   user_id = ? OR user_id IS NULL
-- 详见 docs/design/user-isolation/02-design.md 第二节。
--
-- ----------------------------------------------------------------------------
-- ① 列表型（每人多行）：普通索引即可
-- ----------------------------------------------------------------------------
-- ALTER TABLE workspace
--     ADD COLUMN user_id BIGINT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
--     ADD KEY idx_user (user_id);
--
-- ALTER TABLE skill
--     ADD COLUMN user_id BIGINT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
--     ADD KEY idx_user (user_id);
--
-- ALTER TABLE mcp_server
--     ADD COLUMN user_id BIGINT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
--     ADD KEY idx_user (user_id);
--
-- ALTER TABLE remote_server
--     ADD COLUMN user_id BIGINT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
--     ADD KEY idx_user (user_id);
--
-- ALTER TABLE team_group
--     ADD COLUMN user_id BIGINT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
--     ADD KEY idx_user (user_id);
--
-- ----------------------------------------------------------------------------
-- ② 单行配置型（每人一行）：唯一键
--    注意：user_id 为 NULL 的历史行不受唯一键约束（MySQL 允许多个 NULL），
--    所以「历史全局行」与「每人自己的行」可以共存。
-- ----------------------------------------------------------------------------
-- ALTER TABLE vision_config
--     ADD COLUMN user_id BIGINT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
--     ADD UNIQUE KEY uk_user (user_id);
--
-- ALTER TABLE object_storage
--     ADD COLUMN user_id BIGINT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
--     ADD UNIQUE KEY uk_user (user_id);
--
-- ALTER TABLE remote_policy
--     ADD COLUMN user_id BIGINT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
--     ADD UNIQUE KEY uk_user (user_id);
--
-- ----------------------------------------------------------------------------
-- ③ 记忆表：去重键必须带上 user_id
--    否则两个人记了同一句话会被误合并成一条，表现为「A 的记忆里出现 B 写的内容」。
-- ----------------------------------------------------------------------------
-- ALTER TABLE agent_memory
--     ADD COLUMN user_id BIGINT NULL COMMENT '归属用户（sys_user.id）；NULL=历史数据，普通用户不可见',
--     ADD UNIQUE KEY uk_user_scope_hash (user_id, scope, content_hash),
--     DROP INDEX uk_scope_hash;
--
-- ----------------------------------------------------------------------------
-- ④ 历史数据归属（可选；项目未上线时一般不需要）
--    上述 9 张表的历史行 user_id 为 NULL，普通用户看不到它们。
--    若要把它们归给某个用户，执行（把 @uid 换成目标 id）：
-- ----------------------------------------------------------------------------
-- SELECT id, username FROM sys_user;          -- 先查 id
-- SET @uid = 1;
-- UPDATE workspace      SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE skill          SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE mcp_server     SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE remote_server  SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE team_group     SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE agent_memory   SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE vision_config  SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE object_storage SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE remote_policy  SET user_id = @uid WHERE user_id IS NULL;
-- -- 若 vision_config / object_storage / remote_policy 存在多行 NULL，
-- -- 上述 UPDATE 会撞 uk_user 唯一键，先删掉多余行或只更新 id 最小的一行。

-- ============================================================
-- 迁移：【用户隔离】文件层面的越权不做防护（刻意，非遗漏）
-- ============================================================
-- 本项目支持命令执行与代码执行。只要用户能写代码、能执行代码，他就能读到
-- 这台机器上任何进程有权限读的文件 —— 无论那文件是否在「他的」workspace 里。
-- 目录级 ACL 在「能执行任意代码」的前提下不构成边界，做了只会给人
-- 「已经隔离了」的错觉。因此 harness.file-roots 的默认值保持为空（不限制）。
-- 详见 docs/design/user-isolation/02-design.md 第 7.1 节。
