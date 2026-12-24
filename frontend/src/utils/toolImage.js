// ============================================================
// 「待识别图片」的取图（图片识别工具卡点击查看原图）
// ------------------------------------------------------------
// 后端随工具卡下发的只是一份「引用」清单（kind + ref + name），不存 base64：
// 一张 10MB 的图 base64 后约 13MB，塞进 chat_message.tools 会直接撑爆列容量。
// 因此原图是「用户点了才去取」——取法按 kind 分四种，都在这里收口。
//
// 为什么抽成独立模块而不是写在 App.vue 里：Agent 页（agent/AgentApp.vue）同样会
// 渲染 MessageItem -> ToolCallCard，也就能用到图片识别。两处各写一份的话，
// 必然随着改动漂移（其中「附件必须带令牌 fetch」这一条尤其容易漏）。
// ============================================================

import { api } from '../api/index.js'
import { getToken } from './auth.js'

/**
 * 附件访问地址（与后端 ObjectStorageService#buildUrl 的相对地址一致）。
 *
 * <p>兼容几种写法：纯 key、`/api/v1/attachments/{key}`、完整绝对地址。
 */
export function attachmentUrl(key) {
  const cleaned = String(key || '')
    .replace(/^.*\/api\/v1\/attachments\//, '')
    .replace(/^\/+/, '')
  return `/api/v1/attachments/${cleaned}`
}

/** 图片请求用的认证头（复用 auth 模块的取令牌方式，避免钥存 key 不一致）。 */
function authHeader() {
  const token = getToken()
  return token ? { 'X-Auth-Token': token } : {}
}

/**
 * 解析一个图片引用，取回可直接放进 `<img src>` 的地址。
 *
 * <p><b>优先用后端解析好的 {@code url}</b>：待识别的图片常常不在本地 ——
 * 附件在对象存储（OSS/COS/S3，靠 key 访问）、或者干脆是一个公网链接。
 * 拼出可访问地址需要知道当前的存储配置（publicBase / endpoint+bucket），
 * 那只有后端知道，所以它在下发引用时就已解析好。
 * 这里的其余分支是「后端没解析出来时」的兜底，以及纯本地工作区路径的情形。
 *
 * @param {{kind?: string, ref?: string, url?: string, inline?: boolean, name?: string}} imageRef
 *   后端下发的引用
 * @param {{root?: string}} [options] root = 当前会话工作区根目录（工作区路径那类需要它）
 * @returns {Promise<{url: string, revoke?: () => void, note?: string}>}
 *   · url 为空 + note 有值 = 「这张图没法显示」的可读说明（内联图 / 未绑定工作区）
 *   · revoke 只有 blob 型地址才有（调用方在组件销毁时释放，避免内存泄漏）
 */
export async function resolveToolImage(imageRef, options = {}) {
  if (!imageRef) {
    return { url: '', note: '这张图片没有可回取的地址。' }
  }
  // 内联图（粘贴的 data URL）：base64 不入库，只能给一句说明
  if (!imageRef.ref) {
    if (imageRef.inline) {
      return { url: '', note: '这张图是直接粘贴的内联图片，原图内容没有保存在记录里。' }
    }
    return { url: '', note: '这张图片没有可回取的地址。' }
  }
  const kind = imageRef.kind || 'path'
  const ref = String(imageRef.ref || '')
  const resolved = String(imageRef.url || '')

  // ① 后端已给出可访问地址（对象存储的 publicBase / bucket 直链 / 代理下载路径）：
  //    直接用，不必再问一次接口。
  if (resolved) {
    // 只有「后端代理下载」这种同源相对路径需要带令牌（<img src> 带不上请求头），
    // 其余（公网直链 / OSS 公开前缀）都是匿名可读的绝对地址，直接给浏览器。
    if (!/^https?:\/\//i.test(resolved)) {
      return await blobUrl(resolved)
    }
    return { url: resolved }
  }

  if (kind === 'url') {
    // 公网图片：本来就是可直连的地址（后端做过 allow_remote 校验）
    return { url: ref }
  }

  if (kind === 'attachment') {
    // 附件下载路径不在「允许查询参数令牌」的白名单里（见后端 AuthFilter.TOKEN_IN_QUERY_PATHS），
    // `<img src>` 带不上 X-Auth-Token 会 401。这里用 fetch + 请求头取回 blob 再包成
    // object URL —— 比放宽令牌白名单更稳妥（URL 里不出现令牌）。
    return await blobUrl(attachmentUrl(ref))
  }

  // ② 工作区路径：走既有的图片预览通道（需要 root + 短时效下载令牌）
  const root = options.root || ''
  if (!root) {
    return { url: '', note: '当前会话未绑定工作区目录，无法回取这张图片。' }
  }
  const { token } = await api.createDownloadToken()
  return { url: api.filePreviewUrl(root, ref, token || '') }
}

/**
 * 用带认证头的 fetch 取回图片再包成 object URL。
 *
 * <p>这些地址（附件代理下载 / files/preview）都要求登录态，而 `<img src>`
 * 是浏览器直发请求、带不上 X-Auth-Token，直接放 src 会 401。
 */
async function blobUrl(path) {
  const resp = await fetch(path, { headers: authHeader() })
  if (!resp.ok) throw new Error(`读取图片失败（HTTP ${resp.status}）`)
  const blob = await resp.blob()
  const url = URL.createObjectURL(blob)
  return { url, revoke: () => URL.revokeObjectURL(url) }
}
