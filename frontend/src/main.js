import { createApp } from 'vue'
import App from './App.vue'
import AgentApp from './agent/AgentApp.vue'
import './styles/theme.css'
import { initTheme } from './utils/theme.js'
import { installGlobalErrorHandlers } from './utils/errors.js'

// 默认请求真实后端（经 vite proxy 转发到 Spring Boot）；
// 如需使用 MSW 纯前端 mock，启动时设置环境变量 VITE_ENABLE_MOCK=true
async function bootstrap() {
  // 先应用已保存的主题（CSS 变量 + 代码高亮），避免闪烁
  initTheme()
  if (import.meta.env.DEV && import.meta.env.VITE_ENABLE_MOCK === 'true') {
    const { setupMocks } = await import('./mocks/browser.js')
    await setupMocks()
  }
  // /agent 与 /editor 一样是「整页独立」入口：它有自己的界面与状态机，
  // 不该被管理模式 App.vue 那套框架（侧栏、群聊、设置弹窗）包住。
  //
  // 为什么用 pathname 判断而不是引入 vue-router：
  //   本项目只有这几处整页入口，引一个路由库要多维护一份路由表与守卫逻辑；
  //   而 pathname 判断只有一行，且与既有 /editor 的做法保持一致。
  //
  // 同时匹配 /agent 与 /agent/{id}：后者是从会话页「前往 Agent 页」跳转落地的地址，
  // 带着 agentId 以便刷新后仍停在同一个 Agent 上。
  const isAgentRoute = /^\/agent(\/|$)/.test(window.location.pathname)
  const app = createApp(isAgentRoute ? AgentApp : App)
  // 全局异常兜底必须在 mount 之前安装：挂载过程本身就可能抛错
  installGlobalErrorHandlers(app)
  app.mount('#app')
}

bootstrap()
