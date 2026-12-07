# 通用 Agent 平台

> 分支：`feat/agent-platform`
> 相关代码：`AgentService` / `AgentAccessService` / `AgentPublishService` / `AgentChatService` /
> `AgentWorkspaceService` / `AdminAgentController` / `AgentChatController` / 前端 `src/agent/`

## 一、一句话说明

把「用哪些技能、能给多大权限、默认哪个模型」固化成一条可发布的 **Agent**，
再用一套**极简的独立对话页**（`/agent`）交给被授权的人使用。

它与管理模式（原来的工作台）**完全并存**：老页面的行为一行未改，两边互相看不见对方的会话。

## 二、与「技能」的区别

| | 技能（`skill`） | Agent（`agent`） |
| --- | --- | --- |
| 使用者 | 只有自己 | 被授权的多个人 |
| 能力边界 | 无（只加一段提示词） | 有（权限上限 + 工具白名单） |
| 模型 | 跟自己的提供商 | 可指定默认模型，使用者仍可切换 |
| 交付形态 | 自己设置里的一条配置 | 一个可打开的对话入口 |

技能是「给我的模型加一段指令」；Agent 是「交付给别人用的一个成品」。

## 三、数据模型

```sql
agent          -- 定义：名称/头像/简介/角色提示/权限上限/允许的技能与工具/默认模型/状态
agent_grant    -- 授权：一行 = 这个 Agent 允许这个用户使用（UNIQUE(agent_id, user_id)）
chat_session   -- + agent_id 列：NULL = 管理模式的普通会话（老功能），非空 = 某个 Agent 的会话
```

`chat_session.agent_id` 是两套界面互不越界的**物理边界**：

- 管理模式的列表 / 回收站一律带 `agent_id IS NULL`；
- Agent 页一律带 `agent_id = ?` 且 `user_id = ?`。

## 四、状态机

```
draft ──publish──> published ──archive──> archived
  ^                    │                     │
  └─────unpublish──────┘                     │
                     （archived 也可再 publish 回来）
```

| 状态 | 创建者 | 被授权使用者 | 已有会话 |
| --- | --- | --- | --- |
| `draft` | 可打开（预览） | 打不开（404） | — |
| `published` | 可对话 | 可对话 | 可继续对话 |
| `archived` | 可打开（**只读**） | 打不开（404） | **只读**：能看历史，发消息返回 409 |

「下架」不删授权行：重新上架时不必重填名单；只读判定看的是 `agent.status`，不是有没有授权。

## 五、权限收敛（三层，每层只做减法）

```
最终可用工具 = Permissions.capabilitiesFor(min(agent.permission, user.permission))
             ∩ WorkModes.allowsTool(工作模式)
             ∩ agent.allowed_tools（非 null 时）
```

- **权限取 min**：四档权限的能力类别天然层层包含（禁止 ⊂ 只读 ⊂ Ask ⊂ 全部允许），
  因此「类别集合更小」就等于「更严」，实现见 `AgentAccessService#effectivePermission`。
  发布一个「全部允许」的 Agent **不会**抬高使用者的权限。
- **技能**：Agent 模式下**只**注入 `agent.allowed_skills` 点名的那批，
  **不掺**使用者自己启用的技能——否则「交给别人的受限助手」会突然拥有使用者私人的一堆指令。
- **技能归属**：发布时与运行时各校验一次（必须属于创建者或平台内置），
  防「保存后手工改库把别人的技能 id 塞进来」。

## 六、工作目录

每个 Agent 会话一个独立目录，名字就是会话 uuid：

```
{harness.agent-session-dir 或 {data-dir}/agent_workspaces}/
  └── {会话uuid}/          ← 一个会话一个目录，互不干扰
```

两点刻意的设计：

1. **不复用 `temp-session-dir`**：临时会话的语义是「可弃，删会话即清目录」，
   而 Agent 会话里常常是用户要留的成果。混在一起会让「清理临时目录」误伤产物。
2. **删除会话时连目录一起清**：那个目录本来就只为这次对话建的。
   清理前校验「路径在 Agent 父目录内」且「目录名是合法 UUID」——两条都满足才递归删除，
   宁可留一个无用目录，也不能删错别的东西。

## 七、接口

### 管理端（`/api/v1/admin/**`，要求 admin 角色）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/admin/agents?scope=mine\|all` | 我创建的 / 全部 |
| GET | `/admin/agents/{id}` | 详情（含授权名单） |
| POST | `/admin/agents` | 新建（草稿） |
| PATCH | `/admin/agents/{id}` | 编辑 |
| POST | `/admin/agents/{id}/publish` | 发布 + 授权（`userIds` / `replace`） |
| POST | `/admin/agents/{id}/archive` | 下架（已有会话转只读） |
| POST | `/admin/agents/{id}/unpublish` | 退回草稿 |
| DELETE | `/admin/agents/{id}/grants/{userId}` | 收回某人的权限 |
| DELETE | `/admin/agents/{id}` | 删除（授权行同删，历史会话保留） |
| GET | `/admin/agents/grantable-users` | 可授权用户清单 |

**为什么放在 admin 下**：发布 = 跨用户授权，是管理动作。否则任何登录用户都能
造一个「全部允许 + 全套技能」的 Agent 授权给自己，等于绕过整个权限体系。
放在 admin 前缀下还有个附带好处：`AuthFilter` 对 `/**` 统一要求 admin 角色，
**将来新增的接口自动受保护**，不会忘。

### 使用端（`/api/v1/agent-chat/**`，只要求登录）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/agent-chat/agents` | 我能用的 Agent（授权给我的 + 我创建的） |
| GET | `/agent-chat/agents/{id}/options` | 可选模型 / 权限上限 / Agent 卡片 |
| GET | `/agent-chat/agents/{id}/sessions` | 我的会话列表 |
| POST | `/agent-chat/agents/{id}/sessions` | 新建对话（自动建目录） |
| GET | `/agent-chat/agents/{id}/sessions/{sid}` | 会话详情 + 历史消息 |
| POST | `/agent-chat/agents/{id}/sessions/{sid}/messages` | **发消息（SSE）** |
| POST | `/agent-chat/agents/{id}/sessions/{sid}/stop` | 停止生成 |
| DELETE | `/agent-chat/agents/{id}/sessions/{sid}/messages` | 清空记录（保留会话） |
| DELETE | `/agent-chat/agents/{id}/sessions/{sid}` | 删除会话（软删除 + 清目录） |

发消息只接受两个字段：`content` 与可选的 `model`。
**其余一切（权限、技能、工具）都由服务端按 Agent 配置决定，不接受客户端指定。**

## 八、鉴权（这是本次最需要盯住的部分）

### 8.1 三层判断，全部 fail-closed

1. **能不能打开**：`AgentAccessService#requireUsable` = 已发布 **且** 有授权
   （创建者例外：可预览自己的草稿）。任一不符 → **404**（不是 403，403 会泄漏存在性）。
2. **会话是不是我的**：`requireSession` 同时校验 `agent_id` 与 `user_id`。
   只判 user_id → 同一 Agent 发布给多人时 A 能读 B 的对话；只判 agent_id → 界面会串。
3. **权限能用到多大**：`min(agent.permission, user.permission)`，非法值一律「禁止」。

`userId == null`（没有登录身份）在本模块一律 **401**，
**不**退化成 `Ownership` 那套「null = 不过滤」——那是给内部无身份链路的语义，
用在面向登录用户的访问控制上就是越权。

### 8.2 老接口必须显式关掉（实测发现的真实漏洞）

Agent 会话与普通会话共用 `chat_session` 表，而管理模式接口只校验 `user_id`。
端到端实测时按这条路径真的把一轮对话跑起来了：

```
1. 使用者用自己的身份，通过 Agent 页建一个会话（他确实是 user_id 本人）
2. 拿这个 id 调 POST /sessions/{id}/messages（管理模式接口）
3. 归属校验通过，SSE 开始出事件
```

第 3 步走的是**不认 Agent 上下文**的链路：不注入 Agent 提示、不按技能白名单过滤、
不与权限上限取 min。等于用一个普通对话把 Agent 的全部边界绕开。

**修复**：`MessageController` 与 `SessionController` 的**写操作**统一换成
`requireManageableSession`（在归属之外额外要求 `agent_id == null`）：

| 入口 | 修复前 | 修复后 |
| --- | --- | --- |
| 老接口发消息 / 续播 / 停止 / 补充 / 审批 | 可用（**绕过**） | 404 |
| 老接口改权限 / 重命名 / 改绑目录 / 转正 / 删除 | 可用 | 404 |
| 老接口恢复 / 彻底删除 | 可用 | 404 |
| 只读（消息列表、分页、审计） | 可用 | **仍可用**（读历史无害，且列表已按 agent_id 过滤） |

教训：**同一条数据有第二条写入路径时，那条路径必须被显式关掉**，
不能指望「前端不会那么调」。界面上完全看不出来，只有构造请求才暴露。

### 8.3 机械保障

- 新 controller 已加入 `AuthOwnershipCoverageTest` 的扫描清单
  （「按 id 操作的接口必须接收登录身份」这条规则会机械检查整类文件）；
- `AgentAccessTest`（18 例）覆盖状态/授权/会话归属/权限 min 的正反用例；
- `AgentSessionBypassTest` 锁住「`agent_id` 是区分两套界面的依据」这一事实；
- `AgentChatInjectionTest`（12 例）断言提示与技能的注入内容与顺序、
  以及目录删除的越界防护（含 `..` 形态与哨兵目录）。

## 九、前端

`/agent` 是**整页独立入口**（与 `/editor` 同一模式，见 `frontend/src/main.js`），
不复用管理模式的任何布局：

```
frontend/src/agent/
  AgentApp.vue      外壳：登录守卫 + 左侧栏 + 对话区 + 输入区
  AgentSidebar.vue  简化侧栏：Agent 列表 / 会话列表 / 主题 / 用户菜单
  api.js            Agent 页专用接口（刻意不含「选目录」等管理模式能力）
```

**复用**的部分只有纯展示与纯协议：`MessageItem.vue`、`utils/markdown.js`、
SSE 解析（`api.js` 里同构实现了一份，因为路径与事件语义不同）。

页面能力：新建对话（自动建目录）/ 选模型 / 会话内搜索 / 主题切换 / 清空记录 / 删除会话。
**没有**：选工作目录、@ 引用文件、压缩上下文、转正、回收站、设置弹窗、项目群、后台入口。

## 十、部署注意（漏了会「本地正常、上线卡顿」）

nginx 必须为 Agent 的 SSE 路径单独放行，否则 `proxy_buffering` 会把
几十字节一帧的事件攒批，表现为「憋一会儿、哗地出一大段」：

```nginx
location ~ ^/api/v1/agent-chat/agents/[^/]+/sessions/[^/]+/messages$ {
    proxy_buffering off;
    proxy_cache     off;
    gzip off;
    proxy_read_timeout 3600s;
}
```

已写入 `docker/nginx/default.conf.template`。
**本地 vue dev 走 vite 代理（不过 nginx），所以这个问题在本地复现不出来。**

## 十一、数据库迁移

- 全新部署：直接跑 `backend/doc/schema.sql`（已含 `agent` / `agent_grant` 与
  `chat_session.agent_id`）；
- 已有库升级：跑 `backend/doc/migration-agent-platform.sql`（幂等，用
  `information_schema` 判断后再 `ALTER`，重复执行不报错）。

## 十二、已知限制

1. **文件系统级别未做隔离**：与 `docs/design/user-isolation/` 的结论一致——
   项目支持命令执行，目录级 ACL 在「能执行任意代码」的前提下不构成边界。
   Agent 的权限上限约束的是**模型能用哪些工具**，不是「它能读到磁盘上哪些文件」。
2. **删除 Agent 不清历史会话**：那些对话是使用者自己的内容。
   删掉 Agent 后它们打不开（404），但记录还在库里。想只停服务请用「下架」。
3. **Agent 页不提供回收站**：删除即软删除（后台可找回），但页面本身没有恢复入口——
   这是「简化」的一部分，恢复入口在管理后台。