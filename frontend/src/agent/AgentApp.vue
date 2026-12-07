<script setup>
// Agent 对话页（独立整页入口，/agent）。
//
// 设计约束（来自需求）：
//   1. 不复用管理模式的页面与逻辑——那边有工作区选择、群聊、设置弹窗、回收站……
//      全部塞进来会又变成一团。这里只保留「新建对话 / 选模型 / 搜索 / 主题 / 清空」。
//   2. 左侧栏简化：Agent 列表 + 当前 Agent 的会话列表 + 底部用户菜单。
//   3. 对话输入区简化：只有发送与停止，没有「切换目录」「@引用文件」「压缩上下文」。
//   4. 不影响老功能：老页面完全感知不到本页面的存在（两边的会话列表互相看不见）。
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import LoginPage from '../components/LoginPage.vue'
import FeedbackHost from '../components/FeedbackHost.vue'
import MessageItem from '../components/MessageItem.vue'
import AppIcon from '../components/AppIcon.vue'
import AgentSidebar from './AgentSidebar.vue'
import { agentApi, streamAgentChat } from './api.js'
import { fetchMe, isLoggedIn, logout } from '../utils/auth.js'
import { getTheme, setTheme } from '../utils/theme.js'
import { showMessage } from '../utils/message.js'

// ---------- 登录态 ----------
// 与 App.vue 同一套令牌与 /auth/me 校验，但状态机刻意简单：
// 这里没有「服务暂不可用」的精细分支，只有「能进」和「要登录」两种。
const authChecking = ref(true)
const needLogin = ref(false)
const currentUser = ref(null)
const isAdmin = ref(false)

// ---------- 数据 ----------
const agents = ref([]) // 我能用的 Agent 卡片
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

const activeAgent = computed(() => agents.value.find((a) => a.id === activeAgentId.value) || null)

/**
 * 会话内搜索的命中列表：只在已加载的消息里找。
 *
 * <p>Agent 页刻意<b>不</b>做服务端全文检索：会话通常只有几十条，
 * 前端过滤足够快，而加一个后端搜索接口意味着要维护索引、分页、高亮三件事，
 * 与本页面「简化」的定位不符。命中项带消息 id，点击后滚动定位。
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
    // 截取命中处前后一小段，够看清上下文即可
    const start = Math.max(0, idx - 30)
    const snippet = text.slice(start, Math.min(text.length, idx + q.length + 60))
    hits.push({ id: m.id, role: m.role, snippet: (start > 0 ? '…' : '') + snippet })
  })
  return hits
})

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
    const res = await agentApi.listAgents()
    agents.value = res?.items || []
    if (!agents.value.length) return
    // 默认选中第一个，用户进来就有东西可看，不必先点一下
    if (!activeAgentId.value) {
      await selectAgent(agents.value[0].id)
    }
  } catch (e) {
    showMessage(e.message || '加载 Agent 列表失败', 'error')
  }
}

async function selectAgent(agentId) {
  if (agentId === activeAgentId.value && options.value) return
  stopStream()
  activeAgentId.value = agentId
  activeSessionId.value = null
  messages.value = []
  sessions.value = []
  options.value = null
  sidebarOpen.value = false
  try {
    options.value = await agentApi.getOptions(agentId)
    // 默认模型：Agent 配了就用它，否则用使用者当前的提供商
    selectedModel.value = options.value?.defaultModel || options.value?.currentModel || ''
    readOnly.value = !!(options.value?.agent && options.value?.agent.status === 'archived')
    const list = await agentApi.listSessions(agentId)
    sessions.value = (list?.items || []).map((it) => it.session)
    if (sessions.value.length) {
      await openSession(sessions.value[0].id)
    }
  } catch (e) {
    showMessage(e.message || '打开 Agent 失败', 'error')
  }
}

async function openSession(sessionId) {
  if (sessionId === activeSessionId.value) return
  stopStream()
  loading.value = true
  activeSessionId.value = sessionId
  sidebarOpen.value = false
  try {
    const data = await agentApi.getSession(activeAgentId.value, sessionId)
    messages.value = data?.messages || []
    readOnly.value = !!data?.readOnly
  } catch (e) {
    showMessage(e.message || '打开会话失败', 'error')
    messages.value = []
  } finally {
    loading.value = false
  }
}

async function onNewSession() {
  if (!activeAgentId.value) return
  stopStream()
  try {
    const view = await agentApi.createSession(activeAgentId.value)
    const s = view?.session
    if (!s) throw new Error('新建会话失败')
    // 后端已按顺序返回，前端插到最前面即可（不必再拉一次列表）
    sessions.value = [s, ...sessions.value]
    activeSessionId.value = s.id
    messages.value = []
    readOnly.value = !!(view && view.readOnly)
    sidebarOpen.value = false
  } catch (e) {
    showMessage(e.message || '新建对话失败', 'error')
  }
}

async function onDeleteSession(sessionId) {
  const ok = window.confirm('删除这条对话？删除后记录会进入回收站，可在管理后台找回。')
  if (!ok) return
  try {
    await agentApi.deleteSession(activeAgentId.value, sessionId)
    sessions.value = sessions.value.filter((s) => s.id !== sessionId)
    if (activeSessionId.value === sessionId) {
      activeSessionId.value = null
      messages.value = []
    }
    showMessage('已删除')
  } catch (e) {
    showMessage(e.message || '删除失败', 'error')
  }
}

/** 清空会话记录：保留会话本身（清空后还能继续聊）。 */
async function onClearMessages() {
  if (!activeSessionId.value) return
  const ok = window.confirm('清空这条对话的全部消息？该操作不可撤销（会话本身会保留）。')
  if (!ok) return
  try {
    await agentApi.clearMessages(activeAgentId.value, activeSessionId.value)
    messages.value = []
    showMessage('已清空')
  } catch (e) {
    showMessage(e.message || '清空失败', 'error')
  }
}

// ---------- 主题 ----------

function toggleTheme() {
  theme.value = theme.value === 'light' ? 'dark' : 'light'
  setTheme(theme.value)
}

// ---------- 发送 / 停止 ----------

function stopStream() {
  if (streamAbort) {
    try {
      streamAbort.abort()
    } catch {
      /* 忽略 */
    }
    streamAbort = null
  }
  sending.value = false
}

async function onStop() {
  if (!activeSessionId.value) return
  // 先本地收尾再通知后端：用户点「停止」时应立即看到按钮恢复，
  // 而不是等网络往返（后端那边也在中断，两条路径互不依赖）。
  stopStream()
  messages.value.forEach((m) => {
    if (m.streaming) m.streaming = false
  })
  try {
    await agentApi.stop(activeAgentId.value, activeSessionId.value)
  } catch {
    /* 会话可能刚好自然结束，不必打扰用户 */
  }
}

async function onSend() {
  const text = composerText.value.trim()
  if (!text || sending.value || !activeAgentId.value) return
  if (readOnly.value) {
    showMessage('该 Agent 已停止服务，只能查看历史对话', 'error')
    return
  }
  if (!activeSessionId.value) {
    await onNewSession()
    if (!activeSessionId.value) return
  }

  const agentId = activeAgentId.value
  const sessionId = activeSessionId.value
  const time = new Date().toTimeString().slice(0, 5)

  // 用户消息立即上屏（后端也会落库，但界面不该等往返）
  messages.value.push({ id: `local-u-${Date.now()}`, role: 'user', content: text, time })
  composerText.value = ''

  // 助手占位行：所有增量都写到这一条上。
  // 用 reactive 而不是 ref：下面要按字段直接改（assistant.content += ...），
  // 而 ref 得处处写 .value，读起来比数据本身还吵。
  const assistant = reactive({
    id: `local-a-${Date.now()}`,
    role: 'assistant',
    content: '',
    reasoning: null,
    tools: [],
    streaming: true,
    stopped: false,
    time,
  })
  messages.value.push(assistant)

  sending.value = true
  streamAbort = new AbortController()
  try {
    await streamAgentChat(
      agentId,
      sessionId,
      text,
      {
        reasoning_start: (d) => {
          assistant.reasoning = { summary: d?.summary || '' }
        },
        reasoning_step: () => {
          // Agent 页刻意不展示逐行思考（简化界面）；
          // 但保留思考的 summary，用户想看时仍能看到「它在想什么」。
        },
        message_delta: (d) => {
          if (d?.text) assistant.content += d.text
        },
        tool: (d) => {
          if (d) assistant.tools.push(d)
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
          if (d?.message) assistant.content += `\n\n> 发送失败：${d.message}`
        },
      },
      { model: selectedModel.value, signal: streamAbort.signal }
    )
  } catch (e) {
    assistant.streaming = false
    // 用户主动中断会走到这里（AbortError），不该弹错误提示
    if (e?.name === 'AbortError') {
      assistant.stopped = true
    } else {
      assistant.content += `\n\n> 发送失败：${e?.message || '未知错误'}`
    }
  } finally {
    sending.value = false
    streamAbort = null
    // 重新拉一次列表：首条消息会让后端自动给会话命名
    try {
      const list = await agentApi.listSessions(agentId)
      const fresh = (list?.items || []).map((it) => it.session)
      if (fresh.length) sessions.value = fresh
    } catch {
      /* 列表刷新失败不影响本轮对话 */
    }
  }
}

// 搜索面板与侧栏互斥：打开其中一个就收起另一个，避免窄屏上互相遮挡
watch(searchOpen, (open) => {
  if (open) sidebarOpen.value = false
})
</script>

<template>
  <div v-if="authChecking" class="agent-auth-checking">正在恢复登录状态…</div>

  <LoginPage v-else-if="needLogin" @success="onLoginSuccess" />

  <div v-else class="agent-app" :class="{ 'nav-open': sidebarOpen }">
    <AgentSidebar
      :agents="agents"
      :active-agent-id="activeAgentId"
      :sessions="sessions"
      :active-session-id="activeSessionId"
      :user="currentUser"
      :theme="theme"
      :is-admin="isAdmin"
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
            :disabled="!activeSessionId || !messages.length"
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
            @click="() => {}"
          >
            <span class="agent-search-role">{{ hit.role === 'user' ? '我' : 'AI' }}</span>
            <span class="agent-search-text">{{ hit.snippet }}</span>
          </button>
        </div>
      </div>

      <div class="agent-scroll">
        <div v-if="loading" class="agent-hint">加载中…</div>

        <div v-else-if="!activeAgentId" class="agent-empty">
          <p>还没有可用的 Agent。</p>
          <p class="agent-empty-desc">请让管理员在后台创建并发布一个 Agent 给你。</p>
        </div>

        <div v-else-if="!messages.length" class="agent-empty">
          <div class="agent-empty-avatar">{{ activeAgent?.avatar || '🤖' }}</div>
          <p class="agent-empty-title">{{ activeAgent?.name }}</p>
          <p class="agent-empty-desc">{{ activeAgent?.description || '有什么可以帮你？' }}</p>
        </div>

        <div v-else class="agent-messages">
          <MessageItem
            v-for="(m, i) in messages"
            :key="m.id"
            :message="m"
            :show-head="i === 0 || messages[i - 1]?.role !== 'assistant'"
          />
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
/* 布局：左侧栏 + 主区。窄屏时侧栏变成抽屉（与老页面同一套交互习惯）。 */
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
  width: 32px;
  height: 32px;
  border-radius: 8px;
  border: 1px solid transparent;
  background: transparent;
  color: inherit;
  cursor: pointer;
}

.agent-icon-btn:hover:not(:disabled) {
  background: var(--panel, #1b1e24);
}

.agent-icon-btn.active {
  border-color: var(--border, #2a2e35);
  background: var(--panel, #1b1e24);
}

.agent-icon-btn:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}

/* 搜索条：展开后占据顶部一条，不遮挡消息区 */
.agent-search {
  border-bottom: 1px solid var(--border, #2a2e35);
  padding: 8px 14px;
  flex-shrink: 0;
}

.agent-search input {
  width: 100%;
  background: var(--panel, #1b1e24);
  border: 1px solid var(--border, #2a2e35);
  border-radius: 8px;
  padding: 7px 10px;
  color: inherit;
  font-size: 13px;
}

.agent-search-hits {
  max-height: 30vh;
  overflow: auto;
  margin-top: 8px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.agent-search-hit {
  display: flex;
  gap: 8px;
  align-items: baseline;
  text-align: left;
  background: transparent;
  border: none;
  border-radius: 6px;
  padding: 6px 8px;
  color: inherit;
  cursor: pointer;
  font-size: 12px;
}

.agent-search-hit:hover {
  background: var(--panel, #1b1e24);
}

.agent-search-role {
  color: var(--muted, #8b93a1);
  flex-shrink: 0;
}

.agent-search-text {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.agent-search-empty {
  color: var(--muted, #8b93a1);
  font-size: 12px;
  margin: 4px 0;
}

.agent-scroll {
  flex: 1;
  overflow-y: auto;
  padding: 16px 14px 24px;
}

.agent-messages {
  max-width: 860px;
  margin: 0 auto;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.agent-empty {
  max-width: 460px;
  margin: 12vh auto 0;
  text-align: center;
  color: var(--muted, #8b93a1);
}

.agent-empty-avatar {
  font-size: 44px;
  margin-bottom: 10px;
}

.agent-empty-title {
  font-size: 17px;
  font-weight: 600;
  color: var(--text, #e6e6e6);
  margin: 0 0 6px;
}

.agent-empty-desc {
  font-size: 13px;
  line-height: 1.6;
  margin: 0;
}

.agent-hint {
  text-align: center;
  color: var(--muted, #8b93a1);
  font-size: 13px;
  padding: 24px 0;
}

/* 输入区：只留文本框与发送/停止 */
.agent-composer {
  display: flex;
  align-items: flex-end;
  gap: 8px;
  padding: 10px 14px 14px;
  border-top: 1px solid var(--border, #2a2e35);
  flex-shrink: 0;
}

.agent-input {
  flex: 1;
  resize: none;
  max-height: 30vh;
  min-height: 40px;
  background: var(--panel, #1b1e24);
  border: 1px solid var(--border, #2a2e35);
  border-radius: 10px;
  padding: 10px 12px;
  color: inherit;
  font-size: 14px;
  font-family: inherit;
  line-height: 1.5;
}

.agent-input:disabled {
  opacity: 0.6;
}

.agent-send {
  height: 40px;
  padding: 0 18px;
  border-radius: 10px;
  border: none;
  background: var(--accent, #3b82f6);
  color: #fff;
  font-size: 14px;
  cursor: pointer;
  flex-shrink: 0;
}

.agent-send:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}

.agent-send.stop {
  background: var(--danger, #dc2626);
}

.agent-auth-checking {
  display: flex;
  align-items: center;
  justify-content: center;
  height: 100vh;
  color: var(--muted, #8b93a1);
}

/* 移动端：侧栏改抽屉 */
.agent-nav-mask {
  position: fixed;
  inset: 0;
  background: rgba(0, 0, 0, 0.4);
  z-index: 20;
}

@media (max-width: 768px) {
  .agent-app :deep(.agent-sidebar) {
    position: fixed;
    z-index: 30;
    transform: translateX(-100%);
    transition: transform 0.2s ease;
  }

  .agent-app.nav-open :deep(.agent-sidebar) {
    transform: translateX(0);
  }
}
</style>
