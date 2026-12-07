// Agent 页数据形状适配的自检脚本（零依赖，直接 node 运行）。
//
// 守的是什么：后端返回结构与前端假设的契约。上一版前端把
// `[{ session: {...}, readOnly }]` 当成会话数组直接用，于是：
//   - 左侧会话列表每项的 s.id / s.title 全是 undefined
//   - 点一下「没反应」（emit 出去的 id 是 undefined）
//   - 标题列全是占位「新会话」
//   - 地址栏也带不上会话 id
// 而 eslint 与 check:sfc 都发现不了这类错位 —— 只有真跑起来点一下才暴露。
// 所以把形状规则抽成纯函数并用下面的用例锁住。
//
// 用法：npm run test:unit

import assert from 'node:assert/strict'
import {
  agentPath,
  findByUuid,
  unwrapSession,
  unwrapSessionList,
} from '../src/agent/shape.js'

let passed = 0
let failed = 0

function test(name, fn) {
  try {
    fn()
    passed += 1
    console.log('  ✓', name)
  } catch (e) {
    failed += 1
    console.log('  ✗', name)
    console.log('     ', e.message)
  }
}

console.log('shape（Agent 页数据形状适配）')

// ---------- unwrapSession ----------

test('解包后端包装结构 { session, readOnly }', () => {
  const item = { session: { id: 7, uuid: 'u-7', title: '会议纪要' }, readOnly: false }
  const s = unwrapSession(item)
  assert.equal(s.id, 7)
  assert.equal(s.uuid, 'u-7')
  assert.equal(s.title, '会议纪要')
})

test('已经是裸会话对象时原样返回（兼容后端改形状）', () => {
  const s = unwrapSession({ id: 9, uuid: 'u-9', title: 't' })
  assert.equal(s.id, 9)
})

test('null / undefined / 非对象一律返回 null', () => {
  assert.equal(unwrapSession(null), null)
  assert.equal(unwrapSession(undefined), null)
  assert.equal(unwrapSession('x'), null)
  assert.equal(unwrapSession(42), null)
})

test('没有 id 的条目返回 null（否则会渲染成点不动的死条目）', () => {
  assert.equal(unwrapSession({ session: { uuid: 'u-1', title: 'x' } }), null)
  assert.equal(unwrapSession({ uuid: 'u-1' }), null)
})

// ---------- unwrapSessionList ----------

test('整个列表都能摊平', () => {
  const list = unwrapSessionList([
    { session: { id: 1, uuid: 'a' }, readOnly: false },
    { session: { id: 2, uuid: 'b' }, readOnly: false },
  ])
  assert.equal(list.length, 2)
  assert.deepEqual(
    list.map((s) => s.id),
    [1, 2]
  )
})

test('列表里的坏条目被丢掉，不影响其余条目', () => {
  const list = unwrapSessionList([
    { session: { id: 1, uuid: 'a' } },
    null,
    { session: {} }, // 没有 id
    { session: { id: 3, uuid: 'c' } },
  ])
  assert.deepEqual(
    list.map((s) => s.id),
    [1, 3]
  )
})

test('非数组输入返回空数组（接口返回 null 时不能炸）', () => {
  assert.deepEqual(unwrapSessionList(null), [])
  assert.deepEqual(unwrapSessionList(undefined), [])
  assert.deepEqual(unwrapSessionList({}), [])
})

// ---------- findByUuid ----------

test('按 uuid 找到会话', () => {
  const list = [{ id: 1, uuid: 'a' }, { id: 2, uuid: 'b' }]
  assert.equal(findByUuid(list, 'b').id, 2)
})

test('找不到或参数非法时返回 null（刷新后会话已被删的场景）', () => {
  assert.equal(findByUuid([{ id: 1, uuid: 'a' }], 'zzz'), null)
  assert.equal(findByUuid([{ id: 1, uuid: 'a' }], null), null)
  assert.equal(findByUuid(null, 'a'), null)
})

// ---------- agentPath ----------

test('没有 agent 时退到 /agent', () => {
  assert.equal(agentPath(null, null), '/agent')
  assert.equal(agentPath(null, 'u-1'), '/agent')
})

test('只有 agent：表示该 Agent 下还没选会话', () => {
  assert.equal(agentPath(12, null), '/agent/12')
})

test('带会话 uuid：刷新与分享都落到同一条会话', () => {
  assert.equal(agentPath(12, 'abc-123'), '/agent/12/session/abc-123')
})

console.log(`\n通过 ${passed} 个，失败 ${failed} 个`)
if (failed > 0) process.exit(1)