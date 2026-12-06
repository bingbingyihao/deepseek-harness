# 用户隔离 —— 数据模型梳理（动手前的现状调查）

> 分支：`feat/user-isolation`（**本文档只做梳理，未改任何代码**）
> 目的：把「哪些数据现在是全局共享的、谁会读到它、隔离后哪些地方必须跟着改」一次说清。

## 一、结论速览

现有 20 张业务表里，**只有 4 张做了用户隔离**，其余 16 张是全局共享：

| 已隔离 | 机制 |
| --- | --- |
| `chat_session` | 有 `user_id`，`SessionService#applyOwner` + `require(ownerId, id)` |
| `app_config` | 有 `user_id`（唯一键），`ConfigService` 按用户读写 |
| `model_provider` | 有 `user_id`，`ProviderService` 按用户读写 |
| `token_usage` | 有 `user_id`（只是快照，仅用于统计） |

**以下 16 张没有任何用户维度**，任意登录用户都能读写全部行：

`workspace`、`chat_message`（靠 session 间接隔离）、`mcp_server`、`skill`、
`vision_config`、`object_storage`、`agent_memory`、`remote_server`、`ssh_audit_log`、
`remote_policy`、`team_group`、`team_member`、`team_message`、`team_task`、
`team_artifact`、`sys_user`（这个本来就该全局，见 §5）。

**风险最高的是三个「凭据型」表**：`remote_server`（SSH 密码密文 + 主机地址）、
`object_storage`（S3 AccessKey/SecretKey）、`mcp_server`（可执行任意命令的 stdio 配置）。
任何一个普通用户能读到它们，就等于拿到了管理员的服务器与云存储权限。

## 二、逐表梳理

### 2.1 需要加 `user_id` 的表（10 张）

| 表 | 当前语义 | 加 `user_id` 后的语义 | 风险 |
| --- | --- | --- | --- |
| `mcp_server` | 全局所有 MCP 配置 | 每人的 MCP 配置 | 🔴 **高**：`command` 可执行任意命令 |
| `remote_server` | 全局 SSH 目标 | 每人的服务器 | 🔴 **高**：含 AES 加密的密码密文 |
| `object_storage` | 全局单行 S3 配置 | 每人一份 | 🔴 **高**：含 AccessKey/SecretKey |
| `vision_config` | 全局单行多模态配置 | 每人一份 | 🟠 中：含 API Key |
| `skill` | 全局技能（注入系统提示） | 每人的技能 | 🟠 中：别人的技能会污染你的对话 |
| `agent_memory` | 全局记忆（`scope` 固定 `default`） | 每人的记忆 | 🟠 中：别人的偏好会被注入你的对话 |
| `workspace` | 全局工作区（按路径复用） | 每人的工作区 | 🟠 中：能看到别人在哪个目录干活 |
| `team_group` | 全局群 | 每人的群 | 🟠 中：`root_path` 泄露他人目录 |
| `remote_policy` | 全局单行审批策略 | 每人一份 | 🟡 低：但**放宽策略是强权限** |
| `workspace` 相关：`ssh_audit_log` | 全局审计 | 按人过滤（靠 `session_id` 间接） | 🟡 低：审计可追溯已足够 |

### 2.2 不加列、靠上游过滤即可的表

| 表 | 理由 |
| --- | --- |
| `chat_message` | 一切访问都先 `sessionService.require(ownerId, sessionId)`，会话隔离了就够 |
| `team_member` / `team_message` / `team_task` / `team_artifact` | 都通过 `group_id` 归属，群隔离了就够 |
| `ssh_audit_log` | 通过 `session_id` 归属会话，会话隔离了就够（但见 §3.2 的细节） |

> **这条原则要写进代码注释**：只有「聚合根」加 `user_id`，子表靠父级校验。
> 给每张子表都加列会让「同一份数据两处归属」不一致的风险陡增。

### 2.3 保持全局的表

| 表 | 理由 |
| --- | --- |
| `sys_user` | 账号表本身；只有管理员能看全部，普通用户只能看自己（现有 `AdminUserController`） |

## 三、按调用点梳理「谁在读」

### 3.1 已有的正确模式（照抄即可）

`ConfigService` / `ProviderService` 已经跑通了完整模式，新表直接复用：

```
读：WHERE user_id = ?            （并且 userId 为 null 时不加条件 —— 内部链路用）
写：INSERT 时带上 user_id
改/删：先 require(ownerId, id) 校验归属，再执行
查不到 / 不属于自己：抛 404，不抛 403
```

`SessionService#require(ownerId, id)` 的注释已经把两个关键点写清了，值得沿用：

- **404 而不是 403**：403 等于承认「这条存在」，可被用来枚举 id；
- **`null` 表示「不校验」而不是「查不到」**：内部链路（`ChatStreamService`、各类工具）
  需要看到全部数据，用 `null` 让调用点显式表明意图。

### 3.2 🔴 最大的架构约束：工具执行时没有用户身份

这是本次隔离能不能做干净的关键，必须先说清。

**现状**：`ChatStreamService` 在执行工具时构造的是
`ToolContext(Path root, Long sessionId, CancelToken, Long serverId)` ——
**里面没有 userId**。而 MCP 工具调用走的是：

```java
// McpManager#toolDefinitions()
for (McpServer server : serverMapper.selectList(null)) {   // ← 无条件，读全部
    ...
}
// 工具名形如 mcp__{serverId}__{toolName}
```

也就是说：**只要 MCP 配置里有一个 server，它就会被注入到每个人的对话里**，
而且 `mcp__{serverId}__xxx` 这种工具名允许直接指定 serverId。

**好消息**：`run.userId` 在 `ChatStreamService` 里是存在的，且已经用于
`providerService.resolveEndpoint(run.userId)` 与 `resolveWorkMode(run.userId)`。
所以把 userId 传下去**不需要重构链路**，只需要在几处加参数：

1. `ToolContext` 增加 `Long userId` 字段；
2. `McpManager#toolDefinitions(Long userId)` / `callTool(..., Long userId)`
   内部按 `user_id` 过滤，并在 `callTool` 里<b>校验该 server 属于这个用户</b>
   （否则可以用别人的 serverId 强行调用）；
3. `SkillService#listEnabled()` → `listEnabled(Long userId)`；
4. `MemoryService#injectionBlock()` → `injectionBlock(Long userId)`。

> ⚠️ 第 2 条里的 `callTool` 归属校验是**必须**的，不能只过滤 `toolDefinitions`：
> 模型可以凭空生成一个 `mcp__11__exec` 的工具名（提示注入就能做到），
> 只过滤列表等于留了一个「知道 id 就能用」的后门。

### 3.3 🟠 团队协作：群是聚合根，但当前没有 owner 列

`TeamGroupService` 里有一段注释很说明问题：

```java
// 为什么不把 ownerId 存到 team_group：本次改动的范围只是「会话」的归属，
// 给群表加列属于另一件事；而角色会话本身就带着这个信息，读一次即可。
private Long ownerOfGroup(TeamGroup group) { ... 遍历成员的 session 取 userId ... }
```

**这个「绕过去」的做法现在必须收正**：靠遍历成员会话推断群主，
一是每次都要 N 次查询，二是**群主一旦没有成员就推断不出来**（表现为群对所有人可见）。

方案：给 `team_group` 加 `user_id`，`ownerOfGroup` 改为直接读列。

### 3.4 🟠 `file-roots` 为空 = 任意文件读写

```yaml
file-roots: []          # 当前默认
```

`FileService#requireDirectory` 的注释说明：白名单为空时**不做任何 root 范围限制**，
`root` 完全由客户端指定。任何已登录用户都能通过
`GET /api/v1/files/list?root=C:\` 读整台机器（含 `.secret.key`、数据库配置）。

这不是「加个 user_id」能解决的——文件系统没有「行归属」的概念。
方案见设计文档 §4。

## 四、老数据怎么办（这是最容易出问题的部分）

### 4.1 现状的既有约定

`chat_session.user_id` 允许 `NULL`，注释写得很明确：

> 允许 NULL 是刻意的——升级前已存在的会话没有归属人，把它们一律划给某个人等于篡改历史；
> 这类「无主会话」对任何普通用户都不可见（条件 `user_id = ?` 匹配不到 NULL），
> 管理员可在后台按键值显式查看并认领。

`app_config` / `model_provider` 更宽松：`NULL` 表示「历史全局配置」，
读取时按 `(user_id = ? OR user_id IS NULL)` 兜底匹配。

**三者策略不一致**，本次要统一。

### 4.2 本次建议的统一策略

| 数据类型 | 老数据处理 | 理由 |
| --- | --- | --- |
| **凭据型**（`remote_server`、`object_storage`、`mcp_server`、`vision_config`） | `NULL` = **仅管理员可见可改**，普通用户看不到 | 这些是「管理员配的基础设施」，不该因为隔离而让所有历史用户都拿不到；但也不能让普通用户看到 |
| **个人偏好型**（`skill`、`agent_memory`、`workspace`、`team_group`） | `NULL` = 归给**第一个管理员**（迁移时一次性 UPDATE） | 这类数据是「某个人的」，挂着 NULL 会让所有人看到，直接归给管理员最符合直觉 |
| **策略型**（`remote_policy`） | `NULL` = 全局兜底，读取时 `(user_id = ? OR user_id IS NULL)` | 与 `app_config` 一致：没配的人沿用全局默认 |

> 为什么凭据型选「仅管理员可见」而不是「归给管理员」：
> 迁移是不可逆的。留着 `NULL` 至少保留「这是谁的说不清」这个事实，
> 管理员可以在后台看到并显式认领（就像会话的 `assignOwner`）。
> 而一旦 UPDATE 成管理员 id，就再也分不清哪些是「本来就属于管理员」的了。

### 4.3 迁移脚本必须幂等且可回滚

沿用 `schema.sql` 末尾已有的写法：`ALTER TABLE ... ADD COLUMN` 用注释包起来，
由部署方手工执行（因为 MySQL 的 `ADD COLUMN IF NOT EXISTS` 语法在 8.0 之前不支持）。

迁移前后必须能回答：**「这条数据原来是全局的，现在归谁了？」**
→ 方案：迁移语句一律带 `WHERE user_id IS NULL`，并且**先备份**：
`CREATE TABLE xxx_bak_20260101 AS SELECT * FROM xxx;`

## 五、不在本次范围

| 项 | 理由 |
| --- | --- |
| `sys_user` 本身的隔离 | 账号表天然全局；普通用户只能看自己，已由 `AdminUserController` 保证 |
| 文件系统的「按人沙箱」 | 见 §3.4，需要独立设计（目录级 ACL 或每用户独立根目录），不适合塞进本次 |
| 团队协作内部的成员权限 | 群内成员共享工作目录是<b>设计意图</b>（见 schema.sql 注释），不是漏洞 |
| 云端多租户 | 本项目定位是「个人/小团队自建」，隔离粒度是「一个登录账号 = 一个租户」 |

## 六、给设计文档的输入

1. **加列的 10 张表**及各自的默认值策略（§2.1 + §4.2）；
2. **工具链路要传 userId**（§3.2），`ToolContext` 加字段；
3. **`callTool` 必须校验 server 归属**，不能只过滤列表；
4. **`team_group` 加 `user_id`**，废弃 `ownerOfGroup` 的遍历推断（§3.3）；
5. **`file-roots` 的处理需要单独决策**（§3.4）；
6. **老数据三档策略**（§4.2），迁移脚本幂等 + 可回滚（§4.3）。