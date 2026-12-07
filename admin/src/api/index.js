// 管理端 API 客户端
//
// 与用户端的 frontend/src/api/index.js 分开维护：
//   两边只共享「登录」这一件事，业务接口完全不重叠（后台全是 /api/v1/admin/**）。
//   共用一份反而会让「改用户端时不小心动到后台」的风险变高。

const BASE = '/api/v1'
const TOKEN_KEY = 'dsh.admin.token'
const USER_KEY = 'dsh.admin.user'

/** 读取令牌。管理端刻意用独立 key：同一浏览器里可以同时登录用户端与后台。 */
export function getToken() {
  try {
    return localStorage.getItem(TOKEN_KEY) || ''
  } catch {
    return ''
  }
}

export function getCachedUser() {
  try {
    const raw = localStorage.getItem(USER_KEY)
    return raw ? JSON.parse(raw) : null
  } catch {
    return null
  }
}

function saveAuth(token, user) {
  try {
    localStorage.setItem(TOKEN_KEY, token)
    localStorage.setItem(USER_KEY, JSON.stringify(user || null))
  } catch {
    /* 存储不可用时忽略 */
  }
}

export function clearAuth() {
  try {
    localStorage.removeItem(TOKEN_KEY)
    localStorage.removeItem(USER_KEY)
  } catch {
    /* 同上 */
  }
}

/** 后端业务错误 → 用户能看懂的提示。 */
function friendlyMessage(status, serverMessage) {
  // 后端给的是中文具体原因（如「用户名或口令错误」），原样用
  if (serverMessage && /[\u4e00-\u9fa5]/.test(serverMessage)) return serverMessage
  if (status === 0) return '连不上后端服务，请确认服务正在运行'
  if (status === 401) return '登录已过期，请重新登录'
  if (status === 403) return '需要管理员权限'
  if (status === 404) return '要访问的资源不存在'
  if (status >= 500) return '服务端出错了，请稍后重试'
  return serverMessage || `请求失败（HTTP ${status}）`
}

/**
 * 401 回调：由 App 注册，用于「令牌失效 → 回登录页」。
 *
 * <p>为什么不在这里直接跳转：本模块不该知道页面长什么样；
 * 且集中处理能避免每个调用点各写一遍跳逻辑。
 */
let onUnauthorized = null
export function setUnauthorizedHandler(fn) {
  onUnauthorized = fn
}

async function request(path, options = {}) {
  const token = getToken()
  const headers = { ...(options.headers || {}) }
  if (options.body) headers['Content-Type'] = 'application/json'
  if (token) headers['X-Auth-Token'] = token

  let res
  try {
    res = await fetch(`${BASE}${path}`, { ...options, headers })
  } catch (e) {
    const err = new Error(friendlyMessage(0, null))
    err.status = 0
    throw err
  }
  const body = await res.json().catch(() => null)
  if (!res.ok || !body || body.code !== 0) {
    // 401/403 统一交给上层：清登录态并回登录页，而不是让用户对着空表格发呆
    if (res.status === 401 && onUnauthorized) onUnauthorized()
    const err = new Error(friendlyMessage(res.status, body?.message))
    err.status = res.status
    err.code = body?.code ?? res.status
    throw err
  }
  return body.data
}

/** 登录（走与用户端相同的 auth 接口，只是额外要求 admin 角色）。 */
export async function login(username, password) {
  const data = await request('/auth/login', {
    method: 'POST',
    body: JSON.stringify({ username, password }),
  })
  if (!data.isAdmin) {
    // 明确拒绝而不是「登进去但什么都点不动」：后者会让人以为是权限配置错了
    const err = new Error('该账号不是管理员，无法进入后台')
    err.status = 403
    throw err
  }
  saveAuth(data.token, data.user)
  return data
}

/** 当前登录用户（用于校验令牌是否仍有效）。 */
export function fetchMe() {
  return request('/auth/me')
}

export async function logout() {
  try {
    await request('/auth/logout', { method: 'POST' })
  } catch {
    /* 后端不可达也要能退出本地登录态 */
  }
  clearAuth()
}

/** 后台接口集合。 */
export const adminApi = {
  // ---------- 概览 ----------
  overview: () => request('/admin/overview'),

  // ---------- 用户管理 ----------
  listUsers: (keyword, page, size) => {
    const params = new URLSearchParams({ page: String(page), size: String(size) })
    if (keyword) params.set('keyword', keyword)
    return request(`/admin/users?${params}`)
  },
  createUser: (payload) =>
    request('/admin/users', { method: 'POST', body: JSON.stringify(payload) }),
  updateUser: (id, payload) =>
    request(`/admin/users/${id}`, { method: 'PUT', body: JSON.stringify(payload) }),
  resetPassword: (id, password) =>
    request(`/admin/users/${id}/reset-password`, {
      method: 'POST',
      body: JSON.stringify({ password }),
    }),
  deleteUser: (id) => request(`/admin/users/${id}`, { method: 'DELETE' }),

  // ---------- Agent 管理 ----------
  //
  // 这一组接口在 /admin/agents 下（见后端 AdminAgentController）：
  // 创建/编辑属主自己的 Agent 走 /my-agents，而**发布（跨用户授权）只能是管理动作**，
  // 因此后台是「审核 + 授权」的工作台，不是唯一的创建入口。
  listAgents: (scope) => request(`/admin/agents?scope=${encodeURIComponent(scope || 'all')}`),
  agentDetail: (id) => request(`/admin/agents/${id}`),
  createAgent: (payload) =>
    request('/admin/agents', { method: 'POST', body: JSON.stringify(payload) }),
  updateAgent: (id, payload) =>
    request(`/admin/agents/${id}`, { method: 'PATCH', body: JSON.stringify(payload) }),
  publishAgent: (id, payload) =>
    request(`/admin/agents/${id}/publish`, { method: 'POST', body: JSON.stringify(payload) }),
  archiveAgent: (id) => request(`/admin/agents/${id}/archive`, { method: 'POST' }),
  unpublishAgent: (id) => request(`/admin/agents/${id}/unpublish`, { method: 'POST' }),
  revokeAgentGrant: (id, userId) =>
    request(`/admin/agents/${id}/grants/${userId}`, { method: 'DELETE' }),
  deleteAgent: (id) => request(`/admin/agents/${id}`, { method: 'DELETE' }),
  grantableUsers: () => request('/admin/agents/grantable-users'),

  // 技能 / 工具清单：这两个接口在用户侧前缀（/api/v1/my-agents/**）下。
  // 走同一套 request() 而不是在组件里手写 fetch，好处有三个：
  //   1) 复用 401 的统一处理（令牌失效会触发回登录页，而不是静默返回空列表）；
  //   2) 复用友好的错误文案；
  //   3) 清单只有一份实现，管理端与用户端不会出现「这边有那个工具、那边没有」。
  // 管理员自己也是用户，/my-agents 的语义对他完全成立（返回「他创建的 + 平台内置」）。
  agentSkills: () => request('/my-agents/skills'),
  agentTools: () => request('/my-agents/tools'),

  // ---------- 会话管理 ----------
  listSessions: (includeDeleted) =>
    request(`/admin/sessions?includeDeleted=${includeDeleted ? 'true' : 'false'}`),
  sessionDetail: (id) => request(`/admin/sessions/${id}`),
  deleteSession: (id) => request(`/admin/sessions/${id}`, { method: 'DELETE' }),
  // 恢复是写操作，必须 POST：GET 会被浏览器预取 / 扫描器批量请求，一次误扫就能把回收站全恢复
  restoreSession: (id) => request(`/admin/sessions/${id}/restore`, { method: 'POST' }),
  purgeSession: (id) => request(`/admin/sessions/${id}/purge`, { method: 'DELETE' }),

  // ---------- Token 消耗 ----------
  tokenSummary: () => request('/admin/token-usage/summary'),
  tokenUsage: (sessionId, userId, page, size) => {
    const params = new URLSearchParams({ page: String(page), size: String(size) })
    if (sessionId) params.set('sessionId', String(sessionId))
    if (userId) params.set('userId', String(userId))
    return request(`/admin/token-usage?${params}`)
  },
  tokenTrend: (days) => request(`/admin/token-usage/trend?days=${days}`),
  tokenByModel: () => request('/admin/token-usage/by-model'),
  tokenTopUsers: (limit) => request(`/admin/token-usage/top-users?limit=${limit}`),
}

/** 数字千分位（后台表格里读数字更省力）。 */
export function formatNumber(value) {
  const n = Number(value || 0)
  if (!Number.isFinite(n)) return '0'
  return n.toLocaleString('zh-CN')
}

/** 大数字缩写（token 数很大时表格不至于被撑爆）。 */
export function formatCompact(value) {
  const n = Number(value || 0)
  if (!Number.isFinite(n)) return '0'
  // 用普通数字而不是数字分隔符（1_000_000）：
  // ESLint 8 默认解析器按 ES2020 解析会报「Identifier directly after number」，
  // 语法本身浏览器能跑，但没必要为了一点可读性让整个 lint 失败。
  if (n >= 1000000) return `${(n / 1000000).toFixed(1)}M`
  if (n >= 1000) return `${(n / 1000).toFixed(1)}k`
  return String(n)
}

/**
 * 时间展示：统一成「yyyy-MM-dd HH:mm:ss」。
 *
 * <p>为什么不能直接 slice(0,16)：后端的 LocalDateTime 走 Jackson 的 JSR-310 序列化，
 * 输出的是 ISO 形式 {@code 2026-12-03T15:49:12.3364755}——直接截前 16 位会得到
 * {@code 2026-12-03T15:49}，既带一个不该露出的 T，也丢了秒。
 * （application.yml 里的 spring.jackson.date-format 只作用于 java.util.Date，
 * 对 LocalDateTime 无效，所以不能指望后端改成空格分隔。）
 *
 * <p>这里用正则解析而不是 new Date(...)：LocalDateTime 没有时区信息，
 * 交给 Date 解析会在不同环境下按本地时区换算，可能出现整体偏移几小时；
 * 而字符串本身已经是要展示的字面时间，原样拼装才是正确的。
 *
 * <p>兼容以下几种输入：带/不带小数秒、T 或空格分隔、只有日期、纯数字时间戳。
 */
export function formatTime(value) {
  if (!value) return '—'
  const s = String(value).trim()
  // trim 之后再判一次空：纯空格字符串能过上面的 !value，trim 后却成了空串
  if (!s) return '—'

  // ISO 形式：2026-12-03T15:49:12.3364755 / 2026-12-03 15:49:12 / 2026-12-03T15:49
  const m = s.match(/^(\d{4})-(\d{2})-(\d{2})(?:[T ](\d{2}):(\d{2})(?::(\d{2}))?)?/)
  if (m) {
    const [, y, mo, d, hh, mm, ss] = m
    // 只有日期（没有时分）时不要硬凑一个 00:00:00，那会让「没有值」看起来像「零点整」
    if (hh === undefined) return `${y}-${mo}-${d}`
    return `${y}-${mo}-${d} ${hh}:${mm}:${ss ?? '00'}`
  }

  // 兜底：数字时间戳（毫秒或秒）
  const n = Number(s)
  if (Number.isFinite(n) && n > 0) {
    const d = new Date(n < 1e11 ? n * 1000 : n)
    if (!Number.isNaN(d.getTime())) {
      const p = (x) => String(x).padStart(2, '0')
      return (
        `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ` +
        `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
      )
    }
  }

  // 都不匹配：原样返回，总比显示 — 更有助于排查
  return s
}
