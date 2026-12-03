import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 管理端以 /admin/ 子路径与用户端同源提供（开发、打包、桌面版、Nginx 一致）：
//   - 开发：管理端产物由 npm run build 复制到 frontend/public/admin，
//           于是本 dev server 在 /admin/ 下就提供它；
//   - 打包：Vite 会把 public/ 一并复制进 dist，产物里自然有 dist/admin。
// 因此管理端不需要独立端口，也不需要额外的 CORS 白名单。
export default defineConfig({
  plugins: [
    vue(),
    {
      name: 'admin-index-fallback',
      /**
       * 把 /admin 与 /admin/ 重写到 /admin/index.html。
       *
       * <p>为什么需要：public/ 下的文件按原路径提供，但不做「目录 → index.html」的
       * 隐式映射；而本 dev server 的 SPA 回退会把 /admin/ 当成用户端路由，
       * 返回用户端的 index.html —— 打开就是用户端界面，看着像「管理端没生效」。
       *
       * <p>只精确匹配这两个路径，不碰 /admin/assets/* 与 /admin/xxx.js，
       * 否则静态资源也会被改写成 HTML（浏览器会因 MIME 不对而拒绝执行）。
       */
      configureServer(server) {
        server.middlewares.use((req, _res, next) => {
          if (req.url === '/admin' || req.url === '/admin/') {
            req.url = '/admin/index.html'
          }
          next()
        })
      },
    },
  ],
  server: {
    port: 5173,
    open: false,
    // 开发环境把 /api/v1 请求转发到后端服务（Spring Boot 8080）。
    // 管理端与用户端同源，共用这一条代理即可，无需第二份配置。
    proxy: {
      '/api/v1': {
        target: 'http://localhost:8080',
        changeOrigin: true,
        // 后端开启本地访问令牌时（HARNESS_TOKEN），由代理统一注入，前端代码无需感知
        ...(process.env.HARNESS_TOKEN
          ? { headers: { 'X-Harness-Token': process.env.HARNESS_TOKEN } }
          : {}),
      },
    },
  },
})
