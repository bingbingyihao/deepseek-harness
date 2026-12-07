<script setup>
// Agent 对话页（独立整页入口，/agent/:id?）。
//
// 设计约束（来自需求）：
//   1. 不复用管理模式的 App.vue——那边有工作区选择、项目群、设置弹窗、回收站、
//      文件编辑器、版本快照……全部塞进来会又变成一团两千多行。本页面只保留
//      「新建对话 / 选模型 / 搜索 / 主题 / 清空记录」。
//   2. 左侧栏简化：Agent 列表 + 当前 Agent 的会话列表 + 底部用户菜单。
//   3. 对话输入区简化：只有发送与停止，没有「切换目录」「@引用文件」「压缩上下文」。
//   4. 不影响老功能：老页面完全感知不到本页面的存在（两边会话列表互相看不见，
//      物理边界是 chat_session.agent_id）。
//
// 复用的只有纯展示组件（MessageItem）与纯工具（markdown / theme / message），
// 不搬老页面的状态机：那些逻辑与工作区、群聊、版本快照深度耦合。
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import LoginPage from '../components/LoginPage.vue'
import FeedbackHost from '../components/FeedbackHost.vue'
import MessageItem from '../components/MessageItem.vue'
import AppIcon from '../components/AppIcon.vue'
import AgentSidebar from './AgentSidebar.vue'
import { agentChatApi, streamAgentChat } from './api.js'
import { fetchMe, isLoggedIn, logout } from '../utils/auth.js'
import { getTheme, setTheme } from '../utils/theme.js'
import { showMessage } from '../utils/message.js'

// ---------- 登录态 ----------
// 与管理模式共用同一套令牌与 /auth/me 校验，但状态机刻意简单：
// 这里没有「服务暂不可用」的精细分支，只有「能进」和「要登录」两种。
const authChecking = ref(true)
const needLogin = ref(false)
const currentUser = ref(null)
const isAdmin = ref(false)

// ---------- 数据 ----------
const agents = ref([]) // 我能对话的 Agent 卡片
const activeAgentId = ref(null)
const options = ref(null) // 当前 Agent 的 { defaultModel, permissionCeiling, models, currentModel }
const sessions = ref([]) // 当前 Agent 下我的会话
const activeSessionId = ref(null)
const messages = ref([])
const readOnly = ref(false)
const loading = ref(false)

// ---------- 输入与生成 ----------
const composerText = ref('')
const sending = ref(false)
const selectedModel = ref('')
let streamAbort = null // AbortController：停止 / 切会话时中断流

// ---------- 界面状态 ----------
const sidebarOpen = ref(false) // 移动端抽屉
const searchOpen = ref(false)
const searchText = ref('')
const theme = ref(getTheme())
const scrollerEl = ref(null)

const activeAgent = computed(() => agents.value.find((a) => a.id === activeAgentId.value) || null)

/**
 * 会话内搜索的命中列表：只在已加载的消息里找。
 *
 * <p>刻意<b>不</b>做服务端全文检索：Agent 会话通常只有几十条，前端过滤足够快；
 * 而加一个后端搜索接口意味着要维护索引、分页、高亮三件事，与本页面「简化」的定位不符。
 */
const searchHits = computed(() => {
  const q = searchText.value.trim().toLowerCase()
  if (!q) return []
  const hits = []
  messages.value.forEach((m) => {
    const text = String(m.content || '')
    if (!text) return
    const idx = text.toLowerCase().indexOf(q)
    if (idx < 0) return
    const start = Math.max(0, idx - 30)
    const snippet = text.slice(start, Math.min(text.length, idx + q.length + 60))
    hits.push({ id: m.id, role: m.role, snippet: (start > 0 ? '…' : '') + snippet })
  })
  return hits
})

/** 从地址栏读 agentId：支持 /agent/12 这种直达链接（发布通知里可以直接给一条链接）。 */
function agentIdFromPath() {
  const m = window.location.pathname.match(/^\/agent\/(\d+)/)
  return m ? Number(m[1]) : null
}

/** 把当前 Agent 写进地址栏，刷新后仍停在同一个 Agent 上。 */
function syncPath(agentId) {
  const target = agentId ? `/agent/${agentId}` : '/agent'
  if (window.location.pathname !== target) {
    window.history.replaceState(null, '', target)
  }
}

onMounted(async () => {
  if (!isLoggedIn()) {
    authChecking.value = false
    needLogin.value = true
    return
  }
  try {
    const data = await fetchMe()
    currentUser.value = data.user
    isAdmin.value = !!data.isAdmin
    authChecking.value = false
    await loadAgents()
  } catch (e) {
    authChecking.value = false
    if (e.status === 401 || e.status === 403) {
      needLogin.value = true
    } else {
      showMessage(e.message || '加载失败', 'error')
    }
  }
})

onBeforeUnmount(() => {
  // 离开页面时中断在途的流：否则后端会继续跑到结束，白白消耗 token
  if (streamAbort) {
    try {
      streamAbort.abort()
    } catch {
      /* 已结束 */
    }
  }
})

async function onLoginSuccess(data) {
  currentUser.value = data.user
  isAdmin.value = !!data.isAdmin
  needLogin.value = false
  await loadAgents()
}

async function onLogout() {
  await logout()
  currentUser.value = null
  needLogin.value = true
  agents.value = []
  sessions.value = []
  messages.value = []
  activeAgentId.value = null
  activeSessionId.value = null
}

// ---------- Agent 与 会话 ----------

async function loadAgents() {
  try {
    const res = await agentChatApi.listAgents()
    agents.value = res?.items || []
    if (!agents.value.length) return
    // 优先用地址栏指定的 Agent（分享链接能直达）；否则选第一个
    const fromPath = agentIdFromPath()
    const exists = fromPath && agents.value.some((a) => a.id === fromPath)
    await selectAgent(exists ? fromPath : agents.value[0].id)
  } catch (e) {
    showMessage(e.message || '加载 Agent 列表失败', 'error')
  }
}

async function selectAgent(agentId) {
  if (!agentId) return
  stopStream()
  activeAgentId.value = agentId
  activeSessionId.value = null
  messages.value = []
  readOnly.value = false
  syncPath(agentId)
  sidebarOpen.value = false
  loading.value = true
  try {
    const opts = await agentChatApi.getOptions(agentId)
    options.value = opts
    // 默认模型：Agent 指定的优先，其次跟随使用者当前提供商
    selectedModel.value = opts?.defaultModel || opts?.currentModel || ''
    await loadSessions()
  } catch (e) {
    showMessage(e.message || '加载失败', 'error')
  } finally {
    loading.value = false
  }
}

async function loadSessions() {
  if (!activeAgentId.value) return
  try {
    const res = await agentChatApi.listSessions(activeAgentId.value)
    sessions.value = res?.items || []
  } catch (e) {
    showMessage(e.message || '加载会话列表失败', 'error')
  }
}

/** 新建对话：服务端会自动在 Agent 目录下开一个独立子目录，前端不需要选路径。 */
async function onNewSession() {
  if (!activeAgentId.value || sending.value) return
  stopStream()
  try {
    const view = await agentChatApi.createSession(activeAgentId.value)
    const session = view?.session || view
    await loadSessions()
    if (session?.id) {
      activeSessionId.value = session.id
      messages.value = []
      readOnly.value = !!view?.readOnly
      composerText.value = ''
      sidebarOpen.value = false
    }
  } catch (e) {
    showMessage(e.message || '新建对话失败', 'error')
  }
}

async function openSession(sessionId) {
  if (!activeAgentId.value || !sessionId) return
  stopStream()
  activeSessionId.value = sessionId
  sidebarOpen.value = false
  loading.value = true
  try {
    const data = await agentChatApi.getSession(activeAgentId.value, sessionId)
    messages.value = data.messages || []
    readOnly.value = !!data.readOnly
    composerText.value = ''
    await scrollToBottom()
  } catch (e) {
    showMessage(e.message || '打开对话失败', 'error')
  } finally {
    loading.value = false
  }
}

async function onDeleteSession(sessionId) {
  if (!activeAgentId.value || !sessionId) return
  try {
    await agentChatApi.deleteSession(activeAgentId.value, sessionId)
    sessions.value = sessions.value.filter((s) => s.id !== sessionId)
    if (activeSessionId.value === sessionId) {
      activeSessionId.value = null
      messages.value = []
      readOnly.value = false
    }
    showMessage('已删除该对话')
  } catch (e) {
    showMessage(e.message || '删除失败', 'error')
  }
}

/** 清空当前会话的记录（保留会话本身，还能继续聊）。 */
async function onClearMessages() {
  if (!activeAgentId.value || !activeSessionId.value || sending.value) return
  try {
    await agentChatApi.clearMessages(activeAgentId.value, activeSessionId.value)
    messages.value = []
    searchOpen.value = false
    showMessage('已清空本次会话记录')
  } catch (e) {
    showMessage(e.message || '清空失败', 'error')
  }
}

// ---------- 发送与流式接收 ----------

async function onSend() {
  const text = composerText.value.trim()
  if (!text || sending.value || readOnly.value) return
  if (!activeAgentId.value) {
    showMessage('请先选择一个 Agent', 'error')
    return
  }
  // 没有会话时先建一个：让「直接开始打字」也能用（不必先点新建）
  if (!activeSessionId.value) {
    await onNewSession()
    if (!activeSessionId.value) return
  }

  const sessionId = activeSessionId.value
  const agentId = activeAgentId.value
  composerText.value = ''
  sending.value = true

  // 用户消息立即上屏（后端也会落库，返回历史时以服务端为准）
  const time = nowTime()
  messages.value.push({ id: `u-${Date.now()}`, role: 'user', time, content: text })

  // 助手占位消息：随 SSE 事件增量更新
  const assistant = {
    id: `a-${Date.now()}`,
    role: 'assistant',
    time,
    content: '',
    reasoning: null,
    tools: null,
    streaming: true,
    stopped: false,
  }
  messages.value.push(assistant)
  await scrollToBottom()

  const ac = new AbortController()
  streamAbort = ac
  try {
    await streamAgentChat(
      agentId,
      sessionId,
      text,
      {
        reasoning_start: (d) => {
          assistant.reasoning = { summary: d?.summary || '' }
        },
        reasoning_step: (d) => {
          if (!assistant.reasoning) assistant.reasoning = { summary: '' }
          assistant.reasoning.detail = (assistant.reasoning.detail || '') + (d?.detail || '')
        },
        reasoning_end: () => {},
        tool: (d) => {
          // 同一工具会先 running 再 done，按 id 合并，避免出现两张卡片
          if (!assistant.tools) assistant.tools = []
          const idx = assistant.tools.findIndex((t) => t.id === d?.id)
          if (idx >= 0) assistant.tools[idx] = { ...assistant.tools[idx], ...d }
          else assistant.tools.push({ ...d })
        },
        message_delta: (d) => {
          assistant.content += d?.text || ''
        },
        notice: (d) => {
          if (d?.message) assistant.content += `\n\n> ${d.message}`
        },
        done: () => {
          assistant.streaming = false
        },
        stopped: () => {
          assistant.streaming = false
          assistant.stopped = true
        },
        error: (d) => {
          assistant.streaming = false
          if (!assistant.stopped) {
            assistant.content += `\n\n> 出错了：${d?.message || '未知错误'}`
          }
        },
      },
      { model: selectedModel.value, signal: ac.signal }
    )
    // 结束后拉一次列表：后端可能已按首条消息自动命名
    await loadSessions()
  } catch (e) {
    assistant.streaming = false
    // 用户主动停止会抛 AbortError，不该显示成错误
    if (e.name !== 'AbortError') {
      assistant.content += `\n\n> 出错了：${e.message}`
      showMessage(e.message || '发送失败', 'error')
    }
  } finally {
    if (streamAbort === ac) streamAbort = null
    sending.value = false
    await scrollToBottom()
  }
}

async function onStop() {
  if (!activeAgentId.value || !activeSessionId.value) return
  stopStream()
  try {
    await agentChatApi.stop(activeAgentId.value, activeSessionId.value)
  } catch {
    /* 停止失败不影响本地已中断的事实 */
  }
}

/** 中断在途的流并把状态复位（切会话 / 离开页面 / 点停止都走这里）。 */
function stopStream() {
  if (streamAbort) {
    try {
      streamAbort.abort()
    } catch {
      /* 已结束 */
    }
    streamAbort = null
  }
  sending.value = false
}

// ---------- 展示辅助 ----------

function toggleTheme() {
  theme.value = theme.value === 'dark' ? 'light' : 'dark'
  setTheme(theme.value)
}

/** 当前时间，格式与后端一致（HH:mm 用于气泡右下角）。 */
function nowTime() {
  const d = new Date()
  const p = (x) => String(x).padStart(2, '0')
  return `${p(d.getHours())}:${p(d.getMinutes())}`
}

async function scrollToBottom() {
  await Promise.resolve()
  const el = scrollerEl.value
  if (el) el.scrollTop = el.scrollHeight
}

/** 点击搜索命中项：滚动到那条消息（用 id 定位，不依赖列表下标）。 */
function jumpToHit(hit) {
  if (!hit?.id) return
  const el = scrollerEl.value?.querySelector(`[data-mid="${hit.id}"]`)
  if (el) el.scrollIntoView({ behavior: 'smooth', block: 'center' })
}

// 搜索面板关闭时清空关键字，避免下次打开还残留上一次的命中
watch(searchOpen, (open) => {
  if (!open) searchText.value = ''
})
</script>
<template>
  <div v-if="authChecking" class="agent-boot">加载中…</div>

  <LoginPage v-else-if="needLogin" @success="onLoginSuccess" />

  <div v-else class="agent-app">
    <AgentSidebar
      :agents="agents"
      :active-agent-id="activeAgentId"
      :sessions="sessions"
      :active-session-id="activeSessionId"
      :user="currentUser"
      :theme="theme"
      :is-admin="isAdmin"
      :open="sidebarOpen"
      @select-agent="selectAgent"
      @select-session="openSession"
      @new-session="onNewSession"
      @delete-session="onDeleteSession"
      @toggle-theme="toggleTheme"
      @close-nav="sidebarOpen = false"
      @logout="onLogout"
    />

    <main class="agent-main">
      <header class="agent-header">
        <button class="agent-icon-btn" title="打开菜单" @click="sidebarOpen = true">
          <AppIcon name="menu" :size="20" />
        </button>
        <div class="agent-title">
          <span class="agent-avatar">{{ activeAgent?.avatar || '🤖' }}</span>
          <div class="agent-title-text">
            <strong>{{ activeAgent?.name || 'Agent' }}</strong>
            <small v-if="readOnly" class="agent-readonly">已停止服务 · 只读</small>
          </div>
        </div>
        <div class="agent-header-actions">
          <label v-if="options?.models?.length" class="agent-model">
            <select v-model="selectedModel" :disabled="sending">
              <option v-for="m in options.models" :key="m" :value="m">{{ m }}</option>
            </select>
          </label>
          <button
            class="agent-icon-btn"
            :class="{ active: searchOpen }"
            title="搜索对话内容"
            :disabled="!messages.length"
            @click="searchOpen = !searchOpen"
          >
            <AppIcon name="search" :size="18" />
          </button>
          <button
            class="agent-icon-btn"
            title="清空会话记录"
            :disabled="!activeSessionId || !messages.length || sending"
            @click="onClearMessages"
          >
            <AppIcon name="trash" :size="18" />
          </button>
        </div>
      </header>

      <div v-if="searchOpen" class="agent-search">
        <input v-model="searchText" type="search" placeholder="在本对话中搜索…" autofocus />
        <div v-if="searchText.trim()" class="agent-search-hits">
          <p v-if="!searchHits.length" class="agent-search-empty">没有匹配内容</p>
          <button
            v-for="hit in searchHits"
            :key="hit.id"
            class="agent-search-hit"
            @click="jumpToHit(hit)"
          >
            <span class="agent-search-role">{{ hit.role === 'user' ? '我' : 'AI' }}</span>
            <span class="agent-search-text">{{ hit.snippet }}</span>
          </button>
        </div>
      </div>

      <div ref="scrollerEl" class="agent-scroll">
        <div v-if="loading" class="agent-hint">加载中…</div>

        <div v-else-if="!activeAgentId" class="agent-empty">
          <p>还没有可用的 Agent。</p>
          <p class="agent-empty-desc">
            你可以把自己的会话转成 Agent（在会话页右上角），或等管理员发布一个给你。
          </p>
        </div>

        <div v-else-if="!messages.length" class="agent-empty">
          <div class="agent-empty-avatar">{{ activeAgent?.avatar || '🤖' }}</div>
          <p class="agent-empty-title">{{ activeAgent?.name }}</p>
          <p class="agent-empty-desc">{{ activeAgent?.description || '有什么可以帮你？' }}</p>
        </div>

        <div v-else class="agent-messages">
          <div v-for="(m, i) in messages" :key="m.id" :data-mid="m.id">
            <MessageItem
              :message="m"
              :show-head="i === 0 || messages[i - 1]?.role !== 'assistant'"
            />
          </div>
        </div>
      </div>

      <footer class="agent-composer">
        <textarea
          v-model="composerText"
          class="agent-input"
          rows="1"
          :placeholder="
            readOnly
              ? '该 Agent 已停止服务，只能查看历史对话'
              : '输入消息，Enter 发送，Shift+Enter 换行'
          "
          :disabled="readOnly"
          @keydown.enter.exact.prevent="onSend"
        />
        <button v-if="sending" class="agent-send stop" @click="onStop">停止</button>
        <button
          v-else
          class="agent-send"
          :disabled="readOnly || !composerText.trim()"
          @click="onSend"
        >
          发送
        </button>
      </footer>
    </main>

    <div v-if="sidebarOpen" class="agent-nav-mask" @click="sidebarOpen = false"></div>
  </div>

  <FeedbackHost />
</template>

<style scoped>
/* 布局：左侧栏 + 主区。配色全部取 styles/theme.css 的变量，与老页面同一套观感。 */
.agent-boot {
  display: flex;
  align-items: center;
  justify-content: center;
  height: 100vh;
  color: var(--text-muted, #9aa4b2);
}

.agent-app {
  display: flex;
  height: 100vh;
  overflow: hidden;
  background: var(--bg, #14161a);
  color: var(--text, #e6e6e6);
}

.agent-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
}

.agent-header {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 14px;
  border-bottom: 1px solid var(--border, #2a2e35);
  flex-shrink: 0;
}

.agent-title {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  flex: 1;
}

.agent-avatar {
  font-size: 20px;
  line-height: 1;
}

.agent-title-text {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.agent-title-text strong {
  font-size: 14px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.agent-readonly {
  font-size: 11px;
  color: var(--warn, #d99a2b);
}

.agent-header-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.agent-model select {
  background: var(--panel, #1b1e24);
  color: inherit;
  border: 1px solid var(--border, #2a2e35);
  border-radius: 8px;
  padding: 5px 8px;
  font-size: 12px;
  max-width: 180px;
}

.agent-icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  background: transparent;
  border: 0;
  border-radius: 7px;
  color: var(--text-muted, #9aa4b2);
  cursor: pointer;
}

.agent-icon-btn:hover:not(:disabled) {
  background: var(--hover, rgba(255, 255, 255, 0.07));
  color: var(--text, #e6e6e6);
}

.agent-icon-btn.active {
  background: var(--active, rgba(99, 102, 241, 0.16));
  color: var(--accent, #6366f1);
}

.agent-icon-btn:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}

/* 搜索面板 */
.agent-search {
  padding: 8px 14px;
  border-bottom: 1px solid var(--border, #2a2e35);
  flex-shrink: 0;
}

.agent-search input {
  width: 100%;
  padding: 7px 10px;
  background: var(--panel, #1b1e24);
  border: 1px solid var(--border, #2a2e35);
  border-radius: 8px;
  color: inherit;
  font-size: 13px;
}

.agent-search-hits {
  max-height: 200px;
  overflow-y: auto;
  margin-top: 6px;
}

.agent-search-hit {
  display: flex;
  gap: 8px;
  width: 100%;
  padding: 6px 4px;
  background: transparent;
  border: 0;
  border-radius: 6px;
  color: inherit;
  text-align: left;
  font-size: 12px;
  cursor: pointer;
}

.agent-search-hit:hover {
  background: var(--hover, rgba(255, 255, 255, 0.06));
}

.agent-search-role {
  color: var(--accent, #6366f1);
  flex-shrink: 0;
}

.agent-search-text {
  color: var(--text-muted, #9aa4b2);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.agent-search-empty {
  margin: 6px 4px;
  font-size: 12px;
  color: var(--text-muted, #9aa4b2);
}

/* 消息区 */
.agent-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 16px 0;
}

.agent-hint {
  text-align: center;
  color: var(--text-muted, #9aa4b2);
  font-size: 13px;
  padding: 20px;
}

.agent-messages {
  max-width: 860px;
  margin: 0 auto;
  padding: 0 16px;
}

/* 空状态：居中展示 Agent 卡片信息，让用户知道自己在跟谁说话 */
.agent-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  height: 100%;
  min-height: 320px;
  padding: 20px;
  text-align: center;
}

.agent-empty-avatar {
  font-size: 44px;
  line-height: 1;
}

.agent-empty-title {
  margin: 0;
  font-size: 17px;
  font-weight: 600;
}

.agent-empty-desc {
  margin: 0;
  max-width: 460px;
  font-size: 13px;
  color: var(--text-muted, #9aa4b2);
  line-height: 1.6;
}

/* 输入区：只有一个 textarea 与发送/停止，刻意不放任何其它入口 */
.agent-composer {
  display: flex;
  align-items: flex-end;
  gap: 8px;
  max-width: 860px;
  width: 100%;
  margin: 0 auto;
  padding: 10px 16px 16px;
  flex-shrink: 0;
}

.agent-input {
  flex: 1;
  min-height: 44px;
  max-height: 200px;
  resize: vertical;
  padding: 11px 12px;
  background: var(--panel, #1b1e24);
  border: 1px solid var(--border, #2a2e35);
  border-radius: 10px;
  color: inherit;
  font-size: 13.5px;
  font-family: inherit;
  line-height: 1.5;
}

.agent-input:focus {
  outline: none;
  border-color: var(--accent, #6366f1);
}

.agent-input:disabled {
  opacity: 0.6;
}

.agent-send {
  height: 44px;
  padding: 0 18px;
  background: var(--accent, #6366f1);
  border: 0;
  border-radius: 10px;
  color: #fff;
  font-size: 13.5px;
  cursor: pointer;
  flex-shrink: 0;
}

.agent-send:hover:not(:disabled) {
  filter: brightness(1.08);
}

.agent-send:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.agent-send.stop {
  background: var(--danger, #e5534b);
}

/* 移动端遮罩 */
.agent-nav-mask {
  position: fixed;
  inset: 0;
  z-index: 30;
  background: rgba(0, 0, 0, 0.45);
}

@media (min-width: 769px) {
  /* 宽屏不需要抽屉遮罩；菜单按钮也只在窄屏出现 */
  .agent-nav-mask {
    display: none;
  }
}
</style>
