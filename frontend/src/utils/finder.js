// ============================================================
// 会话内关键词查找 & 定位滚动
// ------------------------------------------------------------
// 直接在「已渲染的 DOM」上查找并打标记，不修改任何响应式数据：
//   · 命中处用 <mark class="dsw-find-hit" data-dsw-find-hit="序号"> 包裹；
//   · 重新查找 / 关闭查找时把标记拆开并归并文本节点，完整还原 DOM，
//     不会干扰 Vue 对 v-html 内容的后续 patch（文本内容本身没有被改写）。
//
// 为什么不用浏览器自带的 window.find：
//   · 拿不到命中总数，无法做「第 n / 共 m 个」的进度提示；
//   · 无法控制滚动落点，也会把侧栏、输入框里的文字一起搜进去。
// ============================================================

const HIT_ATTR = 'data-dsw-find-hit'
const HIT_CLASS = 'dsw-find-hit'
const CURRENT_CLASS = 'is-current'

// 不参与查找的子节点：脚本样式、隐藏域、代码块右上角的「复制」按钮文案等
const SKIP_SELECTOR = 'script, style, textarea, noscript, .code-copy'

/** 收集容器内可参与查找的文本节点（按文档顺序）。 */
function collectTextNodes(root) {
  const nodes = []
  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, {
    acceptNode(node) {
      if (!node.nodeValue) return NodeFilter.FILTER_REJECT
      const parent = node.parentElement
      if (!parent || parent.closest(SKIP_SELECTOR)) return NodeFilter.FILTER_REJECT
      return NodeFilter.FILTER_ACCEPT
    },
  })
  let current = walker.nextNode()
  while (current) {
    nodes.push(current)
    current = walker.nextNode()
  }
  return nodes
}

/**
 * 把某个文本节点内的 [from, to) 区间用 <mark> 包起来。
 *
 * <p>调用方按「从后往前」的顺序处理，所以这里切分节点不会影响尚未处理的偏移。
 */
function wrapRange(node, from, to, hitIndex) {
  const text = node.nodeValue || ''
  if (to < text.length) node.splitText(to)
  const target = from > 0 ? node.splitText(from) : node
  if (!target.nodeValue) return
  const mark = document.createElement('mark')
  mark.className = HIT_CLASS
  mark.setAttribute(HIT_ATTR, String(hitIndex))
  target.parentNode.insertBefore(mark, target)
  mark.appendChild(target)
}

/** 清除容器内全部查找标记，并把被切开的文本节点归并回原样。 */
export function clearFind(root) {
  if (!root) return
  const marks = root.querySelectorAll(`mark[${HIT_ATTR}]`)
  if (!marks.length) return
  const parents = new Set()
  marks.forEach((mark) => {
    const parent = mark.parentNode
    if (!parent) return
    while (mark.firstChild) parent.insertBefore(mark.firstChild, mark)
    parent.removeChild(mark)
    parents.add(parent)
  })
  parents.forEach((parent) => parent.normalize())
}

/**
 * 在容器内高亮全部命中，返回 { total }。
 *
 * <p>先把文本节点拼成全文再匹配，因此被行内标签打断的关键词（如 `**加粗**后缀`）
 * 同样能被搜到；命中跨节点时会在每个节点内各包一个 mark（视觉上连续）。
 */
export function findAndHighlight(root, query) {
  clearFind(root)
  const needle = String(query || '')
  if (!root || !needle) return { total: 0 }

  const textNodes = collectTextNodes(root)
  if (!textNodes.length) return { total: 0 }

  const segments = []
  let full = ''
  textNodes.forEach((node) => {
    const text = node.nodeValue || ''
    segments.push({ node, start: full.length, end: full.length + text.length })
    full += text
  })

  // 大小写不敏感：统一转小写后比对（英文关键词足够；中文不受影响）
  const haystack = full.toLowerCase()
  const lowerNeedle = needle.toLowerCase()
  const matches = []
  let cursor = 0
  while (cursor <= haystack.length) {
    const at = haystack.indexOf(lowerNeedle, cursor)
    if (at < 0) break
    matches.push({ start: at, end: at + lowerNeedle.length })
    cursor = at + lowerNeedle.length // 命中之间不重叠
  }
  if (!matches.length) return { total: 0 }

  // 从后往前包标记：这样前面文本节点的偏移不会被切分改动
  for (let mi = matches.length - 1; mi >= 0; mi -= 1) {
    const { start, end } = matches[mi]
    for (let si = segments.length - 1; si >= 0; si -= 1) {
      const seg = segments[si]
      const localStart = Math.max(start, seg.start) - seg.start
      const localEnd = Math.min(end, seg.end) - seg.start
      if (localEnd > localStart) wrapRange(seg.node, localStart, localEnd, mi)
    }
  }
  return { total: matches.length }
}

/**
 * 把第 index 个命中标为「当前命中」，返回该命中的第一个 <mark>。
 *
 * <p>不滚动，供「重新高亮后恢复当前项」使用（避免流式输出时把用户滚到别处）。
 */
export function highlightHit(root, index) {
  if (!root) return null
  const marks = root.querySelectorAll(`mark[${HIT_ATTR}]`)
  let first = null
  marks.forEach((mark) => {
    const isCurrent = mark.getAttribute(HIT_ATTR) === String(index)
    mark.classList.toggle(CURRENT_CLASS, isCurrent)
    if (isCurrent && !first) first = mark
  })
  return first
}

/**
 * 把容器内的某个元素滚到可视位置（只滚动该容器，不带动整页）。
 *
 * @param container 滚动容器
 * @param el 目标元素
 * @param align 'center' 居中（查找命中用）/ 'start' 贴顶（跳转到某条消息用）
 */
export function scrollIntoContainer(container, el, { align = 'center', smooth = true } = {}) {
  if (!container || !el) return
  const cRect = container.getBoundingClientRect()
  const eRect = el.getBoundingClientRect()
  const offset = align === 'start' ? 12 : Math.max(0, (container.clientHeight - eRect.height) / 2)
  const raw = container.scrollTop + (eRect.top - cRect.top) - offset
  const max = Math.max(0, container.scrollHeight - container.clientHeight)
  const top = Math.min(Math.max(raw, 0), max)
  container.scrollTo({ top, behavior: smooth ? 'smooth' : 'auto' })
}

/** 标记当前命中并滚动到它（查找条的「上一个 / 下一个」）。 */
export function scrollToHit(root, index, { smooth = true } = {}) {
  const first = highlightHit(root, index)
  if (!first) return false
  scrollIntoContainer(root, first, { align: 'center', smooth })
  return true
}

/** 目标元素的 id 可能来自后端（纯数字 uuid 等），拼进选择器前统一转义。 */
export function cssEscape(value) {
  const text = String(value)
  if (typeof CSS !== 'undefined' && typeof CSS.escape === 'function') return CSS.escape(text)
  return text.replace(/["\\\]]/g, '\\$&')
}
