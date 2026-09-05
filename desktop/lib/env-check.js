'use strict'

const { spawn } = require('child_process')
const net = require('net')

/**
 * 检测 JDK：执行 `java -version` 并解析主版本号。
 * resolve 形如 { ok, found, version, raw }，ok = found && version >= 17
 */
function checkJava() {
  return new Promise((resolve) => {
    const p = spawn('java', ['-version'], { windowsHide: true })
    let out = ''
    p.stdout.on('data', (d) => {
      out += d
    })
    p.stderr.on('data', (d) => {
      out += d
    })
    p.on('error', () => resolve({ ok: false, found: false, version: 0, raw: '' }))
    p.on('close', () => {
      const raw = (out.split(/\r?\n/)[0] || '').trim()
      const m = out.match(/version\s+"?(\d+)(?:\.(\d+))?/)
      let major = 0
      if (m) major = m[1] === '1' ? parseInt(m[2] || '0', 10) : parseInt(m[1], 10)
      resolve({ ok: major >= 17, found: true, version: major, raw })
    })
  })
}

/** 检测 MySQL：仅 TCP 探测端口是否可达（账号校验由后端启动时完成）。 */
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
