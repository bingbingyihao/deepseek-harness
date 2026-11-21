// 跳转落点校正的自检（零依赖，node 运行）。
//
// 守的是什么：历史会话里消息节点是 `content-visibility: auto` +
// `contain-intrinsic-size: auto 220px`（见 MessageItem 的样式说明），离屏消息只按
// 220px 的**估算高度**撑开滚动条。目标之前的消息真实高度普遍远大于这个估算值，
// 于是按「目标当前 offsetTop」一次算出的落点必然偏上，且偏多少取决于前面那些
// 消息的真实高度 —— 表现为「跳到某条提问总是偏上一点，有时又不太准」。
//
// 这里用极简假 DOM 复刻该场景，验证 utils/finder.js 采用的策略：
//   1. 只滚一次（旧做法）会偏上，偏差量随「上方已渲染多少」变化 —— 复现 bug；
//   2. 逐帧重新测量并逼近（新做法）最终能贴到目标位置；
//   3. 目标上方内容在滚动途中才真正渲染时，仍能收敛（最关键的一条）；
//   4. 用户中途自己滚动可以取消校正，不会被拽回去；
//   5. 目标在文档最末一段、滚动条已到底时不会空转。
//
// 用法：node scripts/scrollSettle.test.mjs（已并入 npm run test:unit）

import assert from 'node:assert/strict'

let passed = 0
let failed = 0

function test(name, fn) {
  try {
    fn()
    passed += 1
    console.log(`  ✓ ${name}`)
  } catch (e) {
    failed += 1
    console.error(`  ✗ ${name}`)
    console.error(`    ${e.message}`)
  }
}

// 与 utils/finder.js 保持一致的常量
const SETTLE_EASE = 0.3
const SETTLE_EPS_PX = 1
const SETTLE_STABLE_FRAMES = 3
const START_OFFSET_PX = 12
const ESTIMATED_HEIGHT = 220 // contain-intrinsic-size 的估算值

/**
 * 假消息列表。
 *
 * <p>每条消息有「估算高度」（离屏未渲染时占的位置）与「真实高度」（滚到附近、
 * 浏览器真正渲染后占的位置）。scrollTo 会把位置夹到 [0, scrollHeight - clientHeight]，
 * 与真实浏览器一致。
 *
 * @param heights 每条消息的真实高度
 * @param renderedAbove 初始已渲染前几条（模拟「刚加载完历史会话」）
 */
function makeList({ heights, renderedAbove = 0, clientHeight = 600 }) {
  const revealed = new Set()
  for (let i = 0; i < renderedAbove && i < heights.length; i += 1) revealed.add(i)

  return {
    clientHeight,
    revealed,
    scrollTop: 0,
    /** 第 i 条当前生效的高度：已渲染用真实值，否则用估算值 */
    heightOf(i) {
      return revealed.has(i) ? heights[i] : Math.min(heights[i], ESTIMATED_HEIGHT)
    },
    get scrollHeight() {
      let sum = 0
      for (let i = 0; i < heights.length; i += 1) sum += this.heightOf(i)
      return sum
    },
    /** 第 index 条消息在内容坐标里的顶部偏移 */
    topOf(index) {
      let sum = 0
      for (let i = 0; i < index; i += 1) sum += this.heightOf(i)
      return sum
    },
    /** 与浏览器一致：赋值时夹到合法范围，返回实际位移量 */
    scrollTo(top) {
      const max = Math.max(0, this.scrollHeight - this.clientHeight)
      const before = this.scrollTop
      this.scrollTop = Math.min(Math.max(top, 0), max)
      return this.scrollTop - before
    },
    /** 模拟浏览器把「当前视口附近」的消息真正渲染出来，高度随之变大 */
    revealNearViewport() {
      const bottom = this.scrollTop + this.clientHeight
      let top = 0
      let changed = false
      for (let i = 0; i < heights.length; i += 1) {
        const h = this.heightOf(i)
        if (top < bottom && top + h > this.scrollTop && !revealed.has(i)) {
          revealed.add(i)
          changed = true
        }
        top += this.heightOf(i)
      }
      return changed
    },
  }
}

/** 复刻 utils/finder.js 的 settleDelta（align=start）。 */
function deltaTo(box, targetIndex) {
  return box.topOf(targetIndex) - box.scrollTop - START_OFFSET_PX
}

/**
 * 复刻 settleScrollTo 的核心循环（一个 tick = 一帧）。
 *
 * @param shouldStop 每帧开始前询问「是否已被取消」（对应用户滚动 → cancelScrollSettle）
 */
function settle(box, targetIndex, { maxFrames = 300, onFrame = null, shouldStop = null } = {}) {
  let stable = 0
  let lastHeight = -1
  let frames = 0

  for (;;) {
    if (shouldStop && shouldStop()) return { frames, stopped: 'cancelled' }
    if (frames >= maxFrames) return { frames, stopped: 'deadline' }
    frames += 1

    // 内容高度还在变时不能算收敛：目标位置可能又移动了，重新计数
    const height = box.scrollHeight
    if (height !== lastHeight) {
      lastHeight = height
      stable = 0
    }

    const delta = deltaTo(box, targetIndex)
    if (Math.abs(delta) <= SETTLE_EPS_PX) {
      stable += 1
      if (stable >= SETTLE_STABLE_FRAMES) return { frames, stopped: 'stable' }
    } else {
      stable = 0
      const wanted = delta * SETTLE_EASE
      // 每帧至少走 1px：否则剩余 1~2px 时步长不足 0.5px，会被误判成「已到边界」
      const stepPx = Math.abs(wanted) < 1 ? Math.sign(delta) : wanted
      if (Math.abs(box.scrollTo(box.scrollTop + stepPx)) <= 0.5) {
        return { frames, stopped: 'clamped' }
      }
    }

    // 帧末：浏览器渲染视口附近内容，高度可能变大
    box.revealNearViewport()
    if (onFrame) onFrame(box)
  }
}

console.log('跳转落点校正（content-visibility 估算高度场景）')

test('复现：只滚一次时落点偏上，偏差大小取决于目标上方内容的实际高度', () => {
  const target = 6

  // 旧做法：按「当前估算位置」一次滚过去，之后浏览器才渲染视口附近内容
  const once = (realHeight) => {
    const heights = new Array(20).fill(realHeight)
    const box = makeList({ heights, renderedAbove: 2 })
    box.scrollTo(box.topOf(target) - START_OFFSET_PX)
    // 滚动完成后浏览器才把新进入视口的内容真正渲染出来，上方高度变大 → 目标下移
    box.revealNearViewport()
    return deltaTo(box, target) // 正数 = 目标还在视口下方 = 落点偏上
  }

  const gapShortReply = once(900) // 上方是较短的回复
  const gapLongReply = once(1600) // 上方是更长的回复：被低估得更多

  assert.ok(gapShortReply > 0, `落点应偏上，实际差 ${gapShortReply}`)
  assert.ok(gapLongReply > 0, `落点应偏上，实际差 ${gapLongReply}`)
  assert.ok(
    gapLongReply > gapShortReply,
    '内容越长，估算误差越大，偏差也就越大 —— 一次性估算无法修正'
  )
})

test('校正：逐帧重新测量后最终贴到目标位置', () => {
  const heights = new Array(20).fill(600)
  const box = makeList({ heights, renderedAbove: 20 }) // 全部已渲染：高度不会变
  const target = 15

  const { stopped } = settle(box, target)
  assert.equal(stopped, 'stable', '应收敛而不是超时')
  assert.ok(Math.abs(deltaTo(box, target)) <= SETTLE_EPS_PX, '落点应贴合目标')
})

test('目标上方内容在滚动途中才真正渲染时仍能收敛（关键回归）', () => {
  // 初始只渲染了第一条，其余全是 220px 估算值：这正是刚加载完历史会话的样子
  const heights = new Array(12).fill(1000)
  const box = makeList({ heights, renderedAbove: 1 })
  const target = 6

  const estimatedTop = box.topOf(target) // 按估算值算出的目标位置
  const { stopped } = settle(box, target)

  assert.equal(stopped, 'stable', '应收敛而不是超时')
  const gap = deltaTo(box, target)
  assert.ok(Math.abs(gap) <= SETTLE_EPS_PX, `落点应贴合，实际差 ${gap}`)
  assert.ok(box.topOf(target) > estimatedTop, '真实位置确实比估算值更靠下')
  assert.ok(box.revealed.has(target), '目标所在消息应已渲染出来（否则用户看不到它）')
})

test('用户中途滚动可取消校正，不会被拽回去', () => {
  const heights = new Array(12).fill(800)
  const box = makeList({ heights, renderedAbove: 1 })
  const target = 9
  let cancelled = false

  // 取消语义与 cancelScrollSettle 一致：下一帧不再继续
  settle(box, target, {
    onFrame: (b) => {
      if (!cancelled) {
        b.scrollTo(0) // 用户滚到顶部
        cancelled = true
      }
    },
    shouldStop: () => cancelled,
  })

  assert.equal(box.scrollTop, 0, '用户滚动后位置应停在用户滚到的地方')
})

test('目标在文档末尾、滚动条已到底时不会空转', () => {
  const heights = [400, 300, 200] // 总高 900，视口 600：最大 scrollTop = 300
  const box = makeList({ heights, renderedAbove: 3 })
  const target = 2 // 贴底，留白 12px 时理论位置超过最大滚动量
  const { stopped, frames } = settle(box, target)
  assert.ok(['stable', 'clamped'].includes(stopped), `应正常结束，实际 ${stopped}`)
  assert.ok(frames < 50, `不应长时间空转，实际 ${frames} 帧`)
})

test('内容比视口还短时落点被夹到 0，不出现负值', () => {
  const box = makeList({ heights: [100, 100], renderedAbove: 2 })
  box.scrollTo(box.topOf(1))
  assert.equal(box.scrollTop, 0)
})

console.log(`\n通过 ${passed} 个，失败 ${failed} 个`)
if (failed > 0) process.exit(1)
