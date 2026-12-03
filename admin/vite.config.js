import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 管理端独立前端项目：与用户端共用同一个后端（/api/v1/admin/**）。
//
// 端口刻意与用户端（5173）分开：两边经常同时开着，
// 共用端口会导致「改了用户端结果打开的是管理端」这种低级混乱。
//
// ADMIN_BASE：部署子路径。开发时是 '/'，部署到站点 /admin/ 子路径下时
// 用 `ADMIN_BASE=/admin/ npm run build` 构建，产物里的资源引用就会带上 /admin/ 前缀
// （否则打开 /admin/ 会整站 404——资源被请求到站点根）。
const ADMIN_BASE = process.env.ADMIN_BASE || '/'

export default defineConfig({
  base: ADMIN_BASE,
  plugins: [vue()],
  server: {
    port: 5174,
    open: false,
    proxy: {
      '/api': {
        target: 'http://localhost:8080',
        changeOrigin: true,
        // 后端开启本地访问令牌时（HARNESS_TOKEN），由代理统一注入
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
