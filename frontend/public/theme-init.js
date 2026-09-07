// 提前应用已保存的主题，避免首屏闪烁（classic 同步脚本，置于 <head>；与 CSP script-src 'self' 兼容）
;(function () {
  try {
    document.documentElement.dataset.theme = localStorage.getItem('dsw-theme') || 'dark'
  } catch (e) {
    /* 忽略隐私模式等异常 */
  }
})()
