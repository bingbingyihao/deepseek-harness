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
 * 监听 127.0.0.1 随机空闲端口。
 */
function startProxyServer({ webDir, backendHost = '127.0.0.1', backendPort }) {
  return new Promise((resolve, reject) => {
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
    server.on('error', reject)
    server.listen(0, '127.0.0.1', () => resolve({ server, port: server.address().port }))
  })

  function proxyApi(req, res) {
    const headers = { ...req.headers }
    HOP_BY_HOP.forEach((h) => delete headers[h])
    headers.host = `${backendHost}:${backendPort}`
    const proxyReq = http.request(
      { host: backendHost, port: backendPort, path: req.url, method: req.method, headers },
      (proxyRes) => {
        const resHeaders = { ...proxyRes.headers }
        HOP_BY_HOP.forEach((h) => delete resHeaders[h])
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
    res.writeHead(200, { 'Content-Type': type })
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
}

module.exports = { startProxyServer }
