<script setup>
import { ref, reactive, computed, watch, nextTick, onMounted, onBeforeUnmount } from 'vue'
import Sidebar from './components/Sidebar.vue'
import ChatHeader from './components/ChatHeader.vue'
import MessageItem from './components/MessageItem.vue'
import Composer from './components/Composer.vue'
import DirectoryPicker from './components/DirectoryPicker.vue'
import FeedbackHost from './components/FeedbackHost.vue'
import AppIcon from './components/AppIcon.vue'
import { api, streamChat } from './api/index.js'
import { showMessage } from './utils/message.js'

const listEl = ref(null)
const composerEl = ref(null)
const sessionId = ref(null) // 当前会话 id；未创建会话（空会话草稿）时为 null
const sessions = ref([])
const workspaces = ref([])
const messageList = ref([])
const loading = ref(false)
const sending = ref(false)
const pickerOpen = ref(false) // 文件夹选择器（新会话选择工作区用）
const pendingPath = ref('') // 已选但尚未绑定到会话的文件夹路径

const currentSession = computed(() => sessions.value.find((s) => s.id === sessionId.value) || null)
// 生效的工作区：仅当会话绑定了带根目录路径的工作区（无路径的旧工作区视为未绑定）
const currentWorkspace = computed(() => {
  const wsId = currentSession.value?.workspaceId
  if (wsId == null) return null
  const ws = workspaces.value.find((w) => w.id === wsId)
  return ws && ws.path ? ws : null
})
// 当前上下文是否缺少工作区文件夹（此时聊天框切换为“选择文件夹”）
const folderPath = computed(() => currentWorkspace.value?.path || pendingPath.value || '')
const needsFolder = computed(() => !folderPath.value)
// 仅“已选未绑定”时可更换文件夹；绑定后工作区随会话固定、不可再改
const folderChangeable = computed(() => !currentWorkspace.value && !!pendingPath.value)

const headerTitle = computed(() => {
  if (currentSession.value) return currentSession.value.title || '新会话'
  const parts = folderPath.value.split(/[\\/]/).filter(Boolean)
  return parts.length ? parts[parts.length - 1] : '新会话'
})

// ---------- 地址栏路由：/ 空会话（草稿），/session/:uuid 指定会话 ----------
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

/** 打开指定会话并同步地址栏；深链会话不在本地列表时补插，保证分组与标题一致。 */
async function openSession(session) {
  sessionId.value = session.id
  pendingPath.value = ''
  if (!sessions.value.some((s) => s.id === session.id)) {
    sessions.value.unshift(session)
  }
  navigateTo(session.uuid)
  await loadMessages(session.id)
}

/** 回到空会话（新会话草稿）：仅清空本地状态并跳转 /，不创建后端记录。 */
function resetToEmpty() {
  sessionId.value = null
  pendingPath.value = ''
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

async function refreshWorkspaces() {
  try {
    const { items } = await api.getWorkspaces()
    workspaces.value = items
  } catch (e) {
    console.warn('getWorkspaces failed:', e)
  }
}

async function init() {
  await Promise.all([refreshSessions(), refreshWorkspaces()])

  const uuid = uuidFromUrl()
  if (!uuid) {
    // 首页（无 uuid）：默认加载最近活跃的会话（列表按更新时间倒序，首个即最近）；
    // 仅在无任何历史会话时才停留在空会话草稿
    const latest = sessions.value[0]
    if (latest) {
      await openSession(latest)
      return
    }
    return // 无历史会话：保持空会话（新会话草稿，等待选文件夹）
  }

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

// 新建会话：进入空会话草稿；真正创建发生在用户选好文件夹发出首条消息时
function onNewSession() {
  resetToEmpty()
}

/** 在某工作区下快捷新建会话：复用该工作区已绑定的目录直接创建并打开，无需再次选择文件夹。 */
async function onNewWorkspaceSession(ws) {
  if (!ws?.path) {
    showMessage('该工作区未绑定目录，无法直接新建会话', 'error')
    return
  }
  let session
  try {
    session = await api.createSession(ws.path)
  } catch (e) {
    console.warn('createSession in workspace failed:', e)
    showMessage(`新建会话失败：${e.message}`, 'error')
    return
  }
  await openSession(session)
  await Promise.all([refreshSessions(), refreshWorkspaces()])
}

// 打开文件夹选择器（Composer / 空会话引导均触发此事件）
function onOpenPicker() {
  pickerOpen.value = true
}

/** 文件夹选择完成：仅暂存路径，待发首条消息时随会话创建/绑定。 */
function onFolderPick(path) {
  pendingPath.value = path
  pickerOpen.value = false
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
  await refreshSessions()
  await refreshWorkspaces() // 工作区随会话清理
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
  await refreshSessions()
  await refreshWorkspaces() // 工作区随会话清理
}

/**
 * 确保当前上下文已有可对话的会话与工作区，返回 session id。
 *
 * <ul>
 *   <li>空会话草稿：用已选文件夹创建会话（后端按路径复用/自动创建工作区）；
 *   <li>已存在但未绑定文件夹的会话（旧数据）：先补绑文件夹；
 *   <li>已绑定的会话：直接返回。
 * </ul>
 */
async function ensureSession() {
  if (sessionId.value) {
    if (!currentWorkspace.value && pendingPath.value) {
      await api.bindSessionWorkspace(sessionId.value, pendingPath.value)
      pendingPath.value = ''
      await Promise.all([refreshSessions(), refreshWorkspaces()])
    }
    return sessionId.value
  }
  if (!pendingPath.value) throw new Error('请先选择工作区文件夹')
  const session = await api.createSession(pendingPath.value)
  sessionId.value = session.id
  sessions.value.unshift(session)
  pendingPath.value = ''
  navigateTo(session.uuid)
  await Promise.all([refreshSessions(), refreshWorkspaces()])
  return session.id
}

async function onSend(text) {
  if (sending.value) return
  let id
  try {
    id = await ensureSession()
  } catch (e) {
    console.warn('ensureSession failed:', e)
    showMessage(e.message, 'error')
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
        // 同一工具会先收到 running 再收到 done，按 id 合并更新
        const list = assistant.tools || []
        const i = list.findIndex((t) => t.id === d.id)
        if (i >= 0) list.splice(i, 1, { ...list[i], ...d })
        else list.push(d)
        assistant.tools = [...list]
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
      :workspaces="workspaces"
      @select="onSelectSession"
      @new-session="onNewSession"
      @new-workspace-session="onNewWorkspaceSession"
      @delete="onDeleteSession"
      @delete-many="onDeleteSessions"
    />
    <main class="main">
      <ChatHeader :title="headerTitle" />
      <div ref="listEl" class="message-list">
        <div class="message-column">
          <div v-if="loading" class="loading-hint">加载中…</div>

          <!-- 空会话引导：新会话需先选择文件夹作为工作区 -->
          <div v-else-if="!messageList.length && needsFolder" class="ws-welcome">
            <div class="ws-welcome-icon">
              <AppIcon name="folder" :size="34" />
            </div>
            <p class="ws-welcome-title">选择文件夹，开启新会话</p>
            <p class="ws-welcome-desc">
              工作区由会话承载：选择后绑定到该会话；删除会话后，若没有其他会话使用同一文件夹，工作区会被自动清理。
            </p>
            <button class="ws-welcome-btn" @click="onOpenPicker">选择文件夹…</button>
          </div>

          <!-- 空会话引导：已在工作区下新建的空会话，直接开始输入即可 -->
          <div v-else-if="!messageList.length" class="ws-welcome">
            <div class="ws-welcome-icon">
              <AppIcon name="folder" :size="34" />
            </div>
            <p class="ws-welcome-title">新会话已就绪</p>
            <p class="ws-welcome-desc">
              已绑定工作区「{{ currentWorkspace?.name }}」，直接输入指令开始对话。
            </p>
          </div>

          <template v-else>
            <MessageItem v-for="m in messageList" :key="m.id" :message="m" />
          </template>
        </div>
      </div>
      <Composer
        ref="composerEl"
        :sending="sending"
        :session-id="sessionId"
        :needs-folder="needsFolder"
        :folder-path="folderPath"
        :folder-changeable="folderChangeable"
        @send="onSend"
        @pick-folder="onOpenPicker"
      />
    </main>
    <DirectoryPicker v-model="pickerOpen" @select="onFolderPick" />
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

/* 空会话引导 */
.ws-welcome {
  padding: 96px 24px 40px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
}

.ws-welcome-icon {
  width: 72px;
  height: 72px;
  border-radius: 22px;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--dsw-accent-softer);
  color: var(--dsw-accent-hover);
  margin-bottom: 10px;
}

.ws-welcome-title {
  font-size: 17px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.ws-welcome-desc {
  max-width: 420px;
  font-size: 12.5px;
  line-height: 1.7;
  color: var(--dsw-text-3);
  margin-bottom: 8px;
}

.ws-welcome-btn {
  padding: 8px 20px;
  border-radius: 10px;
  background: var(--dsw-accent);
  color: #fff;
  font-size: 13.5px;
  transition: all 0.15s;
}

.ws-welcome-btn:hover {
  background: var(--dsw-accent-hover);
  box-shadow: 0 2px 12px rgba(77, 107, 254, 0.4);
}
</style>
