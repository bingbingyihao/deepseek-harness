<script setup>
import { ref, computed, watch, nextTick } from 'vue'
import AppIcon from './AppIcon.vue'
import { copyText } from '../utils/markdown.js'
import { useLiveMarkdown } from '../utils/liveMarkdown.js'

const props = defineProps({
  // 本段思考的原始文本行（按行累积，渲染时以 markdown 展示）
  lines: { type: Array, default: () => [] },
  label: { type: String, default: '思考过程' },
  // 生成过程中当前正在追加的思考片段：自动展开，结束后自动收起
  autoOpen: { type: Boolean, default: false },
})

const expanded = ref(false)
const bodyEl = ref(null)

watch(
  () => props.autoOpen,
  (v) => {
    expanded.value = !!v
    if (v) scrollBody()
  },
  { immediate: true }
)

/**
 * 思考正文的 HTML。
 *
 * <p>节流渲染而非 computed：思考是按行持续追加的，每追加一行就让 computed 失效、
 * 把整段重跑一遍 marked + highlight + DOMPurify，累计是平方级开销——
 * 长思考在后半段会明显拖慢界面。详见 utils/liveMarkdown.js。
 *
 * <p>「是否流式中」用 autoOpen 判断：它正是「本段正在被追加」的标志（见 props 注释），
 * 追加结束（生成完成）后它会变为 false，此时立刻做一次完整渲染收尾。
 */
const html = useLiveMarkdown(
  () => props.lines.filter(Boolean).join('\n'),
  () => props.autoOpen
)

// 思考内容持续追加时，让展开区跟随滚动到底部（保持看到最新思考）
watch(
  () => props.lines.length,
  () => {
    if (expanded.value && props.autoOpen) scrollBody()
  }
)

function scrollBody() {
  nextTick(() => {
    const el = bodyEl.value
    if (el) el.scrollTop = el.scrollHeight
  })
}

// 代码块复制（事件委托）：与消息正文一致，渲染出的 data-copy 按钮在此响应
async function onContentClick(e) {
  const btn = e.target.closest('[data-copy]')
  if (!btn) return
  const codeEl = btn.closest('pre')?.querySelector('code')
  if (!codeEl) return
  const ok = await copyText(codeEl.textContent)
  if (ok) {
    const original = btn.textContent
    btn.textContent = '已复制'
    setTimeout(() => {
      btn.textContent = original
    }, 1200)
  }
}

function toggle() {
  expanded.value = !expanded.value
  if (expanded.value) scrollBody()
}
</script>

<template>
  <div class="think-chunk">
    <button class="think-head" @click="toggle">
      <span class="think-icon"><AppIcon name="eye" :size="13" /></span>
      <span class="think-label">{{ label }}</span>
      <span class="think-count">{{ lines.length }} 行</span>
      <AppIcon :name="expanded ? 'chevron-up' : 'chevron-down'" :size="13" class="think-chevron" />
    </button>
    <div v-if="expanded" ref="bodyEl" class="think-body">
      <!-- eslint-disable-next-line vue/no-v-html -->
      <div class="md think-md" @click="onContentClick" v-html="html"></div>
    </div>
  </div>
</template>

<style scoped>
.think-chunk {
  margin: 6px 0;
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-md);
  background: rgba(157, 123, 250, 0.04);
  overflow: hidden;
}

.think-head {
  display: flex;
  align-items: center;
  gap: 7px;
  width: 100%;
  padding: 7px 12px;
  text-align: left;
  transition: background 0.13s;
}

.think-head:hover {
  background: var(--dsw-bg-hover);
}

.think-icon {
  display: inline-flex;
  color: var(--dsw-purple);
}

.think-label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--dsw-text-2);
}

.think-count {
  font-size: 11px;
  color: var(--dsw-text-3);
  flex: 1;
}

.think-chevron {
  color: var(--dsw-text-3);
  flex-shrink: 0;
}

.think-body {
  border-top: 1px solid var(--dsw-border);
  max-height: 320px;
  overflow-y: auto;
  padding: 10px 14px;
  background: rgba(157, 123, 250, 0.03);
}

.think-md {
  font-size: 13px;
  line-height: 1.7;
  color: var(--dsw-text-2);
}
</style>
