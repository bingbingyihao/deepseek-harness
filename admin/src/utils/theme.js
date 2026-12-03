// 管理端主题（亮/暗）切换
//
// 与用户端 frontend/src/utils/theme.js 是同一套思路：
//   通过 <html data-theme="light|dark"> 切换 theme.css 里的 CSS 变量。
// 但刻意不复用那个文件，原因有两个：
//   1. 它 import 了 highlight.js 的主题 CSS，管理端没有代码高亮，不需要这份依赖；
//   2. storage key 分开（dsh.admin.theme）——同一浏览器里可以「用户端用深色、后台用浅色」，
//      这是很常见的偏好（后台常在明亮环境下长时间使用）。
//
// 样式层面完全共用：admin/src/styles/theme.css 就是用户端那份，
// 因此两端的亮/暗配色天然一致。

const STORAGE_KEY = 'dsh.admin.theme'

/** 读取已保存的主题；没有则跟随系统偏好。 */
export function getTheme() {
  try {
    const saved = localStorage.getItem(STORAGE_KEY)
    if (saved === 'light' || saved === 'dark') return saved
  } catch {
    // 隐私模式/禁用存储：读不到就按系统偏好走，不报错
  }
  // 跟随系统：后台默认给一个「和用户环境一致」的初始值，
  // 比硬编码深色更讨喜（深色主题在明亮办公环境下看着很闷）
  try {
    return window.matchMedia('(prefers-color-scheme: light)').matches ? 'light' : 'dark'
  } catch {
    return 'dark'
  }
}

/** 应用主题到 <html data-theme>。 */
export function applyTheme(theme) {
  document.documentElement.dataset.theme = theme
}

/** 保存并应用。 */
export function setTheme(theme) {
  try {
    localStorage.setItem(STORAGE_KEY, theme)
  } catch {
    // 存储不可用时仅本次会话生效
  }
  applyTheme(theme)
}

/** 启动时调用一次。 */
export function initTheme() {
  applyTheme(getTheme())
}
