import { createApp } from 'vue'
import App from './App.vue'
import './styles/theme.css'
import 'highlight.js/styles/github-dark.css'

// 开发环境启用 MSW mock 接口（生产环境请求真实后端）
async function bootstrap() {
  if (import.meta.env.DEV) {
    const { setupMocks } = await import('./mocks/browser.js')
    await setupMocks()
  }
  createApp(App).mount('#app')
}

bootstrap()
