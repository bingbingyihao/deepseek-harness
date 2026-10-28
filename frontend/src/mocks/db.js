// Mock 数据层：可变内存数据库（MSW handlers 的读写后端）
// 数据结构与 docs/api.md 保持一致

const now = Date.now()
const iso = (offsetMin = 0) => new Date(now + offsetMin * 60000).toISOString()
const hhmm = (offsetMin = 0) => {
  const d = new Date(now + offsetMin * 60000)
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
}

// ---------- 工作区（按路径复用；随会话自动生成/清理）----------
export const workspaces = [
  {
    id: 'ws1',
    name: 'deepseek-harness-clone',
    path: 'D:/code/deepseek-harness-clone',
    active: true,
  },
  { id: 'ws2', name: 'agent-docs', path: 'D:/code/agent-docs', active: false },
  { id: 'ws3', name: 'website', path: 'D:/code/website', active: false },
]

// ---------- 会话 ----------
const uuidv4 = () =>
  crypto.randomUUID?.() ||
  'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0
    return (c === 'x' ? r : (r & 0x3) | 0x8).toString(16)
  })

export const sessions = [
  {
    id: 's1',
    uuid: '11111111-1111-4111-8111-111111111111',
    title: '优化构建速度',
    time: '10 分钟前',
    active: true,
    workspaceId: 'ws1',
    updatedAt: iso(-10),
  },
  {
    id: 's2',
    uuid: '22222222-2222-4222-8222-222222222222',
    title: '配置多模型接入',
    time: '昨天',
    active: false,
    workspaceId: 'ws1',
    updatedAt: iso(-60 * 24),
  },
  {
    id: 's3',
    uuid: '33333333-3333-4333-8333-333333333333',
    title: '插件开发指南',
    time: '2 天前',
    active: false,
    workspaceId: 'ws2',
    updatedAt: iso(-60 * 48),
  },
  {
    id: 's4',
    uuid: '44444444-4444-4444-8444-444444444444',
    title: '权限策略调整',
    time: '3 天前',
    active: false,
    workspaceId: 'ws2',
    updatedAt: iso(-60 * 72),
  },
  {
    id: 's5',
    uuid: '55555555-5555-4555-8555-555555555555',
    title: '工作流编排设计',
    time: '上周',
    active: false,
    workspaceId: 'ws3',
    updatedAt: iso(-60 * 24 * 7),
  },
  {
    id: 's6',
    uuid: '66666666-6666-4666-8666-666666666666',
    title: '子代理任务拆分',
    time: '上周',
    active: false,
    workspaceId: 'ws3',
    updatedAt: iso(-60 * 24 * 8),
  },
]

// ---------- 消息（按会话分组）----------
const assistantReply = (id, time) => ({
  id,
  role: 'assistant',
  model: 'deepseek-v4.1',
  time,
  reasoning: {
    summary: '思考 4 步 · 1.2s',
    steps: [
      { title: '理解目标', detail: '用户希望了解项目启动流程并优化构建速度，当前构建耗时约 40s。' },
      {
        title: '查看构建配置',
        detail: '读取 package.json、vite.config.js 以及构建相关脚本，确认当前构建链路。',
      },
      {
        title: '分析性能瓶颈',
        detail: '重点关注依赖打包体积、是否开启预构建、插件加载数量等常见瓶颈点。',
      },
      {
        title: '给出可执行方案',
        detail: '结合官方建议给出 3 条低成本、可量化的优化方案，并直接修改配置验证。',
      },
    ],
  },
  tools: [
    {
      name: 'read_file',
      title: '读取 package.json',
      status: 'done',
      duration: '0.2s',
      detail:
        '读取了 /package.json（文件变更）\n\n```json\n{\n  "scripts": {\n    "dev": "vite",\n    "build": "vite build"\n  }\n}\n```',
    },
    {
      name: 'read_file',
      title: '读取 vite.config.js',
      status: 'done',
      duration: '0.1s',
      detail: '读取了 /vite.config.js（文件变更），共 8 行。',
    },
    {
      name: 'run_command',
      title: 'vite build --profile',
      status: 'done',
      duration: '41.2s',
      detail:
        '执行 vite build 输出：\n\n```\n✓ 12 modules transformed.\nrendering chunks... done [18.4s]\nbuilding... done [22.8s]\n总耗时约 41s\n```',
    },
    {
      name: 'edit_file',
      title: '修改 vite.config.js：开启手动 chunk 拆分',
      status: 'done',
      duration: '0.3s',
      detail:
        '已修改 /vite.config.js（文件变更），新增 build.rollupOptions.output.manualChunks 配置。',
    },
    {
      name: 'write_file',
      title: '写入 src/utils/chunk.js',
      status: 'done',
      duration: '0.2s',
      detail: '已创建 src/utils/chunk.js（18 行 / 512 字节）',
      preview:
        'src/utils/chunk.js（新建文件）\n--- src/utils/chunk.js（当前 0 行）\n+++ src/utils/chunk.js（变更后 18 行）\n+ export function splitVendor(id) {\n+   if (id.includes("node_modules")) return "vendor"\n+   return null\n+ }',
    },
  ],
  content: `已经帮你分析完了。当前构建链路是 **Vite 5 + 未拆分 vendor**，主要瓶颈有 3 个：

1. **依赖包未做分包**：所有第三方库打进了同一个 chunk，缓存失效就得全部重新下载
2. **未开启 esbuild 压缩**：默认使用 terser，体积换速度得不偿失
3. **插件加载了多余的内容**：\`vite.config.js\` 里挂了 4 个插件，其中 2 个只在开发期需要

我已经直接修改了 [vite.config.js](file:///vite.config.js)，核心改动如下：

\`\`\`js
// vite.config.js
import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  build: {
    // 替换 terser，压缩更快
    minify: 'esbuild',
    rollupOptions: {
      output: {
        // 把 vue、marked 等大依赖单独拆包，利于缓存
        manualChunks: {
          vue: ['vue'],
          vendor: ['marked', 'highlight.js'],
        },
      },
    },
  },
})
\`\`\`

> 顺手把开发期才用的插件挪到了 \`apply: 'serve'\`，生产构建不会再加载它们。

**预期收益**（实测对比）：

| 指标 | 优化前 | 优化后 |
| --- | --- | --- |
| 构建耗时 | ~41s | ~13s |
| 产物体积 | 812 KB | 617 KB |
| gzip 后 | 246 KB | 189 KB |
| 缓存命中 | 差（单 chunk） | 好（按依赖拆分） |

三条改动里收益最大的是 **第 1 条**（manualChunks），单这一项就能省掉约 20s。如果还想继续压，可以再看一下代码分割和图片资源的处理，需要的话我继续。`,
  stats: {
    turns: 1,
    steps: 9,
    llmTime: '38.6s',
    toolTime: '3.4s',
    firstToken: '0.8s',
    tokPerSec: '34.2',
    cacheHit: '62%',
    inputTokens: '4.2k',
    outputTokens: '1.1k',
  },
  deliverables: [
    { path: 'vite.config.js', type: 'modified', note: '开启 esbuild 压缩 + manualChunks 分包' },
    { path: 'package.json', type: 'modified', note: 'build script 增加 --profile 参数' },
  ],
})

export const messagesBySession = {
  s1: [
    {
      id: 'm1',
      role: 'user',
      time: hhmm(-14),
      content: '帮我看一下这个项目的启动流程，顺便优化一下构建速度。构建现在要 40 多秒，太慢了。',
    },
    assistantReply('m2', hhmm(-14)),
    {
      id: 'm3',
      role: 'user',
      time: hhmm(-8),
      content:
        '改动已经生效，构建时间降到 12 秒了，效果很明显。顺便问下，这个项目的上下文占用大概多少？',
    },
    {
      id: 'm4',
      role: 'assistant',
      model: 'deepseek-v4.1',
      time: hhmm(-8),
      reasoning: {
        summary: '思考 2 步 · 0.6s',
        steps: [
          { title: '理解问题', detail: '用户确认优化生效，并询问当前会话的上下文占用情况。' },
          {
            title: '计算上下文',
            detail: '根据会话内消息数量与 token 估算，读取 session 上下文统计。',
          },
        ],
      },
      tools: [
        {
          name: 'session_info',
          title: '查询会话上下文统计',
          status: 'done',
          duration: '0.1s',
          detail:
            '会话 s1 上下文统计：已用 18.5k / 1000k tokens（约 2%），其中系统提示 2.1k、历史消息 16.4k。',
        },
      ],
      content: `当前会话的上下文占用大概在 **2%** 左右，还有很充足的空间：

- 已用 **18.5k** tokens / 上限 **1000k**（deepseek-v4.1 的上下文窗口）
- 其中系统提示约 2.1k，历史对话约 16.4k
- 剩余可用 **981.5k**，再聊很久的多轮改动也完全够

上下文占用条就在输入框下方，随着对话增长会实时更新，超过 80% 的时候我会提醒你开新会话或者精简历史。`,
      stats: {
        turns: 2,
        steps: 4,
        llmTime: '12.4s',
        toolTime: '0.2s',
        firstToken: '0.5s',
        tokPerSec: '41.8',
        cacheHit: '88%',
        inputTokens: '2.8k',
        outputTokens: '420',
      },
      deliverables: null,
    },
  ],
}

// 其余会话为空消息列表
for (const s of sessions) {
  if (!messagesBySession[s.id]) messagesBySession[s.id] = []
}

// ---------- 上下文占用（按会话内字符数估算，与后端口径一致：2 字符 ≈ 1 token）----------
/** 最近一次压缩点（role=summary）的下标；从未压缩过时为 -1。 */
const lastSummaryIndex = (msgs) => {
  for (let i = msgs.length - 1; i >= 0; i--) {
    if (msgs[i].role === 'summary') return i
  }
  return -1
}

export const getContext = (sessionId) => {
  const msgs = messagesBySession[sessionId] || []
  let chars = 0
  // 只统计当前上下文：最近一次压缩点（含摘要本身）之后的内容（与后端一致）
  for (let i = Math.max(lastSummaryIndex(msgs), 0); i < msgs.length; i++) {
    const m = msgs[i]
    chars += (m.content || '').length
    if (m.reasoning) chars += JSON.stringify(m.reasoning).length
    if (m.tools) chars += JSON.stringify(m.tools).length
  }
  const used = Math.round((chars / 2 / 1000) * 10) / 10
  return { used, total: 1000 }
}

/**
 * 手动压缩上下文（对应后端 ContextCompressService，mock 下用对话要点拼一份摘要演示形态）：
 * 摘要作为新的压缩点落库，之后的模型上下文只包含该摘要与压缩点之后的新消息。
 */
export const compressSession = (id) => {
  const session = getSession(id)
  if (!session) return null
  const msgs = messagesBySession[id] || []
  const context = msgs.slice(Math.max(lastSummaryIndex(msgs), 0))
  const covered = context.filter((m) => m.role !== 'summary').length
  if (!covered) return { error: '当前会话还没有可压缩的对话内容' }
  const beforeK = getContext(id).used

  const asked = context
    .filter((m) => m.role === 'user')
    .map((m) => `- ${(m.content || '').trim().split('\n')[0].slice(0, 60)}`)
  const summary = [
    '### 用户目标与需求',
    ...(asked.length ? asked : ['- （无）']),
    '',
    '### 已完成的进展',
    `- 共汇总 ${covered} 条消息（mock 摘要，仅用于演示压缩后的上下文形态）`,
    '',
    '### 后续待办',
    '- 继续在下方输入指令；模型只携带本摘要与压缩点之后的新消息',
  ].join('\n')
  const afterK = Math.round((summary.length / 2 / 1000) * 10) / 10

  msgs.push({
    id: nextId('m'),
    role: 'summary',
    time: hhmm(0),
    content: summary,
    stats: { messages: covered, beforeK, afterK },
  })
  session.updatedAt = iso(0)
  session.time = '刚刚'
  return getContext(id)
}

// ---------- 配置 ----------
export const config = {
  model: 'deepseek-v4.1',
  preset: '标准',
  permission: '自动（Ask）',
  thinking: '深度思考',
  // 服务器命令执行策略：与会话权限相互独立（默认最保守的逐条确认）
  remotePolicy: '逐条确认',
  options: {
    models: ['deepseek-v4.1', 'deepseek-r1', 'deepseek-v3.2'],
    presets: ['标准', 'PTC', '极简', '创造'],
    permissions: ['自动（Ask）', '只读', '全部允许', '禁止'],
    thinking: ['快速', '标准', '深度思考'],
    remotePolicies: ['逐条确认', '只读自动', '统一允许'],
  },
}

export const getConfig = () => config

export const updateConfig = (patch) => {
  const keys = ['model', 'preset', 'permission', 'thinking', 'remotePolicy']
  for (const k of keys) {
    if (patch[k] !== undefined) config[k] = patch[k]
  }
  return config
}
// ---------- 全局记忆（跨会话的用户长期偏好）----------
// 与后端一致的约束：单条 500 字上限、常驻注入 1200 字符预算、按确认次数排序。
const MEMORY_MAX_CONTENT_CHARS = 500
const MEMORY_INJECT_BUDGET_CHARS = 1200

const memoryCategoryLabel = (key) =>
  ({ preference: '偏好', habit: '习惯', env: '环境', tool: '工具链' })[key] || '其他'

export const memories = [
  {
    id: 'm1',
    category: 'tool',
    content: '前端包管理偏好使用 pnpm 而不是 npm',
    hits: 4,
    enabled: true,
    sourceSessionId: 's1',
    createdAt: iso(-2880),
    updatedAt: iso(-120),
    lastUsedAt: iso(-5),
  },
  {
    id: 'm2',
    category: 'preference',
    content: '回复与代码注释使用中文，提交信息不加 emoji',
    hits: 3,
    enabled: true,
    sourceSessionId: 's2',
    createdAt: iso(-1440),
    updatedAt: iso(-300),
    lastUsedAt: iso(-5),
  },
  {
    id: 'm3',
    category: 'habit',
    content: '改动后端后习惯先跑一遍单元测试再提交',
    hits: 2,
    enabled: true,
    sourceSessionId: 's3',
    createdAt: iso(-720),
    updatedAt: iso(-360),
    lastUsedAt: null,
  },
  {
    id: 'm4',
    category: 'env',
    content: '本地 MySQL 端口为 3306，库名固定 deepseek_harness',
    hits: 1,
    enabled: false,
    sourceSessionId: null,
    createdAt: iso(-200),
    updatedAt: iso(-200),
    lastUsedAt: null,
  },
]

const toMemoryVO = (m) => ({ ...m, categoryLabel: memoryCategoryLabel(m.category) })

export const getMemories = () => memories.map(toMemoryVO)

export const getMemoryStats = () => {
  const enabled = memories.filter((m) => m.enabled)
  const injected = enabled.reduce((sum, m) => sum + m.content.length + 8, 0)
  return {
    total: memories.length,
    enabled: enabled.length,
    injectedChars: Math.min(injected, MEMORY_INJECT_BUDGET_CHARS),
    injectBudgetChars: MEMORY_INJECT_BUDGET_CHARS,
    maxContentChars: MEMORY_MAX_CONTENT_CHARS,
  }
}

export const createMemory = ({ content, category }) => {
  const text = (content || '').trim()
  if (!text) throw new Error('记忆内容不能为空')
  if (text.length > MEMORY_MAX_CONTENT_CHARS) {
    throw new Error(`单条记忆不能超过 ${MEMORY_MAX_CONTENT_CHARS} 字`)
  }
  // 归一化后去重：与后端「重复则累加 hits」语义一致
  const dup = memories.find((m) => m.content === text)
  if (dup) {
    dup.hits += 1
    dup.updatedAt = iso()
    return toMemoryVO(dup)
  }
  const row = {
    id: nextId('m'),
    category: category || 'habit',
    content: text,
    hits: 1,
    enabled: true,
    sourceSessionId: null,
    createdAt: iso(),
    updatedAt: iso(),
    lastUsedAt: null,
  }
  memories.push(row)
  return toMemoryVO(row)
}

export const updateMemory = (id, patch) => {
  const row = memories.find((m) => m.id === id)
  if (!row) throw new Error('记忆不存在')
  if (patch.content !== undefined) {
    const text = String(patch.content).trim()
    if (!text) throw new Error('记忆内容不能为空')
    if (text.length > MEMORY_MAX_CONTENT_CHARS) {
      throw new Error(`单条记忆不能超过 ${MEMORY_MAX_CONTENT_CHARS} 字`)
    }
    row.content = text
  }
  if (patch.category !== undefined) row.category = patch.category
  if (patch.enabled !== undefined) row.enabled = !!patch.enabled
  row.updatedAt = iso()
  return toMemoryVO(row)
}

export const deleteMemory = (id) => {
  const idx = memories.findIndex((m) => m.id === id)
  if (idx < 0) throw new Error('记忆不存在')
  memories.splice(idx, 1)
}

export const clearMemories = () => {
  const deleted = memories.length
  memories.splice(0, memories.length)
  return { deleted }
}

// ---------- 变更方法 ----------
let idCounter = 100

export const nextId = (prefix) => `${prefix}${++idCounter}`

export const getWorkspaces = () => workspaces

/** 按路径复用工作区（与后端 WorkspaceService.findOrCreateByPath 一致）。 */
const findOrCreateByPath = (path) => {
  if (!path) return null
  const absolute = String(path).trim()
  const existing = workspaces.find((w) => w.path === absolute)
  if (existing) return existing
  const parts = absolute.split(/[\\/]/).filter(Boolean)
  const workspace = {
    id: nextId('ws'),
    name: parts.length ? parts[parts.length - 1] : 'workspace',
    path: absolute,
    active: false,
  }
  workspaces.push(workspace)
  return workspace
}

/** 工作区没有任何会话时删除（与后端 SessionService 级联清理一致）。 */
const cleanupOrphanWorkspace = (workspaceId) => {
  if (!workspaceId) return
  if (sessions.some((s) => s.workspaceId === workspaceId)) return
  const idx = workspaces.findIndex((w) => w.id === workspaceId)
  if (idx !== -1) workspaces.splice(idx, 1)
}

export const getSessions = (workspaceId) => {
  return workspaceId ? sessions.filter((s) => s.workspaceId === workspaceId) : sessions
}

export const getSession = (id) => sessions.find((s) => s.id === id) || null

export const getSessionByUuid = (uuid) => sessions.find((s) => s.uuid === uuid) || null

export const createSession = (path) => {
  const workspace = findOrCreateByPath(path)
  const session = {
    id: nextId('s'),
    uuid: uuidv4(),
    title: '',
    time: '刚刚',
    active: false,
    workspaceId: workspace ? workspace.id : null,
    updatedAt: iso(0),
  }
  sessions.unshift(session)
  messagesBySession[session.id] = []
  return session
}

/** 为已存在但未绑定工作区的会话绑定文件夹（按路径复用）。 */
export const bindSessionWorkspace = (id, path) => {
  const s = getSession(id)
  if (!s) return null
  const workspace = findOrCreateByPath(path)
  cleanupOrphanWorkspace(s.workspaceId)
  s.workspaceId = workspace ? workspace.id : null
  s.updatedAt = iso(0)
  return s
}

/**
 * 导入到新对话继续（与后端 SessionService.handoff 一致）：
 * 原会话完整保留，新会话只带对话正文 —— 用户提问 + 不含工具调用的 assistant 回复。
 */
export const handoffSession = (id) => {
  const s = getSession(id)
  if (!s) return null
  const session = {
    id: nextId('s'),
    uuid: uuidv4(),
    title: s.title && !s.title.endsWith('（续）') ? `${s.title}（续）` : s.title || '',
    time: '刚刚',
    active: false,
    workspaceId: s.workspaceId ?? null,
    permission: s.permission ?? null,
    updatedAt: iso(0),
  }
  sessions.unshift(session)
  messagesBySession[session.id] = (messagesBySession[s.id] || [])
    .filter(
      (m) =>
        (m.role === 'user' || (m.role === 'assistant' && !m.toolCalls)) &&
        (m.content || '').trim() !== ''
    )
    .map((m) => ({ id: nextId('m'), role: m.role, time: hhmm(0), content: m.content.trim() }))
  return session
}

// 未命名会话自动用用户首条消息的首行命名（与后端 SessionService.onMessage 一致）
export const autoTitleSession = (id, text) => {
  const s = getSession(id)
  if (!s) return
  if (s.title && s.title !== '新会话') return
  const line = String(text || '')
    .split('\n')[0]
    .trim()
  if (!line) return
  s.title = line.length > 20 ? line.slice(0, 20) + '…' : line
  s.updatedAt = iso(0)
  s.time = '刚刚'
}

export const renameSession = (id, title) => {
  const s = getSession(id)
  if (!s) return null
  s.title = title
  s.updatedAt = iso(0)
  return s
}

export const deleteSession = (id) => {
  const idx = sessions.findIndex((s) => s.id === id)
  if (idx === -1) return false
  const workspaceId = sessions[idx].workspaceId
  sessions.splice(idx, 1)
  delete messagesBySession[id]
  cleanupOrphanWorkspace(workspaceId) // 工作区无会话时一并清理
  return true
}

export const getMessages = (sessionId) => messagesBySession[sessionId] || []

export const addMessage = (sessionId, message) => {
  const list = messagesBySession[sessionId] || []
  list.push(message)
  return message
}

export const setActiveSession = (id) => {
  for (const s of sessions) s.active = s.id === id
}
