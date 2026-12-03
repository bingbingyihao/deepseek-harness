import { createApp } from 'vue'
import App from './App.vue'
// 复用用户端的设计令牌（配色、圆角、字体），保证两端视觉一致
import './styles/theme.css'
import './styles/admin.css'
import { initTheme } from './utils/theme.js'

// 先应用已保存的主题，再挂载：否则会先渲染深色再跳到浅色，出现一次可感知的闪烁
initTheme()

createApp(App).mount('#app')
