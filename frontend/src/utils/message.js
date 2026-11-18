// 全局轻提示（toast）：由 FeedbackHost 渲染，任意组件调用 showMessage() 即可
import { reactive } from 'vue'

export const messageState = reactive([])

let seed = 0

/** 同类提示的合并窗口：这段时间内重复出现同样的话就累加次数，而不是再弹一条。 */
const MERGE_WINDOW_MS = 2500

/** 同时最多显示几条：多了会盖满屏幕，反而看不清。 */
const MAX_VISIBLE = 4

/**
 * 显示一条轻提示。
 *
 * <p>两类提示的行为刻意不同：
 * <ul>
 *   <li><b>成功/普通提示</b>：自动消失。短时间内重复出现「同一句话」时合并计数
 *       （「已删除 3 个会话」这类连发不会把上一条顶掉）；
 *   <li><b>错误提示</b>：<b>不自动消失</b>，必须用户手动关掉。错误信息往往需要照着去处理
 *       （看日志、改配置），一闪而过等于没说；而且连着出错时，后一条盖掉前一条会丢掉关键线索。
 * </ul>
 *
 * @param {string} text 提示内容
 * @param {'success'|'error'|'info'} type 类型
 * @param {number} [duration] 自动消失毫秒数；错误类型忽略此参数
 */
export function showMessage(text, type = 'success', duration = 2200) {
  const isError = type === 'error'
  const now = Date.now()

  // 合并：同类型 + 同文案，且在合并窗口内 → 只累加次数并续期
  const existing = messageState.find(
    (m) => m.type === type && m.text === text && now - m.at <= MERGE_WINDOW_MS
  )
  if (existing) {
    existing.count = (existing.count || 1) + 1
    existing.at = now
    if (existing.timer) clearTimeout(existing.timer)
    if (!isError) {
      existing.timer = setTimeout(() => dismissMessage(existing.id), duration)
    }
    return existing.id
  }

  const id = ++seed
  const item = { id, type, text, count: 1, at: now, timer: null }
  messageState.push(item)
  // 超出可见上限时挤掉最早的一条（错误提示优先保留）
  trimVisible()
  if (!isError) {
    item.timer = setTimeout(() => dismissMessage(id), duration)
  }
  return id
}

/**
 * 超出可见上限时移除最早的一条。
 *
 * <p>优先移除自动消失类（成功/信息），实在没有才动错误——错误是需要用户处理的信息，
 * 不该被一串「已保存」挤走。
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
