// 登录状态管理：令牌存取 + 当前用户信息
//
// 为什么用 localStorage 而不是 Cookie：
//   本项目前后端分离、且后端默认只监听回环、靠 LocalAccessFilter + X-Auth-Token 做部署级防线，
//   没有同站 Cookie 的天然优势；用请求头传令牌可以避免 CSRF（浏览器不会自动附带自定义头），
//   也不需要在后端配 Cookie 的 SameSite/Domain。
//
// 注意：令牌可被 XSS 读走，因此前端对本项目返回的内容一律按不可信处理
// （markdown 已过 DOMPurify 清洗，见 utils/markdown.js）。

const TOKEN_KEY = 'dsh.auth.token'
const USER_KEY = 'dsh.auth.user'

/**
 * 管理后台的令牌 key。
 *
 * <p>两端刻意用不同的 key：同一浏览器里可以同时登录用户端与后台，
 * 互不顶掉对方的登录态。
 *
 * <p>但<b>Agent 对话页（/agent）是两端共用的入口</b>：管理员在后台点「体验」
 * 打开它时，浏览器里只有 admin 令牌，没有用户端令牌。若这里只认 TOKEN_KEY，
 * 管理员会被弹回登录页——而他要做的就是「验证一下刚配好的 Agent」，
 * 这个动作在后台发起，让他再登一次用户端是荒谬的。
 *
 * <p>因此读取顺序是：先用户端令牌，没有再退到 admin 令牌。
 * <b>只在读取时回退，不在写入时合并</b>：两套令牌的登录/登出语义必须保持独立，
 * 否则一边登出会意外踢掉另一边。
 */
const ADMIN_TOKEN_KEY = 'dsh.admin.token'

/** 读取令牌；无则返回空串。 */
export function getToken() {
  try {
    const own = localStorage.getItem(TOKEN_KEY)
    if (own) return own
    // 回退到 admin 令牌：仅供 /agent 这类两端共用页面使用
    return localStorage.getItem(ADMIN_TOKEN_KEY) || ''
  } catch {
    // 隐私模式/禁用存储时 localStorage 会抛异常：退化成「未登录」而不是白屏
    return ''
  }
}

/** 是否已登录（仅看本地有没有令牌，有效性由后端校验）。 */
export function isLoggedIn() {
  return !!getToken()
}

/** 保存登录结果。 */
export function saveAuth(token, user) {
  try {
    localStorage.setItem(TOKEN_KEY, token)
    localStorage.setItem(USER_KEY, JSON.stringify(user || null))
  } catch {
    /* 存储不可用时忽略：本次会话仍可用内存态，刷新后需重新登录 */
  }
}

/** 读取缓存的用户信息（可能为 null）。 */
export function getCachedUser() {
  try {
    const raw = localStorage.getItem(USER_KEY)
    return raw ? JSON.parse(raw) : null
  } catch {
    return null
  }
}

/** 清除登录状态。 */
export function clearAuth() {
  try {
    localStorage.removeItem(TOKEN_KEY)
    localStorage.removeItem(USER_KEY)
  } catch {
    /* 同上 */
  }
}

/**
 * 统一的鉴权请求封装。
 *
 * <p>与 api/index.js 的 request 分开是因为：那边是业务接口，这边只管登录相关，
 * 且要在 401 时集中做「清登录态 + 跳登录页」，避免每个调用点各写一遍。
 */
async function authRequest(path, options = {}) {
  const token = getToken()
  const headers = { 'Content-Type': 'application/json', ...(options.headers || {}) }
  if (token) headers['X-Auth-Token'] = token

  let res
  try {
    res = await fetch(`/api/v1/auth${path}`, { ...options, headers })
  } catch (e) {
    const err = new Error('连不上后端服务，请确认服务正在运行')
    err.status = 0
    throw err
  }
  const body = await res.json().catch(() => null)
  if (!res.ok || !body || body.code !== 0) {
    const err = new Error(body?.message || `请求失败（HTTP ${res.status}）`)
    err.status = res.status
    err.code = body?.code ?? res.status
    throw err
  }
  return body.data
}

/** 登录。 */
export async function login(username, password) {
  const data = await authRequest('/login', {
    method: 'POST',
    body: JSON.stringify({ username, password }),
  })
  saveAuth(data.token, data.user)
  return data
}

/** 拉取当前登录用户（用于校验本地令牌是否仍有效）。 */
export async function fetchMe() {
  return authRequest('/me')
}

/** 修改自己的口令。 */
export async function changePassword(oldPassword, newPassword) {
  return authRequest('/change-password', {
    method: 'POST',
    body: JSON.stringify({ oldPassword, newPassword }),
  })
}

/** 登出（清本地状态；无状态令牌在服务端没有需要作废的东西）。 */
export async function logout() {
  try {
    await authRequest('/logout', { method: 'POST' })
  } catch {
    // 后端不可达也要能退出本地登录态
  }
  clearAuth()
}
