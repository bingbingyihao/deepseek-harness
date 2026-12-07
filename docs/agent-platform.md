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

## 二之二、两条创建路径（这是与「只有管理员能建」的关键差别）

| 动作 | 谁能做 | 入口 | 结果状态 |
| --- | --- | --- | --- |
| **从自己的会话转出** | 任何登录用户 | 会话页顶栏「转为 Agent」按钮 | `draft`（只有自己能用） |
| **空白表单新建** | 管理员 | 后台「Agent」页 | `draft` |
| **编辑能力边界** | 作者本人 / 管理员 | 用户端 `PATCH /my-agents/{id}`、后台编辑弹窗 | 不变 |
| **发布 + 授权给他人** | **仅管理员** | 后台「发布授权」弹窗 | `published` |
| **下架 / 退回草稿 / 收回授权** | **仅管理员** | 后台表格操作 | `archived` / `draft` |

为什么这样切：

- **创建/编辑**只影响自己（`user_id` 由服务端按登录态写入，改不成别人的），
  风险局限于作者本人的使用体验；
- **发布**是跨用户授权——把某个 Agent 的使用权交给别人。若放开给普通用户，
  任何人都能造一个「全部允许 + 全套技能」的 Agent 授权给自己或同伙，
  等于绕过整个权限体系。

代码上这条边界靠**「用户侧控制器里没有那些方法」**保证
（`MyAgentController` 刻意不提供 publish / archive / grant / revoke），
而不是靠「方法内部再判断一次是不是 admin」——后者容易在加方法时漏掉。

### 从会话转出时抽哪些字段

| 字段 | 来源 | 理由 |
| --- | --- | --- |
| `name` | 用户入参 → 会话标题 → 「我的 Agent」 | 标题通常就是「这个 Agent 干什么」 |
| `defaultModel` | 会话当前生效的模型 | 换模型后效果会变，固化当时的值更可信 |
| `permission` | 会话级覆盖，无则取全局默认 | 反映「这条会话实际被允许做到什么」 |
| `systemPrompt` | **不抽** | 会话里没有这个字段；历史提问不是提示词 |
| `skillIds` | **不抽** | 会话不记录当时启用了哪些技能；乱猜会带上不属于它的指令 |

留空的两项由作者在编辑页自己填。「猜一个看起来合理的值」比「留空让人明确知道要填」糟糕得多。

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
| `draft` | **可对话**（预览 = 自用） | 打不开（404） | 可继续对话 |
| `published` | 可对话 | 可对话 | 可继续对话 |
| `archived` | 可对话（视为自用） | 打不开（404） | 被授权者只读（409）；创建者仍可继续 |

草稿态为什么对创建者「可对话」而不是「只读预览」：用户从自己的会话转出 Agent 之后，
下一步一定是**先自己用用看**。若草稿不能对话，他就必须等管理员发布才能验证效果，
而「发布」是跨用户授权动作，与「作者自用」无关——两件事被绑在一起是设计错误。
实现见 `AgentChatService#prepareSend` 与 `#getSession` 里的
`!agent.isPublished() && !accessService.isOwner(...)` 判定。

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

## 六、工作目录与 Agent 知识库

### 6.1 目录结构

每个 Agent 有自己的**主目录**，会话目录落在主目录之下：

```
{harness.agent-session-dir 或 {data-dir}/agent_workspaces}/
  └── agent-{agentId}/                  ← Agent 主目录 = 它的「知识库」
        ├── README.md                    ← 首次创建时自动生成
        ├── 规范.md / 模板 / 脚本 …      ← 作者手工放的知识文件
        ├── {会话uuid-1}/                ← 会话沙箱（工具可写）
        └── {会话uuid-2}/
```

### 6.2 为什么要有主目录

上一版把所有会话目录平铺在父目录下，结果每个 Agent 都**没有自己的东西**：
会话里模型不知道这个 Agent 是干什么的、手头有哪些资料与脚本，
只能靠 `systemPrompt` 里那几句话——这样的 Agent 与「换了个提示词的普通对话」
没有区别。主目录就是解决这件事的。

### 6.3 知识库如何被模型看到

开启会话时，主目录的内容会**注入为一条 system 消息**（`ChatStreamService#injectAgentKnowledge`）：

- 文件清单（名称 + 字节数）
- **每个文本文件的正文**（不是只列名字）

第二点是关键。只给清单的话，作者放了《规范.md》，模型只知道「有这么个文件」、
却读不到内容——而会话的工作目录是子目录，父目录不在工具沙箱内，
它连自己去读都做不到。所以必须把正文一并注入。

体积三重约束（这段内容每轮都进上下文，放任增长等于持续烧 token）：

| 约束 | 值 | 理由 |
| --- | --- | --- |
| 文件数 | 40 | 放几百个文件的目录不罕见 |
| 单文件 | 256 KB | 更大的多半是日志/数据，没有注入价值 |
| 总正文 | 6000 字符 | 超出后逐个文件按剩余预算截断 |

二进制文件（含 NUL 字节）跳过正文，只在清单里列名字——
硬读成字符串会得到一堆乱码塞进上下文。

### 6.4 为什么工具沙箱仍是会话子目录

同一 Agent 可能发布给多个使用者。若工具根目录设为共享的主目录，
A 的会话就能读到 B 会话产出的文件——那是跨用户数据泄漏。
因此：

- **主目录内容** → 以文本形式注入（只读、可控、可截断）
- **会话子目录** → 工具的可写沙箱

这样「能知道 Agent 是什么」与「会话之间互不可见」两者兼得。

### 6.5 删除时的清理边界

删除会话只清它的会话子目录；主目录里还有知识文件时**绝不动**（那是作者的东西）。
只有当主目录已经空了（作者没放任何东西）才顺手删掉，避免攒一堆空目录。

清理前校验「目录名是合法 UUID」且「路径在 Agent 主目录之内」——两条都满足才递归删除，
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

### 作者端（`/api/v1/my-agents/**`，只要求登录）

普通用户管理**自己创建的** Agent。**刻意不提供**任何发布/授权接口——那些只在 admin 前缀下。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/my-agents` | 我创建的（含草稿与已下架） |
| GET | `/my-agents/{id}` | 详情（非本人 → 404） |
| POST | `/my-agents` | 新建（草稿） |
| PATCH | `/my-agents/{id}` | 编辑能力边界 |
| DELETE | `/my-agents/{id}` | 删除（历史会话保留但打不开） |
| POST | `/my-agents/from-session/{sessionId}` | **从我的会话转出 Agent**（请求体只接受可选的 `name`） |
| GET | `/my-agents/skills` | 可挑选的技能（我的 + 平台内置） |

`from-session` 的三个校验（见 `AgentService#createFromSession`，12 例单测覆盖）：

1. 会话必须属于当前用户——否则 404（**不是** 403：403 等于承认「这条会话存在」，
   而创建时会用会话标题当名称，泄漏标题就等于泄漏用户问的第一句话）；
2. 会话不能本身是 Agent 会话（`agent_id != null` → 400，否则会套娃）；
3. 归属只由登录态决定，**不接受请求体里的 userId**。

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
  以及目录删除的越界防护（含 `..` 形态与哨兵目录）；
- `AgentCreateFromSessionTest`（12 例）覆盖「从会话转出 Agent」的越权与字段推导：
  别人的会话 → 404 且**不写库**、Agent 会话 → 400、未登录 → 401、
  权限/模型按会话与配置推导、读不到配置时回落只读。

## 九、前端

`/agent` 与 `/agent/{id}` 都是**整页独立入口**（与 `/editor` 同一模式，见
`frontend/src/main.js` 的 pathname 判断）。带 id 的形式用于从会话页「转为 Agent」后
直接落到刚创建的那个 Agent，刷新后也停在原处。

不复用管理模式的任何**状态机**（那边两千多行，与工作区/群聊/版本快照深度耦合），
但**复用纯展示组件与纯工具**：`MessageItem.vue`、`utils/markdown.js`、
`utils/theme.js`、`utils/message.js`。配色全部取 `styles/theme.css` 的 CSS 变量，
因此视觉上与管理模式是同一个产品，而不是另做一套皮肤——这是上一版返工的主要原因
（上一版从零手写 `.agent-*` 样式，看起来像另一个产品）。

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

### 9.1 三个页面之间的连接点

```
用户端会话页（老页面，一行未改的对话逻辑）
  ├── 顶栏「✨ 转为 Agent」 → POST /my-agents/from-session/{sid} → 生成草稿
  └── 左侧栏底部「Agent」入口 → 跳到 /agent
                │
                ▼
        /agent/{id}  Agent 对话页（新页面，简化：无工作区/无群聊/无回收站）
                │
                │ 管理员在后台发布后，被授权的人也在这里看到它
                ▼
        管理后台「Agent」页（嵌在现有 admin 侧栏，与用户/会话/Token 并列）
          ├── 编辑能力边界（权限上限 / 技能 / 工具 / 默认模型）
          └── 发布授权（勾选具体账号；覆盖 or 追加）
```

后台入口放在现有 admin 侧栏的 `NAV` 数组里（`admin/src/App.vue`），
与「用户管理 / 会话管理 / Token 消耗」并列——这是上一版缺的那个「连接点」：
上一版把 Agent 接口放在 `/admin/**` 下，但后台前端一行代码都没写，
doc 里只有一张接口表，用户视角完全找不到「在哪里创建 Agent」。

### 9.2 页面上**没有**什么（刻意删掉）

用户端 Agent 页刻意不提供：选工作目录、@ 引用文件、压缩上下文、转正、
回收站、设置弹窗、项目群、文件编辑器、版本快照、服务器绑定。

原因有两层：一是这些功能各自都带着一整套状态与弹窗，塞进来就会重演「两千行 App.vue」；
二是它们都是**绕过 Agent 能力上限的路径**——Agent 的权限上限由服务端按配置决定，
界面不该给出任何可能越界的操作入口。

工作目录因此改为**自动创建**：新建对话时服务端在
`{harness.agent-session-dir 或 {data-dir}/agent_workspaces}/{会话uuid}/` 下开独立目录，
用户不需要（也不能）选择路径。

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