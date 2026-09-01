<script setup>
import { ref, computed, nextTick, onMounted, watch } from 'vue'
import Sidebar from './components/Sidebar.vue'
import ChatHeader from './components/ChatHeader.vue'
import MessageItem from './components/MessageItem.vue'
import Composer from './components/Composer.vue'
import { api, streamChat } from './api/index.js'

const listEl = ref(null)
const sessionId = ref(null)
const sessions = ref([])
const messageList = ref([])
const loading = ref(false)
const sending = ref(false)

const currentSession = computed(
  () => sessions.value.find((s) => s.id === sessionId.value) || null
)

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

async function init() {
  const { items } = await api.getSessions()
  sessions.value = items
  const active = items.find((s) => s.active) || items[0]
  if (active) {
    sessionId.value = active.id
    await loadMessages(active.id)
  }
}

function onSelectSession(id) {
  if (id === sessionId.value) return
  sessionId.value = id
  loadMessages(id)
}

async function onNewSession() {
  const session = await api.createSession('新会话')
  sessions.value.unshift(session)
  sessionId.value = session.id
  messageList.value = []
  scrollToBottom('auto')
}

async function onSend(text) {
  if (!sessionId.value || sending.value) return
  const time = hhmm()

  // 追加用户消息
  messageList.value.push({ id: `u-${Date.now()}`, role: 'user', time, content: text })
  scrollToBottom()

  // 创建助手占位消息，随 SSE 事件增量更新
  const assistant = ref({
    id: `a-${Date.now()}`,
    role: 'assistant',
    model: 'deepseek-v4.1',
    time,
    content: '',
    reasoning: null,
    tools: null,
    stats: null,
    deliverables: null,
    streaming: true,
  })
  messageList.value.push(assistant.value)
  sending.value = true

  try {
    await streamChat(sessionId.value, text, {
      reasoning_start: (d) => {
        assistant.value.reasoning = { summary: d.summary, steps: [] }
      },
      reasoning_step: (d) => {
        assistant.value.reasoning.steps.push({ title: d.title, detail: d.detail })
      },
      reasoning_end: () => {},
      tool: (d) => {
        assistant.value.tools = [...(assistant.value.tools || []), d]
      },
      message_delta: (d) => {
        assistant.value.content += d.text
      },
      stats: (d) => {
        assistant.value.stats = d
      },
      done: () => {
        assistant.value.streaming = false
      },
      error: (d) => {
        assistant.value.streaming = false
        assistant.value.content += `\n\n> 出错了：${d.message}`
      },
    })
  } catch (e) {
    assistant.value.streaming = false
    assistant.value.content += `\n\n> 发送失败：${e.message}`
  } finally {
    sending.value = false
  }
}

onMounted(init)
</script>

<template>
  <div class="app">
    <Sidebar :active-session-id="sessionId" @select="onSelectSession" @new-session="onNewSession" />
    <main class="main">
      <ChatHeader :title="currentSession?.title || '新会话'" />
      <div ref="listEl" class="message-list">
        <div class="message-column">
          <div v-if="loading" class="loading-hint">加载中…</div>
          <MessageItem v-for="m in messageList" :key="m.id" :message="m" />
        </div>
      </div>
      <Composer :sending="sending" :session-id="sessionId" @send="onSend" />
    </main>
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
