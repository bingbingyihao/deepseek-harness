# DeepSeek Harness API 文档 v1

Base URL：`/api/v1`（开发环境由 MSW 拦截，生产环境由网关/后端提供）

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
// 工作区
interface Workspace {
  id: string
  name: string
  active: boolean // 是否为当前工作区
}

// 会话
interface Session {
  id: string
  uuid: string      // 会话唯一标识，地址栏路由用（/session/:uuid）
  title: string     // 空字符串表示未命名，首次对话后自动用首条消息命名
  active: boolean   // 是否为当前会话
  updatedAt: string // ISO 时间
}

// 思考过程步骤
interface ReasoningStep {
  title: string
  detail: string
}

// 工具调用
interface ToolCall {
  name: string     // 工具名：read_file / edit_file / run_command / session_info ...
  title: string
  status: 'running' | 'done'
  duration: string // 展示用耗时
  detail: string   // 详情（Markdown/代码）
}

// 会话统计
interface MessageStats {
  turns: number
  steps: number
  llmTime: string
  toolTime: string
  firstToken: string
  tokPerSec: string
  cacheHit: string
  inputTokens: string
  outputTokens: string
}

// 消息
interface Message {
  id: string
  role: 'user' | 'assistant'
  time: string       // HH:mm 展示用
  model?: string     // assistant 消息：使用的模型
  content: string
  reasoning?: {
    summary: string
    steps: ReasoningStep[]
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

### 获取工作区列表

`GET /api/v1/workspaces`

响应 `data`：

```json
{
  "items": [
    { "id": "ws1", "name": "deepseek-harness-clone", "active": true }
  ]
}
```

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
{ "title": "" }
```

`title` 可缺省或传空，此时会话为未命名（前端展示「新会话」占位），发出第一条消息后由服务端自动用首条消息命名。响应 `data`：`Session`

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

---

## 消息

### 获取会话消息列表

`GET /api/v1/sessions/:id/messages`

响应 `data`：`{ "items": Message[] }`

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
| `tool` | `ToolCall` | 工具调用（每次一个，`status` 可能为 `running`，随后再发一条 `done` 状态） |
| `message_start` | `{}` | 正文开始 |
| `message_delta` | `{ "text": "..." }` | 正文增量片段（流式） |
| `stats` | `MessageStats` | 会话统计 |
| `done` | `{ "messageId": "m123" }` | 全部结束 |
| `error` | `{ "message": "..." }` | 出错终止 |

事件帧格式（SSE 标准）：

```
event: message_delta
data: {"text":"优化"}

```

前端读取完成后，可通过 `GET /api/v1/sessions/:id/messages` 再次拉取完整消息列表（mock 会在流结束后持久化本次对话）。

---

## 上下文

### 获取上下文占用

`GET /api/v1/sessions/:id/context`

响应 `data`：`ContextInfo`（如 `{ "used": 18.5, "total": 128 }`，单位 k tokens）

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
  "options": {
    "models": ["deepseek-v4.1", "deepseek-r1", "deepseek-v3.2"],
    "presets": ["标准", "PTC", "极简", "创造"],
    "permissions": ["自动（Ask）", "只读", "全部允许", "禁止"],
    "thinking": ["快速", "标准", "深度思考"]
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
