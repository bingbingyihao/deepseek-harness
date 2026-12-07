// Agent 页与后端之间的数据形状适配（零依赖，可在 node 里直接测）。
//
// 为什么单独成一个模块：这里守的是「后端返回结构与前端假设一致」这条契约。
// 上一版就因为没对上一层结构，导致左侧会话列表点击无反应、标题全空、
// 地址栏也带不上会话 id —— 而 eslint 与 check:sfc 都发现不了这类错位，
// 只有真的跑起来点一下才暴露。抽出来之后，形状规则可以被机械验证。

/**
 * 把会话列表接口返回的条目摊平成会话对象。
 *
 * <p>后端 {@code GET /agent-chat/agents/{id}/sessions} 返回的是
 * {@code [{ session: {...}, readOnly: bool }, ...]}（见 ChatSessionView），
 * 而侧栏要的是会话本身的 {@code id / uuid / title / updatedAt}。
 *
 * <p>兼容两种形态是刻意的：若后端哪天直接把 items 改成会话数组，
 * 这里不用跟着改；当前形态下则必须解一层。
 *
 * @param {object|null} item 列表条目
 * @returns {object|null} 会话对象；没有 id 的条目返回 null（无法选中/删除的死条目）
 */
export function unwrapSession(item) {
  if (!item || typeof item !== 'object') return null
  const s = item.session || item
  if (!s || typeof s !== 'object') return null
  return s.id != null ? s : null
}

/**
 * 摊平整个列表，并丢掉无法使用的条目。
 *
 * @param {Array} items 接口返回的 items
 * @returns {Array} 会话对象数组
 */
export function unwrapSessionList(items) {
  if (!Array.isArray(items)) return []
  return items.map(unwrapSession).filter(Boolean)
}

/**
 * 在会话列表里按 uuid 找一条（地址栏恢复时用）。
 *
 * @param {Array} list 已摊平的会话数组
 * @param {string|null} uuid
 * @returns {object|null}
 */
export function findByUuid(list, uuid) {
  if (!Array.isArray(list) || !uuid) return null
  return list.find((s) => s && s.uuid === uuid) || null
}

/**
 * 拼地址栏路径。
 *
 * <p>形态照 App.vue 的 / 与 /session/{uuid}：
 * {@code /agent/{id}} 表示「打开了某个 Agent 还没选会话」，
 * {@code /agent/{id}/session/{uuid}} 表示「正在看某条会话」。
 * 用 uuid 而不是自增 id：与会话页同一套语义，刷新与分享都落到同一条。
 *
 * @param {number|null} agentId
 * @param {string|null} sessionUuid
 * @returns {string}
 */
export function agentPath(agentId, sessionUuid) {
  if (!agentId) return '/agent'
  return sessionUuid ? `/agent/${agentId}/session/${sessionUuid}` : `/agent/${agentId}`
}
