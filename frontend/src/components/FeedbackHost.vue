<script setup>
// 全局反馈层：确认弹窗 + 轻提示，在 App 根节点挂载一次
import { onMounted, onBeforeUnmount } from 'vue'
import AppIcon from './AppIcon.vue'
import { modalState, closeConfirmDialog } from '../utils/modal.js'
import { messageState, dismissMessage } from '../utils/message.js'
import { longTaskState } from '../utils/longTask.js'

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
    <!--
      长任务遮罩：用于「要跑十几秒且不能被打断」的操作（如转为 Agent）。
      层级高于确认弹窗与轻提示——此时界面上的其它交互都没有意义，
      让用户明确知道「正在忙，别重复点」比让他继续乱点要好。
      刻意不提供「取消」：这类操作的每一步都不可回滚，给一个取消按钮
      反而会让人以为中途停下是安全的。
    -->
    <Transition name="modal">
      <div v-if="longTaskState.show" class="longtask-mask">
        <div class="longtask-card">
          <span class="longtask-spinner" aria-hidden="true"></span>
          <p class="longtask-title">{{ longTaskState.title }}</p>
          <p v-if="longTaskState.detail" class="longtask-detail">{{ longTaskState.detail }}</p>
        </div>
      </div>
    </Transition>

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

    <!-- 轻提示：错误类留得更久（5s），也可手动提前关掉 -->
    <div class="toast-wrap">
      <TransitionGroup name="toast">
        <div v-for="t in messageState" :key="t.id" class="toast" :class="t.type">
          <span class="toast-text">{{ t.text }}</span>
          <span v-if="t.count > 1" class="toast-count">×{{ t.count }}</span>
          <button
            v-if="t.type === 'error' || t.type === 'info'"
            type="button"
            class="toast-close"
            title="关闭"
            @click="dismissMessage(t.id)"
          >
            <AppIcon name="x" :size="12" />
          </button>
        </div>
      </TransitionGroup>
    </div>
  </Teleport>
</template>

<style scoped>
/* ===== 确认弹窗 ===== */
/*
 * 层级必须高于所有业务弹窗（组件里常见 100 / 120 / 1200）。
 * 确认框常常是「在某个弹窗之上再问一句」——典型场景就是回收站里点「彻底删除」。
 * 原先这里取 100，而回收站自身是 1200，于是确认框被它的遮罩盖住：
 * 用户只看到界面变暗、按钮点不动，也就是「层级不对」。
 */
.modal-mask {
  position: fixed;
  inset: 0;
  z-index: 2000;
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
  /* 提示里可能有换行（如删除临时会话时分行说明会删掉多少文件）：
     保留换行才有层次，挤成一段会读不清 */
  white-space: pre-line;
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
/*
 * 轻提示要浮在确认框（2000）之上：确认框里的报错/成功提示（如「彻底删除失败」）
 * 若被遮罩盖住，用户会以为按钮没反应。
 */
.toast-wrap {
  position: fixed;
  top: 18px;
  left: 50%;
  transform: translateX(-50%);
  z-index: 2100;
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
  /* 一行内左文右按钮：错误提示要能点关闭，计数贴在文字后面 */
  display: flex;
  align-items: center;
  gap: 8px;
}

.toast-text {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* 同类提示合并了 N 次：用一个小角标说明，而不是把同样的句子堆成两行 */
.toast-count {
  flex-shrink: 0;
  padding: 0 5px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-hover);
  font-size: 11px;
  line-height: 16px;
  color: var(--dsw-text-3);
}

/* 错误提示的关闭按钮：错误不自动消失，必须留一个「我知道了」的出口 */
.toast-close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  flex-shrink: 0;
  border: none;
  border-radius: 4px;
  background: none;
  color: var(--dsw-text-3);
  cursor: pointer;
  /* toast-wrap 是 pointer-events: none（不挡页面），这里要单独开回来 */
  pointer-events: auto;
  transition:
    background 0.13s,
    color 0.13s;
}

.toast-close:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.toast.success {
  border-left-color: var(--dsw-green);
}

.toast.error {
  border-left-color: var(--dsw-red);
  color: var(--dsw-red);
  /* 错误要读全文，不被省略号截断 */
  white-space: normal;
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

/* ===== 长任务遮罩 =====
   层级高于确认弹窗（2000）：它表示「正在执行、请勿操作」，
   此时任何其它弹窗都不该盖在它上面。 */
.longtask-mask {
  position: fixed;
  inset: 0;
  z-index: 2200;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(0, 0, 0, 0.45);
  backdrop-filter: blur(2px);
}

.longtask-card {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
  width: 320px;
  max-width: calc(100vw - 40px);
  padding: 22px 20px 20px;
  border-radius: var(--dsw-radius-lg);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  box-shadow: var(--dsw-shadow-pop);
  text-align: center;
}

/* 纯 CSS 转圈：不引入 SVG 动画，避免和图标体系耦合 */
.longtask-spinner {
  width: 26px;
  height: 26px;
  border-radius: 50%;
  border: 2.5px solid var(--dsw-border-strong);
  border-top-color: var(--dsw-accent);
  animation: longtask-spin 0.8s linear infinite;
}

@keyframes longtask-spin {
  to {
    transform: rotate(360deg);
  }
}

/* 尊重「减少动效」偏好：改用缓慢呼吸，避免旋转引起不适 */
@media (prefers-reduced-motion: reduce) {
  .longtask-spinner {
    animation: longtask-pulse 1.4s ease-in-out infinite;
    border-top-color: var(--dsw-border-strong);
    border-color: var(--dsw-accent);
  }

  @keyframes longtask-pulse {
    0%,
    100% {
      opacity: 0.35;
    }
    50% {
      opacity: 1;
    }
  }
}

.longtask-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.longtask-detail {
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--dsw-text-3);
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
