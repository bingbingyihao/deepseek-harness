// 全局异常兜底：把「静默失败」变成「用户看得见的一条提示」。
//
// 为什么需要它：Vue 组件内（渲染函数、watcher、生命周期）抛出的异常默认只打印一条
// console 警告，界面看上去「还在」，但依赖它的整块功能已经失效——项目里 check-sfc-bindings.cjs
// 的注释就记录过这种情形（模板引用了未声明的标识符，页面能用、编辑器路由静默失灵）。
// 同理，未被捕获的 Promise 拒绝（大量 async 事件回调属于此类）在浏览器里也只有一条控制台记录。
//
// 设计取舍：
// - **不改写错误本身**：一律 console.error 保留完整堆栈，排查时不丢信息；
// - **提示文案面向用户**：不把 "Cannot read properties of undefined" 这类术语丢给用户，
//   而是说明「哪里出了问题 + 该做什么」；技术细节仍在控制台；
// - **同类错误合并**：一个渲染循环可能每帧抛一次，showMessage 的合并窗口
//   （见 utils/message.js）会把它们压成一条带次数的提示，不会刷屏。

import { showMessage } from './message.js'

/** 提示里最多出现的原始错误文本长度：太长会把 toast 撑破，关键字在开头就够定位。 */
const MAX_DETAIL_CHARS = 120

/** 合并窗口内重复的同类错误不再重复提示（showMessage 自己也会合并，这里省掉字符串拼接开销）。 */
const WARN_INTERVAL_MS = 5000
let lastWarnAt = 0
let lastWarnKey = ''

/** 把任意抛出物转成可读的短文本（Error / 字符串 / 其它对象都兜住）。 */
function detailOf(err) {
  if (!err) return ''
  const raw = err instanceof Error ? err.message || err.name : String(err)
  const text = String(raw || '').trim()
  if (!text) return ''
  return text.length > MAX_DETAIL_CHARS ? `${text.slice(0, MAX_DETAIL_CHARS)}…` : text
}

/**
 * 上报一次未被捕获的错误。
 *
 * @param {unknown} err 抛出物
 * @param {string} where 出问题的位置描述（如「界面渲染」「异步操作」），拼进提示文案
 */
function report(err, where) {
  // 控制台永远保留完整堆栈：这是排查的第一手资料
  console.error(`[${where}]`, err)
  const detail = detailOf(err)
  const key = `${where}|${detail}`
  const now = Date.now()
  if (key === lastWarnKey && now - lastWarnAt < WARN_INTERVAL_MS) return
  lastWarnKey = key
  lastWarnAt = now
  showMessage(
    detail
      ? `${where}出错了：${detail}（详细堆栈见浏览器控制台）`
      : `${where}出错了，操作可能未生效（详细堆栈见浏览器控制台）`,
    'error'
  )
}

/**
 * 安装全局兜底。在任何组件挂载之前调用一次即可（见 main.js）。
 *
 * @param {import('vue').App} app Vue 应用实例
 */
export function installGlobalErrorHandlers(app) {
  // 1) 组件内同步异常：渲染、watcher、生命周期、事件处理（未被组件自己 try 的）
  app.config.errorHandler = (err, _instance, info) => {
    report(err, '界面渲染')
    // info 是 Vue 给的出错环节（如 "render function" / "watcher callback"），
    // 放进控制台便于区分「渲染炸了」还是「某个回调炸了」
    if (info) console.error('[Vue] 出错环节:', info)
  }

  // 2) 未处理的 Promise 拒绝：项目里大量事件回调是 async 的，
  //    漏一个 catch 就等于静默失败（如「保存后没反应」）
  window.addEventListener('unhandledrejection', (event) => {
    report(event.reason, '异步操作')
    // 不 preventDefault：让浏览器控制台照常记录，便于对照
  })

  // 3) 兜底脚本级错误（同步抛在模块顶层/定时器里，未被任何 try 包住的）
  window.addEventListener('error', (event) => {
    // 资源加载失败（img/script 的 error 不冒泡到 window，但会触发捕获阶段）
    // 这里只处理真正的脚本错误：有 event.error 才算
    if (!event.error) return
    report(event.error, '运行')
  })
}
