// 全局确认对话框
//
// 为什么不用 window.confirm：
//   它的样式完全跟随浏览器、无法体现「删除类操作」的危险色，
//   而本后台的删除/停用操作不可逆，视觉提示很重要。
//
// 用法：const ok = await confirmDialog({ title, message, confirmText, danger })
// 组件 AdminApp 里挂一个 <ConfirmHost ref="..."/>，本模块通过注册的实例渲染。

let hostRef = null

/** 由 AdminApp 在挂载时调用，把弹窗宿主组件注册进来。 */
export function registerConfirmHost(instance) {
  hostRef = instance
}

/**
 * 弹出确认框。
 *
 * @returns {Promise<boolean>} 用户点「确认」为 true，取消/关闭为 false
 */
export function confirmDialog({
  title,
  message,
  confirmText = '确认',
  cancelText = '取消',
  danger = false,
}) {
  if (!hostRef) {
    // 宿主未注册（理论不可达）：退化为原生 confirm，至少不会让操作卡死
    return Promise.resolve(window.confirm(message))
  }
  return hostRef.open({ title, message, confirmText, cancelText, danger })
}
