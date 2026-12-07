// 长任务提示：一个会一直留着、直到调用方主动关掉的遮罩。
//
// 为什么需要它（与 showMessage 的分工）：
//   showMessage 是自动消失的轻提示，默认 2.2 秒。而「转为 Agent」这类操作要跑
//   复制文件 + 两次模型调用，可能十几秒；轻提示早就消失了，用户只看到界面没反应，
//   会以为点击失效并反复重点。
//
// 为什么做成全局单例而不是组件内 state：
//   这类「请稍候」的语义是独占的——同一时刻不应该有两件事都要求用户等。
//   全局单例天然保证这一点（后调用的会顶掉前一个），也省去每个调用点自己管显隐。

import { reactive } from 'vue'

/**
 * @typedef {object} LongTaskState
 * @property {boolean} show 是否显示
 * @property {string} title 主文案（如「正在创建 Agent…」）
 * @property {string} detail 补充说明（解释为什么要等，降低焦虑）
 */
export const longTaskState = reactive({
  show: false,
  title: '',
  detail: '',
})

let hideTimer = null

/**
 * 显示长任务遮罩。
 *
 * @param {string} title 主文案
 * @param {string} [detail] 补充说明
 * @param {number} [safetyMs] 兜底自动关闭时间（默认 3 分钟）
 *
 * <p>为什么要兜底：调用方可能因为某个分支漏了 clearLongTask（比如早期 return），
 * 一旦遮罩卡住不消失，整个界面就点不动了——那比没有进度提示严重得多。
 */
export function setLongTask(title, detail = '', safetyMs = 180000) {
  longTaskState.show = true
  longTaskState.title = title || '处理中…'
  longTaskState.detail = detail || ''
  if (hideTimer) clearTimeout(hideTimer)
  hideTimer = setTimeout(() => clearLongTask(), safetyMs)
}

/** 关闭长任务遮罩（幂等，重复调用无副作用）。 */
export function clearLongTask() {
  if (hideTimer) {
    clearTimeout(hideTimer)
    hideTimer = null
  }
  longTaskState.show = false
  longTaskState.title = ''
  longTaskState.detail = ''
}
