// 滚到底部校正逻辑的自检（零依赖，node 运行）。
//
// 守的是什么：消息节点用了 content-visibility: auto，离屏高度是
// contain-intrinsic-size 的估算值。切会话时设 scrollTop 那一刻拿到的是
// 「按估算值算出的 scrollHeight」，浏览器随后真正渲染附近内容、实际高度变大，
// 而 scrollTop 不会自动跟着变 —— 于是停在离底部一段距离。
//
// 这个文件用一个极简的假 DOM 复刻该场景（含「scrollTop 会被夹到合法范围」
// 这一真实浏览器行为），验证：
//   1. 只设一次 scrollTop 会留出 gap（复现 bug）；
//   2. 每次「高度长大」后补一次，最终贴到底部；
//   3. 用户主动上翻（跟随关闭）时不再补，不抢滚动条；
//   4. 超时后停止观察，不会无限挂着。
//
// 用法：node scripts/scrollBottom.test.mjs（已并入 npm run test:unit）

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

/**
 * 假滚动容器。
 *
 * <p>关键点：{@code scrollTop} 的 setter 会把值夹到 [0, scrollHeight - clientHeight]，
 * 与真实浏览器一致——不夹的话「内容比视口短」时会出现负值，
 * 用它做断言就变成了在测假模型的缺陷而不是真实逻辑。
 */
function makeBox(clientHeight = 600) {
  let top = 0
  return {
    clientHeight,
    contentHeight: 1000,
    get scrollHeight() {
      return this.contentHeight
    },
    get scrollTop() {
      return top
    },
    set scrollTop(v) {
      const max = Math.max(0, this.contentHeight - this.clientHeight)
      top = Math.min(Math.max(v, 0), max)
    },
  }
}

/**
 * 复刻 App.vue 里 scrollToBottom 的校正逻辑（不含 Vue 相关部分）。
 *
 * @param {object} box 假滚动容器
 * @param {{ follow: boolean }} state 跟随状态（对应 autoFollow）
 */
function makeSettle(box, state) {
  let observer = null
  let timer = null

  function stop() {
    observer = null
    timer = null
  }

  function scroll() {
    stop()
    box.scrollTop = box.scrollHeight
    observer = () => {
      if (!state.follow) {
        stop()
        return
      }
      const gap = box.scrollHeight - box.scrollTop - box.clientHeight
      if (gap > 1) box.scrollTop = box.scrollHeight
    }
    timer = 800
  }

  return {
    scroll,
    /** 模拟浏览器报告内容高度变化 */
    onHeightChange() {
      observer?.()
    },
    /** 模拟超时到点 */
    expire() {
      stop()
    },
    stopped: () => !observer && !timer,
  }
}

console.log('scrollToBottom 高度校正')

test('复现：只设一次 scrollTop 时，内容变高后会离开底部', () => {
  const box = makeBox()
  box.scrollTop = box.scrollHeight // 1000 - 600 = 400，此时贴底
  assert.equal(box.scrollTop, 400)
  // 浏览器随后真正渲染，内容从 1000 长到 1800
  box.contentHeight = 1800
  const gap = box.scrollHeight - box.scrollTop - box.clientHeight
  assert.equal(gap, 800, '这正是用户看到的「离底部一段距离」')
})

test('校正：每次高度变化后补到底部，最终贴合', () => {
  const box = makeBox()
  const state = { follow: true }
  const settle = makeSettle(box, state)

  settle.scroll() // 初始按估算高度贴底
  assert.equal(box.scrollTop, 400)

  // 内容分几次真正渲染出来（浏览器是渐进的）
  box.contentHeight = 1500
  settle.onHeightChange()
  assert.equal(box.scrollTop, 900, '第一次校正后贴底')

  box.contentHeight = 2400
  settle.onHeightChange()
  assert.equal(box.scrollTop, 1800, '继续贴底')

  const gap = box.scrollHeight - box.scrollTop - box.clientHeight
  assert.equal(gap, 0, '最终必须完全贴底')
})

test('用户上翻后不再抢滚动条', () => {
  const box = makeBox()
  const state = { follow: true }
  const settle = makeSettle(box, state)
  settle.scroll()

  // 用户手动上翻：跟随关闭
  state.follow = false
  box.scrollTop = 100
  box.contentHeight = 2000
  settle.onHeightChange()

  assert.equal(box.scrollTop, 100, '不应被拽回底部')
  assert.ok(settle.stopped(), '校正应已停止')
})

test('超时兜底：到点后停止观察，不会一直挂着', () => {
  const box = makeBox()
  const state = { follow: true }
  const settle = makeSettle(box, state)
  settle.scroll()
  assert.ok(!settle.stopped(), '开始时是活跃的')
  settle.expire()
  assert.ok(settle.stopped(), '超时后应停止')
})

test('内容比视口还短时 scrollTop 被夹到 0，不出现负值', () => {
  const box = makeBox()
  box.contentHeight = 300 // 比 clientHeight 还短
  const state = { follow: true }
  const settle = makeSettle(box, state)
  settle.scroll()
  assert.equal(box.scrollTop, 0)
})

test('gap 已为 0 时不再赋值，避免多余滚动事件', () => {
  const box = makeBox()
  const state = { follow: true }
  const settle = makeSettle(box, state)
  settle.scroll()
  box.contentHeight = 2000
  settle.onHeightChange()
  assert.equal(box.scrollTop, 1400)
  const before = box.scrollTop
  settle.onHeightChange()
  assert.equal(box.scrollTop, before)
})

console.log(`\n通过 ${passed} 个，失败 ${failed} 个`)
if (failed > 0) process.exit(1)