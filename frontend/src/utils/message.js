// 全局轻提示（toast）：由 FeedbackHost 渲染，任意组件调用 showMessage() 即可
import { reactive } from 'vue'

export const messageState = reactive([])

let seed = 0

export function showMessage(text, type = 'success', duration = 2200) {
  const id = ++seed
  messageState.push({ id, type, text })
  setTimeout(() => dismissMessage(id), duration)
}

export function dismissMessage(id) {
  const i = messageState.findIndex((m) => m.id === id)
  if (i !== -1) messageState.splice(i, 1)
}
