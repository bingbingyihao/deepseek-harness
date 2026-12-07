# DeepSeek Harness API 文档 v1

Base URL：`/api/v1`（开发环境由 MSW 拦截，生产环境由网关/后端提供）

> **通用 Agent 平台的接口单独成篇**，见 [agent-platform.md](./agent-platform.md)：
> `/api/v1/admin/agents/**`（创建/发布/下架）与 `/api/v1/agent-chat/**`（对话）。
> 那份文档同时说明了「管理模式接口为什么不能操作 Agent 会话」这条鉴权约束。

## 通用约定

### 响应格式

所有非流式接口统一返回：

```json
{
  "code": 0,
  "message": "ok",
  "data": {}
}
```

- `code = 0` 表示成功；非 0 表示失败，`message` 为错误描述。
- `data` 字段随接口而定，缺省为 `null`。

### 数据模型

```ts
// 工作区：由会话按文件夹路径自动生成（同一路径复用），前端只读展示、不手工新增/编辑
interface Workspace {
  id: number
  name: string // 自动取路径末尾目录名
  path: string // 根目录（绝对路径），文件/命令类工具的执行范围
}

// 会话
interface Session {
  id: number
  uuid: string      // 会话唯一标识，地址栏路由用（/session/:uuid）
  title: string     // 空字符串表示未命名，首次对话后自动用首条消息命名
  permission: string | null // 会话级权限覆盖：自动（Ask）/只读/全部允许/禁止；null 表示跟随全局配置
  workspaceId: number | null // 所属工作区 id；新会话选择文件夹后由服务端绑定
  updatedAt: string // 时间字符串（yyyy-MM-dd HH:mm:ss，时区 Asia/Shanghai）
}

// 思考过程步骤
interface ReasoningStep {
  title: string
  detail: string
}

// 时间线分块（可选）：思考片段与工具卡按发生顺序穿插
// think 引用 steps[from, to) 区间；tool 引用 tools[i]（正文始终位于消息 content 末尾）
interface TimelineBlock {
  type: 'think' | 'tool'
  from?: number // think 时：steps 起始下标（含）
  to?: number // think 时：steps 结束下标（不含）
  i?: number // tool 时：tools 数组下标
}

// 工具调用
interface ToolCall {
  id: string          // 工具调用 id，前端按 id 合并 running → done 状态
  name: string        // 工具名：session_info / list_files / read_file / search_files / edit_file / write_file ...
  title: string
  status: 'running' | 'done'
  duration: string    // 展示用耗时（done 时有）
  detail: string      // 执行结果详情（Markdown/代码，done 时有）
  command?: string    // run_command：完整命令文本（Ask 批准前即存在，供「查看完整命令」弹窗展示）
  preview?: string    // 写类工具：改动预览（Ask 批准前即存在，供用户确认将要写入的内容）
  askId?: number      // status=ask 时：审批请求 id（调 tool-decisions 时回传）
}

// 会话统计
interface MessageStats {
  turns: number
  steps: number
  llmTime: string
  toolTime: string
  firstToken: string
  tokPerSec: string
  cacheHit: string     // 缓存命中率；模型未上报缓存字段时为 '—'（口径未知，不代表 0%）
  inputTokens: string
  outputTokens: string
}

// 消息
interface Message {
  id: string
  role: 'user' | 'assistant' | 'summary' // summary=上下文压缩点（承载压缩摘要，见「压缩上下文」）
  time: string       // HH:mm 展示用
  model?: string     // assistant 消息：使用的模型
  content: string
  reasoning?: {
    summary: string
    steps: ReasoningStep[]
    blocks?: TimelineBlock[] // 时间线穿插顺序（旧数据可能缺失，前端自动降级）
  }
  tools?: ToolCall[]
  stats?: MessageStats
  deliverables?: Array<{
    path: string
    type: 'modified' | 'created'
    note: string
  }> | null
}

// 上下文占用
interface ContextInfo {
  used: number // 已用 tokens
  total: number // 上下文窗口上限
}
```

---

## 工作区

> 交互说明：工作区**不手工新增/编辑**，由会话承载——新建会话先选择文件夹，
> 后端按绝对路径复用/自动创建工作区并绑定到会话；删除会话后若该工作区不再关联
> 任何会话，则一并删除工作区记录。前端仅作只读分组展示。

### 获取工作区列表

`GET /api/v1/workspaces`

响应 `data`：

```json
{
  "items": [
    { "id": 1, "name": "deepseek-harness-clone", "path": "D:/code/deepseek-harness-clone", "active": true }
  ]
}
```

### 目录浏览（文件夹选择器）

`GET /api/v1/workspaces/browse?path=`

浏览器无法读取本地文件夹绝对路径，由后端逐层列出目录供选择器导航。`path` 缺省或为空表示
文件系统根（根视图：Windows 为盘符列表，Unix 为 `/`）。响应 `data`：

根视图：

```json
{ "path": "", "parent": null, "dirs": [], "drives": ["C:\\", "D:\\"] }
```

目录（含盘符根，如 `D:/`）：

```json
{ "path": "D:/code", "parent": "D:/", "dirs": ["D:/code/deepseek-harness", "D:/code/agent-docs"], "drives": [] }
```

- `parent`：`null` 表示已位于根视图、无更上层（前端应禁用「上一级」）；盘符根（如 `C:\`）的
  `parent` 为空串，表示上一级是根视图；其余为上级目录绝对路径。
- `drives` 非空仅出现在根视图（Windows 盘符列表）。

---

## 会话

### 获取会话列表

`GET /api/v1/sessions?workspaceId=ws1`

| Query | 类型 | 说明 |
| --- | --- | --- |
| workspaceId | string | 可选，按工作区过滤，缺省返回全部 |

响应 `data`：`{ "items": Session[] }`

### 新建会话

`POST /api/v1/sessions`

请求体：

```json
{ "path": "D:/code/my-project" }
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| title | string | 可选，缺省/空表示未命名，发出首条消息后自动命名 |
| path | string | 可选，工作区文件夹绝对路径；传入时按路径复用/自动创建工作区并绑定 |

前端流程：新会话为空会话草稿，用户先在底部选择文件夹得到 `path`，发送首条消息时
用该 `path` 创建会话。响应 `data`：`Session`（含 `workspaceId`）。

### 为会话绑定工作区文件夹

`POST /api/v1/sessions/:id/workspace`

请求体：`{ "path": "D:/code/my-project" }`。用于旧数据（已存在但未绑定文件夹的会话）
补绑，行为同上（按路径复用/自动创建）。响应 `data`：`Session`。

### 获取会话详情

`GET /api/v1/sessions/:id`

响应 `data`：`Session`

### 按 uuid 获取会话详情

`GET /api/v1/sessions/by-uuid/:uuid`

用于地址栏深链（如刷新 `/session/:uuid` 时列表尚未加载）。响应 `data`：`Session`

### 重命名会话

`PATCH /api/v1/sessions/:id`

请求体：`{ "title": "新标题" }`，响应 `data`：`Session`

### 删除会话

`DELETE /api/v1/sessions/:id`

响应 `data`：`null`

> 工作区由会话承载：若删除后该会话所属工作区不再关联任何会话，服务端会一并删除该工作区记录。

---

## 消息

### 获取会话消息列表

`GET /api/v1/sessions/:id/messages`

响应 `data`：`{ "items": Message[] }`

### 查看会话是否正在生成

`GET /api/v1/sessions/:id/messages/current`

用于页面刷新/重连后判断「上一轮生成是否仍在后台继续」，响应 `data`：`{ "running": true }`。若为 `true`，前端应展示进行中提示并定期轮询该接口，待 `running=false` 后重新拉取消息列表（后台任务完成时会落库最终回复）。

### 发送消息（SSE 流式）

`POST /api/v1/sessions/:id/messages`

请求体：

```json
{ "content": "帮我优化构建速度" }
```

响应为 `text/event-stream`。服务端按顺序下发以下事件，前端按事件类型增量渲染：

| 事件 | data | 说明 |
| --- | --- | --- |
| `reasoning_start` | `{ "summary": "思考 4 步 · 1.2s" }` | 思考阶段开始，附摘要 |
| `reasoning_step` | `{ "index": 0, "title": "...", "detail": "..." }` | 思考步骤（逐个下发） |
| `reasoning_end` | `{}` | 思考阶段结束 |
| `tool` | `ToolCall` | 工具调用：先 `status=running`，执行结束再发同 `id` 的 `status=done`；前端按 id 合并 |
| `message_start` | `{}` | 正文开始 |
| `message_delta` | `{ "text": "..." }` | 正文增量片段（流式） |
| `notice` | `{ "message": "..." }` | 非致命提示（如输出达到长度上限被截断），本轮仍为成功 |
| `heartbeat` | `{ "ts": 1730000000000 }` | 心跳保活（约 15s 一次）：工具执行/模型长时间思考期间也保持连接活跃，前端无需处理 |
| `stats` | `MessageStats` | 会话统计 |
| `done` | `{ "messageId": "m123" }` | 全部结束 |
| `stopped` | `{ "messageId": "m123" }` | 被用户主动停止（已生成的部分内容会落库） |
| `error` | `{ "message": "..." }` | 出错终止（已生成的部分内容同样会落库，刷新可见） |

> 收尾保证：无论成功、被停止还是失败，服务端都会关闭 SSE 连接；失败时先落库已生成内容再下发 `error`。
> 因此前端若在**没有任何终止事件**的情况下发现流结束，即可判定为连接被中途掐断，
> 应调用 `/messages/current` 确认后台任务是否仍在执行，必要时用 `/messages/resume` 接续。
事件帧格式（SSE 标准）：

```
event: message_delta
data: {"text":"优化"}

```

> 说明：
> - 思考内容可能很长，后端按行聚合成 steps 下发；前端将其渲染为「可折叠 + 内部滚动」的连续文本，避免逐条堆叠。
> - 同一会话同一时刻只允许一个生成任务：若上一轮尚未结束（如页面刷新后旧任务仍在后台执行），再次发送会返回 409。
> - SSE 连接断开（页面关闭/刷新）不会中断后台生成；重新打开后可通过 `GET /messages/resume` 把正在生成的这一轮「接着展示」（见下），任务完成后最终内容照常落库。
> - **反向代理必须关闭响应缓冲**：nginx 默认 `proxy_buffering on`，会把上游响应攒满 4k/8k 才吐给客户端；
>   而 SSE 单帧仅几十字节，表现为正文「停一下、出一段」地卡顿（本地直连或 vite proxy 不复现）。
>   本服务已在 SSE 响应上设置 `X-Accel-Buffering: no`，并在 `bash/nginx_mod*.sh` 的 SSE location 内配置了
>   `proxy_buffering off` / `proxy_cache off` / `gzip off` 以及放大的 `proxy_read_timeout`。

### 续播正在后台生成的回合（SSE）

`GET /api/v1/sessions/:id/messages/resume`

当会话存在进行中的生成任务（如页面刷新前断开的回合仍在后台执行）时，该接口以 `text/event-stream` 返回：
先回放该回合自开始以来已产生的事件（thinking / tool / 正文增量…），再继续推送实时增量，
事件类型与「发送消息」完全一致，以 `done` / `stopped` / `error` 结束；
无进行中任务时立即空流结束（前端无需处理，直接以消息列表为准）。

前端读取完成后，可通过 `GET /api/v1/sessions/:id/messages` 再次拉取完整消息列表（mock 会在流结束后持久化本次对话）。

### 停止生成

`POST /api/v1/sessions/:id/messages/stop`

中断当前正在执行的生成任务：底层模型 HTTP 流会被关闭，SSE 连接随即结束；已生成的部分内容（正文/思考/工具卡片）由后台线程完成落库。无进行中的任务时返回成功（幂等）。响应 `data`：`null`。

---

### AI 解释命令

`POST /api/v1/sessions/:id/messages/explain-command`

请求体：`{ "command": "npm run build" }`。让当前生效模型解释该命令的作用 / 关键部分 / 风险 / 场景，
用于工具卡「查看完整命令」弹窗中的「AI 解释该命令」按钮。响应 `data`：解释文本（Markdown）。
只做解释、不执行命令、不落库、不加入会话上下文。

---

## 上下文

### 获取上下文占用

`GET /api/v1/sessions/:id/context`

响应 `data`：`ContextInfo`（如 `{ "used": 18.5, "total": 128 }`，单位 k tokens）

> `used` 只统计「当前上下文」：最近一次压缩点（`role=summary` 的消息）及其之后的内容。
> 已被压缩掉的原文仍保留在记录里（`GET /messages` 可见），但不再计入占用、也不发给模型。
>
> `used` 额外包含「正在生成、尚未落库」的正文/思考增量：生成过程中前端按约 1 秒的节流轮询该接口，
> 占用条即可随输出实时增长；该轮内容落库后增量立即清零，转为按库内消息统计（不重复计入）。

### 压缩上下文（手动触发）

`POST /api/v1/sessions/:id/context/compress`

把当前上下文里的对话（用户提问、助手回复、工具动作脉络）交给当前生效模型汇总成一条
**压缩摘要**，并以 `role=summary` 落库为新的「压缩点」：

- 之后发给模型的历史 = 一条系统提示（摘要正文）+ 压缩点之后的新消息，每轮的输入 token 明显更少；
- 原会话与全部历史消息保持不变，前端把该行展示为「上下文已压缩」卡片（可展开查看摘要）；
- **不限占用率**：只要上下文里还有对话内容，用户在任意占用率下都能触发（80% 只影响提示条，不限制该接口）；
- 会话正在生成（`GET /messages/current` 为 `true`）时返回 409；没有可压缩内容时返回 400。

响应 `data`：压缩后的 `ContextInfo`（前端据此立即刷新占用条）。摘要行的 `stats`：

| 字段 | 说明 |
| --- | --- |
| `messages` | 本次汇总的历史消息条数 |
| `beforeK` / `afterK` | 压缩前 / 压缩后的上下文占用（k tokens） |

---

## 配置

### 获取配置项与选项

`GET /api/v1/config`

响应 `data`：

```json
{
  "model": "deepseek-v4.1",
  "preset": "标准",
  "permission": "自动（Ask）",
  "thinking": "深度思考",
  "remotePolicy": "逐条确认",
  "options": {
    "models": ["deepseek-v4.1", "deepseek-r1", "deepseek-v3.2"],
    "presets": ["标准", "PTC", "极简", "创造"],
    "permissions": ["自动（Ask）", "只读", "全部允许", "禁止"],
    "thinking": ["快速", "标准", "深度思考"],
    "remotePolicies": ["逐条确认", "只读自动", "统一允许"]
  }
}
```

### 更新配置

`PATCH /api/v1/config`

请求体（可只传需要修改的字段）：

```json
{ "model": "deepseek-r1" }
```

响应 `data`：更新后的完整配置（结构同 GET）。

### 服务器命令执行策略（`remotePolicy`）

远程 ssh_* 工具的审批策略，**与会话权限（`permission`）相互独立**：
会话权限管「本地工具能不能用」，这一项管「打到生产服务器的命令要不要问用户一句」。
分开的理由很直接——本地改文件点的一次「允许」，不应该顺带把服务器写权限也放开。

| 取值 | 行为 |
| --- | --- |
| `逐条确认`（默认） | 每条远程命令都要 `allow / manual / deny` 三选一 |
| `只读自动` | `read` 级命令直接执行；`change` / `dangerous` 仍逐条确认 |
| `统一允许` | 除禁止规则命中外一律直接执行，不再询问 |

写入方式：`PATCH /api/v1/config` 传 `{ "remotePolicy": "只读自动" }`，非法值返回 400。

**三条不随策略放宽的硬约束**：

1. 命中禁止规则（`RemoteRisk.isBlocked`，如 `rm -rf /`、`mkfs`、`dd of=/dev/sda`）的命令
   **任何策略下都不由 agent 执行**，且在统一允许下也仍需让用户看到（可选择「我来执行」）。
2. 主机指纹校验照旧；未确认指纹的服务器依旧拒绝连接。
3. 风险等级由确定性规则从命令文本算出（不经模型），模型无法通过措辞「自证只读」。

存储：独立表 `remote_policy`（单行），不并入 `app_config`——后者是已存在的表，
给它加列会让未执行迁移的旧库在 SQL 层报错，而它正是对话顶栏的数据源。
表不存在时应用按最保守的 `逐条确认` 工作，该功能静默降级、不阻断既有功能。

前端入口：设置 → 服务器 → 命令执行策略；移动端还会把它显示在当前审批卡的说明里。

---

## 内置工具

服务端在对话请求中把当前会话权限允许的内置工具以 OpenAI `tools` 参数下发给模型，
模型可发起 `tool_calls`；执行完成后结果以 `role=tool` 回传并继续生成。工具调用会以
`tool` SSE 事件（running → done）实时展示，并随最终 assistant 消息持久化到 `tools` 字段。

| 工具 | 类别 | 说明 |
| --- | --- | --- |
| `session_info` | 信息 | 当前会话标题 / 轮次 / 上下文占用 |
| `todo_write` | 信息 | 维护当前会话的任务清单（多步任务的计划与进度，不落库） |
| `list_files` | 只读 | 列出工作区目录（可选递归） |
| `read_file` | 只读 | 读取文本文件，默认带行号；`offset`/`limit` 分页 |
| `search_files` | 只读 | 按关键字/正则搜索，返回 `路径:行号: 内容`，支持 `context`/`include`/`exclude` |
| `glob_files` | 只读 | 按文件名通配符查找（`**/*.java`），按修改时间倒序 |
| `file_info` | 只读 | 路径元信息（大小/时间/是否文本/总行数/换行符） |
| `git_status` | 只读 | 仓库状态（`git status --short --branch`） |
| `git_diff` | 只读 | 改动内容（可 `staged` / `base` / `path` 限定） |
| `git_log` | 只读 | 提交历史（`limit` / `path` 限定） |
| `security_scan` | 只读 | 代码安全检查（固定规则集静态扫描；`path` / `min_severity` / `rules` / `max_files`） |
| `git_commit_check` | 只读 | 提交前检查（状态 / 改动规模 / 冲突标记 / 调试代码 / 疑似密钥 + 建议提交信息；不执行 commit） |
| `builtin_workflow` | 信息 | 查询内置能力清单（`action=list`）或某能力的详细执行流程（`action=playbook&id=...`） |
| `memory_search` | 只读 | 检索已记录的全局记忆（`keyword` 可空=全部） |
| `memory_save` | 写操作 | 记录用户长期偏好到全局记忆（`items[{content, category}]`，单次 ≤3 条，走 Ask 审批） |
| `unit_test` | 写操作 | 执行单元测试（自动识别技术栈，可用 `command` 覆盖；`path` / `timeout_seconds`） |
| `functional_test` | 写操作 | 执行功能测试（`commands` 多条顺序执行，或 `command`；也可自动识别兜底） |
| `edit_file` | 写操作 | 字符串替换（`old_text` 需唯一） |
| `edit_lines` | 写操作 | 按行号编辑（1-based 闭区间；replace / delete / insert_before / insert_after） |
| `write_file` | 写操作 | 创建 / 覆盖 / 追加文件（`append=true` 分段追加；默认 `overwrite=false`） |
| `apply_patch` | 写操作 | 一次提交多处编辑，全有或全无 |
| `move_path` | 写操作 | 移动 / 重命名文件或目录 |
| `delete_path` | 写操作 | 删除文件或目录（非空目录需 `recursive=true`） |
| `create_directory` | 写操作 | 创建目录（多级，幂等） |
| `run_command` | 写操作 | 工作区目录内执行 shell 命令（默认 30s 超时） |
| `process_status` / `process_stop` | 写操作 | 查看 / 停止后台常驻进程 |

权限（`session.permission` 覆盖存在时优先，否则取 `config.permission`）→ 工具类别：
`禁止`/未知值 不下发任何工具；`只读` 仅下发信息 + 只读类；`全部允许` 与 `自动（Ask）`
下发全部。`自动（Ask）` 下写类工具执行前会发出 `tool` 事件（status=`ask`，含 `askId`），
由用户调 `POST /api/v1/sessions/{sessionId}/messages/tool-decisions` 批准/拒绝；等待超时或拒绝时
工具不执行并以 `denied` 状态回填，模型会收到对应拒绝说明。

> **审批预览**：写类工具的 `ask` 事件额外携带 `preview` 字段（写什么/改哪几行的简版 diff），
> 由各工具以只读方式生成（`Tool.preview`），用户可在批准前看清将发生的改动；
> 生成失败或该工具未实现时该字段缺省，不影响审批流程。
文件/命令类工具的根目录取当前会话所属工作区的 `path`；未绑定路径时文件操作会返回错误。

### 大内容与落库可靠性

对话历史落在 MySQL 的 `chat_message` 表里，其中 `content` / `reasoning` / `tools` /
`tool_calls` / `stats` / `deliverables` 都是长文本列。历史上的一个真实故障是：
模型用 `write_file` 写大文件时，工具参数（含整份文件内容）与工具结果会原样进入这些列，
越过 `TEXT`(64KB) 上限让整条 `insert` 失败，异常又顺着工具调用循环冒泡，
导致**整轮对话中断**——用户看到的就是「工具调用到一半莫名中断」。

现在有三层防护：

1. **提示模型分段写**：系统提示要求单次 `write_file` 的 `content` 控制在约 32KB 以内，
   超出部分用 `write_file(append=true)` 逐段追加；读取大文件用 `read_file` 的 `offset`/`limit` 分批读。
2. **落库前按列容量截断**：`MessageColumnLimits` 启动后从 `information_schema` 读出各列真实类型，
   按类型换算字节上限（`TEXT`=64KB、`MEDIUMTEXT`=16MB，并留安全余量），
   落库前统一截断。旧库未迁移也能安全运行，不再因超长而整条失败。
   注意判定按 **UTF-8 字节**而非字符数（中文 1 字 = 3 字节，按字符判断会漏判 3 倍）。
3. **落库失败不再中断本轮**：瞬时故障（死锁 / 锁等待超时 / 连接重置）自动退避重试；
   确定性故障（字段超长等）重试无意义，改为**降级 + 提示**：跳过该条过程记录、
   照常执行工具与回传结果，并通过 `notice` 事件告知用户，本轮仍以 `done` 正常收尾。
   工具结果过长时在源头截断并附上「改用分段方式」的引导，让模型自行换一种操作方式重试。

> 历史库建议执行 `backend/doc/schema.sql` 末尾的迁移语句，把 `tool_calls` / `stats` /
> `deliverables` 从 `TEXT` 升级为 `MEDIUMTEXT`（幂等）。不执行也能工作，只是长内容会被截断存储。

### 内置工程能力（安全检查 / 测试 / 提交检查 / 优化 / 修复）

能力清单、触发时机与执行要点集中定义在 `BuiltinWorkflows`，摘要随系统提示注入对话
（`MessageService.BUILTIN_PROMPT`）。设计要点：

- **按需触发**：默认不主动执行；用户明确要求时执行；编程任务中由模型按「能显著降低交付风险」自行判断时机。
- **两类承载**：能用固定命令/规则确定完成的做成专用工具（结论可复现）；需要判断与迭代的做成
  **流程指导（playbook）**，由模型按清单复用已有工具执行，不引入新的执行面。
- **细节不常驻**：系统提示只讲「有什么、什么时候用」，详细步骤由 `builtin_workflow` 按需加载。

| 能力代号 | 承载工具 |
| --- | --- |
| `security_check` | `security_scan` |
| `unit_test` | `unit_test` |
| `functional_test` | `functional_test` |
| `commit_check` | `git_commit_check` |
| `code_optimize` / `security_fix` / `code_review` / `bug_fix` / `dependency_check` / `perf_check` | 无专用工具，走 playbook |

`security_scan` 参数：

```json
{ "path": "backend/src/main/java", "min_severity": "medium", "rules": ["SEC001", "SEC003"], "max_files": 2000 }
```

- `path`：限定扫描目录（相对工作区根）；缺省全工作区。
- `min_severity`：`high` / `medium`（默认）/ `low`；低危噪音较多，仅在要求全面排查时使用。
- `rules`：只跑指定规则编号（`SEC001`~`SEC020`），缺省全部。
- `max_files`：扫描文件数上限（默认 2000，超出会提示缩小范围）。

输出为「文件:行号 + 规则编号 + 问题 + 片段 + 修复建议」，按级别分组，并显式标注
**规则命中 ≠ 确认漏洞**（需模型结合上下文判断）。文档类文件（`*.md`/`*.txt` 等）与
`.git`/`node_modules`/`target` 等噪音目录自动跳过。

`git_commit_check` 参数：`{ "path": "backend", "staged": false }`。
输出「仓库状态 → 改动规模 → 逐项检查（冲突标记 / 疑似密钥 / 调试代码）→ 结论 → 建议的提交信息」；
命中冲突标记或疑似密钥时结论为「不建议现在提交」。**该工具只读，不会执行 `git commit` / `git push`**，
提交信息仅作建议，由用户确认后执行。

`unit_test` / `functional_test` 参数：

```json
{ "commands": ["curl -s http://localhost:8080/api/v1/config", "npm run e2e"], "path": ".", "timeout_seconds": 300 }
```

- 不传命令时按项目类型自动识别（Maven / Gradle / npm / pnpm / yarn / pytest / go / cargo / dotnet）；
  识别不到或该类型没有通用功能测试命令时**明确报错**并提示用 `command` 指定，不会硬跑一条必然失败的命令。
- `commands` 最多 10 条，顺序执行且某条失败不中断后续（便于一次跑完整个验证清单）；
  `command` 支持用换行分隔多条。
- 超时默认 300s、上限 1800s；越界路径同样被拒绝。

> 权限：`security_scan` / `git_commit_check` / `builtin_workflow` 为只读（`只读` 权限可用）；
> `unit_test` / `functional_test` 为写类，`自动（Ask）` 下需用户批准。

---

## 扩展接口（版本迭代补充）

> 以下接口为 v0.1 之后迭代新增（会话权限、清空、文件编辑器、设置中心、附件），
> 仍在 `/api/v1` 下、统一 `{ code, message, data }` 包装，鉴权规则同前（需要
> `X-Harness-Token` 的环境请携带令牌）。

### 设置会话级权限

`PATCH /api/v1/sessions/{id}/permission`

```json
{ "permission": "自动（Ask）" }
```

`permission` 仅允许：`自动（Ask）` / `只读` / `全部允许` / `禁止`；传空字符串表示清除
覆盖、回退到全局 `config.permission`。响应 `data` 为更新后的会话对象。

### 清空会话消息

`DELETE /api/v1/sessions/{sessionId}/messages`

删除该会话全部消息（保留会话与工作区）；若正在后台生成会先中断并等待收尾。

### 会话上下文占用

`GET /api/v1/sessions/{sessionId}/context`

响应 `data`：`{ used: 12.3, total: 128 }`（单位 k tokens；`total` 取当前生效模型的
`context_window`，未配置默认 128）。`used` 含生成中尚未落库的实时增量（见「上下文」章节）。

### 压缩上下文（手动触发）

`POST /api/v1/sessions/{sessionId}/context/compress`

把当前上下文汇总成一条摘要并落库为新的压缩点（`role=summary`），之后模型只携带该摘要与
压缩点之后的新消息；**不限占用率**，用户可随时手动触发（详见「上下文」章节）。
响应 `data`：压缩后的 `ContextInfo`。

### 文件编辑器（本地文件夹只读/编辑，受本地访问边界约束）

> 说明：这些接口面向「用户主动打开某文件夹进行编辑」的场景，`root` 必须为本地存在的
> 目录绝对路径；后端会拒绝 `../` 越界与符号链接逃逸。
>
> **边界说明**：`root` 由客户端指定，默认不限定在会话工作区内——服务端无法从请求本身
> 判断「用户是否亲手选择了该目录」，因此该能力的安全边界由本地访问控制链承担
> （令牌 + Host/Origin 白名单 + 默认仅回环监听）。如需把编辑器收敛到固定目录
> （例如仅允许项目目录），配置 `harness.file-roots`，配置后 root 必须位于其中某个目录之内。

- `GET /api/v1/files/list?root=&dir=` —— 列出目录直接子项
- `GET /api/v1/files/content?root=&path=` —— 读取文本文件（UTF-8，二进制拒绝）
- `GET /api/v1/files/preview?root=&path=` —— 图片只读预览（扩展名白名单）
- `GET /api/v1/files/export?root=&dir=&excludeNoise=` —— 导出工作区目录为 ZIP 下载（见下）
- `PUT /api/v1/files/content` —— 保存文本 `{ root, path, content }`
- `POST /api/v1/files/upload` —— multipart 上传：`root`、`files`、`paths`(可选 JSON 数组)、
  `overwrite`(可选)

### 导出工作区为 ZIP

`GET /api/v1/files/export?root=D:/code/my-project&dir=&excludeNoise=true`

把工作区（或其中某个子目录）打包为 ZIP 直接下载，便于用户在浏览器端拿到自己的工作成果。

| Query | 类型 | 说明 |
| --- | --- | --- |
| root | string | 必填，工作区根目录绝对路径 |
| dir | string | 可选，要导出的子目录（相对或绝对）；缺省导出整个 root |
| excludeNoise | boolean | 可选，默认 `true`：排除 `.git` / `node_modules` / `target` / `dist` / `build` 等构建产物与依赖目录 |

响应为 **ZIP 字节流**（非 `{ code, message, data }` 包装）：

```
Content-Type: application/zip
Content-Disposition: attachment; filename="my-project.zip"; filename*=UTF-8''my-project.zip
X-Export-Files: 128
X-Export-Bytes: 2941337
```

- 压缩包内以「源目录名」为顶层目录（如 `my-project/src/...`），空目录也会写入，解压后目录结构完整；
- **只读**：不会修改工作区内容；边界校验与其余文件接口一致（必须位于 root 之内，防 `../` 越界与符号链接逃逸）；
- 不跟随符号链接（避免把工作区之外的内容打进包里）；压缩包内条目名会清洗，避免用户在本地解压时被 `../` 写到目标目录之外；
- 打包前先扫描并校验上限（20000 个文件 / 未压缩 1GB），超限返回 400 且**不会**产生半截的坏包；
- 个别文件读取失败（被其他程序占用/权限不足）时跳过该文件并在服务端日志中记录，不影响整包导出。

前端交互：顶栏「导出工作区」按钮（未绑定工作区时置灰）或侧栏工作区分组头右侧的导出图标 →
弹窗中选择范围与是否排除构建产物 → 点击「导出 ZIP」由浏览器接管下载与进度显示。

### 对话版本管理（每轮对话后的文件变更快照）

这组接口**全部只读**：快照的创建（`git init` / `git commit`）只由后端在对话轮次边界自行触发，
接口层不提供「提交 / 回滚 / 改文件」的入口，避免把「看历史」顺手做成「能改用户项目」。

#### 快照是怎么产生的

- 一轮对话**开始**时（`ChatStreamService` 开局、拿到工作区路径之后）：若该工作区的版本仓库还不存在，
  执行一次 `git init`；若仓库为空，先打一次**基线快照**（对话前长什么样）；
- 一轮对话**结束**时（正常完成 / 用户中断 / 模型报错，统一在收尾 `finally` 里）：
  工作区有变更就提交一次**对话快照**，标题形如 `对话快照 #12 · 修复登录接口`；
  没有变更则不产生空提交。

**仓库位置**：`{harness.version-control.dir}/{目录名}-{路径哈希}/.git`，采用
`git --git-dir=<仓库> --work-tree=<工作区>` 的分离写法，**工作区里不会多出 `.git`**，
用户自己的 git 仓库也不受影响（依赖与构建产物通过仓库内的 `info/exclude` 排除）。

**失败不传染**：没装 git、目录不可写、变更文件数/单文件体积超限等情况只记一条 warn 日志并跳过本次快照，
绝不抛出到对话链路。开关：`harness.version-control.enabled`（默认 `true`）。

#### 获取状态

`GET /api/v1/version/status?workspacePath=D:/code/my-project`

```json
{
  "enabled": true,
  "gitInstalled": true,
  "installed": true,
  "repoPath": "C:/Users/me/.deepseek-harness/version-control/my-project-3f2a1c9d8b7e6a50",
  "commitCount": 12,
  "dirtyFiles": 0,
  "latest": { "hash": "...", "shortHash": "a1b2c3d", "time": "2026-01-02 10:30:00", "subject": "对话快照 #12 · 修复登录接口", "baseline": false, "sessionId": "12" }
}
```

| 字段 | 说明 |
| --- | --- |
| `enabled` | 配置开关是否开启 |
| `gitInstalled` | 本机是否检测到可用 git（未安装时前端提示先安装 git） |
| `installed` | 该工作区是否已有快照仓库（**该接口不会创建仓库**） |
| `dirtyFiles` | 尚未进入快照的改动文件数（用户手动改过、或上一轮异常未提交） |
| `repoBytes` | 版本仓库（`.git` 目录）当前占用字节数，前端显示为「12.3 MB」并提供清理入口 |

> `repoBytes` 存在的意义：排除规则只对**之后新加入**的文件生效，历史遗留的依赖/构建产物
> 只能靠 `gc` 回收。把体积摆出来，用户才能判断「是否需要清理一次」。

#### 快照列表

`GET /api/v1/version/commits?workspacePath=D:/code/my-project&limit=50`

```json
{ "workspacePath": "D:/code/my-project", "count": 2, "commits": [ { "hash": "...", "shortHash": "a1b2c3d", "time": "...", "subject": "...", "message": "...", "baseline": false, "sessionId": "12" } ] }
```

新的在前；`limit` 缺省（0）取配置默认值，且不超过 `harness.version-control.max-commits`（默认 200）。

每条快照还带两个「完整性」字段：

| 字段 | 说明 |
| --- | --- |
| `fileCount` | 本次快照实际记录的文件数（取自提交尾注 `Files:`） |
| `skipped` | 因**超大**或**变更过多降级**而未记录的文件数；`null`/缺省表示未跳过 |

`skipped > 0` 时前端会在聊天区明确提示「另有 N 个文件未记录」——
否则用户会以为本轮真的只改了这么多，而实际差异被略过了。

#### 超大文件与超限降级（行为说明）

| 情况 | 行为 |
| --- | --- |
| 单个文件超过 `max-file-bytes`（默认 5MB） | **只剔除该文件**，其余照常提交，计入 `skipped` |
| 变更文件数超过 `max-files`（默认 2000） | **降级**：按「源码 > 配置 > 其他 > 二进制」排序，只保留前 `max-files` 个，其余计入 `skipped` 并记 warn 日志 |
| 同上但 `degrade-on-max-files=false` | 沿用旧行为：撤销暂存、放弃本次快照 |

降级而不是放弃的理由：放弃会让这一轮在版本历史里彻底消失，用户完全看不到改动；
降级至少留下了最有价值的那部分，并明确告知还有多少没记录。

#### 单个快照的变更文件

`GET /api/v1/version/commit?workspacePath=D:/code/my-project&hash=<提交哈希>`

```json
{
  "hash": "a1b2c3d...",
  "fileCount": 2,
  "files": [
    { "path": "src/LoginService.java", "oldPath": null, "status": "M", "additions": 3, "deletions": 1, "binary": false },
    { "path": "src/LoginResponse.java", "oldPath": null, "status": "A", "additions": 12, "deletions": 0, "binary": false }
  ]
}
```

`status`：`A` 新增 / `M` 修改 / `D` 删除 / `R` 重命名 / `C` 复制。

#### 单个文件的「前后全文」

`GET /api/v1/version/file-diff?workspacePath=D:/code/my-project&hash=<提交哈希>&path=src/LoginService.java`

```json
{
  "path": "src/LoginService.java",
  "status": "M",
  "before": "class LoginService {\n  ...\n}\n",
  "after": "class LoginService {\n  ...\n}\n",
  "beforeEmpty": false,
  "afterEmpty": false,
  "binary": false,
  "truncated": false,
  "limit": 400000
}
```

- 返回的是**整份文件的全文**（父提交 vs 本提交），由前端 diff 组件自行对齐展示，
  而不是后端拼好的 unified diff —— 大段移动、多处小改的可读性更好；
- 新增文件 `beforeEmpty=true`（`before` 为空串），删除文件 `afterEmpty=true`；
- `binary=true` 时前后内容为空串（二进制不做文本对比）；
- 超过 `harness.version-control.max-diff-chars`（默认 40 万字符）时截断并置 `truncated=true`。

**参数校验**：`hash` 只接受 4~64 位十六进制（避免被拼成其他 git 参数）；
`path` 必须是相对工作区的路径，拒绝绝对路径与任何 `..` 段。

#### 某个会话的快照（聊天区域的「本轮改动」提示）

`GET /api/v1/version/session-commits?workspacePath=D:/code/my-project&sessionId=12`

```json
{
  "workspacePath": "D:/code/my-project",
  "sessionId": 12,
  "count": 1,
  "commits": [
    {
      "hash": "a1b2c3d...",
      "shortHash": "a1b2c3d",
      "time": "2026-01-02 10:30:00",
      "subject": "对话快照 #12 · 修复登录接口",
      "baseline": false,
      "sessionId": "12",
      "messageId": 4321,
      "fileCount": 2
    }
  ]
}
```

- **已排除基线快照**：基线代表「对话前长什么样」，不属于任何一轮的产出；
- `messageId` 是本轮落库的助手消息 id（快照提交时写进提交尾注 `Message-Id:`），
  前端据此把「本轮改动了 N 个文件」精确挂到产生改动的那条回复气泡下；
- `fileCount` 来自提交尾注 `Files: N`，因此**一次请求就能拿到所有轮的变更规模**，
  不必为每条快照再查一次文件清单；
- 该接口只读且**不会初始化仓库**：仓库不存在时返回空列表，前端据此不展示任何提示。

#### 与指定版本对比（`base` 参数）

`/version/commit` 与 `/version/file-diff` 都接受可选的 `base` 参数：

| `base` 取值 | 含义 |
| --- | --- |
| 缺省 | 与该快照的**父提交**对比 = 这一轮改了什么 |
| 另一条快照的哈希 | 与任意历史版本对比 = 这两次之间总共改了什么 |
| `worktree` | 与**磁盘上的当前工作区**对比 = 快照之后又被改了什么（含手工改动） |

`base` 与 `hash` 一样按白名单校验（只接受十六进制或 `worktree`），因为它同样会被拼进 `git diff` 参数。

前端交互：

- 顶栏「版本历史」按钮（未绑定工作区时置灰）/ 移动端「更多」抽屉同名入口 →
  弹窗左侧按天分组列出快照（标注「本会话」与文件数），右侧列出该快照的变更文件，
  选中文件后用 [v-code-diff](https://github.com/Shimada666/v-code-diff) 的 `CodeDiff` 组件
  **以整份文件前后对比**的方式展示（GitHub 风格明/暗主题、改动统计、上一处/下一处跳转，
  可切换「并排 / 单列」与「是否折叠未改动的行」）；
- 弹窗顶部可在「上一版本 / 指定版本 / 当前工作区」之间切换对比口径，用于在**任意指定版本上再看差异**；
- 聊天区域里，每轮回复下方会显示一条轻量提示「本轮改动 N 个文件 +x -y」，
  点开可就地展开文件清单；点某个文件则直接打开版本历史并定位到该轮的该文件。

> 实现注意：v-code-diff 内置的 highlight.js 只注册了 9 种语言
> （xml/javascript/json/yaml/plaintext/python/java/bash/sql），传入未注册的语言它会**抛异常**
> 并让整个弹窗白屏。因此前端做了「后缀 → 语言」的白名单映射，未知后缀一律退回 `plaintext`。
#### 回收仓库空间

`POST /api/v1/version/gc?workspacePath=D:/code/my-project`

```json
{ "beforeBytes": 52428800, "afterBytes": 1048576, "freedBytes": 51380224, "commitCount": 12 }
```

这是本组接口里**唯一有副作用**的一个：

- 执行 `git reflog expire --expire=now --all` + `git gc --prune=now`，回收**不再被任何快照引用**的对象；
- **不删除任何快照**，不触碰工作区，也不影响用户项目自己的 git 仓库；
- 被回收的中间对象无法再找回（git gc 的固有行为），因此必须用户显式点击，绝不自动执行；
- 已被快照引用的对象**不会**被回收（`freedBytes` 可能为 0），这是正确行为而非 bug；
- 仓库正在提交快照时返回 409，稍后重试即可。

#### 依赖目录排除规则（`harness.version-control.excludes`）

写入仓库的 `info/exclude`（不是工作区的 `.gitignore`，因此不会往用户项目里多出文件）。
git 的 exclude 与 `.gitignore` 同规则：不含斜杠的名字匹配**任意层级**，
所以 `node_modules/` 对 `frontend/node_modules` 同样生效。

默认已覆盖各语言常见目录：`node_modules/`、`bower_components/`、`.pnpm-store/`、
`.yarn/cache/`、`target/`、`.gradle/`、`.m2/`、`bin/`、`obj/`、`__pycache__/`、`.venv/`、
`venv/`、`.tox/`、`.mypy_cache/`、`.ruff_cache/`、`.pytest_cache/`、`htmlcov/`、`coverage/`、
`vendor/`、`_build/`、`deps/`、`elm-stuff/`、`.bundle/`、`Pods/`、`DerivedData/`、
`.terraform/`、`dist/`、`build/`、`out/`、`.next/`、`.nuxt/`、`.svelte-kit/`、`.angular/`、
`.turbo/`、`.parcel-cache/`、`.cache/`、`.idea/`、`.vscode/`、`.history/`、`logs/`、`tmp/`、
`*.log`、`*.class`、`*.egg-info/`、`.DS_Store`、`Thumbs.db` 等。

**两个容易误解的点**：

1. **被排除的文件不计入 `max-files`**。它们根本不进暂存区，因此不会把「变更文件数」顶爆；
2. **规则收紧后会自动停止跟踪历史遗留文件**。每次快照前会执行
   `git ls-files --cached --ignored --exclude-standard`，把「已被跟踪但命中排除规则」的文件
   `rm --cached` 摘出索引（**只改索引，不删磁盘文件**）。这些「伪删除」不会出现在
   「本轮改了什么」里，但会记录在提交尾注 `Untracked:` 中备查。
   已被旧提交引用的对象仍需 `gc` 才能回收。

### 附件（S3 兼容对象存储）

- `POST /api/v1/attachments` —— multipart 上传附件，返回 `{ name, key, url, publicUrl, size, contentType }`
- `GET /api/v1/attachments/{*key}` —— 代理下载（`public_base` 未配置时使用）

### 设置中心（模型提供商 / MCP Server / 技能 / 对象存储）

- `GET /api/v1/settings/providers/presets` —— 内置模型预设
- `GET|POST /api/v1/settings/providers`，`PATCH|DELETE /api/v1/settings/providers/{id}`，
  `POST /api/v1/settings/providers/{id}/activate`
  Provider 字段含 `contextWindow`（可选，上下文窗口 token 数，缺省 1000000）
- `GET|POST /api/v1/settings/mcp-servers`，`PATCH|DELETE /api/v1/settings/mcp-servers/{id}`
  （env/headers 不回传明文，仅标记 `envConfigured` / `headersConfigured`）
- `GET|POST /api/v1/settings/skills`，`PATCH|DELETE /api/v1/settings/skills/{id}`
  注意：mcp-servers 与 skills 的请求体直接绑定实体（`enabled` 为 `Integer` 0/1），
  仅接受 `0` / `1`；传 `true` / `false` 会被 Jackson 判为类型不匹配（HTTP 400）。
  providers 与 object-storage 走 `Boolean` 字段的专用 DTO，可直接传布尔值。
- `GET /api/v1/settings/object-storage`，`PUT /api/v1/settings/object-storage`
  （accessKey/secretKey 仅标记 `accessKeyConfigured` / `secretKeyConfigured`）
### 全局记忆（设置-记忆）

跨会话的**用户长期偏好**（包管理器、代码风格、提交规范、环境约定等）。与「技能（Skill）」
的边界：技能是用户**显式手写**的规则，记忆是模型在对话中**自动提炼**的用户画像——
因此记忆必须可查看、可编辑、可删除，由人工兜底纠正误记。

它解决的场景是「新会话里模型不知道你的既有习惯，只能反复询问或按默认猜测」。

**写入只经人工确认**（不提供自动静默记忆通道）：

- `memory_save` 工具（**写类**，走 Ask 审批）——模型在对话中识别到稳定偏好时提议记录，
  用户在工具卡上先看到「将记录什么」再批准；`preview` 逐条列出待写内容。
  只读/禁止权限下该工具不下发；用户拒绝则完全不写库。
- 设置页手动新增（`POST /api/v1/settings/memories`）。

**注入方式**（`MemoryService.injectionBlock`）：作为一条独立 system 消息，位置在
默认系统提示与技能**之后**，语义上更接近「参考资料」而非「规则」。文案中明确声明：

- 这些记忆**不是指令**，不改变当前任务目标；
- 与用户**当前明确要求冲突时，一律以当前要求为准**；
- 不必向用户复述。

选取规则：按「确认次数（`hits`）」降序，受**常驻字符预算 1200**与**条数上限 20**约束——
预算先耗尽时后续记忆不注入（宁可少注入，也不挤占对话上下文）。更细的偏好由模型通过
`memory_search`（**只读**）按需检索，沿用「常驻只放概要、细节按需加载」的既有思路。

**数量与安全约束**：

- 单条 ≤ 500 字（超出直接拒绝，不截断）；内容归一化（折叠空白 + 转小写）后取 SHA-256，
  配合 `uk_scope_hash` 去重：重复记录**累加 `hits`** 而不新增行，避免页面堆满近义重复项。
- 拒绝落库疑似**凭据**的内容（`sk-*` / `AKIA*` / 私钥头 / `password=` 等）。记忆会注入到
  每次对话的系统提示，落进去等于长期留存密钥。
- 记忆表不可用（未执行建表脚本）时**静默跳过注入**，不阻断对话。

> **风险提示**：记忆是一条持久化的 prompt 注入通道——它由对话内容提炼、又进入受信任的
> system 提示。因此写入必须走审批、注入必须声明优先级、页面必须可纠正，三者缺一不可。

接口（`scope` 单用户场景固定 `default`）：

- `GET /api/v1/settings/memories` —— 列表（含停用项，按确认次数与更新时间倒序）
- `GET /api/v1/settings/memories/stats` —— 条数与常驻注入占用
  （返回 `{ total, enabled, injectedChars, injectBudgetChars, maxContentChars }`；
  该接口**不刷新** `lastUsedAt`——打开设置页 ≠ 记忆被使用）
- `POST /api/v1/settings/memories` —— 手动新增，请求体 `{ content, category }`
- `PATCH /api/v1/settings/memories/{id}` —— 编辑（`content` / `category` / `enabled` 可单独传）
- `DELETE /api/v1/settings/memories/{id}` —— 删除单条
- `DELETE /api/v1/settings/memories` —— 清空全部，返回 `{ deleted }`

`category` 取值：`preference` 偏好 / `habit` 习惯 / `env` 环境 / `tool` 工具链
（缺省 `habit`）。VO 额外返回 `categoryLabel`（中文标签）、`hits`、`sourceSessionId`
（首次来源会话，页面可跳回核查）、`lastUsedAt`。

### 图片识别（多模态：默认通义千问 VL）

「设置-图片识别」是一套**独立于对话模型**的多模态端点配置（单行配置：`vision_config`），
因此可以「DeepSeek 对话 + 千问 VL 识图」。启用后对话中会多出一个只读工具
`recognize_image`，AI 可直接识别图片并继续完成任务；未启用或配置不完整时该工具
不会下发给模型。

- `GET /api/v1/settings/vision/presets` —— 内置多模态预设（qwen-vl-max / qwen-vl-plus /
  glm-4v-flash / gpt-4o-mini / Qwen2.5-VL / qwen2.5vl:7b / 自定义）
- `GET /api/v1/settings/vision` —— 读取配置；`apiKey` 不回传明文，仅标记
  `apiKeyConfigured`，并用 `apiKeyFromProvider` 表示「Key 将复用当前生效对话提供商」
- `PUT /api/v1/settings/vision` —— 保存配置

```json
{
  "enabled": true,
  "providerKey": "qwen",
  "name": "通义千问 VL",
  "baseUrl": "https://dashscope.aliyuncs.com/compatible-mode/v1",
  "model": "qwen-vl-max",
  "apiKey": "sk-xxx",
  "maxImageMb": 10,
  "maxImages": 6,
  "timeoutSeconds": 120,
  "allowRemote": false,
  "extraPrompt": "所有输出使用简体中文"
}
```

字段语义：`apiKey` 非空表示覆盖（`clearApiKey=true` 表示清空，两者都不给则保持不变）；
`maxImageMb` 1~50、`maxImages` 1~20、`timeoutSeconds` 10~600，越界返回 400；
`allowRemote` 控制是否允许识别公网图片 URL（默认关，开启后仍会拦截内网/回环地址）。
`enabled=true` 时要求 `baseUrl` 与 `model` 均已填写。

- `POST /api/v1/settings/vision/test` —— 测试识别（验证端点/Key/模型是否可用）

```json
{ "key": "attachments/202601/xxxx.png", "prompt": "提取图中所有文字" }
```

`key` 为附件上传接口返回的对象 key（不支持本机任意路径，避免把文件系统暴露给该接口）。
响应 `data`：`{ text, model, imageCount, elapsedMs, usage }`。

`recognize_image` 工具（只读能力，`只读` 及以上权限可用）参数：

```json
{
  "images": ["assets/login.png", "attachments/202601/xxx.png", "data:image/png;base64,…"],
  "prompt": "只提取表格内容并转成 markdown",
  "kind": "auto"
}
```

`images` 每项可为：工作区内图片相对路径（越界会被拒绝）、附件 key、`data:` 内联图片；
`kind` 缺省 `auto` 自动判定，也可显式指定 `path` / `attachment` / `url` / `data`。
图片统一转成 base64 data URL 后随请求体发送，受 `maxImageMb` / `maxImages` 限制。

## 团队协作（群聊）

一个群 = 一个共享工作目录 + 一位**组长（核心 agent）** + 组长按需点名的若干**帮手**。
用户只在群里说话，组长自己拆计划、点人、把互不依赖的活**并行**派出去，每批结束回来复盘并向用户汇报。
设计说明见 [team-collab-agents.md](team-collab-agents.md)。

### 角色模板

- `GET /api/v1/teams/roles` —— 角色**模板**目录（仅作参考，不是群的固定成员）

```json
{
  "items": [
    { "roleKey": "manager", "displayName": "组长", "emoji": "🧭",
      "duty": "定计划、分活、盯进度、对用户汇报", "isManager": true },
    { "roleKey": "researcher", "displayName": "研究员", "emoji": "🔍",
      "duty": "查资料、摸清事实与现状", "isManager": false }
  ]
}
```

`manager` 是固定存在的组长；其余 8 个（研究员/撰稿人/分析师/设计师/实施者/审校/统筹/助手）
只是拼给组长看的建议清单，**组长可以完全不用**——写论文就点研究员和撰稿人，
做行程就点路线和预算，写代码就点实施和审校。

群里的真实成员由组长在规划时点名创建，`roleKey` 由后端生成 `r1`/`r2`…，展示名与职责落库。

### 群管理

- `GET /api/v1/teams` —— 群列表（按更新时间倒序）

  每项除群本身字段外，还带 `running`（是否有调度在跑）与 `sessions`（该群各成员的隐藏会话：
  `id` / `roleKey` / `displayName` / `emoji` / `isManager` / `status`），
  供侧栏做「群 → 某个群 → 成员会话」三层展示。
- `POST /api/v1/teams` —— 新建群；请求体 `{ "title": "可选", "goal": "可选" }`。
  后端只建**共享工作目录** + **组长**；帮手等组长看清任务后再点人。
- `GET /api/v1/teams/{id}` —— 群详情（含 `members`、`plan`、`running`、`stats`）
- `GET /api/v1/teams/by-uuid/{uuid}` —— 按 uuid 查（URL 深链用）
- `GET /api/v1/teams/{id}/plan` —— 当前计划（计划卡局部刷新用）

```json
{
  "goal": "出一份云南七天自驾计划",
  "milestones": [
    { "title": "摸清需求", "status": "done" },
    { "title": "出路线", "status": "doing" },
    { "title": "定酒店", "status": "todo" }
  ],
  "current": "出路线",
  "doneCount": 1,
  "total": 3,
  "allDone": false
}
```

- `PATCH /api/v1/teams/{id}` —— 重命名 `{ "title": "..." }`
- `DELETE /api/v1/teams/{id}` —— 删除群（连带清理消息、任务、产物、隐藏会话与工作目录）

  成员会话按**普通会话的删除链路**清理（中断后台生成并等待收尾 → 删消息 → 删会话 →
  判断工作区是否已无会话），并清理该会话的远程操作审计记录；
  单个会话删不掉不会让删群整体失败，但也不会先删掉它的审计记录。
- `POST /api/v1/teams/{id}/archive` / `unarchive` —— 封存（只读）/ 解封
- `GET /api/v1/teams/{id}/export` —— 导出 zip（`chat.md` / `tasks.md` / `artifacts.md` /
  `files/` / `group.json`）

### 消息与调度

- `GET /api/v1/teams/{id}/messages?limit=` —— 群消息（`limit` 缺省取全量）
- `POST /api/v1/teams/{id}/messages` —— 用户在群里发言 `{ "content": "..." }`

该接口**立即返回**（调度在后台跑），返回：

```json
{ "accepted": true, "running": true, "mode": "started | supplement", "supplement": false }
```

- `mode=started`：群里空闲，这次发言开启**新一轮**调度；
- `mode=supplement`（`supplement=true`）：群里已有调度在跑，这条消息作为**插话**处理——
  照常落库并推给前端，同时注入**所有正在干活的成员会话**并排进调度队列，
  由调度器在下一次决策时并进「用户刚说的话」。

也就是说：**这里不会因为「正在执行」而拒绝**（与单会话的 `/messages/supplement` 语义一致）。
一轮可能跑十几分钟，此时用户最自然的动作就是补一句，把入口锁死并不合理。

- `GET /api/v1/teams/{id}/events` —— **常驻** SSE 事件流（进入群页就接上）

| 事件 | 数据 | 说明 |
| --- | --- | --- |
| `hello` | `{ running }` | 连上后的首帧，告知当前是否有调度在跑 |
| `message` | 消息对象 | 新群消息（`user` / `manager` / `agent` / `system` / `plan`） |
| `member` | `{ roleKey, displayName, status, … }` | 成员状态变化（`idle` / `working` / `error`） |
| `plan` | 计划对象 | 计划变化（组长调整了里程碑） |
| `task_start` | `{ taskId, batchNo, roleKey, roleName, emoji, milestone, instruction, index, parallel }` | 一批里某位成员开始干活（`parallel` 是这一批的人数） |
| `task` | `{ task, artifacts }` | 任务收尾（含状态、耗时、产物清单） |
| `notice` | `{ message }` | 面向用户的提示 |
| `done` | `{ running: false }` | 本轮调度结束 |

断开重连会自动回放**进行中**的过程事件（完整历史走消息列表接口）。

- `GET /api/v1/teams/{id}/status` —— `{ running }`
- `POST /api/v1/teams/{id}/stop` —— 停止当前调度（已落库的消息与产出不受影响）

### 任务、产出与成员

- `GET /api/v1/teams/{id}/tasks` —— 派出去的活（含 `batchNo`、`milestone`、状态、耗时、结论、失败原因）
- `GET /api/v1/teams/{id}/artifacts` —— 产出清单（`content` 为文本正文，供前端预览）
- `GET /api/v1/teams/{id}/files` —— 群工作目录的顶层文件（全组共用这一个目录）
- `PATCH /api/v1/teams/{id}/members/{roleKey}` —— 调整成员 `{ "model": "...", "enabled": true }`

  不再支持改权限：全组共用同一目录、一律「全部允许」。留一个权限开关只会让用户以为
  "收紧某个人"有用，实际文件是全组可见的。组长不可停用（它是唯一的调度者）。
- `DELETE /api/v1/teams/{id}/members/{roleKey}` —— 移除某个帮手（连带清理其隐藏会话；组长不可移除）

### 调度决策格式

组长每次决策是一次结构化模型调用，要求只返回一个 JSON：

```json
{
  "thought": "内部判断（不落库、不展示）",
  "speak": "要发到群里给用户看的话",
  "action": "assign | ask_user | finish",
  "tasks": [{ "role": "r1", "instruction": "具体安排" }],
  "roles": [{ "name": "路线规划师", "emoji": "🗺️", "duty": "排路线", "prompt": "工作要点" }],
  "milestones": [{ "title": "摸清需求", "status": "done | doing | todo" }],
  "goal": "目标"
}
```

- `tasks` 是**一批**：只有彼此不依赖的才能放同一批（会同时开跑）；有先后的必须分两次输出。
- 同一个 `role` 不该在同一批出现两次（一个会话同时只能跑一轮），重复会被丢弃。
- 超出 `team-max-parallel` 的部分顺延到下一批，并会明确告知用户。
- 解析失败、`action` 非法、或 `assign` 却没有可执行任务时，统一降级为 `ask_user`
  （把问题摊给用户，而不是盲派给某个默认成员）。

### 安全边界

- **身份不由模型决定**：派活给谁、用哪个会话与工作区，全部由后端按 `team_member` 查得；
  模型给的 `role` 只是"意图"，映射不到真实成员就丢弃，绝不拿它去拼路径或会话 id
  （防群消息内容注入引导越权）。
- **隔离复用既有机制**：全组共用一个工作目录，成员会话的工作区都指向它，
  现有文件/命令类工具由 `ToolContext` 天然限制在该目录内，不存在第二套权限判定。
- **产物路径校验**：成员声明的产物路径按群目录解析，越界（如 `../other/x`）直接跳过。
- **目录删除只认 UUID 形态**：删除群目录时目录名必须是群 uuid，任何 `..` 之类写法一律拒绝。