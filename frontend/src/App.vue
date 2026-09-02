<script setup>
import { ref, reactive, computed, nextTick, onMounted, onBeforeUnmount, watch } from 'vue'
import Sidebar from './components/Sidebar.vue'
import ChatHeader from './components/ChatHeader.vue'
import MessageItem from './components/MessageItem.vue'
import Composer from './components/Composer.vue'
import FeedbackHost from './components/FeedbackHost.vue'
import { api, streamChat } from './api/index.js'
import { showMessage } from './utils/message.js'

const listEl = ref(null)
const composerEl = ref(null)
const sessionId = ref(null) // 当前会话 id；空会话（未选择）时为 null
const sessions = ref([])
const messageList = ref([])
const loading = ref(false)
const sending = ref(false)

const currentSession = computed(() => sessions.value.find((s) => s.id === sessionId.value) || null)

// ---------- 地址栏路由：/ 空会话，/session/:uuid 指定会话 ----------
function uuidFromUrl() {
  const m = window.location.pathname.match(/^\/session\/([0-9a-fA-F-]{36})$/)
  return m ? m[1] : null
}

function navigateTo(uuid) {
  const path = uuid ? `/session/${uuid}` : '/'
  if (window.location.pathname !== path) {
    history.pushState(null, '', path)
  }
}

function scrollToBottom(behavior = 'smooth') {
  nextTick(() => {
    const el = listEl.value
    if (el) el.scrollTop = el.scrollHeight
  })
}

watch(
  () => messageList.value.length,
  () => scrollToBottom(),
  { deep: true }
)

function hhmm() {
  return new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
}

async function loadMessages(id) {
  if (!id) return
  loading.value = true
  try {
    const { items } = await api.getMessages(id)
    messageList.value = items
    scrollToBottom('auto')
  } finally {
    loading.value = false
  }
}

/** 打开指定会话并同步地址栏。 */
async function openSession(session) {
  sessionId.value = session.id
  navigateTo(session.uuid)
  await loadMessages(session.id)
}

/** 回到空会话：仅清空当前状态并跳转 /，不创建后端记录。 */
function resetToEmpty() {
  sessionId.value = null
  messageList.value = []
  navigateTo(null)
}

async function refreshSessions() {
  try {
    const { items } = await api.getSessions()
    sessions.value = items
  } catch (e) {
    console.warn('getSessions failed:', e)
  }
}

async function init() {
  await refreshSessions()
  const uuid = uuidFromUrl()
  if (!uuid) return // 无 uuid：保持空会话

  const hit = sessions.value.find((s) => s.uuid === uuid)
  if (hit) {
    await openSession(hit)
    return
  }
  // 深链：列表中没有（如新开标签页或已被删除），按 uuid 查询
  try {
    const session = await api.getSessionByUuid(uuid)
    await openSession(session)
  } catch (e) {
    resetToEmpty()
  }
}

function onSelectSession(id) {
  if (id === sessionId.value) return
  const session = sessions.value.find((s) => s.id === id)
  if (session) openSession(session)
}

// 新建会话：只做路由跳转进入空会话；真正的会话在发出第一条消息时才创建
function onNewSession() {
  resetToEmpty()
}

/** 删除单个会话；若删除的是当前会话则回到空会话。 */
async function onDeleteSession(id) {
  const session = sessions.value.find((s) => s.id === id)
  try {
    await api.deleteSession(id)
  } catch (e) {
    console.warn('deleteSession failed:', e)
    showMessage(`删除失败：${e.message}`, 'error')
    return
  }
  showMessage(`已删除会话「${session?.title || '新会话'}」`)
  if (id === sessionId.value) resetToEmpty()
  refreshSessions()
}

/** 批量删除会话；若包含当前会话则回到空会话。 */
async function onDeleteSessions(ids) {
  try {
    await Promise.all(ids.map((id) => api.deleteSession(id)))
  } catch (e) {
    console.warn('deleteSessions failed:', e)
    showMessage(`删除失败：${e.message}`, 'error')
    return
  }
  showMessage(`已删除 ${ids.length} 个会话`)
  if (ids.includes(sessionId.value)) resetToEmpty()
  refreshSessions()
}

/** 空会话发出第一条消息时创建会话并同步地址栏。 */
async function ensureSession() {
  if (sessionId.value) return sessionId.value
  const session = await api.createSession('')
  sessionId.value = session.id
  sessions.value.unshift(session)
  navigateTo(session.uuid)
  // 与后端对齐（标题为空、按活跃排序）
  refreshSessions()
  return session.id
}

async function onSend(text) {
  if (sending.value) return
  let id
  try {
    id = await ensureSession()
  } catch (e) {
    console.warn('createSession failed:', e)
    return
  }
  const time = hhmm()

  // 追加用户消息
  messageList.value.push({ id: `u-${Date.now()}`, role: 'user', time, content: text })
  scrollToBottom()

  // 创建助手占位消息，随 SSE 事件增量更新
  const assistant = reactive({
    id: `a-${Date.now()}`,
    role: 'assistant',
    model: 'deepseek-v4-flash',
    time,
    content: '',
    reasoning: null,
    tools: null,
    stats: null,
    deliverables: null,
    streaming: true,
  })
  messageList.value.push(assistant)
  sending.value = true

  try {
    await streamChat(id, text, {
      reasoning_start: (d) => {
        assistant.reasoning = { summary: d.summary, steps: [] }
      },
      reasoning_step: (d) => {
        assistant.reasoning.steps.push({ title: d.title, detail: d.detail })
      },
      reasoning_end: () => {},
      tool: (d) => {
        assistant.tools = [...(assistant.tools || []), d]
      },
      message_delta: (d) => {
        assistant.content += d.text
      },
      stats: (d) => {
        assistant.stats = d
      },
      done: () => {
        assistant.streaming = false
        // 流结束后刷新：会话标题（首条消息自动命名）/ 列表顺序 + 上下文占用
        refreshSessions()
        composerEl.value?.refreshContext()
      },
      error: (d) => {
        assistant.streaming = false
        assistant.content += `\n\n> 出错了：${d.message}`
        composerEl.value?.refreshContext()
      },
    })
  } catch (e) {
    assistant.streaming = false
    assistant.content += `\n\n> 发送失败：${e.message}`
    composerEl.value?.refreshContext()
  } finally {
    sending.value = false
  }
}

// 浏览器前进 / 后退时同步路由
function onPopState() {
  const uuid = uuidFromUrl()
  if (!uuid) {
    resetToEmpty()
    return
  }
  const hit = sessions.value.find((s) => s.uuid === uuid)
  if (hit) openSession(hit)
}

onMounted(() => {
  init()
  window.addEventListener('popstate', onPopState)
})

onBeforeUnmount(() => {
  window.removeEventListener('popstate', onPopState)
})
</script>

<template>
  <div class="app">
    <Sidebar
      :active-session-id="sessionId"
      :sessions="sessions"
      @select="onSelectSession"
      @new-session="onNewSession"
      @delete="onDeleteSession"
      @delete-many="onDeleteSessions"
    />
    <main class="main">
      <ChatHeader :title="currentSession?.title || '新会话'" />
      <div ref="listEl" class="message-list">
        <div class="message-column">
          <div v-if="loading" class="loading-hint">加载中…</div>
          <MessageItem v-for="m in messageList" :key="m.id" :message="m" />
        </div>
      </div>
      <Composer ref="composerEl" :sending="sending" :session-id="sessionId" @send="onSend" />
    </main>
    <FeedbackHost />
  </div>
</template>

<style scoped>
.app {
  display: flex;
  height: 100vh;
  overflow: hidden;
}

.main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  background: var(--dsw-bg-base);
}

.message-list {
  flex: 1;
  overflow-y: auto;
  overflow-x: hidden;
}

.message-column {
  max-width: 760px;
  margin: 0 auto;
  padding: 8px 24px 20px;
}

.loading-hint {
  padding: 40px 0;
  text-align: center;
  font-size: 13px;
  color: var(--dsw-text-3);
}
</style>
