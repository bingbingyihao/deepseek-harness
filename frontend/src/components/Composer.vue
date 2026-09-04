<script>
export default {
  name: 'ChatComposer',
}
</script>

<script setup>
import { ref, computed, watch } from 'vue'
import AppIcon from './AppIcon.vue'
import { api } from '../api/index.js'

const props = defineProps({
  sending: { type: Boolean, default: false },
  sessionId: { type: [String, Number], default: null },
  // 当前上下文缺少工作区时，聊天框切换为“选择文件夹”入口
  needsFolder: { type: Boolean, default: false },
  // 当前生效的文件夹路径（已绑定工作区的路径，或新会话已选未绑定的路径）
  folderPath: { type: String, default: '' },
  // 是否允许更换文件夹（仅“已选未绑定”状态）
  folderChangeable: { type: Boolean, default: false },
})
const emit = defineEmits(['send', 'stop', 'pick-folder'])

const input = ref('')
const attachments = ref([])
const context = ref({ used: 0, total: 128 })

const contextPct = computed(() => {
  if (!context.value.total) return 0
  return Math.min(100, Math.round((context.value.used / context.value.total) * 100))
})

async function loadContext(id) {
  if (!id) return
  try {
    context.value = await api.getContext(id)
  } catch (e) {
    // 上下文加载失败时保留默认值
    console.warn('getContext failed:', e)
  }
}

watch(
  () => props.sessionId,
  (id) => loadContext(id),
  { immediate: true }
)

function handleKeydown(e) {
  if (e.key === 'Enter' && !e.shiftKey) {
    e.preventDefault()
    send()
  }
}

function send() {
  if (props.needsFolder || props.sending) return
  const text = input.value.trim()
  if (!text) return
  input.value = ''
  emit('send', text)
}

/** 生成中点击按钮 = 停止当前生成；空闲时点击 = 发送。 */
function onPrimaryAction() {
  if (props.sending) {
    emit('stop')
    return
  }
  send()
}

function addAttachment(e) {
  const file = e.target.files?.[0]
  if (!file) return
  attachments.value.push({ id: Date.now(), name: file.name, size: file.size })
  e.target.value = ''
}

function removeAttachment(id) {
  attachments.value = attachments.value.filter((a) => a.id !== id)
}

// 供父组件（App）在流式回复结束后刷新上下文占用
function refreshContext() {
  loadContext(props.sessionId)
}

defineExpose({ refreshContext })

function formatSize(bytes) {
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB'
  return (bytes / 1024 / 1024).toFixed(1) + ' MB'
}
</script>

<template>
  <footer class="composer-wrap">
    <!-- 无工作区：聊天框切换为“选择文件夹”入口 -->
    <div v-if="needsFolder" class="composer folder-pick">
      <div class="folder-pick-icon">
        <AppIcon name="folder" :size="26" />
      </div>
      <div class="folder-pick-text">
        <span class="folder-pick-title">新会话需要一个文件夹作为工作区</span>
        <span class="folder-pick-desc">AI 的文件 / 命令工具将以该文件夹为根目录</span>
      </div>
      <button class="folder-pick-btn" @click="emit('pick-folder')">选择文件夹…</button>
    </div>

    <div v-else class="composer">
      <!-- 当前工作区路径（绑定后只读；已选未绑定可更换） -->
      <div v-if="folderPath" class="folder-chip">
        <AppIcon name="folder" :size="13" class="folder-chip-icon" />
        <span class="folder-chip-path" :title="folderPath">{{ folderPath }}</span>
        <button
          v-if="folderChangeable"
          class="folder-chip-change"
          title="更换文件夹"
          @click="emit('pick-folder')"
        >
          更换
        </button>
      </div>

      <!-- 附件预览 -->
      <div v-if="attachments.length" class="attachments">
        <div v-for="a in attachments" :key="a.id" class="attachment-chip">
          <AppIcon name="file-text" :size="14" />
          <span class="attachment-name">{{ a.name }}</span>
          <span class="attachment-size">{{ formatSize(a.size) }}</span>
          <button class="attachment-remove" @click="removeAttachment(a.id)">
            <AppIcon name="x" :size="12" />
          </button>
        </div>
      </div>

      <!-- 输入区 -->
      <div class="composer-input">
        <textarea
          v-model="input"
          rows="1"
          :placeholder="'输入指令，或使用 @ 引用文件、/ 选择技能…'"
          @keydown="handleKeydown"
        ></textarea>

        <div class="composer-toolbar">
          <div class="composer-tools-left">
            <label class="composer-icon-btn" title="添加附件">
              <AppIcon name="paperclip" :size="16" />
              <input type="file" hidden @change="addAttachment" />
            </label>
            <button class="composer-icon-btn" title="添加文件">
              <AppIcon name="file-plus" :size="16" />
            </button>
            <button class="composer-icon-btn" title="语音输入">
              <AppIcon name="mic" :size="16" />
            </button>
          </div>

          <!-- 上下文占用条 -->
          <div
            class="context-bar"
            :title="`上下文占用 ${context.used}k / ${context.total}k tokens`"
          >
            <span class="context-label">上下文</span>
            <div class="context-track">
              <div class="context-fill" :style="{ width: contextPct + '%' }"></div>
            </div>
            <span class="context-pct">{{ contextPct }}%</span>
          </div>

          <button
            class="send-btn"
            :class="sending ? 'send-stop-active' : { disabled: !input.trim() }"
            :title="sending ? '停止生成' : '发送（Enter）'"
            @click="onPrimaryAction"
          >
            <span v-if="sending" class="send-stop"><AppIcon name="stop" :size="14" /></span>
            <AppIcon v-else name="send" :size="15" />
          </button>
        </div>
      </div>

      <!-- 底部提示 -->
      <div class="composer-footer">
        <span>DeepSeek Harness · 内容由 AI 生成，请注意甄别</span>
        <span class="composer-shortcuts">
          <kbd>Enter</kbd> 发送 · <kbd>Shift</kbd> + <kbd>Enter</kbd> 换行
        </span>
      </div>
    </div>
  </footer>
</template>

<style scoped>
.composer-wrap {
  padding: 10px 20px 14px;
  position: relative;
}

.composer {
  max-width: 760px;
  margin: 0 auto;
  border: 1px solid var(--dsw-border-strong);
  border-radius: var(--dsw-radius-xl);
  background: var(--dsw-bg-input);
  box-shadow: var(--dsw-shadow-composer);
  transition:
    border-color 0.2s,
    box-shadow 0.2s;
}

.composer:focus-within {
  border-color: var(--dsw-border-accent);
  box-shadow:
    0 0 0 3px var(--dsw-accent-softer),
    var(--dsw-shadow-composer);
}

/* 选择文件夹模式（新会话无工作区时替代输入框） */
.composer.folder-pick {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 16px 20px;
  cursor: pointer;
}

.composer.folder-pick:hover {
  border-color: var(--dsw-border-accent);
}

.folder-pick-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 46px;
  height: 46px;
  border-radius: 12px;
  background: var(--dsw-accent-softer);
  color: var(--dsw-accent-hover);
  flex-shrink: 0;
}

.folder-pick-text {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.folder-pick-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.folder-pick-desc {
  font-size: 12px;
  color: var(--dsw-text-3);
}

.folder-pick-btn {
  padding: 7px 16px;
  border-radius: 9px;
  background: var(--dsw-accent);
  color: #fff;
  font-size: 13px;
  flex-shrink: 0;
  transition: all 0.15s;
}

.folder-pick-btn:hover {
  background: var(--dsw-accent-hover);
}

/* 当前工作区路径条 */
.folder-chip {
  display: flex;
  align-items: center;
  gap: 7px;
  padding: 9px 16px 0;
  font-size: 12px;
  color: var(--dsw-text-3);
}

.folder-chip-icon {
  color: var(--dsw-amber);
  flex-shrink: 0;
}

.folder-chip-path {
  flex: 1;
  min-width: 0;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  font-family: var(--dsw-font-mono);
}

.folder-chip-change {
  padding: 2px 8px;
  border-radius: 5px;
  border: 1px solid var(--dsw-border);
  color: var(--dsw-text-2);
  font-size: 11.5px;
  flex-shrink: 0;
  transition: all 0.13s;
}

.folder-chip-change:hover {
  border-color: var(--dsw-border-accent);
  color: var(--dsw-accent-hover);
}

/* 附件 */
.attachments {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  padding: 12px 16px 0;
}

.attachment-chip {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 5px 8px 5px 10px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border);
  color: var(--dsw-text-2);
  font-size: 12.5px;
}

.attachment-chip > svg {
  color: var(--dsw-accent-hover);
}

.attachment-name {
  max-width: 180px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  color: var(--dsw-text-1);
}

.attachment-size {
  color: var(--dsw-text-3);
  font-size: 11.5px;
}

.attachment-remove {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  border-radius: 4px;
  color: var(--dsw-text-3);
  transition: all 0.15s;
}

.attachment-remove:hover {
  background: var(--dsw-red-soft);
  color: var(--dsw-red);
}

/* 输入 */
.composer-input {
  padding: 12px 14px 8px;
}

.composer-input textarea {
  width: 100%;
  border: none;
  outline: none;
  resize: none;
  background: transparent;
  font-size: 14.5px;
  line-height: 1.6;
  color: var(--dsw-text-1);
  max-height: 200px;
  min-height: 26px;
}

.composer-input textarea::placeholder {
  color: var(--dsw-text-3);
}

.composer-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 8px;
}

.composer-tools-left {
  display: flex;
  align-items: center;
  gap: 2px;
}

.composer-icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  border-radius: var(--dsw-radius-md);
  color: var(--dsw-text-3);
  cursor: pointer;
  transition: all 0.15s;
}

.composer-icon-btn:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

/* 上下文条 */
.context-bar {
  flex: 1;
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  padding: 0 4px;
}

.context-label {
  font-size: 12px;
  color: var(--dsw-text-3);
  white-space: nowrap;
}

.context-track {
  flex: 1;
  height: 5px;
  border-radius: 3px;
  background: var(--dsw-bg-surface-2);
  overflow: hidden;
  min-width: 40px;
}

.context-fill {
  height: 100%;
  border-radius: 3px;
  background: linear-gradient(90deg, var(--dsw-accent), var(--dsw-accent-hover));
  transition: width 0.3s ease;
}

.context-pct {
  font-size: 12px;
  color: var(--dsw-text-3);
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

/* 发送按钮 */
.send-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 34px;
  height: 34px;
  border-radius: 10px;
  background: var(--dsw-accent);
  color: #fff;
  transition: all 0.15s;
  flex-shrink: 0;
}

.send-btn:hover {
  background: var(--dsw-accent-hover);
  box-shadow: 0 2px 12px rgba(77, 107, 254, 0.4);
}

.send-btn.disabled {
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-3);
  box-shadow: none;
  cursor: default;
}

/* 生成中：按钮变为醒目的“停止”态，可点击中断 */
.send-btn.send-stop-active {
  background: var(--dsw-red);
  box-shadow: none;
}

.send-btn.send-stop-active:hover {
  background: #e05555;
  box-shadow: 0 2px 12px rgba(242, 97, 97, 0.4);
}

.send-stop {
  display: inline-flex;
}

/* 底部提示 */
.composer-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 16px 10px;
  font-size: 11.5px;
  color: var(--dsw-text-3);
  border-top: 1px solid var(--dsw-border);
}

.composer-shortcuts {
  display: inline-flex;
  align-items: center;
  gap: 3px;
}

kbd {
  font-family: inherit;
  font-size: 10.5px;
  padding: 1px 5px;
  border-radius: 4px;
  border: 1px solid var(--dsw-border-strong);
  border-bottom-width: 2px;
  background: var(--dsw-bg-surface);
  color: var(--dsw-text-2);
}
</style>
