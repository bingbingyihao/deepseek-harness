'use strict'

/**
 * 构建前端并归集桌面运行资源：
 *   frontend/dist              → desktop/resources/web
 *   backend/target/*.jar       → desktop/resources/server/app.jar
 * 运行前提：frontend 依赖已安装（npm install）、后端可 mvn package。
 */
const { execSync } = require('child_process')
const fs = require('fs')
const path = require('path')

const ROOT = path.resolve(__dirname, '..', '..')
const FRONTEND = path.join(ROOT, 'frontend')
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

// 1. 构建前端
run('npm run build', FRONTEND)

// 2. 确保后端 jar 存在
let jar = newestJar()
if (!jar) {
  run('mvn -q -DskipTests package', BACKEND)
  jar = newestJar()
}
if (!jar) throw new Error('未找到后端 jar，请检查 backend 构建产物')

// 3. 归集资源
fs.rmSync(WEB_OUT, { recursive: true, force: true })
fs.mkdirSync(WEB_OUT, { recursive: true })
fs.cpSync(path.join(FRONTEND, 'dist'), WEB_OUT, { recursive: true })

fs.mkdirSync(SERVER_OUT, { recursive: true })
fs.copyFileSync(jar, path.join(SERVER_OUT, 'app.jar'))

console.log('资源就绪：')
console.log(`  web    → ${WEB_OUT}`)
console.log(`  server → ${path.join(SERVER_OUT, 'app.jar')} (from ${jar})`)
