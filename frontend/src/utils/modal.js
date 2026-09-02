// 全局确认弹窗状态：由 FeedbackHost 渲染，任意组件调用 confirmDialog() 返回 Promise
import { reactive } from 'vue'

export const modalState = reactive({
  show: false,
  title: '',
  message: '',
  danger: false,
  confirmText: '确定',
  resolve: null,
})

export function confirmDialog({
  title = '提示',
  message = '',
  danger = false,
  confirmText = '确定',
} = {}) {
  modalState.title = title
  modalState.message = message
  modalState.danger = danger
  modalState.confirmText = confirmText
  modalState.show = true
  return new Promise((resolve) => {
    modalState.resolve = resolve
  })
}

export function closeConfirmDialog(result) {
  modalState.show = false
  const resolve = modalState.resolve
  modalState.resolve = null
  resolve?.(result)
}
