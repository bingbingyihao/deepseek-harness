// Agent 对话页的 API 客户端。
//
// 为什么不复用 frontend/src/api/index.js：
//   那份是「管理模式」的全部接口（五百多行），含选工作目录、项目群、回收站、
//   转正、版本快照等本页面刻意不提供的能力。混用会让「这个页面还能做什么」
//   无法从代码上看清——而本页面的产品定位正是「受限的通用场景」，
//   多一个入口就多一条绕过 Agent 边界的可能。
//
// 复用的只有纯协议层（SSE 帧解析思路同 api/index.js#readEventStream），
// 因为那是「怎么读流」，不是「能做什么」。

import { getToken } from '../utils/auth.js'

const BASE = '/api/v1'

/** 把底层异常翻译成用户能看懂的话（与管理模式 friendlyMessage 同口径）。 */
function friendlyMessage(status, serverMessage) {
  if (serverMessage && /[\u4e00-\u9fa5]/.test(serverMessage)) return serverMessage
  if (status === 0) return '连不上后端服务，请确认服务正在运行、地址和端口正确'
  if (status === 401) return '登录状态已失效，请重新登录'
  if (status === 403) return '没有访问权限：该操作需要更高权限'
  if (status === 404) return '要访问的资源不存在（可能已被删除或未发布给你）'
  if (status === 409) return '该 Agent 已停止服务，你仍可查看历史对话'
  if (status === 429) return '请求太频繁或同时进行的任务过多，请稍等一会儿再试'
  if (status >= 500) return '服务端出错了，请稍后重试；若持续出现请查看后端日志'
  if (serverMessage) return serverMessage
  return `请求失败（HTTP ${status}）`
}

async function safeFetch(url, options) {
  try {
    return await fetch(url, options)
  } catch (e) {
    const err = new Error(friendlyMessage(0, null))
    err.code = 0
    err.status = 0
    err.cause = e
    throw err
  }
}

function authHeader() {
  const token = getToken()
  return token ? { 'X-Auth-Token': token } : {}
}

async function request(path, options = {}) {
  const res = await safeFetch(`${BASE}${path}`, {
    ...options,
    headers: { 'Content-Type': 'application/json', ...authHeader(), ...(options.headers || {}) },
  })
  const body = await res.json().catch(() => null)
  if (!res.ok || !body || body.code !== 0) {
    const err = new Error(friendlyMessage(res.status, body?.message))
    err.code = body?.code ?? res.status
    err.status = res.status
    throw err
  }
  return body.data
}
/** 对话页接口：只有「用 Agent 聊天」这一组能力。 */
export const agentChatApi = {
  /** 我能对话的 Agent 列表（被授权的已发布 + 我自己的草稿）。 */
  listAgents: () => request('/agent-chat/agents'),

  /** 进入某个 Agent 的初始化信息：卡片 + 可选模型 + 能力上限。 */
  getOptions: (agentId) => request(`/agent-chat/agents/${agentId}/options`),

  /** 该 Agent 下我的会话列表。 */
  listSessions: (agentId) => request(`/agent-chat/agents/${agentId}/sessions`),

  /** 新建对话（服务端自动在 Agent 目录下开一个独立子目录）。 */
  createSession: (agentId) =>
    request(`/agent-chat/agents/${agentId}/sessions`, { method: 'POST', body: '{}' }),

  /** 会话详情 + 历史消息。 */
  getSession: (agentId, sessionId) =>
    request(`/agent-chat/agents/${agentId}/sessions/${sessionId}`),

  /** 清空该会话的记录（保留会话本身，可以继续聊）。 */
  clearMessages: (agentId, sessionId) =>
    request(`/agent-chat/agents/${agentId}/sessions/${sessionId}/messages`, { method: 'DELETE' }),

  /** 删除会话（软删除，并清理它自己的工作目录）。 */
  deleteSession: (agentId, sessionId) =>
    request(`/agent-chat/agents/${agentId}/sessions/${sessionId}`, { method: 'DELETE' }),

  /** 停止当前生成。 */
  stop: (agentId, sessionId) =>
    request(`/agent-chat/agents/${agentId}/sessions/${sessionId}/stop`, { method: 'POST' }),

  /**
   * 重命名会话。
   *
   * <p>走 Agent 前缀而不是 {@code PATCH /sessions/{id}}：后者对 Agent 会话返回 404
   * （见 {@code SessionController#requireManageableSession}），那是「管理模式不碰 Agent 会话」
   * 的边界。本方法此前<b>根本没定义</b>，于是侧栏重命名会抛
   * {@code agentChatApi.renameSession is not a function} —— 界面只弹一句「重命名失败」。
   */
  renameSession: (agentId, sessionId, title) =>
    request(`/agent-chat/agents/${agentId}/sessions/${sessionId}`, {
      method: 'PATCH',
      body: JSON.stringify({ title }),
    }),

  // ---------- 上下文（与普通会话对齐的四件事） ----------

  /** 上下文占用（k tokens）。 */
  getContext: (agentId, sessionId) =>
    request(`/agent-chat/agents/${agentId}/sessions/${sessionId}/context`),

  /** 手动压缩上下文：把已有对话汇总成摘要，作为后续对话的上下文起点。 */
  compressContext: (agentId, sessionId) =>
    request(`/agent-chat/agents/${agentId}/sessions/${sessionId}/context/compress`, {
      method: 'POST',
    }),

  /**
   * 生成过程中追加补充说明（不中断本轮，下一个轮次边界注入）。
   *
   * <p>返回 {@code { applied, running }}：applied=0 表示当时没有在跑的任务。
   */
  supplement: (agentId, sessionId, content) =>
    request(`/agent-chat/agents/${agentId}/sessions/${sessionId}/messages/supplement`, {
      method: 'POST',
      body: JSON.stringify({ content }),
    }),

  /**
   * 导入到新对话继续：把对话正文复制到同 Agent 下的新会话（原会话不变）。
   *
   * <p>新会话会拿到自己的沙箱目录，不与源会话共用（见 {@code SessionService#handoffToAgent}）。
   */
  handoff: (agentId, sessionId) =>
    request(`/agent-chat/agents/${agentId}/sessions/${sessionId}/handoff`, { method: 'POST' }),

  /** 我拥有的 Agent（含已下架）——用于「我的 Agent」管理与从会话转出后的回看。 */
  listMyAgents: () => request('/my-agents'),

  /** 把某个会话转成我的 Agent（草稿态，只有自己能用）。 */
  createFromSession: (sessionId, name) =>
    request(`/my-agents/from-session/${sessionId}`, {
      method: 'POST',
      body: JSON.stringify({ name: name || null }),
    }),
}

/**
 * 读取 SSE 事件流。
 *
 * handlers 的 key 是事件名，值是处理函数；`__cursor` 用于接收游标。
 * 后端每条事件的 data 是 JSON；解析失败按文本处理（一个脏事件不该打断整条流）。
 */
async function readEventStream(res, handlers = {}) {
  const reader = res.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let eventName = 'message'
  let dataLines = []
  let handlerError = null

  const dispatch = () => {
    if (!dataLines.length) return
    const raw = dataLines.join('\n')
    dataLines = []
    const handler = handlers[eventName]
    let payload = raw
    try {
      payload = JSON.parse(raw)
    } catch {
      /* 不是 JSON 就原样传字符串 */
    }
    if (typeof handler === 'function') {
      try {
        handler(payload)
      } catch (e) {
        if (!handlerError) handlerError = e
      }
    }
    eventName = 'message'
  }

  while (true) {
    const { done, value } = await reader.read()
    if (done) break
    buffer += decoder.decode(value, { stream: true })
    let idx
    while ((idx = buffer.indexOf('\n')) >= 0) {
      let line = buffer.slice(0, idx)
      buffer = buffer.slice(idx + 1)
      if (line.endsWith('\r')) line = line.slice(0, -1)
      if (line === '') {
        dispatch()
        continue
      }
      if (line.startsWith(':')) continue // 心跳注释
      if (line.startsWith('event:')) {
        eventName = line.slice(6).trim()
      } else if (line.startsWith('data:')) {
        dataLines.push(line.slice(5).replace(/^ /, ''))
      }
    }
  }
  dispatch()
  if (handlerError) throw handlerError
}

/**
 * 发送一条消息（SSE 流式）。
 *
 * @param {number} agentId Agent id
 * @param {number} sessionId 会话 id
 * @param {string} content 用户输入
 * @param {object} handlers 事件处理表
 * @param {{model?: string, signal?: AbortSignal}} options 本次选中的模型与中断信号
 */
export async function streamAgentChat(agentId, sessionId, content, handlers, options = {}) {
  const res = await safeFetch(
    `${BASE}/agent-chat/agents/${agentId}/sessions/${sessionId}/messages`,
    {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...authHeader() },
      body: JSON.stringify({ content, model: options.model || null }),
      signal: options.signal,
    }
  )
  if (!res.ok) {
    const err = await res.json().catch(() => null)
    const e = new Error(friendlyMessage(res.status, err?.message))
    e.status = res.status
    throw e
  }
  await readEventStream(res, handlers)
}
