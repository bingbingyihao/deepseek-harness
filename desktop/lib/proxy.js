'use strict'

const http = require('http')
const fs = require('fs')
const path = require('path')

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.map': 'application/json',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.gif': 'image/gif',
  '.ico': 'image/x-icon',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
  '.ttf': 'font/ttf',
  '.txt': 'text/plain; charset=utf-8',
  '.wasm': 'application/wasm',
}

const HOP_BY_HOP = ['connection', 'keep-alive', 'transfer-encoding', 'te', 'trailer', 'proxy-authorization', 'proxy-authenticate', 'upgrade']

/**
 * 本地同源服务：
 *  - 静态文件由 webDir 提供（前端构建产物）
 *  - /api/* 反向代理到后端（流式透传，兼容 SSE）
 * 监听 127.0.0.1。传入 webPort 时优先使用该固定端口（保证前端页面源跨启动稳定，
 * 否则每次随机端口会让 localStorage 等按源隔离的数据全部失效）；固定端口被占用时
 * 依次尝试 webPort+1..+9（确定性回退，源依然稳定）。未传 webPort 则随机选空闲端口。
 *
 * 安全：
 *  - 仅允许「来自应用自身页面源」的浏览器请求访问 /api（Origin 白名单）。
 *  - localToken 通过 HttpOnly + SameSite=Strict 的 Cookie 下发给应用页面，
 *    转发 /api 请求时从 Cookie 取值注入 X-Harness-Token——不再对「无 Cookie 的无 Origin
 *    本地进程」代注入令牌，堵住本机其它进程白嫖后端高权限接口的通道。
 *  - 静态响应附带 CSP，作为页面 XSS 防御的第二道防线。
 */
function startProxyServer({ webDir, backendHost = '127.0.0.1', backendPort, webPort, localToken }) {
  return new Promise((resolve, reject) => {
    // 实际监听端口确定后填充：应用自身页面源 = http://127.0.0.1:端口 / http://localhost:端口
    let allowedOrigins = new Set()
    // 令牌 cookie 头；仅回环 http，无需 Secure
    const setCookie = localToken
      ? `x-harness-token=${localToken}; Path=/; HttpOnly; SameSite=Strict`
      : null

    // ---------------- 请求处理 ----------------
    function proxyApi(req, res) {
      // 浏览器请求必须来自应用自身页面源；无 Origin 的请求视为本机非浏览器进程（curl/Node 等），
      // 不再代注入令牌——没有 HttpOnly Cookie 的此类请求到后端会被 401 拦截。
      const origin = req.headers.origin
      if (origin && !allowedOrigins.has(origin)) {
        res.writeHead(403, { 'Content-Type': 'text/plain; charset=utf-8' })
        res.end('Forbidden')
        return
      }
      const headers = { ...req.headers }
      HOP_BY_HOP.forEach((h) => delete headers[h])
      headers.host = `${backendHost}:${backendPort}`
      const token = cookieToken(req)
      if (token) headers['x-harness-token'] = token
      const proxyReq = http.request(
        { host: backendHost, port: backendPort, path: req.url, method: req.method, headers },
        (proxyRes) => {
          const resHeaders = { ...proxyRes.headers }
          HOP_BY_HOP.forEach((h) => delete resHeaders[h])
          if (setCookie) resHeaders['set-cookie'] = setCookie
          res.writeHead(proxyRes.statusCode, resHeaders)
          proxyRes.pipe(res)
        }
      )
      proxyReq.on('error', () => {
        if (!res.headersSent) {
          res.writeHead(502, { 'Content-Type': 'text/plain; charset=utf-8' })
          res.end('后端服务不可用')
        } else {
          res.end()
        }
      })
      req.pipe(proxyReq)
    }

    /** 从 Cookie 头中解析应用页面的访问令牌（HttpOnly，页面 JS 不可读）。 */
    function cookieToken(req) {
      const cookie = req.headers.cookie
      if (!cookie) return null
      for (const part of cookie.split(';')) {
        const [name, ...rest] = part.trim().split('=')
        if (name === 'x-harness-token' && rest.length) {
          return rest.join('=').trim() || null
        }
      }
      return null
    }

    function serveStatic(req, res, pathname) {
      let filePath = path.normalize(pathname).replace(/^[/\\]+/, '')
      filePath = path.join(webDir, filePath)
      if (!filePath.startsWith(webDir)) return notFound(res)
      fs.stat(filePath, (err, st) => {
        if (!err && st.isDirectory()) filePath = path.join(filePath, 'index.html')
        fs.stat(filePath, (err2, st2) => {
          if (!err2 && st2.isFile()) return sendFile(res, filePath)
          // SPA 回退：无扩展名的路径都交给 index.html
          if (!path.extname(pathname)) {
            const idx = path.join(webDir, 'index.html')
            return fs.stat(idx, (e3) => (e3 ? notFound(res) : sendFile(res, idx)))
          }
          notFound(res)
        })
      })
    }

    function sendFile(res, filePath) {
      const type = MIME[path.extname(filePath).toLowerCase()] || 'application/octet-stream'
      const headers = {
        'Content-Type': type,
        'X-Content-Type-Options': 'nosniff',
        'X-Frame-Options': 'DENY',
        'Referrer-Policy': 'no-referrer',
        'Content-Security-Policy':
          "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob: http: https:; " +
          "font-src 'self' data:; connect-src 'self'; worker-src 'self' blob:; media-src 'self' blob:; " +
          "frame-ancestors 'none'; base-uri 'self'; form-action 'self'; object-src 'none'",
      }
      if (setCookie) headers['Set-Cookie'] = setCookie
      res.writeHead(200, headers)
      const stream = fs.createReadStream(filePath)
      stream.on('error', () => {
        if (!res.headersSent) res.writeHead(500)
        res.end()
      })
      stream.pipe(res)
    }

    function notFound(res) {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' })
      res.end('Not Found')
    }

    // ---------------- HTTP 服务 ----------------
    const server = http.createServer((req, res) => {
      let pathname = '/'
      try {
        pathname = decodeURIComponent(new URL(req.url, 'http://localhost').pathname)
      } catch {
        /* 保持默认 */
      }
      if (pathname.startsWith('/api/')) {
        proxyApi(req, res)
      } else {
        serveStatic(req, res, pathname)
      }
    })

    // ---------------- 端口选择与监听 ----------------
    const candidates = webPort ? Array.from({ length: 10 }, (_, i) => webPort + i) : [0]
    let settled = false
    function fail(err) {
      if (!settled) {
        settled = true
        reject(err)
      }
    }
    function tryListen(i) {
      if (i >= candidates.length) return fail(new Error('无可用前端端口'))
      const port = candidates[i]
      const onError = (err) => {
        server.off('listening', onListening)
        if (err.code === 'EADDRINUSE' && port !== 0) return tryListen(i + 1)
        fail(err)
      }
      const onListening = () => {
        server.off('error', onError)
        settled = true
        const actualPort = server.address().port
        allowedOrigins = new Set([`http://127.0.0.1:${actualPort}`, `http://localhost:${actualPort}`])
        resolve({ server, port: actualPort })
      }
      server.once('error', onError)
      server.once('listening', onListening)
      server.listen(port, '127.0.0.1')
    }
    tryListen(0)
  })
}

module.exports = { startProxyServer }
