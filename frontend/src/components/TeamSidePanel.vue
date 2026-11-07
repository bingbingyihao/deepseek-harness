<script>
// 项目群右侧面板：任务进度 + 交付产物
export default {
  name: 'TeamSidePanel',
}
</script>

<script setup>
import { computed, ref } from 'vue'
import AppIcon from './AppIcon.vue'
import { api } from '../api/index.js'
import { showMessage } from '../utils/message.js'

const props = defineProps({
  tasks: { type: Array, default: () => [] },
  artifacts: { type: Array, default: () => [] },
  teamId: { type: [Number, String], default: null },
  running: { type: Boolean, default: false },
})

const tab = ref('tasks') // 'tasks' | 'artifacts'

// 产物预览：点开一个产物直接看正文，不必跳去别处
const previewing = ref(null)
const previewContent = ref('')
const previewLoading = ref(false)

const sortedTasks = computed(() => {
  // 后端已按 id 倒序返回；这里再保证「进行中」排在最前，用户最关心正在跑的那条
  const list = [...props.tasks]
  list.sort((a, b) => {
    const rank = (t) => (t.status === 'running' ? 0 : t.status === 'pending' ? 1 : 2)
    const diff = rank(a) - rank(b)
    return diff !== 0 ? diff : (b.id || 0) - (a.id || 0)
  })
  return list
})

const runningTask = computed(() => props.tasks.find((t) => t.status === 'running'))

function statusInfo(task) {
  switch (task.status) {
    case 'running':
      return { label: '进行中', cls: 'running' }
    case 'done':
      return { label: '已完成', cls: 'done' }
    case 'failed':
      return { label: '失败', cls: 'failed' }
    case 'cancelled':
      return { label: '已取消', cls: 'cancelled' }
    default:
      return { label: '排队中', cls: 'pending' }
  }
}

function formatDuration(ms) {
  if (!ms || ms <= 0) return ''
  if (ms < 1000) return ms + 'ms'
  const seconds = Math.round(ms / 1000)
  if (seconds < 60) return seconds + 's'
  const minutes = Math.floor(seconds / 60)
  return `${minutes}m${seconds % 60}s`
}

function formatSize(bytes) {
  if (!bytes || bytes <= 0) return '0 B'
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB'
  return (bytes / (1024 * 1024)).toFixed(1) + ' MB'
}

/** 打开产物预览。 */
async function openArtifact(artifact) {
  const id = props.teamId
  if (!id || !artifact?.id) return
  previewing.value = artifact
  previewContent.value = ''
  previewLoading.value = true
  try {
    // 产物正文已随清单入库（文本类），这里直接复用清单里的内容，避免再发一次请求；
    // 清单里没带正文时（二进制/超大）提示用户改用导出。
    previewContent.value = artifact.content || ''
  } catch (e) {
    showMessage(e.message || '读取产物失败', 'error')
  } finally {
    previewLoading.value = false
  }
}

function closePreview() {
  previewing.value = null
  previewContent.value = ''
}
</script>

<template>
  <aside class="side-panel">
    <div class="side-tabs">
      <button class="side-tab" :class="{ active: tab === 'tasks' }" @click="tab = 'tasks'">
        任务
        <span v-if="tasks.length" class="side-count">{{ tasks.length }}</span>
      </button>
      <button class="side-tab" :class="{ active: tab === 'artifacts' }" @click="tab = 'artifacts'">
        产物
        <span v-if="artifacts.length" class="side-count">{{ artifacts.length }}</span>
      </button>
    </div>

    <!-- 正在跑的任务单独置顶：这是用户此刻最想知道的事 -->
    <div v-if="runningTask" class="running-card">
      <div class="running-head">
        <i class="running-dot"></i>
        <span>{{ runningTask.roleName }}</span>
      </div>
      <p class="running-text">{{ runningTask.instruction }}</p>
    </div>

    <div class="side-body">
      <!-- 任务列表 -->
      <template v-if="tab === 'tasks'">
        <div v-if="!sortedTasks.length" class="side-empty">
          还没有任务。在群里说一句需求，就会开始派活。
        </div>
        <div v-for="task in sortedTasks" :key="task.id" class="task-card">
          <div class="task-head">
            <span class="task-role">{{ task.roleName }}</span>
            <span class="task-status" :class="statusInfo(task).cls">{{
              statusInfo(task).label
            }}</span>
          </div>
          <div class="task-meta">
            <span v-if="task.stageLabel">{{ task.stageLabel }}</span>
            <span v-if="task.durationMs">· {{ formatDuration(task.durationMs) }}</span>
            <span v-if="task.round > 1">· 第 {{ task.round }} 轮</span>
          </div>
          <p class="task-instruction">{{ task.instruction }}</p>
          <p v-if="task.error" class="task-error">{{ task.error }}</p>
          <details v-else-if="task.summary" class="task-summary">
            <summary>查看结论</summary>
            <p>{{ task.summary }}</p>
          </details>
        </div>
      </template>

      <!-- 产物列表 -->
      <template v-else>
        <div v-if="!artifacts.length" class="side-empty">
          还没有交付物。需求清单、设计文档、代码文件都会出现在这里。
        </div>
        <button
          v-for="artifact in artifacts"
          :key="artifact.id"
          class="artifact-row"
          @click="openArtifact(artifact)"
        >
          <AppIcon name="file-text" :size="14" />
          <div class="artifact-main">
            <span class="artifact-name">{{ artifact.name }}</span>
            <span class="artifact-meta"
              >{{ artifact.roleName }} · {{ formatSize(artifact.size) }}</span
            >
          </div>
          <AppIcon name="eye" :size="13" class="artifact-eye" />
        </button>
      </template>
    </div>

    <!-- 产物预览弹层 -->
    <div v-if="previewing" class="preview-scrim" @click="closePreview"></div>
    <div v-if="previewing" class="preview-box">
      <div class="preview-head">
        <span class="preview-name">{{ previewing.name }}</span>
        <button class="icon-btn" @click="closePreview">
          <AppIcon name="x" :size="15" />
        </button>
      </div>
      <div class="preview-body">
        <div v-if="previewLoading" class="side-empty">加载中…</div>
        <pre v-else-if="previewContent" class="preview-code">{{ previewContent }}</pre>
        <div v-else class="side-empty">
          这份产物没有可预览的文本内容（可能是二进制或过大）。<br />
          可点右上角「导出」拿到完整文件。
        </div>
      </div>
    </div>
  </aside>
</template>

<style scoped>
.side-panel {
  display: flex;
  flex-direction: column;
  min-height: 0;
  height: 100%;
}

.side-tabs {
  display: flex;
  gap: 4px;
  padding: 10px 10px 8px;
  border-bottom: 1px solid var(--dsw-border);
  flex-shrink: 0;
}

.side-tab {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 4px 11px;
  border-radius: var(--dsw-radius-pill);
  color: var(--dsw-text-3);
  font-size: 12.5px;
  transition: all 0.14s;
}

.side-tab:hover {
  color: var(--dsw-text-1);
}

.side-tab.active {
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-1);
}

.side-count {
  min-width: 16px;
  padding: 0 4px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
  font-size: 10.5px;
  line-height: 15px;
  text-align: center;
}

.running-card {
  flex-shrink: 0;
  margin: 10px 10px 0;
  padding: 9px 11px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-green-soft);
  border: 1px solid rgba(47, 191, 113, 0.3);
}

.running-head {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--dsw-green);
}

.running-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--dsw-green);
  animation: blink 1.3s infinite;
}

@keyframes blink {
  0%,
  100% {
    opacity: 1;
  }
  50% {
    opacity: 0.3;
  }
}

.running-text {
  margin-top: 4px;
  font-size: 11.5px;
  line-height: 1.55;
  color: var(--dsw-text-2);
  display: -webkit-box;
  -webkit-line-clamp: 3;
  line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.side-body {
  flex: 1;
  overflow-y: auto;
  padding: 10px;
  min-height: 0;
}

.side-empty {
  padding: 24px 8px;
  text-align: center;
  font-size: 12px;
  line-height: 1.7;
  color: var(--dsw-text-3);
}

.task-card {
  margin-bottom: 8px;
  padding: 9px 11px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface);
  border: 1px solid var(--dsw-border);
}

.task-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.task-role {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.task-status {
  padding: 0 6px;
  border-radius: var(--dsw-radius-pill);
  font-size: 10.5px;
  line-height: 16px;
  flex-shrink: 0;
}

.task-status.running {
  background: var(--dsw-green-soft);
  color: var(--dsw-green);
}

.task-status.done {
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
}

.task-status.failed {
  background: var(--dsw-red-soft);
  color: var(--dsw-red);
}

.task-status.cancelled,
.task-status.pending {
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-3);
}

.task-meta {
  margin-top: 2px;
  font-size: 11px;
  color: var(--dsw-text-3);
}

.task-instruction {
  margin-top: 4px;
  font-size: 11.5px;
  line-height: 1.55;
  color: var(--dsw-text-2);
  display: -webkit-box;
  -webkit-line-clamp: 3;
  line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.task-error {
  margin-top: 5px;
  padding: 5px 7px;
  border-radius: var(--dsw-radius-sm);
  background: var(--dsw-red-soft);
  color: var(--dsw-red);
  font-size: 11px;
  line-height: 1.5;
  word-break: break-word;
}

.task-summary {
  margin-top: 5px;
  font-size: 11.5px;
  color: var(--dsw-text-2);
}

.task-summary summary {
  cursor: pointer;
  color: var(--dsw-text-3);
  font-size: 11px;
}

.task-summary p {
  margin-top: 4px;
  padding: 6px 8px;
  border-radius: var(--dsw-radius-sm);
  background: var(--dsw-bg-surface-2);
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
}

.artifact-row {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 8px 9px;
  margin-bottom: 6px;
  border-radius: var(--dsw-radius-md);
  border: 1px solid var(--dsw-border);
  background: var(--dsw-bg-surface);
  text-align: left;
  transition: all 0.14s;
  color: var(--dsw-text-2);
}

.artifact-row:hover {
  border-color: var(--dsw-border-strong);
  background: var(--dsw-bg-hover);
}

.artifact-main {
  flex: 1;
  min-width: 0;
}

.artifact-name {
  display: block;
  font-family: var(--dsw-font-mono);
  font-size: 11.5px;
  color: var(--dsw-text-1);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.artifact-meta {
  display: block;
  margin-top: 1px;
  font-size: 10.5px;
  color: var(--dsw-text-3);
}

.artifact-eye {
  flex-shrink: 0;
  color: var(--dsw-text-3);
}

/* 产物预览弹层 */
.preview-scrim {
  position: fixed;
  inset: 0;
  background: rgba(0, 0, 0, 0.45);
  z-index: 50;
}

.preview-box {
  position: fixed;
  top: 50%;
  left: 50%;
  transform: translate(-50%, -50%);
  width: min(760px, 92vw);
  max-height: 78vh;
  display: flex;
  flex-direction: column;
  border-radius: var(--dsw-radius-lg);
  background: var(--dsw-bg-surface);
  border: 1px solid var(--dsw-border-strong);
  box-shadow: var(--dsw-shadow-pop);
  z-index: 51;
  overflow: hidden;
}

.preview-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 11px 14px;
  border-bottom: 1px solid var(--dsw-border);
}

.preview-name {
  font-family: var(--dsw-font-mono);
  font-size: 12.5px;
  color: var(--dsw-text-1);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.preview-body {
  flex: 1;
  overflow: auto;
  padding: 12px 14px;
  min-height: 0;
}

.preview-code {
  margin: 0;
  font-family: var(--dsw-font-mono);
  font-size: 12px;
  line-height: 1.65;
  color: var(--dsw-text-2);
  white-space: pre-wrap;
  word-break: break-word;
}
</style>
