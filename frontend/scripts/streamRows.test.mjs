// 过程行归组规则的自检脚本（零依赖，直接 node 运行）。
//
// 为什么不用 vitest：本项目前端目前没有测试框架，为一个纯函数模块引入
// 一整套测试运行时（含 jsdom、配置、CI 集成）成本偏高；而这里要守的规则
// 全是「输入数组 → 输出数组」的纯逻辑，用 node 内置断言就足够。
// 等将来前端开始有更多需要 DOM 的测试时再统一上 vitest，届时这套用例可原样搬过去。
//
// 守的是什么：补充说明重叠那个 bug 的根因就是这四条不变量被破坏——
//   1. 一行 = 一次模型调用的产出；
//   2. 已收束的行不再写入；
//   3. 补充说明行不承载模型产出；
//   4. 每行有稳定 key，插入不影响其它行。
//
// 用法：npm run test:unit

import assert from 'node:assert/strict'
import {
  appendText,
  appendThink,
  appendTool,
  closeLastRow,
  ensureOpenRow,
  insertSupplementRow,
  isEmptyRow,
  isSupplementRow,
} from '../src/utils/streamRows.js'

let passed = 0
let failed = 0

/** 极简用例运行器：一个用例失败不影响其余用例继续跑。 */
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

/** 每个用例独立的 key 生成器，避免用例之间相互影响。 */
function keyGen() {
  let n = 0
  return () => `k${++n}`
}

console.log('streamRows')

test('ensureOpenRow：空数组时开新行', () => {
  const rows = []
  const row = ensureOpenRow(rows, keyGen())
  assert.equal(rows.length, 1)
  assert.equal(row.closed, false)
  assert.deepEqual(row.think, [])
  assert.equal(row.text, '')
})

test('ensureOpenRow：末行未收束时复用它', () => {
  const rows = []
  const next = keyGen()
  const a = ensureOpenRow(rows, next)
  const b = ensureOpenRow(rows, next)
  assert.equal(a, b)
  assert.equal(rows.length, 1)
})

test('ensureOpenRow：末行已收束时开新行', () => {
  const rows = []
  const next = keyGen()
  ensureOpenRow(rows, next)
  closeLastRow(rows)
  ensureOpenRow(rows, next)
  assert.equal(rows.length, 2)
})

test('ensureOpenRow：末行是补充行时必须开新行（防止正文写进气泡）', () => {
  const rows = []
  const next = keyGen()
  insertSupplementRow(rows, next, { content: '补充一句', time: '10:00' })
  assert.equal(rows.length, 1)
  assert.ok(isSupplementRow(rows[0]))
  // 关键断言：模型正文不能落进补充行
  appendText(rows, next, '模型正文')
  assert.equal(rows.length, 2)
  assert.equal(rows[0].text, '')
  assert.equal(rows[1].text, '模型正文')
})

test('appendText：多段增量拼接到同一行', () => {
  const rows = []
  const next = keyGen()
  appendText(rows, next, '你')
  appendText(rows, next, '好')
  assert.equal(rows.length, 1)
  assert.equal(rows[0].text, '你好')
})

test('appendText：空增量不产生空行', () => {
  const rows = []
  const next = keyGen()
  assert.equal(appendText(rows, next, ''), false)
  assert.equal(rows.length, 0)
})

test('appendThink：空行不写入', () => {
  const rows = []
  const next = keyGen()
  assert.equal(appendThink(rows, next, ''), false)
  assert.equal(rows.length, 0)
  assert.equal(appendThink(rows, next, '思考中'), true)
  assert.deepEqual(rows[0].think, ['思考中'])
})

test('appendTool：同一 id 的两次事件合并成一张卡', () => {
  const rows = []
  const next = keyGen()
  appendTool(rows, next, { id: 't1', status: 'running', name: 'read_file' })
  appendTool(rows, next, { id: 't1', status: 'done', name: 'read_file' })
  assert.equal(rows[0].tools.length, 1)
  assert.equal(rows[0].tools[0].status, 'done')
  // name 应被保留（合并而不是替换）
  assert.equal(rows[0].tools[0].name, 'read_file')
})

test('appendTool：不同 id 各占一张卡', () => {
  const rows = []
  const next = keyGen()
  appendTool(rows, next, { id: 't1', status: 'done' })
  appendTool(rows, next, { id: 't2', status: 'done' })
  assert.equal(rows[0].tools.length, 2)
})

test('appendTool：没有 id 的事件被忽略', () => {
  const rows = []
  const next = keyGen()
  assert.equal(appendTool(rows, next, { status: 'done' }), false)
  assert.equal(appendTool(rows, next, null), false)
  assert.equal(rows.length, 0)
})

test('insertSupplementRow：先清掉末尾空占位行', () => {
  const rows = []
  const next = keyGen()
  ensureOpenRow(rows, next) // 刚开轮次的空占位
  assert.equal(rows.length, 1)
  insertSupplementRow(rows, next, { content: '补充', time: '10:00' })
  // 空占位被丢掉，只剩补充行
  assert.equal(rows.length, 1)
  assert.ok(isSupplementRow(rows[0]))
})

test('insertSupplementRow：收束当前行，后续增量排在其后', () => {
  const rows = []
  const next = keyGen()
  appendText(rows, next, '前一段')
  insertSupplementRow(rows, next, { content: '补充', time: '10:00' })
  appendText(rows, next, '后一段')
  assert.equal(rows.length, 3)
  assert.equal(rows[0].text, '前一段')
  assert.ok(isSupplementRow(rows[1]))
  assert.equal(rows[2].text, '后一段')
})

test('insertSupplementRow：连续插入两条补充不互相吞掉', () => {
  const rows = []
  const next = keyGen()
  insertSupplementRow(rows, next, { content: '第一条', time: '10:00' })
  insertSupplementRow(rows, next, { content: '第二条', time: '10:01' })
  assert.equal(rows.length, 2)
  assert.equal(rows[0].supplement.content, '第一条')
  assert.equal(rows[1].supplement.content, '第二条')
})

test('每行 key 唯一且稳定（插入不影响已有行）', () => {
  const rows = []
  const next = keyGen()
  appendText(rows, next, 'a')
  const keyOfFirst = rows[0].key
  insertSupplementRow(rows, next, { content: '补充', time: '10:00' })
  appendText(rows, next, 'b')
  assert.equal(rows[0].key, keyOfFirst, '插入后原有行的 key 不应改变')
  const keys = rows.map((r) => r.key)
  assert.equal(new Set(keys).size, keys.length, 'key 必须互不相同')
})

test('isEmptyRow：各种空行判定', () => {
  assert.equal(isEmptyRow(null), true)
  assert.equal(isEmptyRow({ think: [], text: '', tools: [] }), true)
  assert.equal(isEmptyRow({ text: 'x' }), false)
  assert.equal(isEmptyRow({ think: ['a'] }), false)
  assert.equal(isEmptyRow({ tools: [{ id: 1 }] }), false)
  assert.equal(isEmptyRow({ supplement: { content: 'c' } }), false)
})

test('完整一轮：思考 → 正文 → 工具卡按顺序落在同一行', () => {
  const rows = []
  const next = keyGen()
  appendThink(rows, next, '先看看文件')
  appendTool(rows, next, { id: 't1', status: 'running' })
  appendText(rows, next, '我来读取一下')
  assert.equal(rows.length, 1)
  assert.deepEqual(rows[0].think, ['先看看文件'])
  assert.equal(rows[0].text, '我来读取一下')
  assert.equal(rows[0].tools.length, 1)
})

console.log(`\n通过 ${passed} 个，失败 ${failed} 个`)
if (failed > 0) process.exit(1)