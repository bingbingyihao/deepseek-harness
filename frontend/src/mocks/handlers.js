// MSW 请求处理器：实现 docs/api.md 定义的全部接口
import { http, HttpResponse, delay } from 'msw'
import * as db from './db.js'
import { generateReply } from './generator.js'

const BASE = '/api/v1'

// mock 用的版本快照数据（真实数据来自后端本地 git 仓库）
const MOCK_COMMITS = [
  {
    hash: 'a1b2c3d4e5f60718293a4b5c6d7e8f9012345678',
    shortHash: 'a1b2c3d',
    time: '2026-01-02 10:30:00',
    subject: '对话快照 #1 · 调整登录接口',
    message: '对话快照 #1 · 调整登录接口',
    baseline: false,
    sessionId: '1',
    // messageId 对应 mock 消息里那条助手回复的 id，聊天区域的本轮改动提示据此挂载
    messageId: null,
    fileCount: 2,
  },
  {
    hash: 'b2c3d4e5f60718293a4b5c6d7e8f901234567890',
    shortHash: 'b2c3d4e',
    time: '2026-01-02 09:12:00',
    subject: '初始快照（对话前基线）',
    message: '初始快照（对话前基线）',
    baseline: true,
    sessionId: null,
    messageId: null,
    fileCount: 0,
  },
]

const MOCK_FILES = {
  a1b2c3d4e5f60718293a4b5c6d7e8f9012345678: [
    {
      path: 'src/main/java/demo/LoginService.java',
      status: 'M',
      additions: 3,
      deletions: 1,
      binary: false,
    },
    {
      path: 'src/main/java/demo/LoginResponse.java',
      status: 'A',
      additions: 12,
      deletions: 0,
      binary: false,
    },
  ],
  b2c3d4e5f60718293a4b5c6d7e8f901234567890: [],
}

const MOCK_DIFF_BEFORE = {
  'src/main/java/demo/LoginService.java':
    'class LoginService {\n  boolean login(String u) {\n    return true;\n  }\n}\n',
  'src/main/java/demo/LoginResponse.java': '',
}

const MOCK_DIFF_AFTER = {
  'src/main/java/demo/LoginService.java':
    'class LoginService {\n  boolean login(String u, String p) {\n    return u != null && p != null;\n  }\n}\n',
  'src/main/java/demo/LoginResponse.java':
    'class LoginResponse {\n  boolean ok;\n  String token;\n}\n',
}

// 「与当前工作区对比」时「改后」那一侧的内容（模拟快照之后有人手工改过磁盘文件）
const MOCK_DIFF_WORKTREE = {
  'src/main/java/demo/LoginService.java':
    'class LoginService {\n  // 手工补充的注释（快照之后改的）\n  boolean login(String u, String p) {\n    return u != null && p != null;\n  }\n}\n',
}

const ok = (data) => HttpResponse.json({ code: 0, message: 'ok', data })
const fail = (message, status = 404) =>
  HttpResponse.json({ code: status, message, data: null }, { status })

const encoder = new TextEncoder()
const sseEvent = (event, data) =>
  encoder.encode(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`)

/**
 * 构造一个只含指定顶层目录条目的最小可解压 ZIP（仅 mock 使用）。
 *
 * <p>手写 ZIP 结构而非引入依赖：本地文件头 + 中央目录 + 结束记录，条目用 STORE（不压缩），
 * 保证浏览器下载后能被常见解压工具正常打开。
 */
function emptyZip(dirName) {
  const nameBytes = encoder.encode(`${dirName}/`)
  const crc = crc32(new Uint8Array(0))
  const local = new Uint8Array(30 + nameBytes.length)
  const lv = new DataView(local.buffer)
  lv.setUint32(0, 0x04034b50, true) // 本地文件头签名
  lv.setUint16(4, 20, true) // 解压所需版本
  lv.setUint16(6, 0x0800, true) // 通用标志位：文件名 UTF-8
  lv.setUint16(8, 0, true) // 压缩方法：STORE
  lv.setUint32(14, crc, true) // CRC-32（空内容）
  lv.setUint32(18, 0, true) // 压缩后大小
  lv.setUint32(22, 0, true) // 未压缩大小
  lv.setUint16(26, nameBytes.length, true)
  local.set(nameBytes, 30)

  const central = new Uint8Array(46 + nameBytes.length)
  const cv = new DataView(central.buffer)
  cv.setUint32(0, 0x02014b50, true) // 中央目录头签名
  cv.setUint16(4, 20, true) // 创建版本
  cv.setUint16(6, 20, true) // 解压所需版本
  cv.setUint16(8, 0x0800, true)
  cv.setUint16(10, 0, true)
  cv.setUint32(16, crc, true)
  cv.setUint32(24, nameBytes.length, true)
  cv.setUint32(38, 0x10, true) // 外部属性：目录
  cv.setUint32(42, 0, true) // 本地头偏移
  central.set(nameBytes, 46)

  const end = new Uint8Array(22)
  const ev = new DataView(end.buffer)
  ev.setUint32(0, 0x06054b50, true) // 结束记录签名
  ev.setUint16(8, 1, true) // 本盘条目数
  ev.setUint16(10, 1, true) // 总条目数
  ev.setUint32(12, central.length, true)
  ev.setUint32(16, local.length, true)

  return new Blob([local, central, end], { type: 'application/zip' })
}

/** CRC-32（ZIP 条目校验用；这里内容恒为空，仍按标准算一遍以免解压工具报损坏）。 */
function crc32(bytes) {
  let crc = 0xffffffff
  for (const byte of bytes) {
    crc ^= byte
    for (let i = 0; i < 8; i++) {
      crc = crc & 1 ? (crc >>> 1) ^ 0xedb88320 : crc >>> 1
    }
  }
  return (crc ^ 0xffffffff) >>> 0
}

// 格式化当前时间为 HH:mm
function hhmm() {
  const d = new Date()
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
}

export const handlers = [
  http.get(`${BASE}/workspaces`, async () => {
    await delay(200)
    return ok({ items: db.getWorkspaces() })
  }),

  // 目录浏览（mock 无真实文件系统，返回空目录；请使用真实后端验证）
  http.get(`${BASE}/workspaces/browse`, async ({ request }) => {
    await delay(150)
    const url = new URL(request.url)
    const path = url.searchParams.get('path')
    return ok({ path: path || 'mock:/home', parent: null, dirs: [], drives: [] })
  }),

  // 工作区导出：真实后端返回 ZIP 字节流，mock 下返回一个最小可解压的 ZIP
  // （保持「下载」链路在纯前端调试时也能走通；包内容无实际意义）
  http.get(`${BASE}/files/export`, async ({ request }) => {
    await delay(400)
    const url = new URL(request.url)
    const root = url.searchParams.get('root') || 'workspace'
    const name = root.split(/[\\/]/).filter(Boolean).pop() || 'workspace'
    return new HttpResponse(emptyZip(name), {
      headers: {
        'Content-Type': 'application/zip',
        'Content-Disposition': `attachment; filename="${name}.zip"`,
      },
    })
  }),

  // ---------- 对话版本管理（只读，mock 数据仅用于前端调试） ----------
  // 真实实现里这些快照由后端在每轮对话结束时自动 git commit 产生；
  // mock 模式没有 git，这里返回一份固定的假数据，保证弹窗 UI 可以完整走通。
  http.get(`${BASE}/version/status`, async ({ request }) => {
    await delay(150)
    const url = new URL(request.url)
    const workspacePath = url.searchParams.get('workspacePath') || ''
    if (!workspacePath) {
      return ok({
        enabled: true,
        gitInstalled: true,
        installed: false,
        commitCount: 0,
        latest: null,
      })
    }
    return ok({
      enabled: true,
      gitInstalled: true,
      installed: true,
      repoPath: null,
      commitCount: 2,
      dirtyFiles: 0,
      latest: MOCK_COMMITS[0],
    })
  }),

  http.get(`${BASE}/version/commits`, async () => {
    await delay(150)
    return ok({ commits: MOCK_COMMITS, count: MOCK_COMMITS.length })
  }),

  // 某个会话的快照（已排除基线）：聊天区域用它显示本轮改动了几个文件。
  // mock 模式下没有真实的 messageId 关联，默认返回空列表（等价于「无变更 / 没装 git」），
  // 想看提示条效果时，把 MOCK_COMMITS 里某条的 messageId 填成 mock 消息 id 即可。
  http.get(`${BASE}/version/session-commits`, async ({ request }) => {
    await delay(150)
    const url = new URL(request.url)
    const sessionId = url.searchParams.get('sessionId') || ''
    const commits = MOCK_COMMITS.filter(
      (c) => !c.baseline && c.messageId != null && String(c.sessionId) === String(sessionId)
    )
    return ok({ commits, count: commits.length })
  }),

  // 清理空间（mock 下没有真实仓库，返回 0 释放量即可让 UI 走通）
  http.post(`${BASE}/version/gc`, async () => {
    await delay(300)
    return ok({ beforeBytes: 0, afterBytes: 0, freedBytes: 0, commitCount: MOCK_COMMITS.length })
  }),

  http.get(`${BASE}/version/commit`, async ({ request }) => {
    await delay(150)
    const url = new URL(request.url)
    const hash = url.searchParams.get('hash') || ''
    const files = MOCK_FILES[hash] || []
    return ok({ hash, files, fileCount: files.length })
  }),

  http.get(`${BASE}/version/file-diff`, async ({ request }) => {
    await delay(150)
    const url = new URL(request.url)
    const hash = url.searchParams.get('hash') || ''
    const p = url.searchParams.get('path') || ''
    const diff = (MOCK_FILES[hash] || []).find((f) => f.path === p)
    if (!diff) return fail('该快照里没有这个文件', 404)
    // base=worktree 时，「改后」那一侧应是磁盘上的当前内容，mock 里用另一份文本模拟
    const againstWorktree = url.searchParams.get('base') === 'worktree'
    return ok({
      path: p,
      status: diff.status,
      before: MOCK_DIFF_BEFORE[p] ?? '',
      after: againstWorktree
        ? (MOCK_DIFF_WORKTREE[p] ?? MOCK_DIFF_AFTER[p] ?? '')
        : (MOCK_DIFF_AFTER[p] ?? ''),
      beforeEmpty: diff.status === 'A',
      afterEmpty: diff.status === 'D',
      binary: false,
      truncated: false,
      limit: 400000,
    })
  }),

  // ---------- 会话 ----------
  http.get(`${BASE}/sessions`, async ({ request }) => {
    await delay(200)
    const url = new URL(request.url)
    const workspaceId = url.searchParams.get('workspaceId')
    return ok({ items: db.getSessions(workspaceId) })
  }),

  // 新建会话：path 为工作区文件夹，按路径复用/自动创建工作区
  http.post(`${BASE}/sessions`, async ({ request }) => {
    await delay(300)
    const body = await request.json().catch(() => ({}))
    const session = db.createSession(body.path)
    return session ? ok(session) : fail('创建失败', 400)
  }),

  // 按 uuid 查询会话（URL 深链用），放在 /:id 之前
  http.get(`${BASE}/sessions/by-uuid/:uuid`, async ({ params }) => {
    await delay(150)
    const session = db.getSessionByUuid(params.uuid)
    return session ? ok(session) : fail('会话不存在')
  }),

  http.get(`${BASE}/sessions/:id`, async ({ params }) => {
    await delay(150)
    const session = db.getSession(params.id)
    return session ? ok(session) : fail('会话不存在')
  }),

  // 为已存在但未绑定工作区的会话绑定文件夹
  http.post(`${BASE}/sessions/:id/workspace`, async ({ params, request }) => {
    await delay(200)
    const body = await request.json().catch(() => ({}))
    const session = db.bindSessionWorkspace(params.id, body.path)
    return session ? ok(session) : fail('会话不存在')
  }),

  // 导入到新对话继续：只复制对话正文到新会话，原会话不变
  http.post(`${BASE}/sessions/:id/handoff`, async ({ params }) => {
    await delay(300)
    const session = db.handoffSession(params.id)
    return session ? ok(session) : fail('会话不存在')
  }),

  http.patch(`${BASE}/sessions/:id`, async ({ params, request }) => {
    await delay(150)
    const body = await request.json().catch(() => ({}))
    const session = db.renameSession(params.id, body.title)
    return session ? ok(session) : fail('会话不存在')
  }),

  http.delete(`${BASE}/sessions/:id`, async ({ params }) => {
    await delay(150)
    return db.deleteSession(params.id) ? ok(null) : fail('会话不存在')
  }),

  // ---------- 消息 ----------
  http.get(`${BASE}/sessions/:id/messages`, async ({ params }) => {
    await delay(250)
    if (!db.getSession(params.id)) return fail('会话不存在')
    return ok({ items: db.getMessages(params.id) })
  }),

  // 会话是否正在生成（mock 无后台任务，恒为 false）
  http.get(`${BASE}/sessions/:id/messages/current`, async () => {
    await delay(80)
    return ok({ running: false })
  }),

  // 续播（mock 无后台生成任务，直接返回空流）
  http.get(`${BASE}/sessions/:id/messages/resume`, async () => {
    await delay(80)
    const empty = new ReadableStream({
      start(controller) {
        controller.close()
      },
    })
    return new HttpResponse(empty, {
      headers: {
        'Content-Type': 'text/event-stream',
        'Cache-Control': 'no-cache',
        Connection: 'keep-alive',
      },
    })
  }),

  // 发送消息：SSE 流式响应
  http.post(`${BASE}/sessions/:id/messages`, async ({ params, request }) => {
    const body = await request.json().catch(() => ({}))
    const sessionId = params.id
    if (!db.getSession(sessionId)) {
      return fail('会话不存在')
    }
    const userText = String(body.content || '').trim()
    if (!userText) return fail('消息内容不能为空', 400)

    // 先把用户消息写入数据层
    const userMsg = {
      id: db.nextId('m'),
      role: 'user',
      time: hhmm(),
      content: userText,
    }
    db.addMessage(sessionId, userMsg)
    // 未命名会话自动用首条消息命名（与后端行为一致）
    db.autoTitleSession(sessionId, userText)

    const reply = generateReply(userText)
    // 给工具补稳定 id，便于前端按 id 合并 running/done 状态
    const tools = (reply.tools || []).map((t, i) => ({ ...t, id: `t${Date.now()}-${i}` }))
    const assistantMsg = {
      id: db.nextId('m'),
      role: 'assistant',
      model: 'deepseek-v4.1',
      time: hhmm(),
      reasoning: reply.reasoning,
      tools,
      content: reply.content,
      stats: reply.stats,
      deliverables: reply.deliverables,
    }
    db.addMessage(sessionId, assistantMsg)

    const stream = new ReadableStream({
      async start(controller) {
        const emit = (event, data) => controller.enqueue(sseEvent(event, data))
        try {
          await delay(400)
          emit('reasoning_start', { summary: reply.reasoning.summary })
          for (const [i, step] of reply.reasoning.steps.entries()) {
            await delay(120)
            emit('reasoning_step', { index: i, title: step.title, detail: step.detail })
          }
          emit('reasoning_end', {})
          for (const tool of tools) {
            await delay(120)
            emit('tool', tool)
          }
          emit('message_start', {})
          for (const chunk of reply.chunks) {
            await delay(60)
            emit('message_delta', { text: chunk })
          }
          emit('stats', reply.stats)
          emit('done', { messageId: assistantMsg.id })
          controller.close()
        } catch (e) {
          emit('error', { message: 'mock 流式响应异常' })
          controller.close()
        }
      },
    })

    return new HttpResponse(stream, {
      headers: {
        'Content-Type': 'text/event-stream',
        'Cache-Control': 'no-cache',
        Connection: 'keep-alive',
      },
    })
  }),

  // 停止生成（mock 模式下生成体量很小，直接返回成功即可）
  http.post(`${BASE}/sessions/:id/messages/stop`, async () => {
    await delay(80)
    return ok(null)
  }),

  // ---------- 上下文 ----------
  http.get(`${BASE}/sessions/:id/context`, async ({ params }) => {
    await delay(120)
    return ok(db.getContext(params.id))
  }),

  // 手动压缩上下文（不限占用率：未达 80% 也可触发）
  http.post(`${BASE}/sessions/:id/context/compress`, async ({ params }) => {
    await delay(600)
    const res = db.compressSession(params.id)
    if (!res) return fail('会话不存在')
    if (res.error) return fail(res.error, 400)
    return ok(res)
  }),

  // ---------- 配置 ----------
  http.get(`${BASE}/config`, async () => {
    await delay(120)
    return ok(db.getConfig())
  }),

  http.patch(`${BASE}/config`, async ({ request }) => {
    await delay(120)
    const body = await request.json().catch(() => ({}))
    return ok(db.updateConfig(body))
  }),

  // ---------- 设置-全局记忆 ----------
  http.get(`${BASE}/settings/memories`, async () => {
    await delay(120)
    return ok(db.getMemories())
  }),

  http.get(`${BASE}/settings/memories/stats`, async () => {
    await delay(80)
    return ok(db.getMemoryStats())
  }),

  http.post(`${BASE}/settings/memories`, async ({ request }) => {
    await delay(150)
    const body = await request.json().catch(() => ({}))
    try {
      return ok(db.createMemory(body))
    } catch (e) {
      return fail(e.message, 400)
    }
  }),

  http.patch(`${BASE}/settings/memories/:id`, async ({ params, request }) => {
    await delay(150)
    const body = await request.json().catch(() => ({}))
    try {
      return ok(db.updateMemory(params.id, body))
    } catch (e) {
      return fail(e.message, 400)
    }
  }),

  http.delete(`${BASE}/settings/memories/:id`, async ({ params }) => {
    await delay(150)
    try {
      db.deleteMemory(params.id)
      return ok(null)
    } catch (e) {
      return fail(e.message, 404)
    }
  }),

  // 清空全部记忆（路径不含 id，与上面的单条删除区分）
  http.delete(`${BASE}/settings/memories`, async () => {
    await delay(200)
    return ok(db.clearMemories())
  }),
]
