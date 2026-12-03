'use strict'

/**
 * 构建前端并归集桌面运行资源：
 *   frontend/dist              → desktop/resources/web
 *   backend/target/*.jar       → desktop/resources/server/app.jar
 * 运行前提：frontend 与 admin 的依赖均已安装（npm install）、后端可 mvn package。
 *
 * 管理端不再单独占一个目录：
 *   admin 的构建产物会被复制到 frontend/public/admin，
 *   随后构建用户端时由 Vite 一并打进 frontend/dist/admin。
 *   因此这里只需归集 frontend/dist 一个目录，桌面版的 /admin/ 子路径就有了。
 *
 * 顺序必须是「先 admin、后 frontend」：管理端要先进 public/ 才能被打包进去。
 */
const { execSync } = require('child_process')
const fs = require('fs')
const path = require('path')

const ROOT = path.resolve(__dirname, '..', '..')
const FRONTEND = path.join(ROOT, 'frontend')
const ADMIN = path.join(ROOT, 'admin')
const BACKEND = path.join(ROOT, 'backend')
const RESOURCES = path.join(__dirname, '..', 'resources')
const WEB_OUT = path.join(RESOURCES, 'web')
const SERVER_OUT = path.join(RESOURCES, 'server')

function run(cmd, cwd) {
  console.log(`> ${cmd}  (in ${path.relative(ROOT, cwd)})`)
  execSync(cmd, { cwd, stdio: 'inherit', shell: true })
}

function newestJar() {
  const target = path.join(BACKEND, 'target')
  if (!fs.existsSync(target)) return null
  const jars = fs
    .readdirSync(target)
    .filter((f) => /^deepseek-harness-server-.*\.jar$/.test(f) && !f.endsWith('.original'))
    .map((f) => ({ name: f, mtime: fs.statSync(path.join(target, f)).mtimeMs }))
    .sort((a, b) => b.mtime - a.mtime)
  return jars.length ? path.join(target, jars[0].name) : null
}

// 1. 先构建管理端：它会把自己的产物复制到 frontend/public/admin
run('npm run build', ADMIN)

// 2. 再构建用户端：Vite 把 public/admin 一起打进 dist，admin 子路径随之就位
run('npm run build', FRONTEND)

// 3. 确保后端 jar 存在
let jar = newestJar()
if (!jar) {
  run('mvn -q -DskipTests package', BACKEND)
  jar = newestJar()
}
if (!jar) throw new Error('未找到后端 jar，请检查 backend 构建产物')

// 4. 归集资源（管理端已内嵌在 web/admin）
fs.rmSync(WEB_OUT, { recursive: true, force: true })
fs.mkdirSync(WEB_OUT, { recursive: true })
fs.cpSync(path.join(FRONTEND, 'dist'), WEB_OUT, { recursive: true })

fs.mkdirSync(SERVER_OUT, { recursive: true })
fs.copyFileSync(jar, path.join(SERVER_OUT, 'app.jar'))

// 快速自检：管理端确实进来了
const adminIndex = path.join(WEB_OUT, 'admin', 'index.html')
if (!fs.existsSync(adminIndex)) {
  throw new Error(
    '管理端未出现在 web/admin —— 请确认先执行了 admin 的 npm run build（它会把产物复制到 frontend/public/admin）'
  )
}

console.log('资源就绪：')
console.log(`  web       → ${WEB_OUT}`)
console.log(`  web/admin → ${path.join(WEB_OUT, 'admin')}（来自 admin 构建，经 frontend/public 打包进来）`)
console.log(`  server    → ${path.join(SERVER_OUT, 'app.jar')} (from ${jar})`)