'use strict'

/**
 * 构建前端并归集桌面运行资源：
 *   frontend/dist              → desktop/resources/web          （用户端，站点根路径）
 *   admin/dist                 → desktop/resources/web/admin    （管理端，/admin/ 子路径）
 *   backend/target/*.jar       → desktop/resources/server/app.jar
 * 运行前提：frontend 与 admin 的依赖均已安装（npm install）、后端可 mvn package。
 *
 * 为什么管理端用 /admin/ 子路径而不是独立端口：
 *   桌面端只有一个同源服务（见 lib/proxy.js），它按 webDir 提供静态文件并反代 /api。
 *   管理端放进 webDir/admin 后天然同源：不必再开一个端口，也不必给新端口加 CORS 白名单，
 *   管理端页面访问 /api 直接复用既有的 Cookie 令牌注入与 Origin 校验。
 *
 * 注意构建管理端必须带 ADMIN_BASE=/admin/：
 *   否则产物里是 /assets/... 这样的站点根绝对路径，挂到 /admin/ 下会整站 404。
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
const ADMIN_OUT = path.join(WEB_OUT, 'admin')
const SERVER_OUT = path.join(RESOURCES, 'server')

function run(cmd, cwd, env) {
  console.log(`> ${cmd}  (in ${path.relative(ROOT, cwd)})`)
  execSync(cmd, { cwd, stdio: 'inherit', shell: true, env: { ...process.env, ...(env || {}) } })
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

// 1. 构建用户端（站点根路径）
run('npm run build', FRONTEND)

// 2. 构建管理端（/admin/ 子路径）
run('npm run build', ADMIN, { ADMIN_BASE: '/admin/' })

// 3. 确保后端 jar 存在
let jar = newestJar()
if (!jar) {
  run('mvn -q -DskipTests package', BACKEND)
  jar = newestJar()
}
if (!jar) throw new Error('未找到后端 jar，请检查 backend 构建产物')

// 4. 归集资源
fs.rmSync(WEB_OUT, { recursive: true, force: true })
fs.mkdirSync(WEB_OUT, { recursive: true })
fs.cpSync(path.join(FRONTEND, 'dist'), WEB_OUT, { recursive: true })

// 管理端放到 web/admin 下，成为同源服务的一个子目录
fs.cpSync(path.join(ADMIN, 'dist'), ADMIN_OUT, { recursive: true })

fs.mkdirSync(SERVER_OUT, { recursive: true })
fs.copyFileSync(jar, path.join(SERVER_OUT, 'app.jar'))

console.log('资源就绪：')
console.log(`  web       → ${WEB_OUT}`)
console.log(`  web/admin → ${ADMIN_OUT}`)
console.log(`  server    → ${path.join(SERVER_OUT, 'app.jar')} (from ${jar})`)
