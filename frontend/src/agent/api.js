// Agent 对话页的 API 客户端。
//
// 为什么单独一个文件而不是加进 api/index.js：
//   api/index.js 是「管理模式」的全部接口，已经五百多行；Agent 页只用其中很小一部分。
//   分开之后，这个文件里出现什么调用就代表「Agent 页能做什么」——一眼可核对，
//   也不容易在改动时把管理模式的路径与 Agent 路径写混（两边的错误后果完全不同）。
//
// 注意：这里刻意<b>不</b>导出「新建管理模式会话」「选择工作目录」这类能力。
// Agent 页的产品定位是「受限的通用场景」，多一个入口就多一个绕过 Agent 边界的可能。

import { getToken } from '../utils/auth.js'

const BASE = '/api/v1/agent-chat'

/** 把底层异常翻译成用户能看懂的话（与 api/index.js 的 friendlyMessage 同口径）。 */
function friendlyMessage(status, serverMessage) {
  if (serverMessage && /[\u4e00-\u9fa5]/.test(serverMessage)) return serverMessage
  if (status === 0) return '连不上后端服务，请确认服务正在运行、地址和端口正确'
  if (status === 401) return '登录状态已失效，请重新登录'
  if (status === 403) return '没有访问权限：该操作需要更高权限'
  if (status === 404) return '要访问的资源不存在（可能已被删除）'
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

export const agentApi = {
  /** 我能用的 Agent 列表（左侧栏）。 */
  listAgents: () => request('/agents'),

  /** 进入某个 Agent 前的初始化信息：卡片 + 可选模型 + 能力上限。 */
  getOptions: (agentId) => request(`/agents/${agentId}/options`),

  /** 该 Agent 下我的会话列表。 */
  listSessions: (agentId) => request(`/agents/${agentId}/sessions`),

  /** 新建对话（服务端会自动开一个独立目录）。 */
  createSession: (agentId) =>
    request(`/agents/${agentId}/sessions`, { method: 'POST', body: '{}' }),

  /** 会话详情 + 历史消息。 */
  getSession: (agentId, sessionId) => request(`/agents/${agentId}/sessions/${sessionId}`),

  /** 删除会话（软删除，并清理它自己的目录）。 */
  deleteSession: (agentId, sessionId) =>
    request(`/agents/${agentId}/sessions/${sessionId}`, { method: 'DELETE' }),

  /** 清空该会话的记录（保留会话本身，可以继续聊）。 */
  clearMessages: (agentId, sessionId) =>
    request(`/agents/${agentId}/sessions/${sessionId}/messages`, { method: 'DELETE' }),

  /** 停止当前生成。 */
  stop: (agentId, sessionId) =>
    request(`/agents/${agentId}/sessions/${sessionId}/stop`, { method: 'POST' }),
}

/**
 * 读取 SSE 事件流（与 api/index.js 的实现同构）。
 *
 * handlers 的 key 是事件名，值是处理函数；`__cursor` 用于接收游标。
 * 后端每条事件的 data 是 JSON；解析失败按文本处理（避免一个脏事件把整条流打断）。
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
  const res = await safeFetch(`${BASE}/agents/${agentId}/sessions/${sessionId}/messages`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...authHeader() },
    body: JSON.stringify({ content, model: options.model || null }),
    signal: options.signal,
  })
  if (!res.ok) {
    const err = await res.json().catch(() => null)
    const e = new Error(friendlyMessage(res.status, err?.message))
    e.status = res.status
    throw e
  }
  await readEventStream(res, handlers)
}
