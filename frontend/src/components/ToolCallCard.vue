<script setup>
import { ref, computed } from 'vue'
import AppIcon from './AppIcon.vue'

const props = defineProps({
  tool: { type: Object, required: true },
})

const expanded = ref(false)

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
</script>

<template>
  <div class="tool-card" :class="{ running: tool.status === 'running' }">
    <button class="tool-card-main" @click="expanded = !expanded">
      <span class="tool-icon" :style="{ color: meta.color, background: 'transparent' }">
        <AppIcon :name="meta.icon" :size="14" />
      </span>
      <span class="tool-title">{{ tool.title }}</span>
      <span v-if="tool.status === 'running'" class="tool-status running">
        <span class="spinner"></span>执行中…
      </span>
      <span v-else class="tool-status done">
        <AppIcon name="check" :size="12" />
        {{ tool.duration }}
      </span>
      <AppIcon :name="expanded ? 'chevron-up' : 'chevron-down'" :size="14" class="tool-chevron" />
    </button>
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
</style>
