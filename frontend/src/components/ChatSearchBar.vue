<script setup>
// ============================================================
// 会话内搜索条（Ctrl/Cmd+F）
// ------------------------------------------------------------
// 只负责「输入 + 上一个/下一个 + 计数」这套 UI 与按键处理；
// 真正的 DOM 高亮与滚动定位在 App.vue（用 utils/finder.js）里完成，
// 因为那需要消息容器的引用，且要随流式输出重新打点。
// ============================================================
import { ref, watch, nextTick, onMounted, onBeforeUnmount } from 'vue'
import AppIcon from './AppIcon.vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  // 命中总数（0 且有关键词时展示「无结果」）
  total: { type: Number, default: 0 },
  // 当前第几个命中（1 起；0 表示未定位）
  current: { type: Number, default: 0 },
})

const emit = defineEmits(['update:modelValue', 'search', 'step', 'close'])

const inputEl = ref(null)
const keyword = ref('')
// 输入防抖：连续打字时不必每个字符都重建一遍 DOM 标记
let debounceTimer = null
const DEBOUNCE_MS = 280
// 输入法组合态（打拼音选词期间）：此阶段 input 事件里的是「拼音字母」而非最终词，
// 逐个去扫一遍 DOM 纯属浪费，还会让选词框卡顿。组合结束后再搜。
let composing = false

const hasKeyword = () => !!keyword.value.trim()

function runSearch(immediate = false) {
  if (debounceTimer) {
    clearTimeout(debounceTimer)
    debounceTimer = null
  }
  // 组合态中不搜索：等 compositionend 后统一触发一次
  if (composing && !immediate) return
  const q = keyword.value.trim()
  if (!q) {
    emit('search', '')
    return
  }
  if (immediate) {
    emit('search', q)
    return
  }
  debounceTimer = setTimeout(() => {
    debounceTimer = null
    emit('search', keyword.value.trim())
  }, DEBOUNCE_MS)
}

function onInput() {
  runSearch(false)
}

/** 拼音选词结束：此时 keyword 才是最终文本，立即搜一次（不必再等防抖）。 */
function onCompositionEnd() {
  composing = false
  runSearch(true)
}

function onPrev() {
  if (!hasKeyword() || !props.total) return
  emit('step', -1)
}

function onNext() {
  if (!hasKeyword() || !props.total) return
  emit('step', 1)
}

/** 关闭：清空关键词并通知父组件清除高亮。 */
function close() {
  if (debounceTimer) clearTimeout(debounceTimer)
  debounceTimer = null
  keyword.value = ''
  emit('search', '')
  emit('update:modelValue', false)
  emit('close')
}

// 打开时自动聚焦并全选：Ctrl+F 连按两次也能直接改关键词
watch(
  () => props.modelValue,
  async (open) => {
    if (!open) return
    await nextTick()
    inputEl.value?.focus()
    inputEl.value?.select()
  }
)

function onKeydown(e) {
  // 输入法选词中的回车用于确认候选词，不能当作「下一个」吞掉
  if (e.isComposing || e.keyCode === 229) return
  // 搜索框里的回车 / Shift+回车 = 下一个 / 上一个；Esc = 关闭
  if (e.key === 'Enter') {
    e.preventDefault()
    if (e.shiftKey) onPrev()
    else onNext()
    return
  }
  if (e.key === 'Escape') {
    e.preventDefault()
    e.stopPropagation()
    close()
  }
}

// 卸载时清掉挂起的防抖，避免组件已销毁还往父组件抛事件
onBeforeUnmount(() => {
  if (debounceTimer) clearTimeout(debounceTimer)
})

// 供父组件调用：focus 聚焦输入框；resetInput 只清空关键词（不关闭搜索条，用于切换会话）
defineExpose({
  focus: () => inputEl.value?.focus(),
  resetInput: () => {
    if (debounceTimer) {
      clearTimeout(debounceTimer)
      debounceTimer = null
    }
    keyword.value = ''
    emit('search', '')
  },
})

onMounted(() => {
  if (props.modelValue) inputEl.value?.focus()
})
</script>

<template>
  <Transition name="find-slide">
    <div v-if="modelValue" class="find-bar" role="search">
      <span class="find-icon"><AppIcon name="search" :size="15" /></span>
      <input
        ref="inputEl"
        v-model="keyword"
        class="find-input"
        type="text"
        placeholder="在当前会话中查找…"
        spellcheck="false"
        autocomplete="off"
        @input="onInput"
        @compositionstart="composing = true"
        @compositionend="onCompositionEnd"
        @keydown="onKeydown"
      />

      <span class="find-count" :class="{ empty: hasKeyword() && !total }">
        <template v-if="hasKeyword()">
          {{ total ? `${current || 1} / ${total}` : '无结果' }}
        </template>
      </span>

      <button class="find-btn" :disabled="!total" title="上一个（Shift+Enter）" @click="onPrev">
        <AppIcon name="chevron-up" :size="15" />
      </button>
      <button class="find-btn" :disabled="!total" title="下一个（Enter）" @click="onNext">
        <AppIcon name="chevron-down" :size="15" />
      </button>
      <span class="find-divider"></span>
      <button class="find-btn" title="关闭（Esc）" @click="close">
        <AppIcon name="x" :size="15" />
      </button>
    </div>
  </Transition>
</template>

<style scoped>
/* 悬浮在消息区顶部右侧：不挤压聊天内容，切换会话也不会改变布局 */
.find-bar {
  position: absolute;
  top: 10px;
  right: 18px;
  z-index: 12;
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 5px 6px 5px 9px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  box-shadow: var(--dsw-shadow-pop);
  max-width: calc(100% - 36px);
}

.find-icon {
  display: inline-flex;
  align-items: center;
  color: var(--dsw-text-3);
  flex-shrink: 0;
}

.find-input {
  width: 190px;
  min-width: 0;
  padding: 2px 2px;
  border: none;
  outline: none;
  background: transparent;
  color: var(--dsw-text-1);
  font-size: 13px;
}

.find-input::placeholder {
  color: var(--dsw-text-3);
}

/* 计数用等宽数字，避免 1/9 → 1/10 时抖动 */
.find-count {
  flex-shrink: 0;
  padding: 0 2px;
  font-size: 12px;
  color: var(--dsw-text-3);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.find-count.empty {
  color: var(--dsw-amber);
}

.find-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: 50%;
  color: var(--dsw-text-2);
  flex-shrink: 0;
  transition:
    background 0.13s,
    color 0.13s;
}

.find-btn:hover:not(:disabled) {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.find-btn:disabled {
  opacity: 0.35;
  cursor: default;
}

.find-divider {
  width: 1px;
  height: 15px;
  margin: 0 2px;
  background: var(--dsw-border-strong);
  flex-shrink: 0;
}

.find-slide-enter-active,
.find-slide-leave-active {
  transition:
    opacity 0.16s,
    transform 0.16s;
}

.find-slide-enter-from,
.find-slide-leave-to {
  opacity: 0;
  transform: translateY(-6px);
}

@media (max-width: 768px) {
  .find-bar {
    top: 8px;
    right: 8px;
    left: 8px;
    max-width: none;
  }

  .find-input {
    /* 窄屏：输入框吃掉剩余宽度，按钮保持可点 */
    width: auto;
    flex: 1;
    font-size: 14px; /* iOS 聚焦不放大 */
  }
}
</style>
