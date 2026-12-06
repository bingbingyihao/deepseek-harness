# 用户隔离 —— 设计

> 分支：`feat/user-isolation`
> 依据：`01-inventory.md`（现状调查）
> 状态：**待审阅，尚未动手改代码**

## 一、隔离粒度的定义

**一个登录账号 = 一个租户。** 同一账号在多个设备登录，看到的是同一份数据。

这条定义决定了后面所有取舍：

- 不需要「团队共享数据」的概念（项目群内部成员共享工作目录是**群内**行为，
  与「跨账号共享」不是一回事）；
- 不需要 AC（访问控制列表）、不需要角色继承；
- 管理员**不**自动拥有「看所有人的数据」的能力（延续会话隔离已有的约定：
  管理员身份只决定「能进后台管账号」，不等于「能读全站聊天记录」）。

## 二、统一的读写模式（照抄现有 ConfigService/ProviderService）

### 2.1 三种查询语义，必须区分清楚

从 `ProviderService` 的现有实现可以提炼出三条，本次全部沿用：

| 方法 | 条件 | 用途 |
| --- | --- | --- |
| `selectMine(userId)` | `user_id = ?` | 「我的」，用于写操作前的归属校验 |
| `selectOwned(userId)` | `user_id = ? OR user_id IS NULL` | 「我能用的」，用于运行时要兜底用共享数据 |
| 内部链路 | 不过滤（`userId == null`） | 后台统计、迁移脚本 |

**「我的」与「我能用的」必须分开命名**，不要合成一个方法 ——
把 `IS NULL` 混进写操作的校验里，就等于允许改共享行、进而改掉所有人的默认配置。
`ProviderService` 的注释已经踩过这个坑（「只改自己的提供商，共享行是所有人的默认」）。

### 2.2 归属校验一律 404，不 403

沿用 `SessionService#require` 的约定：

```java
public Xxx require(Long ownerId, Long id) {
    Xxx row = require(id);
    if (ownerId != null && !ownerId.equals(row.getUserId())) {
        throw new BizException(404, "不存在");   // 不是 403
    }
    return row;
}
```

403 等于承认「这条存在」，可被用来枚举 id。

## 三、Skill / Memory / MCP / Vision / Storage / RemoteServer 的隔离

这 6 张表都加 `user_id`，模式完全一致。特殊之处逐个说：

### 3.1 MCP：必须同时改「列表过滤」与「调用校验」

**这是最容易做漏的一处。** 现有实现：

```java
// McpManager#toolDefinitions()
for (McpServer server : serverMapper.selectList(null)) { ... }   // 读全部
// 工具名 = mcp__{serverId}__{toolName}
```

两处都要改：

1. `toolDefinitions(Long userId)`：只注入 `user_id = ? OR user_id IS NULL` 的 server；
2. `callTool(String fullName, JsonNode args, Long userId)`：解析出 `serverId` 后
   **必须校验该 server 的归属**，不属于则拒绝执行。

> 为什么第 2 条不能省：模型可以凭空生成 `mcp__11__exec` 这样的工具名
> （提示注入即可做到）。只过滤列表 = 留一个「知道 id 就能用」的后门。
> 这与上一个分支「下载令牌要 scope」是同一类问题：**过滤可见性 ≠ 阻断访问**。

### 3.2 Skill / Memory：注入链路要带 userId

`ChatStreamService` 里：

```java
List<Skill> skills = skillService.listEnabled();      // → listEnabled(userId)
block = memoryService.injectionBlock();                // → injectionBlock(userId)
```

`run.userId` 里已经有 userId（且已用于 `resolveEndpoint` / `resolveWorkMode`），
不需要重构，只是加参数。

> 这里有个产品判断需要你确认：**记忆/技能是「我的」，但群里多个成员共用一个目录**。
> 群成员各自的隐藏会话 `chat_session.user_id` 已经是群主，
> 所以群内所有成员会话取到的 userId 都是群主 —— 行为上等价于「群用群主的技能」。
> 我认为这是合理的，但需要明确写下来（见 §7 待确认 #2）。

### 3.3 单行配置类（vision_config / object_storage / remote_policy）

这三张现在是「全局单行」，隔离后变成「每人一行」。要点：

- 唯一约束从「无约束」改为 `UNIQUE KEY uk_user (user_id)`；
  但 `user_id` 允许 `NULL` 时 MySQL 允许多行 NULL，因此**历史全局行（NULL）
  仍可能有多行** —— 迁移时要先清理重复行（保留 id 最小的）；
- 读：`selectOwned` 语义（自己的优先，没有就回落到 NULL 共享行）；
- 写：**一律写成带 `user_id` 的行**（`saveOrUpdateByUser`），绝不改 NULL 行。

`remote_policy` 稍有不同：它的语义是「审批策略」，放宽策略是强权限。
我倾向于 **不回落**（没有自己的策略就用最严格的「逐条确认」），
而不是回落到一个可能被放宽过全局行。这点见 §7 待确认 #3。

### 3.4 remote_server：加密密文与 host key 指纹

`remote_server.password_cipher` 是 AES-GCM 密文，`host_key_fp` 是已确认的主机指纹。
加 `user_id` 后：

- 密文本身不需要变（主密钥是全局的，见 `CryptoService`）；
- **归属校验必须覆盖所有使用点**：`ChatStreamService` 的 ssh 工具、
  `RemoteServerService#require`、`SshAuditService`；
- 会话里 `chat_session.server_id` 指向的服务器**必须属于会话的归属人**，
  否则会出现「A 的会话绑定 B 的服务器」这种越权。
  → 在 `bindServer` 时校验 `server.userId == session.userId`。

## 四、Workspace 与「文件系统」这个非行级问题

### 4.1 workspace 表加 `user_id`

现在的语义是「按路径自动复用」（`findOrCreateByPath`）。加 `user_id` 后：

- 同一路径在不同用户下是**两条记录**（各看各的）；
- `findOrCreateByPath(userId, path)` 的查询条件要带上 `user_id`。

> 为什么不能让两个用户共享同一条 workspace 行：一旦共享，
> 用户 A 删除工作区会连带影响 B（`deleteWorkspaceQuietly`）。

### 4.2 `file-roots` 与文件系统隔离：**本次不做**（见 §7.1）

现状：`harness.file-roots: []` 表示**不限制**，`root` 完全由客户端指定。

我原本建议「默认只允许当前用户 workspace 内的路径」，但**这个提议被否掉了，
而且否得对**：本项目支持命令执行与代码执行，
只要用户能写代码、能执行代码，他就能读到这台机器上任何进程有权限读的文件——
无论那文件在不在「他的」workspace 里。目录级 ACL 在「能执行任意代码」的前提下
不构成边界，做了只会给人「已经隔离了」的错觉。

详细理由与将来正确方向见 §7.1。

**本次范围**：只做「人员区分」（谁能看到哪些**配置行**）；
文件层面的越权不做防护，并写进 `docs/auth-and-admin.md` 的「已知限制」。

## 五、团队协作（team_group）的隔离

### 5.1 给 `team_group` 加 `user_id`，废弃遍历推断

现状靠遍历成员会话反推群主：

```java
private Long ownerOfGroup(TeamGroup group) {
    for (TeamMember m : members(group.getId())) { ... 取 s.getUserId() ... }
    return null;   // ← 群没成员时返回 null = 对所有人可见
}
```

问题有两个：N 次查询；**群还没有成员时推断不出来**（新建群到加成员之间有个窗口）。

改：`team_group` 加 `user_id`，`create(ownerId, ...)` 时写入；
`require(ownerId, groupId)` 做归属校验。

### 5.2 子表不加列

`team_member` / `team_message` / `team_task` / `team_artifact` 全部靠 `group_id` 归属。
所有入口先 `teamGroupService.require(ownerId, groupId)`。

> ⚠️ 但 `TeamController` 的 `/events/all`（全局群事件流）与
> `TeamEventHub#attachGlobal` 会把**所有群**的事件推给一个人。
> 必须改成按用户过滤 —— 这是「列表过滤了但推送没过滤」的典型陷阱。

### 5.3 群内的「共享」是设计意图，不是漏洞

群成员共用一个工作目录（`team_member.workspace_id` 全群相同）是刻意设计。
隔离后，一个群仍然只有一个 `user_id`（群主），群内成员不区分人 —— 与现状一致。

## 六、老数据迁移

> **决策（用户已确认）**：项目尚未上线，库里只有 `admin` 一个测试账号，
> **老数据全部不考虑**。因此本节不做「认领入口」，只提供一个手动 UPDATE 脚本兜底。

### 6.1 简化后的策略

新数据一律带 `user_id` 写入。历史行（`user_id IS NULL`）的处理降级为「一条脚本」：

- 代码层面：查询统一用 `selectMine` / `selectOwned` 两种语义（见 §2.1），
  `NULL` 行动态上不会泄漏给普通用户即可，**不需要**任何认领 UI；
- 数据层面：提供一个可选的手动脚本（见 §6.2），把历史行归给指定用户；
- **不写** `_bak` 备份表、**不做**幂等 UPDATE 编排、**不做**「待认领 N 条」提示
  —— 这些在「只有测试数据」的前提下是纯负担。

### 6.2 手动归属脚本（`schema.sql` 末尾，注释状态）

```sql
-- 把历史无主数据归给指定用户（把 <uid> 换成目标用户 id，如 admin 的 id）
-- 可用 SELECT id, username FROM sys_user; 查看
-- SET @uid = 1;
-- UPDATE workspace      SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE skill          SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE agent_memory   SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE mcp_server     SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE remote_server  SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE vision_config  SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE object_storage SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE team_group     SET user_id = @uid WHERE user_id IS NULL;
-- UPDATE remote_policy  SET user_id = @uid WHERE user_id IS NULL;
```

> 注意：`vision_config` / `object_storage` / `remote_policy` 加 `user_id` 后
> 唯一约束是 `uk_user`，跑上面的 UPDATE 前若有**多行 NULL** 会撞唯一键，
> 先 `DELETE` 多余行或只更新 id 最小的一行。由于当前是测试库，一般不会遇到。

## 七、决策记录（用户已确认，2026-12-06）

| # | 决策点 | **结论** | 说明 |
| --- | --- | --- | --- |
| 1 | `file-roots` / 文件系统隔离 | **暂不做**，只保留「人员区分」概念 | 见下方 §7.1 —— 因为支持命令执行与代码执行，文件级隔离无法成立 |
| 2 | 群成员的技能/记忆用谁的 | **群主的**（现有链路天然如此，零改动） | — |
| 3 | `remote_policy` 没有自己配置时 | **不回落，用最严格的「逐条确认」** | 放宽策略是强权限，不继承 |
| 4 | 老数据 | **全部不考虑**（未上线，只有 admin 一个测试账号） | 不写认领入口，只给手动 UPDATE 脚本（§6.2） |

### 7.1 为什么文件系统隔离「做不了」（用户判断，记录在案）

本项目支持**命令执行**与**代码执行**。只要用户能写代码、能执行代码，
他就能读到这台机器上任何进程有权限读的文件 —— 无论那个文件在不在「他的」
workspace 里。目录级 ACL 在「能执行任意代码」的前提下不构成边界。

因此 §4.2 提出的方案 B（默认只允许当前用户 workspace 内的路径）**暂不实施**：
它只能挡住「直接调 `/files/list?root=...`」这一条路，挡不住执行代码这条路，
做了会给人一种「已经隔离了」的错觉，比不做更危险。

**当前采取**：保留「人员区分」（谁能看到哪些配置行），
文件层面的越权不在本次防护范围内。这个结论需要写进
`docs/auth-and-admin.md` 的「已知限制」，避免被当成遗漏。

> 将来若真要做，正确的方向是「每用户独立操作系统账户 / 容器」级别的隔离，
> 而不是在应用层校验路径。那属于部署形态变更，不在应用代码范围内。

> 将来若真要做，正确的方向是「每用户独立操作系统账户 / 容器」级别的隔离，
> 而不是在应用层校验路径。那属于部署形态变更，不在应用代码范围内。

## 八、实施顺序（按此拆提交）

| 步骤 | 内容 | 说明 |
| --- | --- | --- |
| 1 | 基础设施 | 10 张表的实体加 `user_id` 字段 + `schema.sql` 建表与迁移脚本 |
| 2 | 低风险表 | `skill`、`agent_memory`、`vision_config`、`object_storage`（读写点少，先跑通模式） |
| 3 | 高风险表 | `remote_server`、`mcp_server`（含 `callTool` 归属校验 + 会话绑定校验） |
| 4 | `workspace` | 加 `user_id`；**不做** `file-roots` 收紧（§7.1） |
| 5 | 团队协作 | `team_group` 加 `user_id` + `/{id}/events` 与 `/events/all` 推送过滤 |
| 6 | 注入链路 | `ToolContext` 加 `userId`；skill / memory / mcp 按用户过滤 |
| 7 | 文档 | 「已知限制」补上文件层越权不做防护 |

## 九、测试策略（为什么必须成对）

上一轮会话隔离的经验：**「列表过滤了但详情没过滤」在界面上完全看不出来**
（用户只会从列表点进去），但能被人拿着 id 直接读到别人的数据。

因此每个资源至少两组用例：

```
· 列表：A 看不到 B 的数据（断言 SQL 条件真的拼进了 WHERE）
· 详情/改/删：A 拿 B 的 id → 404（不是 403，403 会泄漏存在性）
```

现有可参考的写法：`SessionServiceOwnerFilterTest`（同时断言 SQL 条件与访问控制）。