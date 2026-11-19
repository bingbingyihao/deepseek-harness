// 临时校验：确认顶栏用到的图标名都能在 AppIcon 中解析到路径
import { readFileSync } from 'node:fs'

const src = readFileSync('src/components/AppIcon.vue', 'utf8')

// 取出别名表与图标表里出现的所有键
const aliasBlock = src.slice(src.indexOf('const strokeMap'), src.indexOf('const resolved'))
const aliases = [...aliasBlock.matchAll(/'([a-z0-9-]+)':\s*'([A-Za-z]+)'/g)].map((m) => [m[1], m[2]])
const iconNames = [...src.matchAll(/^ {2}([A-Za-z][A-Za-z0-9]*):/gm)].map((m) => m[1])

// 取 ChatHeader 里用到的图标名
const header = readFileSync('src/components/ChatHeader.vue', 'utf8')
const used = [...header.matchAll(/<AppIcon\s+name="([a-z0-9-]+)"/g)].map((m) => m[1])
const usedDynamic = [...header.matchAll(/:name="theme === 'dark' \? '([a-z-]+)' : '([a-z-]+)'"/g)]
  .flatMap((m) => [m[1], m[2]])

const all = [...new Set([...used, ...usedDynamic])]
const aliasMap = new Map(aliases)

let bad = 0
for (const name of all) {
  const target = aliasMap.get(name) || name
  const ok = iconNames.includes(target)
  if (!ok) {
    bad += 1
    console.error(`✗ ${name} -> ${target} 未在图标表中找到`)
  } else {
    console.log(`✓ ${name} -> ${target}`)
  }
}

if (bad > 0) {
  console.error(`\n${bad} 个图标无法解析，会渲染成空白`)
  process.exit(1)
}
console.log(`\nChatHeader 用到的 ${all.length} 个图标全部可解析`)