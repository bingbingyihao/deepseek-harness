<script setup>
import { ref } from 'vue'

// 确认对话框宿主：由 utils/modal.js 通过 registerConfirmHost 拿到实例后调用 open()。
// 用 Promise 而不是「回调 + 全局状态」，是为了让调用方能写成 await confirmDialog(...) 的直线逻辑。

const visible = ref(false)
const opts = ref({ title: '', message: '', confirmText: '确认', cancelText: '取消', danger: false })
let resolver = null

function open(options) {
  opts.value = { ...opts.value, ...options }
  visible.value = true
  return new Promise((resolve) => {
    resolver = resolve
  })
}

function close(result) {
  visible.value = false
  if (resolver) {
    resolver(result)
    resolver = null
  }
}

defineExpose({ open })
</script>

<template>
  <div v-if="visible" class="modal-mask" @click.self="close(false)">
    <div class="modal-card" style="max-width: 380px">
      <div class="modal-head">
        <span>{{ opts.title }}</span>
      </div>
      <div class="modal-body">
        <p style="font-size: 13.5px; line-height: 1.7; color: var(--dsw-text-2)">
          {{ opts.message }}
        </p>
      </div>
      <div class="modal-foot">
        <button class="btn" @click="close(false)">{{ opts.cancelText }}</button>
        <button
          class="btn"
          :class="opts.danger ? 'btn-danger' : 'btn-primary'"
          @click="close(true)"
        >
          {{ opts.confirmText }}
        </button>
      </div>
    </div>
  </div>
</template>
