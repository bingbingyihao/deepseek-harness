<script setup>
import { ref, computed, inject } from 'vue'
import AppIcon from './AppIcon.vue'
import { renderMarkdown, copyText } from '../utils/markdown.js'

const props = defineProps({
  tool: { type: Object, required: true },
})

// App.vue provide 的审批回调（仅在 Ask 权限的进行中回合存在）
const onDecide = inject('onToolDecide', null)
// App.vue provide 的「AI 解释命令」回调（查看完整命令弹窗使用）
const onExplain = inject('onExplainCommand', null)

const expanded = ref(false)
const alwaysAllow = ref(false) // 「本次任务都允许」勾选状态（仅 ask 卡片可见）
const deciding = ref(false)

// ---------- run_command：完整命令弹窗（查看完整命令 + AI 解释该命令） ----------
const cmdOpen = ref(false)
const cmdCopied = ref(false)
const explaining = ref(false)
const explanation = ref('')
const explainError = ref('')
const explainCopied = ref(false)
// 是否为 run_command 且携带完整命令（历史旧数据可能没有 command 字段，则不展示入口）
const isCommand = computed(() => props.tool.name === 'run_command' && !!props.tool.command)
const explanationHtml = computed(() => (explanation.value ? renderMarkdown(explanation.value) : ''))

function openCommand() {
  cmdOpen.value = true
  cmdCopied.value = false
  explaining.value = false
  explanation.value = ''
  explainError.value = ''
  explainCopied.value = false
}

function closeCommand() {
  cmdOpen.value = false
}

async function onCopyCommand() {
  const ok = await copyText(props.tool.command || '')
  if (ok) {
    cmdCopied.value = true
    setTimeout(() => (cmdCopied.value = false), 1200)
  }
}

/** 请求 AI 解释该命令：经 App.vue 基于当前会话调用后端模型，返回解释文本。 */
async function onExplainCmd() {
  if (explaining.value || !onExplain) return
  explaining.value = true
  explainError.value = ''
  explanation.value = ''
  try {
    const text = await onExplain(props.tool.command)
    explanation.value = text || ''
  } catch (e) {
    explainError.value = e?.message || 'AI 解释失败，请稍后重试'
  } finally {
    explaining.value = false
  }
}

async function onCopyExplanation() {
  const ok = await copyText(explanation.value)
  if (ok) {
    explainCopied.value = true
    setTimeout(() => (explainCopied.value = false), 1200)
  }
}

const toolMeta = {
  read_file: { icon: 'file-search', color: 'var(--dsw-purple)' },
  list_files: { icon: 'folder', color: 'var(--dsw-amber)' },
  search_files: { icon: 'file-search', color: 'var(--dsw-purple)' },
  glob_files: { icon: 'file-search', color: 'var(--dsw-purple)' },
  file_info: { icon: 'file-search', color: 'var(--dsw-amber)' },
  edit_file: { icon: 'file-modified', color: 'var(--dsw-accent)' },
  write_file: { icon: 'file-modified', color: 'var(--dsw-green)' },
  edit_lines: { icon: 'file-modified', color: 'var(--dsw-accent)' },
  apply_patch: { icon: 'file-modified', color: 'var(--dsw-accent)' },
  move_path: { icon: 'file-modified', color: 'var(--dsw-amber)' },
  delete_path: { icon: 'x', color: 'var(--dsw-red)' },
  create_directory: { icon: 'folder', color: 'var(--dsw-green)' },
  run_command: { icon: 'terminal', color: 'var(--dsw-green)' },
  git_status: { icon: 'database', color: 'var(--dsw-purple)' },
  git_diff: { icon: 'file-modified', color: 'var(--dsw-purple)' },
  git_log: { icon: 'database', color: 'var(--dsw-purple)' },
  todo_write: { icon: 'check', color: 'var(--dsw-amber)' },
  security_scan: { icon: 'shield', color: 'var(--dsw-red)' },
  git_commit_check: { icon: 'git-branch', color: 'var(--dsw-purple)' },
  unit_test: { icon: 'check-square', color: 'var(--dsw-green)' },
  functional_test: { icon: 'play', color: 'var(--dsw-green)' },
  builtin_workflow: { icon: 'sliders-h', color: 'var(--dsw-text-2)' },
  session_info: { icon: 'database', color: 'var(--dsw-amber)' },
  process_status: { icon: 'terminal', color: 'var(--dsw-green)' },
  process_stop: { icon: 'terminal', color: 'var(--dsw-red)' },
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

    <!-- run_command：完整命令入口（Ask / 允许模式均可见，可在批准前先查看） -->
    <div v-if="isCommand" class="tool-cmd-bar">
      <button class="tool-cmd-btn" title="查看该命令的完整文本" @click="openCommand">
        <AppIcon name="eye" :size="13" />
        查看完整命令
      </button>
    </div>

    <!-- 写类工具的改动预览：Ask 阶段即可见，也用于已落库卡片回放 -->
    <div v-if="tool.preview" class="tool-preview" @click.stop>
      <div class="tool-preview-head">
        <AppIcon name="file-modified" :size="12" />
        改动预览
      </div>
      <pre class="tool-preview-pre">{{ tool.preview }}</pre>
    </div>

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
  <!-- 完整命令弹窗：查看完整命令 + AI 解释该命令 -->
  <Teleport to="body">
    <Transition name="cmd-fade">
      <div v-if="cmdOpen" class="cmd-mask" @click.self="closeCommand">
        <div class="cmd-card">
          <div class="cmd-head">
            <span class="cmd-title">
              <AppIcon name="terminal" :size="15" />
              完整命令
            </span>
            <button class="cmd-close" title="关闭" @click="closeCommand">
              <AppIcon name="x" :size="15" />
            </button>
          </div>

          <div class="cmd-scroll">
            <pre class="cmd-pre">{{ tool.command }}</pre>
          </div>

          <div class="cmd-foot">
            <button class="cmd-btn ghost" @click="onCopyCommand">
              <AppIcon :name="cmdCopied ? 'check' : 'copy'" :size="13" />
              {{ cmdCopied ? '已复制' : '复制命令' }}
            </button>
            <button class="cmd-btn primary" :disabled="explaining" @click="onExplainCmd">
              <AppIcon name="sparkles" :size="13" />
              {{ explaining ? 'AI 解释中…' : 'AI 解释该命令' }}
            </button>
          </div>

          <!-- AI 解释区 -->
          <div v-if="explaining || explanation || explainError" class="cmd-explain">
            <div v-if="explaining" class="cmd-explain-loading">
              <span class="spinner"></span>
              AI 正在分析这条命令…
            </div>
            <div v-else-if="explainError" class="cmd-explain-error">
              <AppIcon name="x" :size="13" />
              {{ explainError }}
            </div>
            <template v-else>
              <div class="cmd-explain-head">
                <span class="cmd-explain-label">
                  <AppIcon name="sparkles" :size="12" />
                  AI 解释
                </span>
                <button class="cmd-btn tiny ghost" @click="onCopyExplanation">
                  <AppIcon :name="explainCopied ? 'check' : 'copy'" :size="12" />
                  {{ explainCopied ? '已复制' : '复制' }}
                </button>
              </div>
              <!-- eslint-disable-next-line vue/no-v-html -->
              <div class="md cmd-explain-md" v-html="explanationHtml"></div>
            </template>
          </div>
        </div>
      </div>
    </Transition>
  </Teleport>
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

/* 写类工具的改动预览（Ask 批准前 + 历史卡片） */
.tool-preview {
  border-top: 1px dashed rgba(240, 178, 63, 0.5);
  background: var(--dsw-bg-code);
  padding: 8px 12px 10px;
}

.tool-preview-head {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  font-weight: 600;
  color: var(--dsw-amber);
  margin-bottom: 5px;
}

.tool-preview-pre {
  margin: 0;
  font-family: var(--dsw-font-mono);
  font-size: 12px;
  line-height: 1.55;
  color: var(--dsw-text-2);
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 260px;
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
/* ===== run_command：查看完整命令入口 ===== */
.tool-cmd-bar {
  display: flex;
  align-items: center;
  padding: 5px 12px 8px;
  border-top: 1px dashed var(--dsw-border);
}

.tool-cmd-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  color: var(--dsw-accent-hover);
  padding: 3px 8px;
  border-radius: var(--dsw-radius-sm);
  transition: background 0.13s;
}

.tool-cmd-btn:hover {
  background: var(--dsw-accent-soft);
}

/* ===== 完整命令弹窗 ===== */
.cmd-mask {
  position: fixed;
  inset: 0;
  z-index: 300;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background: rgba(0, 0, 0, 0.5);
  backdrop-filter: blur(3px);
}

.cmd-card {
  width: 640px;
  max-width: 100%;
  max-height: calc(100vh - 48px);
  display: flex;
  flex-direction: column;
  border-radius: var(--dsw-radius-lg);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  box-shadow: var(--dsw-shadow-pop);
  overflow: hidden;
}

.cmd-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 12px 16px;
  border-bottom: 1px solid var(--dsw-border);
  flex-shrink: 0;
}

.cmd-title {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.cmd-title svg {
  color: var(--dsw-green);
}

.cmd-close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  transition:
    background 0.15s,
    color 0.15s;
}

.cmd-close:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.cmd-scroll {
  padding: 12px 16px;
  background: var(--dsw-bg-code);
  border-bottom: 1px solid var(--dsw-border);
  max-height: 220px;
  overflow: auto;
  flex-shrink: 0;
}

.cmd-pre {
  margin: 0;
  font-family: var(--dsw-font-mono);
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--dsw-text-1);
  white-space: pre-wrap;
  word-break: break-all;
}

.cmd-foot {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  padding: 10px 16px;
  flex-shrink: 0;
}

.cmd-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  border: 1px solid transparent;
  border-radius: var(--dsw-radius-sm);
  font-size: 12.5px;
  padding: 6px 14px;
  color: var(--dsw-text-2);
  transition: all 0.15s;
}

.cmd-btn.primary {
  color: #fff;
  background: var(--dsw-accent);
}

.cmd-btn.primary:hover {
  background: var(--dsw-accent-hover);
}

.cmd-btn.ghost {
  background: transparent;
  border-color: var(--dsw-border-strong);
}

.cmd-btn.ghost:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.cmd-btn.tiny {
  padding: 3px 9px;
  font-size: 12px;
}

.cmd-btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

/* AI 解释区 */
.cmd-explain {
  border-top: 1px solid var(--dsw-border);
  background: var(--dsw-overlay);
  padding: 12px 16px 14px;
  overflow: auto;
  flex: 1;
}

.cmd-explain-loading {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  color: var(--dsw-text-2);
}

.cmd-explain-error {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: var(--dsw-red);
}

.cmd-explain-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 6px;
}

.cmd-explain-label {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  font-weight: 600;
  color: var(--dsw-accent-hover);
}

.cmd-explain-md {
  font-size: 13.5px;
}

/* 弹窗过渡 */
.cmd-fade-enter-active,
.cmd-fade-leave-active {
  transition: opacity 0.15s;
}

.cmd-fade-enter-active .cmd-card,
.cmd-fade-leave-active .cmd-card {
  transition: transform 0.15s;
}

.cmd-fade-enter-from,
.cmd-fade-leave-to {
  opacity: 0;
}

.cmd-fade-enter-from .cmd-card,
.cmd-fade-leave-to .cmd-card {
  transform: scale(0.96);
}
/* ============================================================
   窄屏适配：工具卡与「完整命令」弹窗
   ------------------------------------------------------------
   工具卡是手机上操作最密集的区域：
   · Ask 审批区（「本次任务都允许」+ 允许/拒绝）在窄屏会挤成一行溢出，
     且批准按钮是危险操作前的最后一步，必须够大好点；
   · 命令正文/输出是长文本，需允许横向滚动而不是撑破卡片。
   ============================================================ */
@media (max-width: 768px) {
  /* 卡片主行：加高到触控目标，避免点到相邻卡片 */
  .tool-card-main {
    min-height: 48px;
    padding: 10px 12px;
  }

  /* Ask 审批区：勾选与按钮各占一行 */
  .tool-ask-actions {
    flex-direction: column;
    align-items: stretch;
    gap: 8px;
    padding: 10px 12px;
  }

  .ask-always {
    min-height: 32px;
  }

  .ask-btns {
    gap: 8px;
  }

  .ask-btns .btn-mini {
    flex: 1;
    min-height: 42px;
    font-size: 13.5px;
  }

  /* 「查看完整命令」入口：加高点击区域 */
  .tool-cmd-bar {
    padding: 6px 12px 10px;
  }

  .tool-cmd-btn {
    min-height: 36px;
    padding: 6px 10px;
  }

  /* 详情/预览：长行不撑破卡片，改为横向滚动 */
  .tool-detail-pre,
  .tool-preview-pre {
    font-size: 12px;
    max-height: 240px;
  }

  /* 完整命令弹窗：贴底满宽，按钮整行铺开 */
  .cmd-mask {
    padding: 0;
    align-items: flex-end;
  }

  .cmd-card {
    width: 100%;
    max-height: 88dvh;
    border-radius: 16px 16px 0 0;
    border-bottom: none;
    padding-bottom: env(safe-area-inset-bottom, 0px);
  }

  .cmd-head {
    padding: 12px 14px;
  }

  .cmd-close {
    width: 36px;
    height: 36px;
  }

  .cmd-scroll {
    padding: 12px 14px;
    max-height: 30dvh;
  }

  .cmd-foot {
    flex-wrap: wrap;
    padding: 10px 14px;
  }

  .cmd-btn {
    min-height: 42px;
  }

  .cmd-foot .cmd-btn {
    flex: 1;
  }

  .cmd-explain {
    padding: 12px 14px 14px;
  }
}
</style>
