// 全局轻提示（toast）：由 FeedbackHost 渲染，任意组件调用 showMessage() 即可
import { reactive } from 'vue'

export const messageState = reactive([])

let seed = 0

/** 同类提示的合并窗口：这段时间内重复出现同样的话就累加次数，而不是再弹一条。 */
const MERGE_WINDOW_MS = 2500

/** 同时最多显示几条：多了会盖满屏幕，反而看不清。 */
const MAX_VISIBLE = 4

/** 成功/信息类提示的默认存活时间。 */
const DEFAULT_DURATION_MS = 2200

/**
 * 错误提示的默认存活时间：比成功提示长得多，但**仍然会自动消失**。
 *
 * <p>曾经的设计是「错误永久停留，必须手动关」——理由是要让人看清错误。
 * 实际用下来这个取舍是错的：报错常常连续出现（一次请求失败会牵出好几条），
 * 于是屏幕上叠了一片永不消失的红条，把真正的界面全挡住了；
 * 而且用户关掉一条、下一条还在，最后干脆不看了。
 *
 * <p>5 秒足够读完一句具体的错误（本项目的错误文案都很短），
 * 同时保证屏幕能自己恢复干净。真要看细节有后端日志，
 * 提示的职责只是「让你知道刚才那一步没成」。
 */
const ERROR_DURATION_MS = 5000

/**
 * 显示一条轻提示。
 *
 * <p>成功/失败都自动消失，只是时长不同（失败留得更久）。
 * 短时间内重复出现「同一句话」时合并计数并续期，
 * 「已删除 3 个会话」这类连发不会把上一条顶掉。
 *
 * @param {string} text 提示内容
 * @param {'success'|'error'|'info'} type 类型
 * @param {number} [duration] 自动消失毫秒数；不传时按类型取默认值
 */
export function showMessage(text, type = 'success', duration) {
  const isError = type === 'error'
  // 显式传了 duration 就尊重它；否则按类型取默认
  const ttl = duration != null ? duration : isError ? ERROR_DURATION_MS : DEFAULT_DURATION_MS
  const now = Date.now()

  // 合并：同类型 + 同文案，且在合并窗口内 → 只累加次数并续期
  const existing = messageState.find(
    (m) => m.type === type && m.text === text && now - m.at <= MERGE_WINDOW_MS
  )
  if (existing) {
    existing.count = (existing.count || 1) + 1
    existing.at = now
    // 续期：重新计满 ttl，避免「第一次出现后 2 秒就消失」而不是从最后一条算起
    if (existing.timer) clearTimeout(existing.timer)
    existing.timer = setTimeout(() => dismissMessage(existing.id), ttl)
    return existing.id
  }

  const id = ++seed
  const item = { id, type, text, count: 1, at: now, timer: null }
  messageState.push(item)
  // 超出可见上限时挤掉最早的一条（错误提示优先保留）
  trimVisible()
  item.timer = setTimeout(() => dismissMessage(id), ttl)
  return id
}

/**
 * 超出可见上限时移除最早的一条。
 *
 * <p>优先移除会自动消失的「成功/信息」类，实在没有才动错误——
 * 错误是刚发生的事、更需要被看到，不该被一串「已保存」挤走。
 */
function trimVisible() {
  if (messageState.length <= MAX_VISIBLE) return
  const removable = messageState.find((m) => m.type !== 'error') || messageState[0]
  if (removable) dismissMessage(removable.id)
}

export function dismissMessage(id) {
  const i = messageState.findIndex((m) => m.id === id)
  if (i !== -1) {
    const [gone] = messageState.splice(i, 1)
    if (gone?.timer) clearTimeout(gone.timer)
  }
}

/** 清空全部提示（切换会话等场景可调用）。 */
export function clearMessages() {
  for (const m of [...messageState]) dismissMessage(m.id)
}
