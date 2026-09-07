<script setup>
import { ref, computed, inject } from 'vue'
import AppIcon from './AppIcon.vue'

const props = defineProps({
  tool: { type: Object, required: true },
})

// App.vue provide 的审批回调（仅在 Ask 权限的进行中回合存在）
const onDecide = inject('onToolDecide', null)

const expanded = ref(false)
const alwaysAllow = ref(false) // 「本次任务都允许」勾选状态（仅 ask 卡片可见）
const deciding = ref(false)

const toolMeta = {
  read_file: { icon: 'file-search', color: 'var(--dsw-purple)' },
  list_files: { icon: 'folder', color: 'var(--dsw-amber)' },
  search_files: { icon: 'file-search', color: 'var(--dsw-purple)' },
  edit_file: { icon: 'file-modified', color: 'var(--dsw-accent)' },
  run_command: { icon: 'terminal', color: 'var(--dsw-green)' },
  session_info: { icon: 'database', color: 'var(--dsw-amber)' },
  default: { icon: 'wrench', color: 'var(--dsw-text-2)' },
}

const meta = computed(() => toolMeta[props.tool.name] || toolMeta.default)

/** 允许/拒绝一次 Ask 审批（决策回调在 App.vue，失败时已弹提示）。 */
function decide(approved) {
  if (deciding.value || !onDecide || props.tool.askId == null) return
  deciding.value = true
  Promise.resolve(
    onDecide({ askId: props.tool.askId, approved, alwaysAllow: alwaysAllow.value })
  ).finally(() => {
    deciding.value = false
  })
}
</script>

<template>
  <div class="tool-card" :class="'st-' + (tool.status || 'done')">
    <button class="tool-card-main" @click="expanded = !expanded">
      <span class="tool-icon" :style="{ color: meta.color, background: 'transparent' }">
        <AppIcon :name="meta.icon" :size="14" />
      </span>
      <span class="tool-title">{{ tool.title }}</span>
      <span v-if="tool.status === 'running'" class="tool-status running">
        <span class="spinner"></span>执行中…
      </span>
      <span v-else-if="tool.status === 'ask'" class="tool-status ask">
        <AppIcon name="clock" :size="12" />
        等待批准…
      </span>
      <span v-else-if="tool.status === 'denied'" class="tool-status denied">
        <AppIcon name="x" :size="12" />
        已拒绝
      </span>
      <span v-else class="tool-status done">
        <AppIcon name="check" :size="12" />
        {{ tool.duration || '完成' }}
      </span>
      <AppIcon :name="expanded ? 'chevron-up' : 'chevron-down'" :size="14" class="tool-chevron" />
    </button>

    <!-- Ask 权限：等待人工批准的操作区 -->
    <div
      v-if="tool.status === 'ask' && onDecide && tool.askId != null"
      class="tool-ask-actions"
      @click.stop
    >
      <label class="ask-always">
        <input v-model="alwaysAllow" type="checkbox" :disabled="deciding" />
        本次任务都允许
      </label>
      <div class="ask-btns">
        <button class="btn-mini danger" :disabled="deciding" @click="decide(false)">拒绝</button>
        <button class="btn-mini primary" :disabled="deciding" @click="decide(true)">
          {{ deciding ? '处理中…' : '允许执行' }}
        </button>
      </div>
    </div>

    <div v-show="expanded" class="tool-detail">
      <pre class="tool-detail-pre">{{ tool.detail }}</pre>
    </div>
  </div>
</template>

<style scoped>
.tool-card {
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface);
  overflow: hidden;
  margin: 4px 0;
}

.tool-card.st-denied {
  border-color: rgba(242, 97, 97, 0.45);
}

.tool-card.st-ask {
  border-color: rgba(240, 178, 63, 0.6);
}

.tool-card-main {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 8px 12px;
  text-align: left;
  transition: background 0.13s;
}

.tool-card-main:hover {
  background: var(--dsw-bg-hover);
}

.tool-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.tool-title {
  flex: 1;
  min-width: 0;
  font-size: 13px;
  color: var(--dsw-text-1);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.tool-status {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  flex-shrink: 0;
}

.tool-status.done {
  color: var(--dsw-text-3);
}

.tool-status.running {
  color: var(--dsw-accent-hover);
}

.tool-status.ask {
  color: var(--dsw-amber);
}

.tool-status.denied {
  color: var(--dsw-red);
}

.spinner {
  width: 11px;
  height: 11px;
  border-radius: 50%;
  border: 2px solid var(--dsw-accent-softer);
  border-top-color: var(--dsw-accent);
  animation: spin 0.8s linear infinite;
}

@keyframes spin {
  to {
    transform: rotate(360deg);
  }
}

.tool-chevron {
  color: var(--dsw-text-3);
  flex-shrink: 0;
}

.tool-detail {
  border-top: 1px solid var(--dsw-border);
  background: var(--dsw-bg-code);
}

.tool-detail-pre {
  margin: 0;
  padding: 10px 14px;
  font-family: var(--dsw-font-mono);
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--dsw-text-2);
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 320px;
  overflow-y: auto;
}

/* Ask 审批操作区 */
.tool-ask-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 12px;
  border-top: 1px dashed rgba(240, 178, 63, 0.5);
  background: rgba(240, 178, 63, 0.05);
  font-size: 12.5px;
  color: var(--dsw-text-2);
}

.ask-always {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  cursor: pointer;
  user-select: none;
}

.ask-btns {
  display: inline-flex;
  gap: 8px;
}

.btn-mini {
  border: 1px solid var(--dsw-border);
  border-radius: 6px;
  padding: 4px 12px;
  font-size: 12.5px;
  color: var(--dsw-text-1);
  background: var(--dsw-bg-surface);
  cursor: pointer;
  transition: background 0.13s;
}

.btn-mini:hover {
  background: var(--dsw-bg-hover);
}

.btn-mini:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.btn-mini.primary {
  color: #fff;
  background: var(--dsw-accent);
  border-color: transparent;
}

.btn-mini.primary:hover {
  background: var(--dsw-accent-hover);
}

.btn-mini.danger {
  color: var(--dsw-red);
  border-color: rgba(242, 97, 97, 0.5);
}
</style>
