// 后台任务进度：右上角一张小卡片 + 进度条，任务结束后自动收起并弹一条完成提示。
//
// 为什么不再用全屏遮罩（原 longTask.js 的做法）：
//   「转为 Agent」这类任务要跑十几秒到两分钟。遮罩把它们做成了「整页不可用」——
//   用户在这段时间里连切会话、翻历史、改设置都做不到，而任务本身并不需要独占界面。
//   改成角标进度后，用户全程可以继续做别的事，只在需要时瞟一眼进度。
//
// 与 showMessage 的分工：
//   · 进行中 → 这里（需要持续可见、带进度、不自动消失）；
//   · 结束时 → 再补一条 showMessage（一次性的「完成了」提醒，会自动消失）。
//   两者叠加的效果正是「完成后弹出完成的消息提醒」。
//
// 为什么是全局单例数组而不是组件内 state：
//   任务由页面逻辑发起（如 App.vue 的转出 Agent），却要渲染在全局反馈层里。
//   用模块级 reactive 数组，发起方不必关心渲染位置，宿主组件也不必知道有哪些任务。

import { reactive } from 'vue'
import { showMessage } from './message.js'

/**
 * @typedef {object} TaskItem
 * @property {number} id 自增 id（渲染 key）
 * @property {string} title 主文案（如「正在创建 Agent」）
 * @property {string} step 当前步骤（服务端上报，如「正在生成说明文档」）
 * @property {number} percent 0-100
 * @property {'running'|'done'|'failed'} status
 * @property {string} error 失败原因
 */

/** 正在展示的任务列表（宿主组件直接 v-for 渲染）。 */
export const taskItems = reactive([])

let seed = 0

/** 完成态卡片停留多久后收起：够看清「完成了」，又不至于一直占着右上角。 */
const DONE_HOLD_MS = 2600

/**
 * 兜底自动收起时间。
 *
 * <p>为什么必须有：调用方可能因为某个分支漏了 done/fail（早期 return、异常被吞等），
 * 卡片一旦卡住不消失，用户就会以为任务还在跑，甚至重复点一次。
 * 时长取建立 Agent 的 5 分钟总上限再留一点余量。
 */
const SAFETY_MS = 6 * 60 * 1000

function remove(id) {
  const i = taskItems.findIndex((t) => t.id === id)
  if (i !== -1) taskItems.splice(i, 1)
}

/**
 * 启动一个后台任务。
 *
 * <p>返回的句柄用于推进进度与收尾；所有方法都是幂等的，
 * 重复调用 done/fail 只会生效第一次（避免把已完成的任务又拉回 running）。
 *
 * @param {{title: string, step?: string, percent?: number}} init
 * @returns {{update(step: string, percent?: number): void, done(message?: string): void, fail(message: string): void}}
 */
export function startTask({ title, step = '', percent = 0 }) {
  const id = ++seed
  const item = reactive({
    id,
    title: title || '处理中',
    step: step || '',
    percent: Math.max(0, Math.min(100, Math.round(percent))),
    status: /** @type {'running'|'done'|'failed'} */ ('running'),
    error: '',
  })
  taskItems.push(item)

  let settled = false
  let holdTimer = null

  const safetyTimer = setTimeout(() => {
    // 兜底：任务没收尾也要把卡片收掉，否则它会永远挂在右上角
    if (!settled) {
      console.warn('[taskProgress] 任务超时未收尾，已自动收起:', item.title)
      settled = true
      remove(id)
    }
  }, SAFETY_MS)

  const clearTimers = () => {
    clearTimeout(safetyTimer)
    if (holdTimer) clearTimeout(holdTimer)
  }

  return {
    id,

    /** 推进进度：step 为空时只更新百分比。 */
    update(nextStep, nextPercent) {
      if (settled) return
      if (nextStep) item.step = nextStep
      if (typeof nextPercent === 'number' && Number.isFinite(nextPercent)) {
        item.percent = Math.max(0, Math.min(100, Math.round(nextPercent)))
      }
    },

    /** 收尾成功：卡片转为完成态，同时弹一条会自动消失的完成提示。 */
    done(message) {
      if (settled) return
      settled = true
      clearTimers()
      item.status = 'done'
      item.percent = 100
      item.step = ''
      if (message) showMessage(message)
      holdTimer = setTimeout(() => remove(id), DONE_HOLD_MS)
    },

    /** 收尾失败：卡片转为失败态（留得更久，方便看清原因），并用错误提示弹一次。 */
    fail(message) {
      if (settled) return
      settled = true
      clearTimers()
      item.status = 'failed'
      item.step = ''
      item.error = message || '任务失败'
      showMessage(item.error, 'error')
      holdTimer = setTimeout(() => remove(id), DONE_HOLD_MS * 2)
    },
  }
}

/** 立刻清空全部任务卡片（切换账号/退出登录等场景用）。 */
export function clearTasks() {
  taskItems.splice(0, taskItems.length)
}
