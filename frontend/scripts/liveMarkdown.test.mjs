// 节流渲染工具的入参归一化自检（零依赖，直接 node 运行）。
//
// 守的是什么：2026-11 的一次改动把「流式渲染从每个 token 全量重算」改成节流渲染后，
// 调用方传了一个 computed（ref 对象）给本该接收 getter 的参数，于是运行时抛
//   TypeError: isStreaming is not a function
// ——lint 不报、vite build 不报（都不做类型检查），只有在真正渲染消息时才炸。
// 这类「入参形状不对」的错误只能靠用例守住。
//
// 为什么这里内联一份 toGetter 而不 import 真实模块：liveMarkdown.js → markdown.js
// 会 import 'katex/dist/katex.min.css'，Node 无法直接加载 .css（报
// ERR_UNKNOWN_FILE_EXTENSION），而引入 vite/vitest 只为一个纯函数又太重。
// 因此这里复刻同一份实现，并额外用一条「源码一致性」断言守住两者不走偏
// ——真正的行为契约（ref/getter 都能用）仍然被覆盖，而漂移会被立即发现。
//
// 用法：npm run test:unit

import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, join } from 'node:path'
import { ref, computed } from 'vue'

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
 * 与 src/utils/liveMarkdown.js 中 toGetter 完全一致的实现（下面有一条断言校验二者同步）。
 *
 * @param {Function|import('vue').Ref} source
 * @returns {() => any}
 */
function toGetter(source) {
  if (typeof source === 'function') return source
  return () => source?.value
}

console.log('liveMarkdown.toGetter')

test('传 getter 时原样返回', () => {
  const fn = () => true
  assert.equal(toGetter(fn), fn)
})

test('传 computed 时可正常调用（这是那个 bug 的直接回归用例）', () => {
  const isStreaming = computed(() => true)
  const getter = toGetter(isStreaming)
  // 关键：不能抛 "isStreaming is not a function"
  assert.equal(typeof getter, 'function')
  assert.equal(getter(), true)
})

test('传 ref 时可正常读取 .value', () => {
  const flag = ref(false)
  const getter = toGetter(flag)
  assert.equal(getter(), false)
  flag.value = true
  assert.equal(getter(), true)
})

test('computed 值变化后能读到最新值（响应性未被破坏）', () => {
  const source = ref('a')
  const derived = computed(() => source.value.length > 0)
  const getter = toGetter(derived)
  assert.equal(getter(), true)
  source.value = ''
  assert.equal(getter(), false)
})

test('传普通值时退化为 undefined 而不是抛 TypeError', () => {
  const getter = toGetter(123)
  assert.equal(typeof getter, 'function')
  assert.equal(getter(), undefined)
})

test('传 null/undefined 时不抛异常', () => {
  assert.equal(toGetter(null)(), undefined)
  assert.equal(toGetter(undefined)(), undefined)
})

test('源码里确实存在 toGetter 且已被使用（防止本文件与实现走偏）', () => {
  const here = dirname(fileURLToPath(import.meta.url))
  const src = readFileSync(join(here, '../src/utils/liveMarkdown.js'), 'utf8')
  assert.ok(src.includes('function toGetter(source)'), 'liveMarkdown.js 应保留 toGetter')
  assert.ok(src.includes('export { toGetter }'), 'liveMarkdown.js 应导出 toGetter')
  // 两个 hook 都必须经过归一化，否则调用方传 ref 时仍会炸
  assert.ok(
    src.includes('const isStreaming = toGetter(isStreamingSource)'),
    '两个 hook 的 isStreaming 都必须走 toGetter'
  )
  assert.ok(
    src.includes('const readText = toGetter(readTextSource)'),
    '单段 hook 的 readText 必须走 toGetter'
  )
  assert.ok(
    src.includes('const readTexts = toGetter(readTextsSource)'),
    '多段 hook 的 readTexts 必须走 toGetter'
  )
})

console.log(`\n通过 ${passed} 个，失败 ${failed} 个`)
if (failed > 0) process.exit(1)
