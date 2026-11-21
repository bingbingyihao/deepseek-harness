// ============================================================
// 会话内关键词查找 & 定位滚动
// ------------------------------------------------------------
// 直接在「已渲染的 DOM」上查找并打标记，不修改任何响应式数据：
//   · 命中处用 <mark class="dsw-find-hit" data-dsw-find-hit="序号"> 包裹；
//   · 重新查找 / 关闭查找时把标记拆开并归并文本节点，完整还原 DOM，
//     不会干扰 Vue 对 v-html 内容的后续 patch（文本内容本身没有被改写）。
//
// 编号规则（务必保持简单，这是易错点）：
//   · 逐个文本节点、按文档顺序、从左到右匹配，配到一个就 +1；
//   · 因此「第 n 个」严格等于页面从上到下看到的第 n 处高亮。
//
// 为什么不做「全局拼接后匹配」：
//   早期版本把所有文本节点拼成一个长串再 indexOf，虽然能命中被行内标签打断的词
//   （如 **加粗**），但会让「段落 A 结尾的字 + 段落 B 开头的字」拼成一个假的命中，
//   并把一个词拆成多个 mark 共用同一编号。结果就是编号提前被占用，
//   后面的真实命中反而拿到更大的号——肉眼看起来顺序全乱。宁可简单可预期。
//
// 为什么不用浏览器自带的 window.find：
//   · 拿不到命中总数，无法做「第 n / 共 m 个」的进度提示；
//   · 无法控制滚动落点，也会把侧栏、输入框里的文字一起搜进去。
// ============================================================

const HIT_ATTR = 'data-dsw-find-hit'
const HIT_CLASS = 'dsw-find-hit'
const CURRENT_CLASS = 'is-current'

// 单次搜索最多落多少个标记。关键词极短时（单个「的」「a」等）命中数可能上千，
// 每个命中都要切分文本节点再插一个 <mark>，是输入卡顿的主要来源。
// 超出上限的部分不再落视觉标记；命中总数照常统计（与已标记数分开返回）。
const MAX_HITS = 300

// 不参与查找的子节点：脚本样式、隐藏域、代码块右上角的「复制」按钮文案等
const SKIP_SELECTOR = 'script, style, textarea, noscript, .code-copy'

/**
 * 该元素当前是否「可见」。
 *
 * <p>为什么必须判断：思考过程（ThinkingChunk）与工具执行结果（ToolCallCard 的
 * tool-detail）用 v-show 折叠，文字仍留在 DOM 里、只是 display:none。
 * 若不排除，编号会把屏幕上根本看不到的命中算进去——用户看到的就是
 * 「1、3、4」跳号，点「下一个」还会滚到一片空白处。
 *
 * <p>用 offsetParent 判断比 getComputedStyle 便宜（后者会强制样式重算）；
 * display:none 的元素 offsetParent 为 null。position:fixed 元素除外，
 * 但消息区里不会有，这里补一个 getClientRects 兜底。
 */
function isVisible(el) {
  if (!el || !el.isConnected) return false
  if (el.offsetParent !== null) return true
  // offsetParent 为 null 也可能是 position:fixed 或 <body> 本身
  return el.getClientRects().length > 0
}

/** 收集容器内可参与查找的文本节点（按文档顺序，跳过隐藏与不相关节点）。 */
function collectTextNodes(root) {
  const nodes = []
  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, {
    acceptNode(node) {
      if (!node.nodeValue) return NodeFilter.FILTER_REJECT
      const parent = node.parentElement
      if (!parent || parent.closest(SKIP_SELECTOR)) return NodeFilter.FILTER_REJECT
      // 折叠内容（v-show / hidden / display:none）不参与查找与编号
      if (!isVisible(parent)) return NodeFilter.FILTER_REJECT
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
 * <p>调用方按「从后往前」处理同一节点内的多个命中，因此这里切分节点
 * 不会影响尚未处理的偏移。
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
 * 在容器内高亮全部命中。
 *
 * <p>逐文本节点按文档顺序匹配并顺序编号，编号即页面上从上到下的第 n 处高亮。
 * 单次复杂度 O(文本总长)，无需拼接大字符串。
 *
 * @returns {{ total: number, wrapped: number }}
 *   total 为命中总数；wrapped 为实际落了标记的个数。
 *   （受 MAX_HITS 限制，一般相等；超出时导航需夹在 wrapped 以内。）
 */
export function findAndHighlight(root, query) {
  clearFind(root)
  const needle = String(query || '')
  if (!root || !needle) return { total: 0, wrapped: 0 }

  const lowerNeedle = needle.toLowerCase()
  if (!lowerNeedle) return { total: 0, wrapped: 0 }

  // 先收集一遍再处理：边遍历边插入 mark 会把新节点也扫进 walker，造成自激
  const textNodes = collectTextNodes(root)
  if (!textNodes.length) return { total: 0, wrapped: 0 }

  let total = 0
  let wrapped = 0

  for (const node of textNodes) {
    const text = node.nodeValue || ''
    if (!text) continue

    // 大小写不敏感：两边一起转小写比对（中文不受影响）。
    // 极少数特殊字符（如 'İ'）转小写后长度会变，偏移会错位：这种节点退回原串匹配。
    let haystack = text.toLowerCase()
    if (haystack.length !== text.length) haystack = text

    // 先找出该节点内的全部命中位置
    const hits = []
    let cursor = 0
    while (cursor <= haystack.length) {
      const at = haystack.indexOf(lowerNeedle, cursor)
      if (at < 0) break
      hits.push(at)
      cursor = at + lowerNeedle.length // 命中之间不重叠
    }
    if (!hits.length) continue

    total += hits.length
    if (wrapped >= MAX_HITS) continue

    // 超出上限的部分只计数、不落标记
    const room = MAX_HITS - wrapped
    const take = Math.min(hits.length, room)
    // 同一节点内从后往前包，前面的偏移才不会被切分改动；
    // 但编号必须按「从左到右」递增，所以倒序处理时编号从 take 递减。
    for (let i = take - 1; i >= 0; i -= 1) {
      const from = hits[i]
      // hits 数组只取前 take 个（take 通常等于 hits.length）
      wrapRange(node, from, from + needle.length, wrapped + i + 1)
    }
    wrapped += take
  }

  return { total, wrapped }
}

/**
 * 把第 index 个命中标为「当前命中」（index 从 1 开始），返回该命中的 <mark>。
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
 * 判断元素是否为「内部可滚动」容器（内容超出且能滚）。
 *
 * <p>思考块与工具结果详情都有 max-height + overflow-y:auto：
 * 只滚动外层消息列表时，命中仍会被这类容器的裁切边缘挡住，
 * 用户看到的是一行看不见的高亮——所以必须把每一层都滚开。
 */
function isScrollableBox(el, root) {
  if (!el || el === root) return false
  if (el.scrollHeight <= el.clientHeight + 1) return false // 没内容可滚
  const cs = getComputedStyle(el)
  const oy = cs.overflowY
  return oy === 'auto' || oy === 'scroll' || oy === 'overlay'
}

// ===== 落点校正（滚动到底后逐帧重新测量并逼近）=====
//
// 为什么一次算准不够：消息节点是 `content-visibility: auto` +
// `contain-intrinsic-size: auto 220px`（见 MessageItem 的样式说明），离屏消息只按
// 220px 的<b>估算高度</b>撑开滚动条，而它的真实高度（带工具卡、代码块、图片的回复）
// 常常远大于这个估算值。于是「目标的 offsetTop」是按偏小的估算值算出来的：真实位置
// 还在更下面，落点就会<b>偏上</b>；偏多少取决于目标上方那些消息的实际高度，所以每次
// 都不一样 —— 这正是「跳过去总是偏上一点、有时又不太准」的来源。
//
// 做法：不信任任何一次性算出的数值，改为逐帧重新测量目标位置、按比例逼近
// （天然得到缓出效果），连续若干帧稳定才收手。逼近途中目标上方的内容被真正渲染、
// 高度得到校正后，下一帧的测量会立刻把新位置算进去，因此最终落点与内容多少、
// 是否首次渲染都无关。
const SETTLE_EASE = 0.3 // 每帧走掉剩余距离的比例：越小越柔和，也越慢
const SETTLE_EPS_PX = 1 // 剩余距离小于它即视为到位
const SETTLE_STABLE_FRAMES = 3 // 连续这么多帧都到位才算稳定（内容可能下一帧又长高）
const SETTLE_DEADLINE_MS = 1500 // 兜底上限：图片等外部资源可能迟迟不回来
const START_OFFSET_PX = 12 // align=start 时目标距容器顶部的留白

let settleRaf = 0

/** 取消正在进行的落点校正（用户自己滚动、切换会话、改用其它滚动策略时必须调用）。 */
export function cancelScrollSettle() {
  if (settleRaf) cancelAnimationFrame(settleRaf)
  settleRaf = 0
}

/** 系统开启「减少动态效果」时不做缓动：直接落到目标，随后仅确认一次。 */
function preferInstantScroll() {
  try {
    return (
      typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches
    )
  } catch {
    return false
  }
}

/**
 * 目标相对「应该所在位置」的偏移量（px，正数=还要往下滚）。
 *
 * @param align 'start' 贴顶（跳转到某条消息）/ 'center' 居中（查找命中）
 */
function settleDelta(container, el, align) {
  const cRect = container.getBoundingClientRect()
  const eRect = el.getBoundingClientRect()
  if (align === 'start') return eRect.top - cRect.top - START_OFFSET_PX
  return eRect.top + eRect.height / 2 - (cRect.top + container.clientHeight / 2)
}

/** 逐帧逼近目标位置，直到稳定、超时、或元素已不在文档里。 */
function settleScrollTo(container, el, align) {
  cancelScrollSettle()
  const ease = preferInstantScroll() ? 1 : SETTLE_EASE
  const deadline = Date.now() + SETTLE_DEADLINE_MS
  let stable = 0
  let lastHeight = -1
  const step = () => {
    settleRaf = 0
    // 切会话/换视图会把节点整块换掉：旧节点上的校正必须立刻停手
    if (!container.isConnected || !el.isConnected) return
    if (Date.now() > deadline) return
    // 内容高度还在变（离屏消息陆续渲染、图片回来、工具卡展开…）时不能算收敛：
    // 只要总高度变了，就说明目标位置可能又移动了，重新开始计数。
    const height = container.scrollHeight
    if (height !== lastHeight) {
      lastHeight = height
      stable = 0
    }
    const delta = settleDelta(container, el, align)
    if (Math.abs(delta) <= SETTLE_EPS_PX) {
      stable += 1
      if (stable >= SETTLE_STABLE_FRAMES) return // 收敛
      settleRaf = requestAnimationFrame(step)
      return
    }
    // 按比例走：剩余越多走得越快，天然缓出。但**每帧至少走 1px**——否则剩余
    // 1~2px 时步长会小于 0.5px，被下面的「没动」判断误当成已到滚动边界而提前收手，
    // 落点就会固定差那么一两像素。
    const before = container.scrollTop
    const wanted = delta * ease
    const stepPx = Math.abs(wanted) < 1 ? Math.sign(delta) : wanted
    const max = Math.max(0, container.scrollHeight - container.clientHeight)
    const next = Math.min(Math.max(before + stepPx, 0), max)
    // 一点都动不了 = 已经贴在滚动两端（目标在文档最末一段），再算也是同一个值
    if (Math.abs(next - before) <= 0.5) return
    container.scrollTop = next
    stable = 0
    settleRaf = requestAnimationFrame(step)
  }
  settleRaf = requestAnimationFrame(step)
}

/**
 * 把元素滚到某个滚动容器的可视位置。
 *
 * <p>先逐层滚动元素与外层容器之间的**中间滚动容器**（由内向外），
 * 让它在自己的小窗口里可见；最后再滚动最外层消息列表。
 *
 * <p>外层容器不使用浏览器的 {@code behavior: 'smooth'}：那是「先算出终点、再动画过去」，
 * 动画期间目标上方的内容一旦被真正渲染、高度变大，终点就已经过期了。这里改用
 * {@link settleScrollTo} 逐帧重新测量，落点才不会随内容量漂移。
 */
function scrollWithin(container, el, { align = 'center', smooth = true } = {}) {
  // 1) 由内向外处理中间滚动容器：把目标滚进每一个小窗口
  const inner = []
  let node = el.parentElement
  while (node && node !== container) {
    if (isScrollableBox(node, container)) inner.push(node)
    node = node.parentElement
  }
  // inner 目前是「由内到外」的顺序，逐个滚（内层先滚，外层后滚才不会被覆盖）
  inner.forEach((box) => {
    const bRect = box.getBoundingClientRect()
    const eRect = el.getBoundingClientRect()
    const offset = Math.max(0, (box.clientHeight - eRect.height) / 2)
    const raw = box.scrollTop + (eRect.top - bRect.top) - offset
    const max = Math.max(0, box.scrollHeight - box.clientHeight)
    // 内层一律即时滚动：若也做成动画，会和外层的逼近并行跑，
    // 外层读取位置时内层还没到位，最终落点就偏了。内层先瞬时到位，
    // 外层再逼近到「已经就位」的位置，视觉上也更自然。
    box.scrollTo({ top: Math.min(Math.max(raw, 0), max), behavior: 'auto' })
  })

  // 2) 再滚动最外层容器（中间容器已就位，这里拿到的是滚动后的位置）
  if (smooth) {
    settleScrollTo(container, el, align)
    return
  }
  const max = Math.max(0, container.scrollHeight - container.clientHeight)
  const raw = container.scrollTop + settleDelta(container, el, align)
  container.scrollTo({ top: Math.min(Math.max(raw, 0), max), behavior: 'auto' })
}

/**
 * 把容器内的某个元素滚到可视位置（只滚动该容器，不带动整页）。
 *
 * <p>会自动逐层滚动中间的滚动容器（思考块 / 工具详情等 max-height 区域）。
 * 平滑滚动由 {@link settleScrollTo} 逐帧校正，落点不会因离屏内容高度变化而偏上。
 *
 * @param container 最外层滚动容器
 * @param el 目标元素
 * @param align 'center' 居中（查找命中用）/ 'start' 贴顶（跳转到某条消息用）
 */
export function scrollIntoContainer(container, el, { align = 'center', smooth = true } = {}) {
  if (!container || !el) return
  scrollWithin(container, el, { align, smooth })
}

/** 标记当前命中并滚动到它（查找条的「上一个 / 下一个」）。 */
export function scrollToHit(root, index, { smooth = true } = {}) {
  const first = highlightHit(root, index)
  if (!first) return false
  scrollWithin(root, first, { align: 'center', smooth })
  return true
}

/** 目标元素的 id 可能来自后端（纯数字 uuid 等），拼进选择器前统一转义。 */
export function cssEscape(value) {
  const text = String(value)
  if (typeof CSS !== 'undefined' && typeof CSS.escape === 'function') return CSS.escape(text)
  return text.replace(/["\\\]]/g, '\\$&')
}
