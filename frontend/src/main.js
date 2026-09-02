import { createApp } from 'vue'
import App from './App.vue'
import './styles/theme.css'
import { initTheme } from './utils/theme.js'

// 默认请求真实后端（经 vite proxy 转发到 Spring Boot）；
// 如需使用 MSW 纯前端 mock，启动时设置环境变量 VITE_ENABLE_MOCK=true
async function bootstrap() {
  // 先应用已保存的主题（CSS 变量 + 代码高亮），避免闪烁
  initTheme()
  if (import.meta.env.DEV && import.meta.env.VITE_ENABLE_MOCK === 'true') {
    const { setupMocks } = await import('./mocks/browser.js')
    await setupMocks()
  }
  createApp(App).mount('#app')
}

bootstrap()
