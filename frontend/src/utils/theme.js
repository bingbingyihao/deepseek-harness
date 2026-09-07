// 主题管理：持久化到 localStorage，并通过 data-theme 切换 CSS 变量主题
// 同时负责 highlight.js 代码高亮主题（浅色/深色）的动态切换
import hljsLightUrl from 'highlight.js/styles/github.css?url'
import hljsDarkUrl from 'highlight.js/styles/github-dark.css?url'

const STORAGE_KEY = 'dsw-theme'

export function getTheme() {
  // 隐私模式/禁用站点存储等场景下 localStorage 读取会抛 SecurityError，需兜底
  try {
    return localStorage.getItem(STORAGE_KEY) || 'dark'
  } catch {
    return 'dark'
  }
}

export function applyTheme(theme) {
  document.documentElement.dataset.theme = theme
  let link = document.head.querySelector('link[data-hljs-theme]')
  if (!link) {
    link = document.createElement('link')
    link.rel = 'stylesheet'
    link.dataset.hljsTheme = ''
    document.head.appendChild(link)
  }
  link.href = theme === 'light' ? hljsLightUrl : hljsDarkUrl
}

export function initTheme() {
  applyTheme(getTheme())
}

export function setTheme(theme) {
  try {
    localStorage.setItem(STORAGE_KEY, theme)
  } catch {
    /* 存储不可用时仅当前会话生效 */
  }
  applyTheme(theme)
}
