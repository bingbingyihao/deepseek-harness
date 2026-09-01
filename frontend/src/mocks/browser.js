// MSW 浏览器端启动（仅开发环境使用）
import { setupWorker } from 'msw/browser'
import { handlers } from './handlers.js'

export async function setupMocks() {
  const worker = setupWorker(...handlers)
  await worker.start({
    onUnhandledRequest: 'bypass',
    serviceWorker: {
      url: '/mockServiceWorker.js',
    },
  })
}
