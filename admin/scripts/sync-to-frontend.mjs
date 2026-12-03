// 把已构建好的管理端产物（admin/dist）同步到用户端的 public/admin，
// 让用户端的 Vite dev server（5173）以 /admin/ 子路径直接提供它，
// 并让用户端构建时把它一并打进 dist（Vite 会自动复制 public/）。
//
// 为什么需要这个同步：
//   管理端不再跑独立 dev server（那样要额外端口 + CORS 白名单）。
//   改为「一次构建，两处可用」：
//     - 开发：http://localhost:5173/admin/
//     - 打包：frontend/dist/admin（Nginx 与桌面版都只需提供 user 这一个目录）
//
// 用 Node 而不是 PowerShell 脚本：npm scripts 里链式调用 powershell -File
// 在 Windows 上对相对路径与引号的处理很不稳，跨平台也不可行。
//
// 本文件只做复制，不负责构建：由 `npm run build` 先执行 vite build 再调用它。

import { cpSync, existsSync, mkdirSync, readdirSync, rmSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const adminDir = resolve(here, '..')
const dist = join(adminDir, 'dist')
// frontend/public/admin
const target = resolve(adminDir, '..', 'frontend', 'public', 'admin')

if (!existsSync(dist)) {
  console.error(`[sync] dist 不存在：${dist}（请先执行 vite build）`)
  process.exit(1)
}

if (!existsSync(target)) {
  mkdirSync(target, { recursive: true })
} else {
  // 先清空：打包产物文件名带 hash，旧文件残留会越积越多
  for (const name of readdirSync(target)) {
    rmSync(join(target, name), { recursive: true, force: true })
  }
}

cpSync(dist, target, { recursive: true })

console.log(`[sync] admin dist -> ${target}`)
console.log('[sync] dev server serves it at http://localhost:5173/admin/')