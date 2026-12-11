'use strict'

const { spawn } = require('child_process')
const net = require('net')

/**
 * 检测 JDK：执行 `java -version` 并解析主版本号。
 * resolve 形如 { ok, found, version, raw }，ok = found && version >= 17
 * 带 10s 超时（进程挂起时不再无限阻塞 boot 流程），按退出码判定 java 是否真实可用。
 */
function checkJava(timeoutMs = 10000) {
  return new Promise((resolve) => {
    let settled = false
    const p = spawn('java', ['-version'], { windowsHide: true })
    let out = ''
    p.stdout.on('data', (d) => {
      out += d
    })
    p.stderr.on('data', (d) => {
      out += d
    })
    const finish = (result) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      resolve(result)
    }
    const timer = setTimeout(() => {
      try {
        p.kill()
      } catch {
        /* ignore */
      }
      finish({ ok: false, found: false, version: 0, raw: '' })
    }, timeoutMs)
    p.on('error', () => finish({ ok: false, found: false, version: 0, raw: '' }))
    p.on('close', (code) => {
      const raw = (out.split(/\r?\n/)[0] || '').trim()
      const m = out.match(/version\s+"?(\d+)(?:\.(\d+))?/)
      let major = 0
      if (m) major = m[1] === '1' ? parseInt(m[2] || '0', 10) : parseInt(m[1], 10)
      // 非零退出码说明拿到的并非可用的 java（或启动即失败），不应误报为“版本过低”
      const found = code === 0 && m != null
      finish({ ok: found && major >= 17, found, version: found ? major : 0, raw })
    })
  })
}

/**
 * 检测 MySQL：仅 TCP 探测端口是否可达（账号校验由后端启动时完成）。
 *
 * <p>只在 dbType=mysql 时调用。H2 兜底模式下没有外部数据库可探测，
 * 调用方会跳过这一步（见 main.js 的 boot 流程）——否则用户会卡在
 * 「无法连接 MySQL」的错误页，而这恰恰是他选 H2 想绕开的问题。
 */
function checkMySql(host, port, timeoutMs = 2000) {
  return new Promise((resolve) => {
    const socket = net.connect({ host, port })
    const timer = setTimeout(() => {
      socket.destroy()
      resolve(false)
    }, timeoutMs)
    socket.on('connect', () => {
      clearTimeout(timer)
      socket.destroy()
      resolve(true)
    })
    socket.on('error', () => {
      clearTimeout(timer)
      socket.destroy()
      resolve(false)
    })
  })
}

module.exports = { checkJava, checkMySql }
