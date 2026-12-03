import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 管理端永远以 /admin/ 子路径提供（开发、桌面版、Nginx 部署三种场景一致）。
//
// 为什么不再用独立端口 + 独立 dev server：
//   管理端与用户端是同一个后端、同一套登录态，做成同一站点的子路径后，
//   /api 请求天然同源——既不需要给 5174 加 CORS 白名单，也不需要维护第二份代理配置。
//   开发时由用户端的 Vite（5173）把 /admin/ 静态托管出来，打包时由各部署方复制到对应目录。
//
// 想临时用独立端口调试管理端时，仍可：ADMIN_BASE=/ npm run dev（端口见 server.port）。
const ADMIN_BASE = process.env.ADMIN_BASE || '/admin/'

export default defineConfig({
  base: ADMIN_BASE,
  plugins: [vue()],
  server: {
    port: 5174,
    open: false,
    // 仅当用 ADMIN_BASE=/ 独立调试管理端时才需要它：此时页面在 5174，
    // /api 要转发到后端。走 /admin/ 子路径（默认）时由用户端的 5173 代管，不会用到这里。
    proxy: {
      '/api': {
        target: 'http://localhost:8080',
        changeOrigin: true,
        ...(process.env.HARNESS_TOKEN
          ? { headers: { 'X-Harness-Token': process.env.HARNESS_TOKEN } }
          : {}),
      },
    },
  },
  build: {
    outDir: 'dist',
  },
})
