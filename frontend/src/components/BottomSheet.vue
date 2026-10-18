<script setup>
// 通用底部抽屉（移动端专用）：从屏幕底部升起、可内部滚动的面板。
//
// 用法与弹窗一致（v-model 控制开关），内容通过默认插槽传入；抽屉内是「列表点选」，
// 因此不依赖 hover 与外部点击关闭，只提供遮罩点击与 Esc 两种退出方式。
//
// 说明：本组件只在移动端断点下被渲染（调用方用 v-if="isMobile" 控制），桌面端不会挂载，
// 所以这里的样式无需再做断点判断。
import { watch, onBeforeUnmount } from 'vue'
import AppIcon from './AppIcon.vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  // 抽屉标题；为空则只显示关闭按钮
  title: { type: String, default: '' },
  // 是否显示右上角关闭按钮（单纯的选择列表可以关掉，靠点选/遮罩退出）
  closable: { type: Boolean, default: true },
})

const emit = defineEmits(['update:modelValue'])

function close() {
  emit('update:modelValue', false)
}

function onKeydown(e) {
  if (e.key === 'Escape' && props.modelValue) close()
}

// 打开时锁定页面滚动：否则在抽屉里上下滑动会带动背后的消息列表一起滚（移动端橡皮筋效果）。
//
// 页面上同时挂着多个抽屉（顶栏「更多 / 状态」+ 输入区「输入选项」），各自监听自己的开关。
// 若每个实例都直接 toggle('dsw-sheet-open', open)，一个抽屉关闭时会把仍在打开的那个
// 锁一并解除（背景又能滚）；顺序上「后挂载的实例先关」时尤其明显。
// 因此用一个模块级计数：只有第一个打开时才加锁、最后一个关闭时才解锁。
let openSheetCount = 0

function setSheetLock(open) {
  openSheetCount += open ? 1 : -1
  if (openSheetCount < 0) openSheetCount = 0
  document.body.classList.toggle('dsw-sheet-open', openSheetCount > 0)
}

watch(
  () => props.modelValue,
  (open) => setSheetLock(open)
)

window.addEventListener('keydown', onKeydown)
onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeydown)
  // 卸载时若本实例仍处于打开状态，需要把它占用的计数释放掉
  if (props.modelValue) setSheetLock(false)
})
</script>

<template>
  <Teleport to="body">
    <Transition name="sheet">
      <div v-if="modelValue" class="sheet-mask" @click.self="close">
        <div class="sheet" role="dialog" aria-modal="true">
          <div class="sheet-grip" aria-hidden="true"></div>
          <div v-if="title || closable" class="sheet-head">
            <span class="sheet-title">{{ title }}</span>
            <button v-if="closable" class="sheet-close" title="关闭" @click="close">
              <AppIcon name="x" :size="16" />
            </button>
          </div>
          <div class="sheet-body">
            <slot />
          </div>
        </div>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.sheet-mask {
  position: fixed;
  inset: 0;
  z-index: 120;
  display: flex;
  align-items: flex-end;
  justify-content: center;
  background: rgba(0, 0, 0, 0.45);
  backdrop-filter: blur(2px);
  /* 遮罩自身不滚动，避免背景跟随抽屉内容一起滚 */
  overscroll-behavior: contain;
}

.sheet {
  display: flex;
  flex-direction: column;
  width: 100%;
  /* 留出顶部空隙，让人仍能感知「下面还有对话」；键盘弹出时也不会顶满整屏 */
  max-height: 86dvh;
  border-radius: 18px 18px 0 0;
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  border-bottom: none;
  box-shadow: var(--dsw-shadow-pop);
  overflow: hidden;
  padding-bottom: env(safe-area-inset-bottom, 0px);
}

/* 顶部把手：提示这是可下拉/可关闭的抽屉 */
.sheet-grip {
  width: 38px;
  height: 4px;
  margin: 8px auto 2px;
  border-radius: 999px;
  background: var(--dsw-border-strong);
  flex-shrink: 0;
}

.sheet-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 6px 16px 8px;
  flex-shrink: 0;
}

.sheet-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.sheet-close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  flex-shrink: 0;
  transition:
    background 0.13s,
    color 0.13s;
}

.sheet-close:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.sheet-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  -webkit-overflow-scrolling: touch;
  overscroll-behavior: contain;
  padding: 2px 12px 12px;
}

/* 上滑进场 / 下滑退场 */
.sheet-enter-active,
.sheet-leave-active {
  transition: opacity 0.2s ease;
}

.sheet-enter-active .sheet,
.sheet-leave-active .sheet {
  transition: transform 0.22s cubic-bezier(0.32, 0.72, 0, 1);
}

.sheet-enter-from,
.sheet-leave-to {
  opacity: 0;
}

.sheet-enter-from .sheet,
.sheet-leave-to .sheet {
  transform: translateY(100%);
}
</style>
