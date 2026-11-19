// 流式渲染的节流：把「每个 token 都重算一遍 markdown」压成「按固定频率重算」。
//
// 背景：一条回复在流式过程中会收到几百次 message_delta，每次都会让依赖
// message.content 的计算属性失效。如果渲染是 computed(() => renderMarkdown(content))，
// 那每个 delta 都要重跑一整段 marked.parse + highlight.js + DOMPurify.sanitize。
// 单次代价随文本长度线性增长，而次数也随文本增长，累计工作量是 O(n²)：
// 短回复看不出问题，长回复（几千字 + 多个代码块）在后半段会明显掉帧，输入框都跟着卡。
//
// 这里的做法：监听文本变化，但**只在距上次渲染超过 interval 毫秒时才真正渲染**，
// 中间的变化合并成一次尾部渲染。渲染频率因此变成常数级，而内容仍然「几乎是实时的」
// （120ms 的延迟人眼基本无感，比光标闪烁慢一点）。
//
// 两个必须保证的边界：
// 1. 流式结束时立即全量渲染一次——尾部的那段增量不能因为节流被丢掉；
// 2. 非流式（历史消息、静态内容）不做任何延迟，改了就立刻渲染。

import { onBeforeUnmount, ref, watch } from 'vue'
import { renderMarkdown } from './markdown.js'
import { onRemoteImagesChanged } from './imagePrefs.js'

/**
 * 节流间隔（毫秒）。
 *
 * <p>取 120ms 的依据：一次完整渲染（含高亮与清洗）在中长文本下约 5~20ms，
 * 120ms 意味着渲染占用不到 20% 的主线程时间，滚动与输入不受影响；
 * 再往小调收益迅速衰减、往大调会出现「肉眼可见的逐跳」。
 */
const DEFAULT_INTERVAL_MS = 120

// 导出以便单测覆盖「ref 与 getter 两种入参」的行为（见 scripts/liveMarkdown.test.mjs）
export { toGetter }

/**
 * 把「取值来源」归一化成 getter 函数。
 *
 * <p><b>为什么需要它</b>：本模块的第二个参数按约定是 getter（{@code () => boolean}），
 * 但调用方很容易顺手传一个 computed 进来——computed 返回的是 ref 对象，
 * 不是可调用函数，于是 {@code isStreaming()} 会在运行时抛
 * "isStreaming is not a function"。这类错误 lint 与 vite build 都不会报
 * （它们不做类型检查），只有在真正渲染消息时才炸，而且炸在错误边界里，
 * 表现为整块内容渲染失败。
 *
 * <p>归一化之后两种写法都支持：传 ref/computed 或传 getter 都能正确工作。
 * 注意 watch 对两者的追踪行为一致（ref 会被自动解包、getter 会被求值），
 * 所以响应性不受影响。
 */
function toGetter(source) {
  if (typeof source === 'function') return source
  // ref / computed / 普通值：统一用 .value 读取（普通值没有 .value 时得到 undefined，
  // 调用方应传 ref 或 getter；这里只保证「不会抛 TypeError」这一底线）
  return () => source?.value
}

/** 单调时钟：用 performance.now 而不是 Date.now，避免系统时间调整导致节流窗口算错。 */
function now() {
  return typeof performance !== 'undefined' && performance.now ? performance.now() : Date.now()
}

/**
 * 单段文本的节流渲染。
 *
 * @param {() => string} readText 读取当前文本（必须是 getter，才能被 watch 追踪）
 * @param {() => boolean} isStreaming 是否处于流式输出中
 * @param {{ interval?: number }} [options]
 * @returns {import('vue').Ref<string>} 可直接交给 v-html 的 HTML
 */
export function useLiveMarkdown(readTextSource, isStreamingSource, options = {}) {
  const interval = options.interval ?? DEFAULT_INTERVAL_MS
  // 归一化：允许调用方传 ref/computed 或 getter（见 toGetter 的说明）
  const readText = toGetter(readTextSource)
  const isStreaming = toGetter(isStreamingSource)
  const html = ref(renderMarkdown(readText() || ''))
  let timer = null
  let lastAt = now()
  let disposed = false

  function renderNow() {
    if (disposed) return
    lastAt = now()
    html.value = renderMarkdown(readText() || '')
  }

  /** 按节流窗口决定「立刻渲染」还是「安排一次尾部渲染」。 */
  function schedule() {
    if (disposed) return
    // 不在流式中：没有高频变化，立即渲染即可（也保证流式结束后的收尾渲染必然发生）
    if (!isStreaming()) {
      if (timer) {
        clearTimeout(timer)
        timer = null
      }
      renderNow()
      return
    }
    const wait = interval - (now() - lastAt)
    if (wait <= 0) {
      renderNow()
      return
    }
    // 已有待执行的尾部渲染：它会用到最新文本，不需要再排一个
    if (timer) return
    timer = setTimeout(() => {
      timer = null
      renderNow()
    }, wait)
  }

  watch([readText, isStreaming], schedule)
  // 图片渲染偏好变了（用户刚在设置里切换）：已渲染的内容需要重算才生效，
  // 否则关掉开关后仍会看到旧的 <img>，看起来像设置没起作用。
  const offImagePrefs = onRemoteImagesChanged(() => renderNow())
  onBeforeUnmount(() => {
    disposed = true
    offImagePrefs()
    if (timer) {
      clearTimeout(timer)
      timer = null
    }
  })
  return html
}

/**
 * 多段文本（按轮次的过程行）的节流渲染。
 *
 * <p>与单段版本的区别只在输入输出：输入是「若干段文本的数组」，输出是同长度的 HTML 数组。
 * 为什么整体节流而不是每段各自节流：一次 delta 只会改动**最后一段**，但把整组一起重算
 * 反而更简单可靠（轮数通常个位数），且能天然保证「某一段被替换/清空」时不会被漏掉。
 *
 * <p>数组按位置对应，长度始终与入参一致：模板里用 {@code rowHtml[ri]} 直接取，
 * 取不到时退化成空字符串即可，不会因为长度错位渲染到别人的内容。
 *
 * @param {() => string[]} readTexts 读取当前各段文本
 * @param {() => boolean} isStreaming 是否处于流式输出中
 * @param {{ interval?: number }} [options]
 * @returns {import('vue').Ref<string[]>}
 */
export function useLiveMarkdownList(readTextsSource, isStreamingSource, options = {}) {
  const interval = options.interval ?? DEFAULT_INTERVAL_MS
  const readTexts = toGetter(readTextsSource)
  const isStreaming = toGetter(isStreamingSource)
  const htmlList = ref((readTexts() || []).map((t) => renderMarkdown(t || '')))
  let timer = null
  let lastAt = now()
  let disposed = false

  function renderNow() {
    if (disposed) return
    lastAt = now()
    htmlList.value = (readTexts() || []).map((t) => renderMarkdown(t || ''))
  }

  function schedule() {
    if (disposed) return
    if (!isStreaming()) {
      if (timer) {
        clearTimeout(timer)
        timer = null
      }
      renderNow()
      return
    }
    const wait = interval - (now() - lastAt)
    if (wait <= 0) {
      renderNow()
      return
    }
    if (timer) return
    timer = setTimeout(() => {
      timer = null
      renderNow()
    }, wait)
  }

  watch([readTexts, isStreaming], schedule)
  const offImagePrefs = onRemoteImagesChanged(() => renderNow())
  onBeforeUnmount(() => {
    disposed = true
    offImagePrefs()
    if (timer) {
      clearTimeout(timer)
      timer = null
    }
  })
  return htmlList
}
