<script setup>
// 全局反馈层：确认弹窗 + 轻提示，在 App 根节点挂载一次
import { onMounted, onBeforeUnmount } from 'vue'
import { modalState, closeConfirmDialog } from '../utils/modal.js'
import { messageState } from '../utils/message.js'

function confirm() {
  closeConfirmDialog(true)
}

function cancel() {
  closeConfirmDialog(false)
}

function onKeydown(e) {
  if (e.key === 'Escape' && modalState.show) cancel()
}

onMounted(() => window.addEventListener('keydown', onKeydown))
onBeforeUnmount(() => window.removeEventListener('keydown', onKeydown))
</script>

<template>
  <Teleport to="body">
    <!-- 确认弹窗 -->
    <Transition name="modal">
      <div v-if="modalState.show" class="modal-mask" @click.self="cancel">
        <div class="modal-card">
          <h3 class="modal-title">{{ modalState.title }}</h3>
          <p class="modal-message">{{ modalState.message }}</p>
          <div class="modal-actions">
            <button class="modal-btn cancel" @click="cancel">取消</button>
            <button
              class="modal-btn"
              :class="modalState.danger ? 'danger' : 'primary'"
              @click="confirm"
            >
              {{ modalState.confirmText }}
            </button>
          </div>
        </div>
      </div>
    </Transition>

    <!-- 轻提示 -->
    <div class="toast-wrap">
      <TransitionGroup name="toast">
        <div v-for="t in messageState" :key="t.id" class="toast" :class="t.type">
          {{ t.text }}
        </div>
      </TransitionGroup>
    </div>
  </Teleport>
</template>

<style scoped>
/* ===== 确认弹窗 ===== */
.modal-mask {
  position: fixed;
  inset: 0;
  z-index: 100;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(0, 0, 0, 0.45);
  backdrop-filter: blur(2px);
}

.modal-card {
  width: 360px;
  max-width: calc(100vw - 40px);
  padding: 18px 20px 16px;
  border-radius: var(--dsw-radius-lg);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  box-shadow: var(--dsw-shadow-pop);
}

.modal-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--dsw-text-1);
  margin-bottom: 10px;
}

.modal-message {
  font-size: 13.5px;
  color: var(--dsw-text-2);
  line-height: 1.7;
  margin-bottom: 18px;
  word-break: break-word;
}

.modal-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.modal-btn {
  padding: 6px 16px;
  border-radius: var(--dsw-radius-sm);
  font-size: 13px;
  border: 1px solid transparent;
  transition: all 0.15s;
}

.modal-btn.cancel {
  background: transparent;
  color: var(--dsw-text-2);
  border-color: var(--dsw-border-strong);
}

.modal-btn.cancel:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.modal-btn.primary {
  background: var(--dsw-accent);
  color: #fff;
}

.modal-btn.primary:hover {
  background: var(--dsw-accent-hover);
}

.modal-btn.danger {
  background: var(--dsw-red);
  color: #fff;
}

.modal-btn.danger:hover {
  background: #e05252;
}

.modal-enter-active,
.modal-leave-active {
  transition: opacity 0.15s;
}

.modal-enter-active .modal-card,
.modal-leave-active .modal-card {
  transition: transform 0.15s;
}

.modal-enter-from,
.modal-leave-to {
  opacity: 0;
}

.modal-enter-from .modal-card,
.modal-leave-to .modal-card {
  transform: scale(0.95);
}

/* ===== 轻提示 ===== */
.toast-wrap {
  position: fixed;
  top: 18px;
  left: 50%;
  transform: translateX(-50%);
  z-index: 200;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  pointer-events: none;
}

.toast {
  max-width: calc(100vw - 40px);
  padding: 8px 16px;
  border-radius: var(--dsw-radius-md);
  font-size: 13px;
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  border-left: 3px solid var(--dsw-border-strong);
  box-shadow: var(--dsw-shadow-pop);
  color: var(--dsw-text-1);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.toast.success {
  border-left-color: var(--dsw-green);
}

.toast.error {
  border-left-color: var(--dsw-red);
  color: var(--dsw-red);
}

.toast-enter-active,
.toast-leave-active {
  transition: all 0.2s ease;
}

.toast-enter-from,
.toast-leave-to {
  opacity: 0;
  transform: translateY(-8px);
}
</style>
/* ============================================================ 窄屏适配：确认弹窗与轻提示
------------------------------------------------------------
确认弹窗是所有删除/清空操作的必经界面，手机上按钮必须够大、 文案不能贴边；轻提示在刘海屏下 top
需避开状态栏。 ============================================================ */ @media (max-width:
768px) { .modal-card { width: calc(100% - 24px); max-width: none; padding: 16px 16px 14px; } /*
操作按钮：纵向排列（主操作在上），高度抬到触控目标 */ .modal-actions { flex-direction:
column-reverse; gap: 8px; } .modal-btn { width: 100%; min-height: 44px; font-size: 14px; } /*
轻提示：顶到安全区下方，并允许长文案换行（原样式强制单行 + 省略号，手机上读不全） */ .toast-wrap {
top: calc(12px + env(safe-area-inset-top, 0px)); left: 12px; right: 12px; transform: none; } .toast
{ max-width: 100%; white-space: normal; text-align: center; line-height: 1.5; } }
