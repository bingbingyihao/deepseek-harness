import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  server: {
    port: 5173,
    open: false,
    // 开发环境把 /api/v1 请求转发到后端服务（Spring Boot 8080）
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
