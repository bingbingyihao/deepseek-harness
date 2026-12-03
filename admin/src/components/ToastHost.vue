<script setup>
// 轻提示渲染层
//
// 用 Teleport 挂到 body：提示必须浮在所有内容之上，
// 若留在某个 position:relative 的祖先里，会被后续内容的层级压住。
import { Teleport } from 'vue'
import AdminIcon from './AdminIcon.vue'
import { messageState, dismissMessage } from '../utils/message.js'
</script>

<template>
  <Teleport to="body">
    <div class="toast-wrap">
      <TransitionGroup name="toast">
        <div v-for="t in messageState" :key="t.id" class="toast" :class="t.type">
          <!-- 类型图标：成功/失败一眼可分，不必读文字 -->
          <AdminIcon
            :name="t.type === 'error' ? 'close' : t.type === 'info' ? 'message' : 'check'"
            :size="14"
            class="toast-icon"
          />
          <span class="toast-text">{{ t.text }}</span>
          <span v-if="t.count > 1" class="toast-count">×{{ t.count }}</span>
          <button
            v-if="t.type === 'error'"
            type="button"
            class="toast-close"
            title="关闭"
            @click="dismissMessage(t.id)"
          >
            <AdminIcon name="close" :size="12" />
          </button>
        </div>
      </TransitionGroup>
    </div>
  </Teleport>
</template>

<style scoped>
/*
 * 位置：右上角。
 * 后台的主要操作区在左上到中间（导航 + 表格），右上角是相对不被遮挡的位置；
 * 而用户端放在正上方居中是因为对话流是纵向单列——两端的「安全区」不一样。
 */
.toast-wrap {
  position: fixed;
  top: 16px;
  right: 16px;
  /* 高于确认弹窗（admin.css 里 modal-mask 是 60）：
     删除确认框里报的错若被遮罩盖住，用户会以为按钮没反应 */
  z-index: 100;
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 8px;
  /* 不拦截鼠标：提示只是信息，不该挡住底下的表格操作 */
  pointer-events: none;
}

.toast {
  display: flex;
  align-items: center;
  gap: 8px;
  max-width: 380px;
  padding: 9px 14px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  box-shadow: var(--dsw-shadow-pop);
  font-size: 13px;
  color: var(--dsw-text-1);
  /* 左侧色条区分类型：比整块染色更克制，深色主题下也不会刺眼 */
  border-left: 3px solid var(--dsw-border-strong);
}

.toast.success {
  border-left-color: var(--dsw-green);
}

.toast.success .toast-icon {
  color: var(--dsw-green);
}

.toast.error {
  border-left-color: var(--dsw-red);
  /* 错误要读全文：允许换行，不省略 */
  white-space: normal;
  align-items: flex-start;
}

.toast.error .toast-icon {
  color: var(--dsw-red);
  /* 多行时图标对齐第一行文字 */
  margin-top: 2px;
}

.toast.info {
  border-left-color: var(--dsw-accent);
}

.toast.info .toast-icon {
  color: var(--dsw-accent-hover);
}

.toast-icon {
  flex-shrink: 0;
  color: var(--dsw-text-3);
}

.toast-text {
  min-width: 0;
  line-height: 1.5;
  word-break: break-word;
}

/* 同类提示合并了 N 次：小角标说明，而不是把同样的句子堆成两行 */
.toast-count {
  flex-shrink: 0;
  padding: 0 5px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-hover);
  font-size: 11px;
  line-height: 16px;
  color: var(--dsw-text-3);
}

/* 错误提示的关闭按钮：错误不自动消失，必须留一个出口 */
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
  /* toast-wrap 是 pointer-events: none，这里要单独开回来 */
  pointer-events: auto;
  transition:
    background 0.13s,
    color 0.13s;
}

.toast-close:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.toast-enter-active,
.toast-leave-active {
  transition: all 0.2s ease;
}

.toast-enter-from {
  opacity: 0;
  transform: translateX(16px);
}

.toast-leave-to {
  opacity: 0;
  transform: translateX(8px);
}

/* 窄屏：贴边铺满，避免长文案被挤成一条 */
@media (max-width: 820px) {
  .toast-wrap {
    top: 12px;
    left: 12px;
    right: 12px;
    align-items: stretch;
  }

  .toast {
    max-width: none;
    justify-content: flex-start;
  }
}
</style>
