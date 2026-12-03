// 全局轻提示（toast）—— 管理端
//
// 之前的做法是把一句提示塞进内容区顶部（一个 badge），问题很明显：
//   · 提示跟着页面滚动，操作发生在表格底部时根本看不见；
//   · 它占着文档流，页面会因提示出现/消失而跳动；
//   · 成功与失败看起来一样（都只是个小角标），"删除失败"很容易被忽略。
//
// 这里改成浮层 toast，行为与用户端 frontend/src/utils/message.js 保持一致：
//   · 成功/信息类自动消失；
//   · 错误类也自动消失，但留得更久（见 ERROR_DURATION_MS 的说明）；
//   · 短时间内重复的同一句话合并计数。
//
// 状态放在模块里而不是组件里：任意组件 import 后直接 showMessage() 即可，
// 不需要层层 provide/inject，也不需要把提示状态提上 App。

import { reactive } from 'vue'

export const messageState = reactive([])

let seed = 0

/** 同类提示的合并窗口：这段时间内重复出现同样的话就累加次数，而不是再弹一条。 */
const MERGE_WINDOW_MS = 2500

/** 同时最多显示几条：多了会盖住整屏。 */
const MAX_VISIBLE = 4

/** 成功/信息类提示的默认存活时间。 */
const DEFAULT_DURATION_MS = 2400

/**
 * 错误提示的默认存活时间：比成功提示留得久，但**同样会自动消失**。
 *
 * <p>曾经的设计是「错误永久停留，必须手动关」——理由是要让人看清错误。
 * 实际用下来这个取舍是错的：后台的报错常常连着来（一次操作失败会牵出好几条），
 * 于是右上角叠了一片永不消失的红条把内容挡住；用户关掉一条下一条还在，
 * 最后干脆不看了。
 *
 * <p>5 秒足够读完一句具体的错误文案，同时保证屏幕能自己恢复干净。
 * 真要排查有后端日志——提示的职责只是「让你知道刚才那一步没成」。
 */
const ERROR_DURATION_MS = 5000

/**
 * 显示一条轻提示。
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
    // 续期：重新计满 ttl，避免「第一次出现后 1 秒就消失」而不是从最后一条算起
    if (existing.timer) clearTimeout(existing.timer)
    existing.timer = setTimeout(() => dismissMessage(existing.id), ttl)
    return existing.id
  }

  const id = ++seed
  const item = { id, type, text, count: 1, at: now, timer: null }
  messageState.push(item)
  trimVisible()
  item.timer = setTimeout(() => dismissMessage(id), ttl)
  return item.id
}

/** 成功提示（最常用，单独给个短名字）。 */
export function showSuccess(text) {
  return showMessage(text, 'success')
}

/** 错误提示：留 5 秒后自动消失，也可手动提前关掉。 */
export function showError(text) {
  return showMessage(text, 'error')
}

/** 超出可见上限时移除最早的一条（优先移除会自动消失的，保住错误提示）。 */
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

/** 清空全部提示（登出等场景）。 */
export function clearMessages() {
  for (const m of [...messageState]) dismissMessage(m.id)
}
