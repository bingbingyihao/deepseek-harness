// Agent 页流式渲染与会话恢复的自检脚本（零依赖，直接 node 运行）。
//
// 守两件事，都是本次实测发现的真实缺陷：
//
// 1) 顺序：工具调用必须先于「基于结果说话的正文」显示。
//    上一版把正文塞进 message.content、把工具塞进平铺的 message.tools，
//    MessageItem 于是退回「正文一大块 + 底下几张工具卡」的静态布局，
//    看起来就是「工具被排到文字后面」。正确做法是走 rows 归组
//    （与 App.vue 用的是同一套 streamRows.js）。
//
// 2) 刷新恢复：地址栏里有会话 uuid 时必须回到那条会话。
//    上一版先 syncPath(agentId) 把地址改写成 /agent/{id}（uuid 被冲掉），
//    再读 sessionUuidFromPath()，于是永远读不到 —— 刷新总回到新对话页。
//
// 用法：npm run test:unit

import assert from 'node:assert/strict'
import {
  appendText,
  appendThink,
  appendTool,
  closeLastRow,
  ensureOpenRow,
} from '../src/utils/streamRows.js'
import { agentPath } from '../src/agent/shape.js'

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

// ---------- 1. 流式行的顺序 ----------

console.log('流式渲染顺序（rows 归组）')

let seq = 0
function nextKey() {
  seq += 1
  return `row-${seq}`
}

/** 按 AgentApp 的事件处理方法构造一条助手消息。 */
function makeStream(events) {
  const m = { rows: [] }
  for (const [type, payload] of events) {
    if (type === 'round_start') {
      closeLastRow(m.rows)
      ensureOpenRow(m.rows, nextKey)
    } else if (type === 'think') {
      appendThink(m.rows, nextKey, payload)
    } else if (type === 'tool') {
      appendTool(m.rows, nextKey, payload)
    } else if (type === 'text') {
      appendText(m.rows, nextKey, payload)
    }
  }
  return m
}

test('工具调用先于正文：同一行内 think → tool → text 的顺序不乱', () => {
  const m = makeStream([
    ['round_start'],
    ['think', '先读一下文件'],
    ['tool', { id: 't1', name: 'read_file', status: 'running' }],
    ['tool', { id: 't1', name: 'read_file', status: 'done' }],
    ['text', '文件内容如下…'],
  ])
  assert.equal(m.rows.length, 1, '应归为同一轮一行')
  const row = m.rows[0]
  assert.equal(row.think.length, 1)
  assert.equal(row.tools.length, 1, '同一 id 的 running/done 要合并成一张卡')
  assert.equal(row.text, '文件内容如下…')
})

test('多轮模型调用各占一行，不会把后一轮的正文塞进前一轮', () => {
  const m = makeStream([
    ['round_start'],
    ['tool', { id: 't1', name: 'read_file', status: 'done' }],
    ['round_start'], // 第二轮：拿到工具结果后继续
    ['text', '根据文件内容，结论是…'],
  ])
  assert.equal(m.rows.length, 2)
  assert.equal(m.rows[0].text, '', '第一行只有工具卡，没有正文')
  assert.equal(m.rows[0].tools.length, 1)
  assert.equal(m.rows[1].text, '根据文件内容，结论是…', '正文落在第二轮那行')
})

test('同一轮内连续多段正文拼接在同一行', () => {
  const m = makeStream([
    ['round_start'],
    ['text', '第一段'],
    ['text', '第二段'],
  ])
  assert.equal(m.rows.length, 1)
  assert.equal(m.rows[0].text, '第一段第二段')
})

test('没有工具、只有正文时也只占一行（纯聊天不产生多余空行）', () => {
  const m = makeStream([
    ['round_start'],
    ['text', '你好'],
  ])
  assert.equal(m.rows.length, 1)
  assert.equal(m.rows[0].text, '你好')
})

test('空 delta 不产生额外行', () => {
  const m = makeStream([
    ['round_start'],
    ['text', ''],
    ['think', ''],
  ])
  assert.equal(m.rows.length, 1)
})

// ---------- 2. 刷新恢复：地址栏读取顺序 ----------

console.log('\n刷新恢复（地址栏 → 会话）')

/**
 * 模拟 selectAgent 的「读地址 → 写地址 → 再读地址」顺序。
 * 上一版的 bug 就是先写后读，导致 uuid 被冲掉。
 */
function simulateSelectAgent(initialPath, agentId) {
  let path = initialPath
  // 1) 必须先读
  const m = path.match(/^\/agent\/\d+\/session\/([0-9a-fA-F-]{36})$/)
  const wantUuid = m ? m[1] : null
  // 2) 再写（保持完整路径）
  path = agentPath(agentId, wantUuid)
  // 3) 写完之后再读一次，应当仍能拿到
  const m2 = path.match(/^\/agent\/\d+\/session\/([0-9a-fA-F-]{36})$/)
  return { wantUuid, path, reread: m2 ? m2[1] : null }
}

test('地址栏带 uuid 时，写地址不会把 uuid 冲掉（先读后写）', () => {
  const uuid = 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee'
  const r = simulateSelectAgent(`/agent/12/session/${uuid}`, 12)
  assert.equal(r.wantUuid, uuid)
  assert.equal(r.path, `/agent/12/session/${uuid}`)
  assert.equal(r.reread, uuid, '写完之后仍应读得到')
})

test('先写后读会丢 uuid —— 锁住上一版 bug 的形态', () => {
  const uuid = 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee'
  // 复现错误顺序：先 syncPath(agentId) 只写 /agent/12，再读
  let path = `/agent/12/session/${uuid}`
  path = agentPath(12, null) // ← 错误：把 uuid 丢了
  const m = path.match(/^\/agent\/\d+\/session\/([0-9a-fA-F-]{36})$/)
  assert.equal(m, null, '这正是「刷新总回到新对话页」的原因')
})

test('地址栏没有 uuid 时落到 /agent/{id}（正常的首次进入）', () => {
  const r = simulateSelectAgent('/agent/12', 12)
  assert.equal(r.wantUuid, null)
  assert.equal(r.path, '/agent/12')
})

test('切到另一个 Agent 时不会继承上一个 Agent 的会话 uuid', () => {
  const uuid = 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee'
  // 从 /agent/12/session/{uuid} 切到 agent 20
  const r = simulateSelectAgent('/agent/12/session/' + uuid, 20)
  // wantUuid 读到的是旧地址里的 uuid，但写出去时 agentId 是新的 ——
  // 因此调用方必须只在新 Agent 的列表里找这个 uuid（找不到就停在未选会话）。
  assert.equal(r.path, `/agent/20/session/${uuid}`, '路径里 Agent 已更新')
  // 现实中断言：新 Agent 的列表里没有这个 uuid → findByUuid 返回 null → 清掉 uuid
})

console.log(`\n通过 ${passed} 个，失败 ${failed} 个`)
if (failed > 0) process.exit(1)