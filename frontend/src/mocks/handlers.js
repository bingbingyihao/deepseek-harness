// MSW 请求处理器：实现 docs/api.md 定义的全部接口
import { http, HttpResponse, delay } from 'msw'
import * as db from './db.js'
import { generateReply } from './generator.js'

const BASE = '/api/v1'

const ok = (data) => HttpResponse.json({ code: 0, message: 'ok', data })
const fail = (message, status = 404) =>
  HttpResponse.json({ code: status, message, data: null }, { status })

const encoder = new TextEncoder()
const sseEvent = (event, data) =>
  encoder.encode(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`)

// 格式化当前时间为 HH:mm
function hhmm() {
  const d = new Date()
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
}

export const handlers = [
  // ---------- 工作区（只读列表 + 目录浏览）----------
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
]
