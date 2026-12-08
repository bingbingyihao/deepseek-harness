<script setup>
// 后台任务进度（右上角）：不遮挡界面，只占一小块，任务完成/失败后自动收起。
//
// 为什么不用全屏 loading 遮罩：转出 Agent 这类任务要跑十几秒到两分钟，
// 遮罩期间用户什么都做不了，而任务本身并不需要独占界面。
// 这里改成「右上角进度条 + 结束提示」，用户可以继续做别的事。
//
// 挂载点：与 FeedbackHost 一样在根节点挂一次（Teleport 到 body，避开父级 overflow）。
import AppIcon from './AppIcon.vue'
import { taskItems } from '../utils/taskProgress.js'
</script>

<template>
  <Teleport to="body">
    <div v-if="taskItems.length" class="task-stack">
      <TransitionGroup name="task">
        <div
          v-for="t in taskItems"
          :key="t.id"
          class="task-card"
          :class="`is-${t.status}`"
          role="status"
          aria-live="polite"
        >
          <div class="task-head">
            <span class="task-icon" :aria-hidden="true">
              <AppIcon v-if="t.status === 'done'" name="check" :size="14" />
              <AppIcon v-else-if="t.status === 'failed'" name="x" :size="14" />
              <span v-else class="task-spinner"></span>
            </span>
            <span class="task-title">{{ t.title }}</span>
            <span class="task-pct">{{ t.percent }}%</span>
          </div>

          <div class="task-track" :aria-hidden="true">
            <div class="task-fill" :style="{ width: t.percent + '%' }"></div>
          </div>

          <p v-if="t.status === 'failed'" class="task-step task-error">{{ t.error }}</p>
          <p v-else-if="t.status === 'done'" class="task-step">已完成</p>
          <p v-else-if="t.step" class="task-step">{{ t.step }}</p>
          <p v-else class="task-step">正在处理，你可以先做别的事</p>
        </div>
      </TransitionGroup>
    </div>
  </Teleport>
</template>

<style scoped>
/* 右上角：**必须落在顶栏下方**。
   顶栏（.chat-header）高度约 86px，右上角正是「搜索 / 清空」那两个图标按钮的位置，
   任务卡若贴顶就会把它们盖住——而卡片是 pointer-events: none 的，
   用户会看到按钮却点不动，比看不见更糟。这里留到 96px，稳在整条顶栏之下。 */
.task-stack {
  position: fixed;
  top: 96px;
  right: 14px;
  /* 层级低于轻提示（FeedbackHost 的 toast 是 2100）：任务完成时会同时弹一条完成提示，
     两者若叠在同一区域，提示会被卡片压住。这个值只需高于业务弹窗（常见 100~1200）。 */
  z-index: 2050;
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: 288px;
  max-width: calc(100vw - 24px);
  /* 卡片本身不接收点击，避免挡住右上角按钮（这里没有可点的东西） */
  pointer-events: none;
}

.task-card {
  padding: 10px 12px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  /* 与轻提示同一套分层方式：靠阴影浮起来，靠左侧色条区分状态 */
  border-left: 3px solid var(--dsw-accent);
  box-shadow: var(--dsw-shadow-pop);
  color: var(--dsw-text-1);
}

.task-card.is-done {
  border-left-color: var(--dsw-green);
}

.task-card.is-failed {
  border-left-color: var(--dsw-red);
}

.task-head {
  display: flex;
  align-items: center;
  gap: 7px;
}

.task-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  flex-shrink: 0;
  color: var(--dsw-accent-hover);
}

.is-done .task-icon {
  color: var(--dsw-green);
}

.is-failed .task-icon {
  color: var(--dsw-red);
}

/* 纯 CSS 转圈：与 FeedbackHost 的 longtask-spinner 同一做法，不引入额外动画依赖 */
.task-spinner {
  width: 13px;
  height: 13px;
  border-radius: 50%;
  border: 2px solid var(--dsw-border-strong);
  border-top-color: var(--dsw-accent);
  animation: task-spin 0.8s linear infinite;
}

@keyframes task-spin {
  to {
    transform: rotate(360deg);
  }
}

.task-title {
  flex: 1;
  min-width: 0;
  font-size: 12.5px;
  font-weight: 600;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.task-pct {
  flex-shrink: 0;
  font-size: 11.5px;
  color: var(--dsw-text-3);
  font-variant-numeric: tabular-nums;
}

.task-track {
  height: 4px;
  margin-top: 8px;
  border-radius: 3px;
  background: var(--dsw-bg-hover);
  overflow: hidden;
}

.task-fill {
  height: 100%;
  border-radius: 3px;
  background: linear-gradient(90deg, var(--dsw-accent), var(--dsw-accent-hover));
  transition: width 0.35s ease;
}

.is-done .task-fill {
  background: var(--dsw-green);
}

.is-failed .task-fill {
  background: var(--dsw-red);
}

.task-step {
  margin-top: 7px;
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--dsw-text-3);
  /* 步骤文案可能较长（含括号里的百分比），允许换行但最多两行 */
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.task-error {
  color: var(--dsw-red);
}

/* 进出场：从右侧滑入，与 toast 的纵向位移区分开 */
.task-enter-active,
.task-leave-active {
  transition:
    opacity 0.22s ease,
    transform 0.22s ease;
}

.task-enter-from,
.task-leave-to {
  opacity: 0;
  transform: translateX(14px);
}

/* 尊重「减少动效」偏好 */
@media (prefers-reduced-motion: reduce) {
  .task-spinner {
    animation: task-pulse 1.4s ease-in-out infinite;
    border-top-color: var(--dsw-border-strong);
    border-color: var(--dsw-accent);
  }

  @keyframes task-pulse {
    0%,
    100% {
      opacity: 0.35;
    }
    50% {
      opacity: 1;
    }
  }

  .task-enter-active,
  .task-leave-active {
    transition: opacity 0.15s;
  }

  .task-enter-from,
  .task-leave-to {
    transform: none;
  }
}

/* 窄屏：卡片铺满宽度，并让开两样东西——
   ① 顶部轻提示（toast 在窄屏固定在安全区下方，长文案会占两行，约 60px）；
   ② 移动端单行顶栏（.header-bar，约 46px 高，右侧是「搜索 / 清空」图标）。
   两者相加约 124px，取 76px 留一点余量，卡片不会盖住任何可点的东西。 */
@media (max-width: 768px) {
  .task-stack {
    top: calc(76px + env(safe-area-inset-top, 0px));
    right: 8px;
    left: 8px;
    width: auto;
    max-width: none;
  }
}
</style>
