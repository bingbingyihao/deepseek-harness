// API 客户端：封装 /api/v1 下的 REST 请求与 SSE 流式对话
// 接口定义见 docs/api.md

const BASE = '/api/v1'

async function request(path, options = {}) {
  const res = await fetch(`${BASE}${path}`, {
    headers: { 'Content-Type': 'application/json' },
    ...options,
  })
  if (!res.ok) {
    const err = await res.json().catch(() => null)
    throw new Error(err?.message || `请求失败（${res.status}）`)
  }
  const body = await res.json()
  if (body.code !== 0) throw new Error(body.message || '请求失败')
  return body.data
}

export const api = {
  // 工作区
  getWorkspaces: () => request('/workspaces'),

  // 会话
  getSessions: (workspaceId) =>
    request(`/sessions${workspaceId ? `?workspaceId=${encodeURIComponent(workspaceId)}` : ''}`),
  createSession: (title) =>
    request('/sessions', { method: 'POST', body: JSON.stringify({ title }) }),
  getSession: (id) => request(`/sessions/${id}`),
  getSessionByUuid: (uuid) => request(`/sessions/by-uuid/${encodeURIComponent(uuid)}`),
  renameSession: (id, title) =>
    request(`/sessions/${id}`, { method: 'PATCH', body: JSON.stringify({ title }) }),
  deleteSession: (id) => request(`/sessions/${id}`, { method: 'DELETE' }),

  // 消息
  getMessages: (id) => request(`/sessions/${id}/messages`),

  // 上下文
  getContext: (id) => request(`/sessions/${id}/context`),

  // 配置
  getConfig: () => request('/config'),
  updateConfig: (patch) => request('/config', { method: 'PATCH', body: JSON.stringify(patch) }),
}

// 发送消息并消费 SSE 事件流。handlers 形如 { [eventName]: (data) => void }
export async function streamChat(sessionId, content, handlers) {
  const res = await fetch(`${BASE}/sessions/${sessionId}/messages`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ content }),
  })
  if (!res.ok) {
    const err = await res.json().catch(() => null)
    throw new Error(err?.message || `发送失败（${res.status}）`)
  }
  if (!res.body) throw new Error('当前环境不支持流式响应')

  const reader = res.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''

  while (true) {
    const { done, value } = await reader.read()
    if (done) break
    buffer += decoder.decode(value, { stream: true })
    let sep
    // 按空行拆分 SSE 帧
    while ((sep = buffer.indexOf('\n\n')) !== -1) {
      const frame = buffer.slice(0, sep)
      buffer = buffer.slice(sep + 2)
      let event = 'message'
      const dataLines = []
      for (const line of frame.split('\n')) {
        if (line.startsWith('event:')) event = line.slice(6).trim()
        else if (line.startsWith('data:')) dataLines.push(line.slice(5).trim())
      }
      if (!dataLines.length) continue
      let data
      try {
        data = JSON.parse(dataLines.join('\n'))
      } catch {
        continue
      }
      handlers[event]?.(data)
    }
  }
}
