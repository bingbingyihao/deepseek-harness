<script>
// 群右侧面板：在做的事 + 交付产出
//
// 侧栏与模板已更换（权限/沙箱相关入口全部移除）：
// 平台不再有「任务阶段」概念，取而代之的是组长自己拟的里程碑，
// 因此任务卡片的状态行显示的是 milestone 而不是 stageLabel。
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

// retry-task：请求把某个失败任务的情况交给组长重新安排（由父组件发消息跑调度）
const emit = defineEmits(['retry-task'])

const tab = ref('tasks') // 'tasks' | 'artifacts'

// 产出预览：点开一个直接看正文，不必跳去别处
const previewing = ref(null)
const previewContent = ref('')
const previewLoading = ref(false)

/**
 * 排序：正在跑的置顶，其余按时间倒序。
 *
 * <p>用户点开这个面板的第一诉求是「他们现在在干嘛」，
 * 因此「正在做」必须排第一，而不是按 id 倒序让最新建的任务占头排。
 */
const sortedTasks = computed(() => {
  const rank = (t) => (t.status === 'running' ? 0 : t.status === 'pending' ? 1 : 2)
  return [...props.tasks].sort((a, b) => {
    const diff = rank(a) - rank(b)
    return diff !== 0 ? diff : (b.id || 0) - (a.id || 0)
  })
})

const runningTask = computed(() => props.tasks.find((t) => t.status === 'running'))

function statusInfo(task) {
  switch (task.status) {
    case 'running':
      return { label: '正在做', cls: 'running' }
    case 'done':
      return { label: '做完了', cls: 'done' }
    case 'failed':
      return { label: '没做成', cls: 'failed' }
    case 'cancelled':
      return { label: '停下了', cls: 'cancelled' }
    default:
      return { label: '排着', cls: 'pending' }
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

/** 打开产出预览（正文已随清单下发，无需再发请求）。 */
function openArtifact(artifact) {
  if (!artifact?.id) return
  previewing.value = artifact
  previewContent.value = artifact.content || ''
  previewLoading.value = false
}

/**
 * 下载单个产物。
 *
 * <p>下载由浏览器直发（顶层导航），带不上 X-Auth-Token 请求头，
 * 所以先申请一个短时效令牌拼进 URL，否则后端只会回 401。
 */
async function downloadArtifact(artifact) {
  if (!artifact?.id) return
  try {
    const { token } = await api.createDownloadToken()
    const url = api.artifactDownloadUrl(props.teamId, artifact.id, token)
    const a = document.createElement('a')
    a.href = url
    a.rel = 'noopener'
    document.body.appendChild(a)
    a.click()
    a.remove()
  } catch (e) {
    showMessage(e.message || '下载失败', 'error')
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
        在做的事
        <span v-if="tasks.length" class="side-count">{{ tasks.length }}</span>
      </button>
      <button class="side-tab" :class="{ active: tab === 'artifacts' }" @click="tab = 'artifacts'">
        产出
        <span v-if="artifacts.length" class="side-count">{{ artifacts.length }}</span>
      </button>
    </div>

    <!-- 正在跑的事单独置顶：这是用户此刻最想知道的事 -->
    <div v-if="runningTask" class="running-card">
      <div class="running-head">
        <i class="running-dot"></i>
        <span>{{ runningTask.roleName }}</span>
      </div>
      <p class="running-text">{{ runningTask.instruction }}</p>
    </div>

    <div class="side-body">
      <!-- 在做的事 -->
      <template v-if="tab === 'tasks'">
        <div v-if="!sortedTasks.length" class="side-empty">
          还没有派出去的活。在群里说一句需求，组长就会开始安排。
        </div>
        <div v-for="task in sortedTasks" :key="task.id" class="task-card">
          <div class="task-head">
            <span class="task-role">{{ task.roleName }}</span>
            <span class="task-status" :class="statusInfo(task).cls">{{
              statusInfo(task).label
            }}</span>
          </div>
          <div class="task-meta">
            <span v-if="task.milestone">{{ task.milestone }}</span>
            <span v-if="task.durationMs">· {{ formatDuration(task.durationMs) }}</span>
            <span v-if="task.round > 1">· 第 {{ task.round }} 轮</span>
          </div>
          <p class="task-instruction">{{ task.instruction }}</p>
          <p v-if="task.error" class="task-error">{{ task.error }}</p>
          <details v-else-if="task.summary" class="task-summary">
            <summary>看他交了什么</summary>
            <p>{{ task.summary }}</p>
          </details>
          <!--
            重派：不提供「指定某人重跑」的入口——平台的设计是「派活由组长决定」，
            绕过组长直接命令某个成员会让计划失去一致性。这里做的是「把失败情况告诉组长」，
            由它决定换人、换法还是先补前置条件。
          -->
          <button
            v-if="task.status === 'failed'"
            class="task-retry"
            :disabled="running"
            :title="running ? '这一轮还在跑，等它结束再重派' : '把失败情况交给组长，由它重新安排'"
            @click="emit('retry-task', task)"
          >
            <AppIcon name="refresh" :size="12" />
            让组长重新安排
          </button>
        </div>
      </template>

      <!-- 产出 -->
      <template v-else>
        <div v-if="!artifacts.length" class="side-empty">
          还没有产出。做出来的文档、表格、代码文件都会出现在这里。
        </div>
        <!--
          外层不能用 <button>：里面还嵌着一个「下载」按钮，而 button 套 button 是无效 HTML，
          Vue 编译期就会报 warning，浏览器解析时还可能把嵌套的按钮提到外面、
          导致点击区域与事件全部错位（download 的 @click.stop 也拦不住）。

          改写成 div + role="button"：键盘可达性（Tab 聚焦、Enter/Space 触发）用
          tabindex 与 @keydown 补回来，样式沿用小节里的 .artifact-row。
        -->
        <div
          v-for="artifact in artifacts"
          :key="artifact.id"
          class="artifact-row"
          role="button"
          tabindex="0"
          @click="openArtifact(artifact)"
          @keydown.enter.prevent="openArtifact(artifact)"
          @keydown.space.prevent="openArtifact(artifact)"
        >
          <AppIcon name="file-text" :size="14" />
          <div class="artifact-main">
            <span class="artifact-name">{{ artifact.name }}</span>
            <span class="artifact-meta"
              >{{ artifact.roleName }} · {{ formatSize(artifact.size) }}</span
            >
          </div>
          <!-- 单文件下载：产物面板本来就列着每个文件，点它就该能直接拿走。
               这里保持 <button>（外层已是 div），@click.stop 才不会被「打开预览」抢走；
               下载需要先取短时效令牌，所以不能用裸 <a href>。 -->
          <button
            type="button"
            class="artifact-download"
            :title="`下载 ${artifact.name}`"
            @click.stop="downloadArtifact(artifact)"
          >
            <AppIcon name="download" :size="13" />
          </button>
          <AppIcon name="eye" :size="13" class="artifact-eye" />
        </div>
      </template>
    </div>

    <!-- 产出预览弹层 -->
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
          这份产出没有可预览的文字内容（可能是二进制或过大）。<br />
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
  position: relative;
}

.side-tabs {
  display: flex;
  gap: 4px;
  padding: 10px 10px 8px;
  flex-shrink: 0;
}

.side-tab {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 5px 10px;
  border-radius: var(--dsw-radius-sm);
  font-size: 12px;
  color: var(--dsw-text-3);
  transition:
    background 0.13s,
    color 0.13s;
}

.side-tab:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.side-tab.active {
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-1);
  font-weight: 500;
}

.side-count {
  padding: 0 5px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-hover);
  font-size: 10px;
  line-height: 15px;
}

/* 正在跑的事：置顶卡片 */
.running-card {
  margin: 0 10px 8px;
  padding: 9px 11px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-accent-softer);
  border: 1px solid var(--dsw-border-accent);
  flex-shrink: 0;
}

.running-head {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.running-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--dsw-green);
  animation: side-pulse 1.4s infinite;
}

@keyframes side-pulse {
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
  line-height: 1.6;
  color: var(--dsw-text-2);
  display: -webkit-box;
  -webkit-line-clamp: 3;
  line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.side-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 0 10px 12px;
}

.side-empty {
  padding: 14px 8px;
  font-size: 11.5px;
  line-height: 1.7;
  color: var(--dsw-text-3);
  text-align: center;
}

/* 任务卡片 */
.task-card {
  padding: 9px 11px;
  margin-bottom: 7px;
  border-radius: var(--dsw-radius-md);
  border: 1px solid var(--dsw-border);
  background: var(--dsw-bg-surface);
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
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.task-status {
  flex-shrink: 0;
  padding: 0 6px;
  border-radius: var(--dsw-radius-pill);
  font-size: 10px;
  line-height: 16px;
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-3);
}

.task-status.running {
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
}

.task-status.done {
  background: var(--dsw-green-soft, rgba(34, 197, 94, 0.12));
  color: var(--dsw-green);
}

.task-status.failed {
  background: var(--dsw-red-soft);
  color: var(--dsw-red);
}

.task-status.cancelled {
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-3);
}

.task-meta {
  margin-top: 3px;
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  font-size: 10.5px;
  color: var(--dsw-text-3);
}

.task-instruction {
  margin-top: 5px;
  font-size: 11.5px;
  line-height: 1.6;
  color: var(--dsw-text-2);
  display: -webkit-box;
  -webkit-line-clamp: 4;
  line-clamp: 4;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.task-error {
  margin-top: 5px;
  font-size: 11px;
  line-height: 1.6;
  color: var(--dsw-red);
}

/* 失败任务的「让组长重新安排」：贴着错误信息出现，视觉上比普通按钮更克制 */
.task-retry {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-top: 7px;
  padding: 3px 9px;
  border-radius: var(--dsw-radius-sm);
  border: 1px solid var(--dsw-border);
  font-size: 11px;
  color: var(--dsw-text-2);
  cursor: pointer;
  transition:
    border-color 0.13s,
    color 0.13s,
    background 0.13s;
}

.task-retry:hover:not(:disabled) {
  border-color: var(--dsw-border-accent);
  color: var(--dsw-accent-hover);
  background: var(--dsw-accent-softer);
}

.task-retry:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.task-summary {
  margin-top: 6px;
}

.task-summary summary {
  font-size: 11px;
  color: var(--dsw-text-3);
  cursor: pointer;
}

.task-summary p {
  margin-top: 4px;
  font-size: 11.5px;
  line-height: 1.65;
  color: var(--dsw-text-2);
  white-space: pre-wrap;
  max-height: 200px;
  overflow-y: auto;
}

/* 产出行
   元素已从 <button> 改为 div[role=button]（内部含下载按钮，button 不能嵌套），
   因此需要显式补上原来由 button 默认样式提供的 cursor 与焦点轮廓。 */
.artifact-row {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 8px 9px;
  margin-bottom: 4px;
  border-radius: var(--dsw-radius-md);
  text-align: left;
  color: var(--dsw-text-2);
  cursor: pointer;
  transition: background 0.13s;
}

.artifact-row:hover {
  background: var(--dsw-bg-hover);
}

/* 键盘可达：div 不会自带聚焦环，用 focus-visible 只对键盘焦点显示 */
.artifact-row:focus-visible {
  outline: 2px solid var(--dsw-accent);
  outline-offset: -2px;
}

.artifact-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.artifact-name {
  font-size: 12px;
  color: var(--dsw-text-1);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.artifact-meta {
  font-size: 10.5px;
  color: var(--dsw-text-3);
}

.artifact-eye {
  flex-shrink: 0;
  color: var(--dsw-text-3);
}

/* 下载图标：hover 行时才显现，避免每行都挂两个图标显得吵 */
.artifact-download {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  flex-shrink: 0;
  border-radius: 4px;
  color: var(--dsw-text-3);
  opacity: 0;
  transition:
    opacity 0.13s,
    background 0.13s,
    color 0.13s;
}

.artifact-row:hover .artifact-download {
  opacity: 1;
}

.artifact-download:hover {
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-accent-hover);
}

/* 预览弹层 */
.preview-scrim {
  position: fixed;
  inset: 0;
  background: rgba(0, 0, 0, 0.4);
  z-index: 40;
}

.preview-box {
  position: fixed;
  top: 50%;
  left: 50%;
  transform: translate(-50%, -50%);
  width: min(680px, 90vw);
  max-height: 78vh;
  display: flex;
  flex-direction: column;
  border-radius: var(--dsw-radius-lg);
  background: var(--dsw-bg-base);
  border: 1px solid var(--dsw-border);
  box-shadow: 0 12px 40px rgba(0, 0, 0, 0.28);
  z-index: 41;
  overflow: hidden;
}

.preview-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 14px;
  border-bottom: 1px solid var(--dsw-border);
  flex-shrink: 0;
}

.preview-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--dsw-text-1);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  flex-shrink: 0;
}

.icon-btn:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.preview-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 12px 14px;
}

.preview-code {
  margin: 0;
  font-family: var(--dsw-font-mono);
  font-size: 12px;
  line-height: 1.7;
  color: var(--dsw-text-2);
  white-space: pre-wrap;
  word-break: break-word;
}
</style>
