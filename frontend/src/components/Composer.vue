<script>
export default {
  name: 'ChatComposer',
}
</script>

<script setup>
import { ref, computed, watch, onMounted, onBeforeUnmount, reactive } from 'vue'
import AppIcon from './AppIcon.vue'
import { api } from '../api/index.js'
import { showMessage } from '../utils/message.js'
import { confirmDialog } from '../utils/modal.js'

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
const emit = defineEmits(['send', 'stop', 'pick-folder', 'handoff'])

const input = ref('')
const attachments = ref([])
// 未绑定会话（新会话草稿）或加载失败时的兜底上限（k tokens，与后端默认窗口口径一致）
const DEFAULT_CONTEXT_TOTAL = 1000
const context = ref({ used: 0, total: DEFAULT_CONTEXT_TOTAL })
// 上下文占用的归属会话与请求序号：切会话/新建会话时立即归零，且拒绝旧请求回写覆盖
let contextOwner = null
let contextSeq = 0

/** 清空上下文占用展示（新会话草稿没有任何历史消息）：上限沿用已知模型窗口。 */
function resetContext() {
  contextOwner = null
  context.value = {
    used: 0,
    total: context.value.total > 0 ? context.value.total : DEFAULT_CONTEXT_TOTAL,
  }
}

// ---------- 会话输入草稿：按会话维度持久化到 localStorage，切换/刷新会话时各自恢复 ----------
const DRAFT_PREFIX = 'dsw-composer-draft:'
// 空会话（新会话草稿，sessionId 为空）使用的固定槽位
const DRAFT_EMPTY_KEY = '__empty__'
function draftKeyOf(sessionId) {
  const key = sessionId == null || sessionId === '' ? DRAFT_EMPTY_KEY : String(sessionId)
  return `${DRAFT_PREFIX}${key}`
}
function loadDraft(sessionId) {
  try {
    return localStorage.getItem(draftKeyOf(sessionId)) || ''
  } catch {
    return ''
  }
}
function saveDraft(sessionId, text) {
  try {
    const key = draftKeyOf(sessionId)
    if (text) localStorage.setItem(key, text)
    else localStorage.removeItem(key)
  } catch {
    /* 存储不可用（隐私模式等）时忽略 */
  }
}

// 当前输入内容“归属”的会话：实时保存一律写到该槽，避免切会话瞬间把旧文本误存到新会话
let inputOwnerSid = null

// 上下文占用达到该比例（%）时提示「导入到新对话继续」，不再自动压缩历史
const CONTEXT_HANDOFF_PCT = 80
const handoffDismissedFor = ref(null)

// 上传文件/目录到工作区
const fileMenuOpen = ref(false)
const fileMenuEl = ref(null)
const fileInput = ref(null)
const dirInput = ref(null)
const fileBusy = ref(false)
let uidSeed = 0
function uid() {
  uidSeed += 1
  return `u-${Date.now()}-${uidSeed}`
}

const contextPct = computed(() => {
  if (!context.value.total) return 0
  return Math.min(100, Math.round((context.value.used / context.value.total) * 100))
})

/** 上下文接近上限：提示开新对话续聊，而不是压缩/丢弃历史。 */
const contextNearFull = computed(() => contextPct.value >= CONTEXT_HANDOFF_PCT)
const showHandoffTip = computed(
  () => contextNearFull.value && !!props.sessionId && handoffDismissedFor.value !== props.sessionId
)

function dismissHandoffTip() {
  handoffDismissedFor.value = props.sessionId
}

/** 文本非空，或有至少一个已上传成功的附件时可以发送。 */
const canSend = computed(
  () => input.value.trim().length > 0 || attachments.value.some((a) => a.status === 'done')
)

/** 附件链接可能是相对地址（后端代理下载），统一转成绝对地址后交给模型。 */
function absUrl(u) {
  if (/^https?:\/\//i.test(u)) return u
  return new URL(u, window.location.origin).href
}

// 输入内容实时保存到“当前归属会话”草稿槽位（发送后 input 被清空，重进该会话时输入框保持为空）
watch(input, (value) => {
  if (inputOwnerSid !== undefined) saveDraft(inputOwnerSid, value)
})

async function loadContext(id) {
  const seq = ++contextSeq
  if (!id) {
    // 无会话（新会话草稿：刚点「新建会话」或刚为其选好工作空间）：不存在任何历史消息，占用须清零
    resetContext()
    return
  }
  // 切到另一个会话：先归零再拉取，避免闪现上一会话的占用；请求失败时也不会残留脏值
  if (contextOwner !== id) resetContext()
  contextOwner = id
  try {
    const data = await api.getContext(id)
    if (seq !== contextSeq || contextOwner !== id) return // 已有更新的请求：丢弃过期响应，避免写串
    context.value = {
      used: Number(data?.used) || 0,
      total: Number(data?.total) > 0 ? Number(data.total) : DEFAULT_CONTEXT_TOTAL,
    }
  } catch (e) {
    // 拉取失败：保持已归零的占位，不把其它会话的占用残留到当前输入框
    console.warn('getContext failed:', e)
  }
}

watch(
  () => props.sessionId,
  (newId, oldId) => {
    // 会话切换/新建：先把上一会话的输入草稿落盘，再恢复目标会话草稿，清空不跨会话的附件预览
    if (newId !== oldId) {
      saveDraft(oldId, input.value)
      // 先更新“归属会话”再写入草稿，input 的实时保存 watcher 不会写错槽位
      inputOwnerSid = newId
      input.value = loadDraft(newId)
      attachments.value = []
    }
    loadContext(newId)
  },
  { immediate: true }
)

function handleKeydown(e) {
  // 输入法组合态（选词/未提交）中的回车用于确认候选词，不触发发送
  if (e.isComposing || e.keyCode === 229) return
  if (e.key === 'Enter' && !e.shiftKey) {
    e.preventDefault()
    send()
  }
}

function send() {
  if (props.needsFolder || props.sending || !canSend.value) return
  const text = input.value.trim()
  const parts = []
  if (text) parts.push(text)
  // 已上传成功的附件：文件名 + 链接统一交给模型自行获取
  attachments.value.forEach((a) => {
    if (a.status === 'done') parts.push(`[附件] ${a.name}: ${modelUrl(a)}`)
  })
  if (!parts.length) return
  input.value = ''
  // 发送后清空本轮附件（上传中/失败的可继续处理）
  attachments.value = attachments.value.filter((a) => a.status !== 'done')
  emit('send', parts.join('\n'))
}

/** 生成中点击按钮 = 停止当前生成；空闲时点击 = 发送。 */
function onPrimaryAction() {
  if (props.sending) {
    emit('stop')
    return
  }
  send()
}

// ---------- 上传附件（上传到对象存储 OSS，发送时携带文件名+链接） ----------
async function addAttachment(e) {
  const picked = Array.from(e.target.files || [])
  e.target.value = ''
  for (const file of picked) {
    const item = reactive({
      id: uid(),
      name: file.name,
      size: file.size,
      status: 'uploading',
      url: '',
      error: '',
    })
    attachments.value.push(item)
    uploadOneAttachment(item, file)
  }
}

async function uploadOneAttachment(item, file) {
  try {
    const res = await api.uploadAttachment(file)
    item.status = 'done'
    item.url = res.url
    item.publicUrl = res.publicUrl
    item.contentType = res.contentType
  } catch (err) {
    item.status = 'error'
    item.error = err.message
  }
}

function removeAttachment(id) {
  attachments.value = attachments.value.filter((a) => a.id !== id)
}

function isImageAttachment(a) {
  return !!a.contentType && a.contentType.startsWith('image/')
}

/**
 * 给模型的附件地址：优先使用公网直链（publicUrl，需 bucket 公开读），
 * 否则退回应用内绝对地址（仅本地可访问，适合本地模型/工具场景）。
 */
function modelUrl(a) {
  if (a.publicUrl && /^https?:\/\//i.test(a.publicUrl)) return a.publicUrl
  return absUrl(a.url || '')
}

// ---------- 上传文件/目录到工作区（支持单/多文件、目录，覆盖需确认） ----------
function toggleFileMenu() {
  if (fileBusy.value) return
  fileMenuOpen.value = !fileMenuOpen.value
}

function pickFiles(dirMode) {
  fileMenuOpen.value = false
  if (fileBusy.value) return
  if (!props.folderPath) {
    showMessage('请先为会话选择文件夹作为工作区', 'error')
    emit('pick-folder')
    return
  }
  if (dirMode) dirInput.value?.click()
  else fileInput.value?.click()
}

async function onFilesPicked(e) {
  const dirMode = e.target === dirInput.value
  const picked = Array.from(e.target.files || [])
  e.target.value = ''
  if (!picked.length) return
  const paths = dirMode
    ? picked.map((f) => f.webkitRelativePath || f.name)
    : picked.map((f) => f.name)
  await doUploadFiles(picked, paths)
}

async function doUploadFiles(files, paths, overwrite = false) {
  fileBusy.value = true
  try {
    const res = await api.uploadFilesToWorkspace({
      root: props.folderPath,
      files,
      paths,
      overwrite,
    })
    showMessage(`已上传 ${res.count} 个文件到工作区`)
  } catch (err) {
    if (err.code === 409 || /已存在/.test(err.message)) {
      const hint = err.message.replace(/^.*[:：]\s*/, '')
      const ok = await confirmDialog({
        title: '同名文件/目录已存在',
        message: hint
          ? `已存在的路径：${hint}\n继续将覆盖这些文件，是否覆盖？`
          : '目标位置已有同名文件/目录，是否覆盖？',
        danger: true,
        confirmText: '覆盖',
      })
      if (ok) await doUploadFiles(files, paths, true)
    } else {
      showMessage(err.message || '上传失败', 'error')
    }
  } finally {
    fileBusy.value = false
  }
}

function onDocClick(e) {
  if (fileMenuEl.value && !fileMenuEl.value.contains(e.target)) {
    fileMenuOpen.value = false
  }
}

onMounted(() => document.addEventListener('click', onDocClick))
onBeforeUnmount(() => document.removeEventListener('click', onDocClick))

// 供父组件（App）在流式回复结束后刷新上下文占用
function refreshContext() {
  loadContext(props.sessionId)
}

/** 删除会话后清理其保存在 localStorage 的输入草稿。 */
function discardDraft(sessionId) {
  saveDraft(sessionId, '')
}

defineExpose({ refreshContext, discardDraft })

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

      <!-- 附件预览（上传中 / 已完成 / 失败；图片展示缩略图，点击名称可查看） -->
      <div v-if="attachments.length" class="attachments">
        <div
          v-for="a in attachments"
          :key="a.id"
          class="attachment-chip"
          :class="`status-${a.status}`"
          :title="a.status === 'error' ? a.error : modelUrl(a)"
        >
          <img
            v-if="a.status === 'done' && isImageAttachment(a)"
            class="attach-thumb"
            :src="absUrl(a.url)"
            alt=""
          />
          <AppIcon v-else name="file-text" :size="14" />
          <a
            v-if="a.status === 'done'"
            class="attachment-name"
            :href="absUrl(a.url)"
            target="_blank"
            rel="noopener"
          >
            {{ a.name }}
          </a>
          <span v-else class="attachment-name">{{ a.name }}</span>
          <span class="attachment-size">{{ formatSize(a.size) }}</span>
          <span v-if="a.status === 'uploading'" class="uploading-dot" title="上传中…"></span>
          <span v-else-if="a.status === 'error'" class="attachment-error">失败</span>
          <button class="attachment-remove" @click="removeAttachment(a.id)">
            <AppIcon name="x" :size="12" />
          </button>
        </div>
      </div>

      <!-- 上下文接近上限：提示导入到新对话继续（不压缩、不丢弃原会话） -->
      <transition name="menu">
        <div v-if="showHandoffTip" class="context-handoff">
          <AppIcon name="sparkles" :size="14" />
          <span class="context-handoff-text">
            上下文已用 {{ contextPct }}%（{{ context.used }}k / {{ context.total }}k）。
            导入到新对话继续可只带走对话正文，之后每轮的输入 token 会明显更少。
          </span>
          <button
            class="context-handoff-btn"
            :disabled="sending"
            :title="sending ? '生成中，请先停止' : '把对话正文导入新会话，原会话保持不变'"
            @click="emit('handoff')"
          >
            导入到新对话继续
          </button>
          <button class="context-handoff-close" title="本会话不再提示" @click="dismissHandoffTip">
            <AppIcon name="x" :size="12" />
          </button>
        </div>
      </transition>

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
            <label
              class="composer-icon-btn"
              title="添加附件（上传到对象存储，随消息把文件名+链接发给模型）"
            >
              <AppIcon name="paperclip" :size="16" />
              <input type="file" multiple hidden @change="addAttachment" />
            </label>
            <div ref="fileMenuEl" class="file-add-wrap">
              <button
                class="composer-icon-btn"
                :class="{ 'btn-busy': fileBusy }"
                title="上传文件/目录到工作区"
                @click.stop="toggleFileMenu"
              >
                <span v-if="fileBusy" class="mini-spinner"></span>
                <AppIcon v-else name="file-plus" :size="16" />
              </button>
              <transition name="menu">
                <div v-if="fileMenuOpen" class="file-menu">
                  <button class="file-menu-item" @click="pickFiles(false)">
                    上传文件（可多选）…
                  </button>
                  <button class="file-menu-item" @click="pickFiles(true)">上传整个目录…</button>
                </div>
              </transition>
              <input ref="fileInput" type="file" multiple hidden @change="onFilesPicked" />
              <input
                ref="dirInput"
                type="file"
                webkitdirectory
                multiple
                hidden
                @change="onFilesPicked"
              />
            </div>
            <button class="composer-icon-btn" title="语音输入">
              <AppIcon name="mic" :size="16" />
            </button>
          </div>

          <!-- 上下文占用条 -->
          <div
            class="context-bar"
            :class="{ 'context-near-full': contextNearFull }"
            :title="`上下文占用 ${context.used}k / ${context.total}k tokens（达 ${CONTEXT_HANDOFF_PCT}% 提示导入到新对话继续）`"
          >
            <span class="context-label">上下文</span>
            <div class="context-track">
              <div class="context-fill" :style="{ width: contextPct + '%' }"></div>
            </div>
            <span class="context-pct">{{ contextPct }}%</span>
          </div>

          <button
            class="send-btn"
            :class="sending ? 'send-stop-active' : { disabled: !canSend }"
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
  text-decoration: none;
  cursor: default;
}
a.attachment-name {
  cursor: pointer;
}
a.attachment-name:hover {
  color: var(--dsw-accent-hover);
  text-decoration: underline;
}

/* 图片附件缩略图 */
.attach-thumb {
  width: 38px;
  height: 38px;
  object-fit: cover;
  border-radius: 6px;
  border: 1px solid var(--dsw-border);
  flex-shrink: 0;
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
  min-height: 26px;
  max-height: 100px;
  overflow-y: auto;
}

/* 内容自适应高度（纯 CSS，Electron/Chromium 原生支持，无需 JS 测量）：
   textarea 高度由内容自然排版决定，中文输入法组合期间不会出现行高闪跳；
   内容超过 max-height 上限后转为内部滚动。 */
@supports (field-sizing: content) {
  .composer-input textarea {
    field-sizing: content;
    height: auto;
  }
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

/* 上下文接近上限：占用条转为警示色 */
.context-near-full .context-fill {
  background: linear-gradient(90deg, var(--dsw-amber), var(--dsw-red));
}

.context-near-full .context-pct {
  color: var(--dsw-amber);
}

/* 「导入到新对话继续」提示条 */
.context-handoff {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 0 14px 6px;
  padding: 7px 8px 7px 10px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-amber-soft);
  color: var(--dsw-amber);
  font-size: 12px;
  line-height: 1.5;
}

.context-handoff-text {
  flex: 1;
  min-width: 0;
  color: var(--dsw-text-2);
}

.context-handoff-btn {
  flex-shrink: 0;
  padding: 4px 10px;
  border: 1px solid var(--dsw-border-accent);
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
  font-size: 12px;
  white-space: nowrap;
  transition: all 0.15s;
}

.context-handoff-btn:hover:not(:disabled) {
  background: var(--dsw-accent);
  color: #fff;
}

.context-handoff-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.context-handoff-close {
  flex-shrink: 0;
  display: inline-flex;
  color: var(--dsw-text-3);
}

.context-handoff-close:hover {
  color: var(--dsw-text-1);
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

/* 附件状态 */
.attachment-chip.status-error {
  border-color: var(--dsw-red);
}
.attachment-chip.status-error > svg {
  color: var(--dsw-red);
}
.attachment-error {
  color: var(--dsw-red);
  font-size: 10.5px;
}
.uploading-dot {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  border: 2px solid var(--dsw-accent-softer);
  border-top-color: var(--dsw-accent);
  animation: upload-spin 0.8s linear infinite;
}
@keyframes upload-spin {
  to {
    transform: rotate(360deg);
  }
}

/* 上传文件/目录（工作区） */
.file-add-wrap {
  position: relative;
  display: inline-flex;
}
.file-add-wrap .btn-busy {
  cursor: default;
  opacity: 0.8;
}
.file-menu {
  position: absolute;
  left: 0;
  bottom: calc(100% + 6px);
  z-index: 40;
  min-width: 200px;
  padding: 5px;
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  border-radius: var(--dsw-radius-md);
  box-shadow: var(--dsw-shadow-pop);
}
.file-menu-item {
  display: block;
  width: 100%;
  padding: 7px 10px;
  border-radius: 6px;
  font-size: 13px;
  color: var(--dsw-text-2);
  text-align: left;
  white-space: nowrap;
  transition:
    background 0.13s,
    color 0.13s;
}
.file-menu-item:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}
.mini-spinner {
  width: 13px;
  height: 13px;
  border-radius: 50%;
  border: 2px solid var(--dsw-accent-softer);
  border-top-color: var(--dsw-accent);
  animation: upload-spin 0.8s linear infinite;
}
.menu-enter-active,
.menu-leave-active {
  transition:
    opacity 0.12s,
    transform 0.12s;
}
.menu-enter-from,
.menu-leave-to {
  opacity: 0;
  transform: translateY(4px);
}
</style>
