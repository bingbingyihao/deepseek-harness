// 检查所有 .vue 单文件组件里「模板引用了但 script setup 未声明」的标识符。
//
// 为什么需要它：`isEditorRoute` 曾被误删，但模板里仍在用，
// 于是运行时只打印一条 Vue warn（"was accessed during render but is not defined on instance"），
// 页面看着「能用」、构建也不失败，但依赖它的整块功能（文件编辑器路由）静默失效。
// eslint（vue3 默认规则集）与 vite build 都抓不到这类漏声明，所以单独做一次基于
// Vue 编译器的机械核对：把模板编译成渲染函数，凡是落到 `_ctx.xxx` 的标识符，
// 就是「setup 没提供、只能去组件实例上找」的——这正是那条警告的成因。
//
// 用法：npm run check:sfc
const fs = require('fs')
const path = require('path')
const { parse, compileScript, compileTemplate } = require('@vue/compiler-sfc')

const SRC = path.join(__dirname, 'src')

// Vue 运行时/内置组件与渲染期属性：它们落到 _ctx 是合法的
const ALLOWED = new Set([
  '$event',
  '$slots',
  '$props',
  '$attrs',
  '$refs',
  '$emit',
  '$el',
  '$options',
  '$parent',
  '$root',
  '$data',
  '$forceUpdate',
  '$nextTick',
  '$watch',
  'Transition',
  'TransitionGroup',
  'KeepAlive',
  'Teleport',
  'Suspense',
  // 模板内联表达式里允许出现的全局对象（如 `() => Promise.resolve([])`）
  'Promise',
  'Object',
  'Array',
  'Math',
  'Date',
  'JSON',
  'Number',
  'String',
  'Boolean',
  'Map',
  'Set',
  'console',
])

/** 递归收集 .vue 文件（跳过 node_modules 与构建产物）。 */
function walk(dir, out = []) {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name)
    if (entry.isDirectory()) {
      if (['node_modules', 'dist', '.git'].includes(entry.name)) continue
      walk(full, out)
    } else if (entry.name.endsWith('.vue')) {
      out.push(full)
    }
  }
  return out
}

/** 检查单个组件，返回问题列表（空表示通过）。 */
function check(file) {
  const source = fs.readFileSync(file, 'utf8')
  const rel = path.relative(process.cwd(), file)
  const { descriptor, errors } = parse(source, { filename: file })
  if (errors.length) {
    return errors.map((e) => `${rel}: SFC 解析失败 - ${e.message || e}`)
  }
  // 只检查用了 <script setup> 的组件：普通 <script> 的模板引用走 options API，规则不同
  if (!descriptor.scriptSetup) return []
  if (!descriptor.template) return []

  const id = 'sfc-check'
  let script
  try {
    script = compileScript(descriptor, { id })
  } catch (e) {
    return [`${rel}: script setup 编译失败 - ${e.message}`]
  }

  const compiled = compileTemplate({
    source: descriptor.template.content,
    filename: file,
    id,
    compilerOptions: { bindingMetadata: script.bindings },
  })
  if (compiled.errors && compiled.errors.length) {
    return compiled.errors.map((e) => `${rel}: 模板编译失败 - ${e.message || e}`)
  }

  // 落到 _ctx 的标识符 = 模板要用、但 setup 没提供
  const ctxUsed = new Set()
  const re = /_ctx\.([A-Za-z_$][\w$]*)/g
  let m
  while ((m = re.exec(compiled.code))) ctxUsed.add(m[1])

  const bindings = new Set(Object.keys(script.bindings || {}))
  return [...ctxUsed]
    .filter((name) => !ALLOWED.has(name) && !bindings.has(name))
    .sort()
    .map(
      (name) =>
        `${rel}: 模板引用了 "${name}"，但 <script setup> 中未声明` +
        `（运行时会打印 Property "${name}" was accessed during render but is not defined on instance）`
    )
}

if (!fs.existsSync(SRC)) {
  console.error('未找到 src 目录: ' + SRC)
  process.exit(1)
}

const files = walk(SRC)
const problems = files.flatMap(check)

if (problems.length) {
  console.error('发现 ' + problems.length + ' 处「模板引用未声明」问题：')
  problems.forEach((p) => console.error('  - ' + p))
  process.exit(1)
}

console.log(`OK: 已检查 ${files.length} 个 .vue 组件，未发现模板引用未声明的问题`)
