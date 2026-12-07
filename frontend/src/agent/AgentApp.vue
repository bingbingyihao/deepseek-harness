<script>
// 与 App.vue 同样的组件声明方式（多词组件名），便于调试工具里区分。
export default {
  name: 'AgentChatApp',
}
</script>

<script setup>
// Agent 对话页（独立整页入口，/agent 与 /agent/:id）。
//
// ============================================================================
// 这个文件是「从 App.vue + ChatHeader.vue + Composer.vue 移过来再删功能」的产物，
// 不是另写一个简化版。每个 class 名都能在源头文件里找到同名定义，
// 因此视觉与老页面完全一致——上一版自己起了 .agent-* 一套名字并用了不存在
// 的 CSS 变量（--panel / --border / --text），观感对不上正是本次重写的原因。
// ============================================================================
//
// 从 App.vue 搬过来（保留）：
//   .app / .main / .chat-scroll / .message-list / .message-column
//   .loading-hint / .auth-checking
//   SSE 接收与增量渲染的状态机（round_start / message_delta / tool / done / stopped / error）
//   登录守卫、会话失效处理
//
// 从 ChatHeader.vue 搬过来（保留）：
//   .chat-header / .header-top / .header-title-wrap / .header-title
//   .header-title-input（重命名）/ .rename-btn / .header-actions / .icon-btn
//   移动端 .header-bar 单行布局
//
// 从 Composer.vue 搬过来（保留）：
//   .composer-wrap / .composer / .composer-input / textarea / .send-btn / .composer-toolbar
//   Enter 发送、Shift+Enter 换行、按会话保存草稿
//
// 删除（每一项都同时是复杂度来源与绕过 Agent 能力上限的入口）：
//   工作区选择 / DirectoryPicker、@ 引用文件、压缩上下文、转正、上传附件
//   项目群 / TeamChat、回收站 / DeletedSessionsDialog、设置 / SettingsDialog
//   版本历史 / 文件编辑器 / 导出 / 统计 / 服务器绑定
//   .header-pills（预设 / 权限 / 推理等级）：Agent 的能力边界由配置固定，页面不可调
//
// 新增（Agent 页特有，但沿用既有排版语言）：
//   顶部「当前 Agent」标识 + 模型下拉（用与 .pill 一致的样式）
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import LoginPage from '../components/LoginPage.vue'
import FeedbackHost from '../components/FeedbackHost.vue'
import MessageItem from '../components/MessageItem.vue'
import AppIcon from '../components/AppIcon.vue'
import AgentSidebar from './AgentSidebar.vue'
import { agentChatApi, streamAgentChat } from './api.js'
import { agentPath, findByUuid, unwrapSessionList } from './shape.js'
import {
  appendText,
  appendThink,
  appendTool,
  closeLastRow,
  ensureOpenRow,
} from '../utils/streamRows.js'
import { fetchMe, isLoggedIn, logout } from '../utils/auth.js'
import { showMessage } from '../utils/message.js'
import { confirmDialog } from '../utils/modal.js'

// ---------- 登录态（照 App.vue 的 authChecking / needLogin 两态） ----------
const authChecking = ref(true)
const needLogin = ref(false)
const currentUser = ref(null)
const isAdmin = ref(false)

// ---------- 数据 ----------
const agents = ref([])
const activeAgentId = ref(null)
const options = ref(null) // { defaultModel, permissionCeiling, models, currentModel }
const sessions = ref([])
const activeSessionId = ref(null)
const messageList = ref([])
const readOnly = ref(false)
const loading = ref(false)
const headerTitle = ref('')

// ---------- 输入与生成 ----------
const input = ref('')
const sending = ref(false)
const selectedModel = ref('')
let streamAbort = null

// ---------- 界面状态 ----------
const navOpen = ref(false)
const isMobile = ref(false)
const searchOpen = ref(false)
const modelMenuOpen = ref(false)
const searchKeyword = ref('')
const listEl = ref(null)
const composerEl = ref(null)

const activeAgent = computed(() => agents.value.find((a) => a.id === activeAgentId.value) || null)

// ---------- 会话内搜索（只搜已加载消息，与 App.vue 的 open-search 同语义） ----------
const searchHits = computed(() => {
  const q = searchKeyword.value.trim().toLowerCase()
  if (!q) return []
  const hits = []
  messageList.value.forEach((m) => {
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

function toggleSearch() {
  searchOpen.value = !searchOpen.value
  if (!searchOpen.value) searchKeyword.value = ''
}

function jumpToHit(hit) {
  if (!hit?.id) return
  const el = listEl.value?.querySelector(`[data-mid="${hit.id}"]`)
  if (el) el.scrollIntoView({ behavior: 'smooth', block: 'center' })
}

// ---------- 地址栏路由 ----------
//
// 形态照 App.vue 的 / 与 /session/{uuid}：
//   /agent/{agentId}                  打开了某个 Agent，还没选会话
//   /agent/{agentId}/session/{uuid}   正在看某条会话
//
// 为什么带 uuid 而不是 sessionId：与会话页同一套语义（uuid 是对外的稳定标识，
// 数据库自增 id 不该出现在地址里），刷新与分享都落到同一条会话。

/** 从地址栏读 agentId（支持 /agent/12 直达，发布通知可直接给链接）。 */
function agentIdFromPath() {
  const m = window.location.pathname.match(/^\/agent\/(\d+)/)
  return m ? Number(m[1]) : null
}

/** 从地址栏读会话 uuid（/agent/{id}/session/{uuid}）。 */
function sessionUuidFromPath() {
  const m = window.location.pathname.match(/^\/agent\/\d+\/session\/([0-9a-fA-F-]{36})$/)
  return m ? m[1] : null
}

/**
 * 同 {@link #syncPath}，但用 replaceState：不新增历史记录。
 *
 * <p>用在「地址栏已经指向这条会话」的恢复场景（刷新页面）：此时再 push 一条相同地址，
 * 用户点浏览器的后退键会停在同一个页面，看起来像「后退坏了」。
 */
function syncPathReplace(agentId, sessionUuid) {
  if (!agentId) return
  const target = agentPath(agentId, sessionUuid)
  if (window.location.pathname !== target) {
    window.history.replaceState(null, '', target)
  }
}

/**
 * 把当前所在位置写进地址栏。
 *
 * <p>用 pushState 而不是 replaceState：切换会话应当产生一条历史记录，
 * 浏览器的后退键才能回到上一条会话。同路径不重复 push（避免后退键里堆满重复项），
 * 这与 App.vue 的 pushPath 是同一套约定。
 *
 * @param {number|null} agentId
 * @param {string|null} sessionUuid 会话 uuid；为空表示「该 Agent 下还没选会话」
 */
function syncPath(agentId, sessionUuid) {
  if (!agentId) return
  const target = agentPath(agentId, sessionUuid)
  if (window.location.pathname !== target) {
    window.history.pushState(null, '', target)
  }
}

// ---------- 生命周期 ----------
onMounted(async () => {
  syncMobile()
  window.addEventListener('resize', syncMobile)
  // 后退/前进：地址栏是唯一数据源，按它恢复视图（与 App.vue 的 popstate 处理同一思路）
  window.addEventListener('popstate', onPopState)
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
  window.removeEventListener('resize', syncMobile)
  window.removeEventListener('popstate', onPopState)
  stopStream()
})

function syncMobile() {
  isMobile.value = window.innerWidth <= 768
}

/**
 * 浏览器后退/前进：以地址栏为准恢复视图。
 *
 * <p>为什么必须监听：地址栏已经能表达「在哪个 Agent、哪条会话」，
 * 若只在点击时写地址而不响应 popstate，用户点后退会出现
 * 「地址变了但画面没变」——那比不写地址更让人困惑。
 *
 * <p>三种目标状态：
 * <ul>
 *   <li>换了 Agent → 走完整加载（重新拉 options 与列表）；</li>
 *   <li>同一 Agent、无会话 → 回到「未选会话」；</li>
 *   <li>同一 Agent、指定会话 → 打开它（push: false，不再往历史里塞一条）。</li>
 * </ul>
 */
function onPopState() {
  const agentId = agentIdFromPath()
  if (!agentId) return
  if (agentId !== activeAgentId.value) {
    selectAgent(agentId)
    return
  }
  const wantUuid = sessionUuidFromPath()
  if (!wantUuid) {
    stopStream()
    activeSessionId.value = null
    messageList.value = []
    headerTitle.value = ''
    readOnly.value = false
    return
  }
  const target = findByUuid(sessions.value, wantUuid)
  if (target && target.id !== activeSessionId.value) {
    openSession(target.id, { push: false })
  }
}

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
  messageList.value = []
  activeAgentId.value = null
  activeSessionId.value = null
}

// ---------- Agent 与会话 ----------

async function loadAgents() {
  try {
    const res = await agentChatApi.listAgents()
    agents.value = res?.items || []
    if (!agents.value.length) return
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
  messageList.value = []
  readOnly.value = false
  headerTitle.value = ''
  navOpen.value = false

  // 必须在改地址栏**之前**读目标会话。
  //
  // 这个顺序是本次修复的关键：上一版先调 syncPath(agentId) 把地址写成
  // /agent/{id}（把 session uuid 冲掉了），再回头读 sessionUuidFromPath()，
  // 于是永远读不到 —— 表现就是「刷新后总是回到新对话页面」。
  //
  // 只在「地址栏里的 Agent 就是当前这个」时才认这个 uuid：
  // 用户从 /agent/12/session/{uuid} 切到别的 Agent（20）时，
  // 地址里的 uuid 属于 12，带过去只会在 20 的列表里找不到、然后被清掉，
  // 但中间会出现一瞬间「地址写着 20/session/{12的uuid}」的错误状态。
  const pathAgentId = agentIdFromPath()
  const wantUuid = pathAgentId === agentId ? sessionUuidFromPath() : null

  // 地址栏同步：带 uuid 时保持完整路径，否则只写 /agent/{id}。
  // 用 replace 而非 push：这是「进入某个 Agent」的初始化，不该产生历史记录
  // （否则刷新一次就多一条，点后退会在这个 Agent 里打转）。
  syncPathReplace(agentId, wantUuid)

  loading.value = true
  try {
    const opts = await agentChatApi.getOptions(agentId)
    options.value = opts
    selectedModel.value = opts?.defaultModel || opts?.currentModel || ''
    await loadSessions()
    // 深链/刷新：地址栏里带了会话 uuid 时直接打开它。
    // 找不到（会话已删或被收回）就静默停在「未选会话」并清掉地址里的 uuid，
    // 不弹错误——刷新后看到一条「会话不存在」的报错比直接落到列表更让人困惑。
    if (wantUuid) {
      const target = findByUuid(sessions.value, wantUuid)
      if (target) {
        await openSession(target.id, { push: false })
      } else {
        syncPathReplace(agentId, null)
      }
    }
  } catch (e) {
    showMessage(e.message || '加载失败', 'error')
  } finally {
    loading.value = false
  }
}

/**
 * 拉当前 Agent 下的会话列表。
 *
 * <h2>后端返回的是「包装结构」，必须摊平</h2>
 *
 * <p>{@code GET /agent-chat/agents/{id}/sessions} 返回的是
 * {@code [{ session: {...}, readOnly: bool }, ...]}（见 Backend 的
 * {@code ChatSessionView}）。侧栏要的是会话本身的 id / title / updatedAt，
 * 因此这里把 {@code item.session} 取出来。
 *
 * <p>上一版直接把 items 当成会话数组塞给侧栏，于是每项的 {@code s.id}
 * 与 {@code s.title} 全是 undefined —— 表现就是「点击左栏没反应、
 * 标题列显示占位「新会话」、地址栏也带不上会话 id」。
 * 这类前后端结构错位不会被 eslint / check:sfc 发现，只能靠跑起来看。
 */
async function loadSessions() {
  if (!activeAgentId.value) return
  try {
    const res = await agentChatApi.listSessions(activeAgentId.value)
    sessions.value = unwrapSessionList(res?.items)
  } catch (e) {
    showMessage(e.message || '加载会话列表失败', 'error')
  }
}

/** 新建对话：服务端自动在 Agent 目录下开独立子目录，前端不需要选路径。 */
// ---------- 模型下拉（与 ChatHeader.vue 的 pill 菜单同一交互） ----------

/**
 * 开关模型菜单。
 *
 * <p>生成中不给切：换模型会让本轮后续请求半途换成另一个模型，
 * 结果既不可复现也难解释。按钮本身也已 disabled，这里再判一次是因为
 * 键盘（Enter/Space）在 disabled 之外仍可能触达。
 */
function toggleModelMenu() {
  if (sending.value) return
  modelMenuOpen.value = !modelMenuOpen.value
}

/**
 * 选中一个模型。
 *
 * <p>先改选中值再关菜单：顺序反过来会让菜单在关闭动画期间显示旧的选中项。
 */
function chooseModel(m) {
  selectedModel.value = m
  modelMenuOpen.value = false
}

/**
 * 点页面其它地方时收起模型菜单。
 *
 * <p>照 ChatHeader.vue 的做法用 document 监听而不是给遮罩加一层：
 * 菜单很小，为它铺一层全屏遮罩会挡住 hover 等其它交互。
 */
function onDocumentClick(e) {
  if (!modelMenuOpen.value) return
  const el = e.target?.closest?.('.pill-wrap')
  if (!el) modelMenuOpen.value = false
}

onMounted(() => document.addEventListener('click', onDocumentClick))
onBeforeUnmount(() => document.removeEventListener('click', onDocumentClick))

async function onNewSession() {
  if (!activeAgentId.value || sending.value) return
  stopStream()
  try {
    const view = await agentChatApi.createSession(activeAgentId.value)
    const session = view?.session || view
    await loadSessions()
    if (session?.id) {
      activeSessionId.value = session.id
      messageList.value = []
      readOnly.value = !!view?.readOnly
      headerTitle.value = session.title || ''
      input.value = ''
      // 新会话也要进地址栏：否则刷新会回到「未选会话」，看起来像对话丢了
      syncPath(activeAgentId.value, session.uuid)
      navOpen.value = false
      focusComposer()
    }
  } catch (e) {
    showMessage(e.message || '新建对话失败', 'error')
  }
}

/**
 * 打开一条会话：拉历史消息并同步地址栏。
 *
 * @param {number} sessionId 会话 id（调接口用）
 * @param {{push?: boolean}} opts push=false 用于「由地址栏恢复」的场景，
 *        避免刷新时又往历史里塞一条相同记录（那样点后退会看起来「没反应」）
 */
async function openSession(sessionId, opts = {}) {
  if (!activeAgentId.value || !sessionId) return
  const push = opts.push !== false
  stopStream()
  activeSessionId.value = sessionId
  navOpen.value = false
  loading.value = true
  try {
    const data = await agentChatApi.getSession(activeAgentId.value, sessionId)
    messageList.value = data.messages || []
    readOnly.value = !!data.readOnly
    headerTitle.value = data.session?.title || ''
    input.value = ''
    // 地址栏带上这条会话的 uuid，刷新/后退/分享都能落到同一条
    const uuid = data.session?.uuid || sessions.value.find((s) => s.id === sessionId)?.uuid
    if (push) syncPath(activeAgentId.value, uuid)
    else syncPathReplace(activeAgentId.value, uuid)
    await scrollToBottom()
  } catch (e) {
    showMessage(e.message || '打开对话失败', 'error')
  } finally {
    loading.value = false
  }
}

async function onDeleteSession(sessionId) {
  if (!activeAgentId.value || !sessionId) return
  const ok = await confirmDialog({
    title: '删除对话',
    message: '删除后这条对话会进回收站（可在管理后台找回），它的临时工作目录也会被清理。',
    confirmText: '删除',
    danger: true,
  })
  if (!ok) return
  try {
    await agentChatApi.deleteSession(activeAgentId.value, sessionId)
    sessions.value = sessions.value.filter((s) => s.id !== sessionId)
    if (activeSessionId.value === sessionId) {
      activeSessionId.value = null
      messageList.value = []
      headerTitle.value = ''
      readOnly.value = false
      // 地址栏退回「该 Agent 未选会话」，避免停在一个已删除的 uuid 上
      syncPath(activeAgentId.value, null)
    }
    showMessage('已删除该对话')
  } catch (e) {
    showMessage(e.message || '删除失败', 'error')
  }
}

/** 重命名（与 Sidebar 的重命名交互配套）。 */
async function onRenameSession({ session, title }) {
  try {
    await agentChatApi.renameSession(activeAgentId.value, session.id, title)
    session.title = title
    if (activeSessionId.value === session.id) headerTitle.value = title
  } catch (e) {
    showMessage(e.message || '重命名失败', 'error')
  }
}

/** 清空当前会话记录（保留会话本身，还能继续聊）。 */
async function onClearMessages() {
  if (!activeAgentId.value || !activeSessionId.value || sending.value) return
  const ok = await confirmDialog({
    title: '清空会话记录',
    message: '将删除该对话的全部消息（会话本身保留，可以继续聊），且无法恢复。确定清空吗？',
    confirmText: '清空',
    danger: true,
  })
  if (!ok) return
  try {
    await agentChatApi.clearMessages(activeAgentId.value, activeSessionId.value)
    messageList.value = []
    searchOpen.value = false
    showMessage('已清空会话记录')
  } catch (e) {
    showMessage(e.message || '清空失败', 'error')
  }
}

// ---------- 流式过程行：包装 streamRows.js（照 App.vue 的四个包装） ----------
//
// 为什么保留这层包装而不是在各处直接调模块：rows 需要懒初始化
// （首条事件到达时才建），把这层样板收在这里，调用点就只剩一行，
// 也更容易看出「这一行在做什么」。

/**
 * 行 key 的全局递增序号。
 *
 * <p>不能用数组下标：插入「补充说明行」会让下标整体位移，Vue 按 key 复用 DOM 时
 * 就会把「新第 3 行」接到「旧第 3 行」的节点上，于是思考块的展开状态、
 * 滚动位置甚至文本都会串位。App.vue 踩过这个坑，这里沿用同一方案。
 */
let streamRowSeq = 0
function nextRowKey() {
  streamRowSeq += 1
  return `row-${streamRowSeq}`
}

function rowsOf(m) {
  if (!Array.isArray(m.rows)) m.rows = []
  return m.rows
}

function beginStreamRound(m) {
  closeLastRow(rowsOf(m))
  ensureOpenRow(rowsOf(m), nextRowKey)
}

function pushThinkLine(m, line) {
  appendThink(rowsOf(m), nextRowKey, line)
}

function pushStreamText(m, text) {
  appendText(rowsOf(m), nextRowKey, text)
}

function pushStreamTool(m, tool) {
  appendTool(rowsOf(m), nextRowKey, tool)
}

// ---------- 发送与流式接收（状态机照 App.vue 的 send 精简） ----------

async function onSend() {
  const text = input.value.trim()
  if (!text || sending.value || readOnly.value) return
  if (!activeAgentId.value) {
    showMessage('请先选择一个 Agent', 'error')
    return
  }
  // 没有会话时先建一个：让「直接开始打字」也能用（与 App.vue 的新会话草稿一致）
  if (!activeSessionId.value) {
    await onNewSession()
    if (!activeSessionId.value) return
  }

  const sessionId = activeSessionId.value
  const agentId = activeAgentId.value
  input.value = ''
  sending.value = true

  const time = nowTime()
  messageList.value.push({ id: `u-${Date.now()}`, role: 'user', time, content: text })

  // 助手占位消息用 rows 模式（不是平铺的 content + tools）。
  //
  // 为什么必须这样：MessageItem 对「正在生成的消息」走 rows 渲染，
  // 每一行 = 一次模型调用的产出，行内按「思考 → 正文 → 工具卡」的先后顺序排。
  // 若只往 content 塞正文、把工具放在平铺的 tools 数组里，MessageItem 会退回
  // 「正文一大块 + 底下几张工具卡」的静态布局——于是工具调用被排到文字后面，
  // 而真实顺序是「先调工具、再基于结果说话」。这正是上一版看着别扭的原因。
  //
  // rows 的归组规则全在 utils/streamRows.js（App.vue 用的是同一套），
  // 因此这里的直播观感与主页面完全一致。
  const assistant = reactive({
    id: `a-${Date.now()}`,
    role: 'assistant',
    time,
    content: '',
    rows: [],
    reasoning: null,
    streaming: true,
    stopped: false,
  })
  messageList.value.push(assistant)
  await scrollToBottom()

  const ac = new AbortController()
  streamAbort = ac
  try {
    await streamAgentChat(
      agentId,
      sessionId,
      text,
      {
        // 新一轮模型调用开始：收束上一行、开新行。
        // 不这么做的话，工具卡和后面那段正文会挤在同一行里。
        round_start: () => beginStreamRound(assistant),
        reasoning_start: (d) => {
          assistant.reasoning = { summary: d?.summary || '' }
        },
        reasoning_step: (d) => {
          // 思考行进当前行的 think 数组：直播时就能看到思考与工具/正文穿插
          if (d?.detail) pushThinkLine(assistant, d.detail)
        },
        reasoning_end: () => {},
        tool: (d) => {
          // 同一工具会先 running 再 done，按 id 合并成一张卡
          pushStreamTool(assistant, d)
        },
        message_delta: (d) => {
          pushStreamText(assistant, d?.text || '')
        },
        notice: (d) => {
          // 非致命提示（超时重试、达到轮次上限等）也走正文行，
          // 保证它出现在「当时那一刻」的位置，而不是被堆到最末尾
          if (d?.message) pushStreamText(assistant, `\n\n> ${d.message}`)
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
            pushStreamText(assistant, `\n\n> 出错了：${d?.message || '未知错误'}`)
          }
        },
      },
      { model: selectedModel.value, signal: ac.signal }
    )
    // 结束后拉一次列表：后端可能已按首条消息自动命名
    await loadSessions()
    if (!headerTitle.value) {
      const mine = sessions.value.find((s) => s.id === sessionId)
      if (mine?.title) headerTitle.value = mine.title
    }
  } catch (e) {
    assistant.streaming = false
    // 用户主动停止会抛 AbortError，不该显示成错误
    if (e.name !== 'AbortError') {
      pushStreamText(assistant, `\n\n> 出错了：${e.message}`)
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

/** 中断在途的流并复位状态（切会话 / 离开页面 / 点停止都走这里）。 */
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

/** 当前时间 HH:mm（气泡右下角用）。 */
function nowTime() {
  const d = new Date()
  const p = (x) => String(x).padStart(2, '0')
  return `${p(d.getHours())}:${p(d.getMinutes())}`
}

async function scrollToBottom() {
  await Promise.resolve()
  const el = listEl.value
  if (el) el.scrollTop = el.scrollHeight
}

function focusComposer() {
  composerEl.value?.focus?.()
}

/**
 * 输入区按键：Enter 发送、Shift+Enter 换行（与 Composer.vue 的 handleKeydown 一致）。
 *
 * <p>三处细节都是从 Composer.vue 搬过来的，缺一个就会在真实输入场景里出错：
 * <ol>
 *   <li><b>输入法组合期不发送</b>：中文选词时按回车是「确认候选词」，
 *       若这里 preventDefault 并发送，用户会发现自己打的字被切成半句发出去；
 *       除了 {@code isComposing}，还要看 {@code keyCode === 229}——
 *       Safari 在组合期只给这个值，{@code isComposing} 可能为 false。</li>
 *   <li><b>Shift+Enter 不拦截</b>：留给浏览器插入换行，不要 preventDefault。</li>
 *   <li><b>生成中不发送</b>：由 {@link #canSend} 拦住，避免重复提交。</li>
 * </ol>
 */
function onComposerKeydown(e) {
  if (e.isComposing || e.keyCode === 229) return
  if (e.key !== 'Enter' || e.shiftKey) return
  e.preventDefault()
  if (!canSend.value) return
  onSend()
}

/**
 * 能否发送：有内容、不在生成中、不是只读。
 *
 * <p>单独抽成 computed 而不是在模板里写一串条件：发送按钮的 disabled、
 * 按键处理器、{@code onSend} 内部都要判同一件事，写三遍必然漂移
 * （典型症状是「按钮是灰的但回车仍能发出去」）。
 */
const canSend = computed(() => !readOnly.value && !sending.value && !!input.value.trim())

// ---------- 输入草稿：按会话维度持久化（照 Composer.vue 的实现） ----------
//
// 为什么必须有：用户打了半句话、切去另一个对话看看、再切回来，
// 那段文字应该还在。老页面一直是这个行为，新页面若没有，会被当成「丢输入」。
const DRAFT_PREFIX = 'dsw-agent-draft:'
// 空会话（新建但还没发过消息）使用的固定槽位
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

// 当前输入「归属」的会话：实时保存一律写到该槽，
// 避免切换会话那一瞬间把旧文本误存到新会话里（Composer.vue 原注释的同一个坑）。
let inputOwnerSid = null

// 输入内容实时落盘
watch(input, (value) => {
  if (inputOwnerSid !== undefined) saveDraft(inputOwnerSid, value)
})

// 切换会话：先落盘旧的，再恢复新的
watch(activeSessionId, (newId, oldId) => {
  if (newId === oldId) return
  saveDraft(oldId, input.value)
  inputOwnerSid = newId
  input.value = loadDraft(newId)
})

function onOpenAdmin() {
  window.open(new URL('/admin/', window.location.origin).href, '_blank', 'noopener')
}

function onOpenProfile() {
  // Agent 页刻意不重建个人中心：它是用户端的页面，直接跳过去
  window.location.href = '/profile'
}
</script>

<template>
  <!-- 登录态校验中的占位：与 App.vue 的 .auth-checking 一致 -->
  <div v-if="authChecking" class="auth-checking">
    <span class="auth-checking-text">加载中…</span>
  </div>

  <LoginPage v-else-if="needLogin" @success="onLoginSuccess" />

  <div v-else class="app">
    <!-- 移动端侧栏遮罩（仅窄屏渲染，与 App.vue 的 nav-scrim 一致） -->
    <div v-if="isMobile && navOpen" class="nav-scrim" @click="navOpen = false"></div>

    <AgentSidebar
      :agents="agents"
      :active-agent-id="activeAgentId"
      :sessions="sessions"
      :active-session-id="activeSessionId"
      :user="currentUser"
      :is-admin="isAdmin"
      :is-mobile="isMobile"
      :nav-open="navOpen"
      @select-agent="selectAgent"
      @select="openSession"
      @new-session="onNewSession"
      @delete="onDeleteSession"
      @rename="onRenameSession"
      @open-admin="onOpenAdmin"
      @open-profile="onOpenProfile"
      @logout="onLogout"
      @close-nav="navOpen = false"
    />

    <main class="main">
      <!-- ===== 顶栏：结构照 ChatHeader.vue ===== -->
      <header class="chat-header">
        <!-- 移动端单行：☰ · 标题 · ⋯ -->
        <div v-if="isMobile" class="header-bar">
          <button class="icon-btn" title="对话列表" @click="navOpen = true">
            <AppIcon name="menu" :size="18" />
          </button>
          <div class="header-bar-title">
            <h1 class="header-title">{{ headerTitle || activeAgent?.name || 'Agent' }}</h1>
            <span v-if="readOnly" class="title-temp-tag">只读</span>
          </div>
          <button class="icon-btn" title="搜索" @click="toggleSearch">
            <AppIcon name="search" :size="18" />
          </button>
          <button
            class="icon-btn"
            title="清空会话记录"
            :disabled="!activeSessionId || !messageList.length"
            @click="onClearMessages"
          >
            <AppIcon name="trash" :size="18" />
          </button>
        </div>

        <!-- 桌面端 -->
        <template v-else>
          <div class="header-top">
            <div class="header-title-wrap">
              <span class="agent-head-emoji">{{ activeAgent?.avatar || '🤖' }}</span>
              <h1 class="header-title">{{ headerTitle || activeAgent?.name || 'Agent' }}</h1>
              <span
                v-if="readOnly"
                class="title-temp-tag"
                title="该 Agent 已停止服务，只能查看历史"
              >
                只读
              </span>
              <!-- Agent 名作为副标识：会话标题才是主标题，与老页面「会话标题在左」一致 -->
              <span v-if="headerTitle && activeAgent" class="agent-head-name">
                · {{ activeAgent.name }}
              </span>
            </div>

            <div class="header-actions">
              <button class="icon-btn" title="在对话中查找（Ctrl+F）" @click="toggleSearch">
                <AppIcon name="search" />
              </button>
              <button
                class="icon-btn danger"
                title="清空本会话的全部消息（不可恢复）"
                :disabled="!activeSessionId || !messageList.length || sending"
                @click="onClearMessages"
              >
                <AppIcon name="trash" />
              </button>
            </div>
          </div>

          <!-- 第二行：模型选择。老页面这里是「模型/预设/权限/推理」四个胶囊，
               Agent 页只保留模型——其余三项由 Agent 配置固定，页面不可调。

               为什么不用原生 <select>：它套不进 .pill 的形状。原生下拉的箭头、
               内边距、hover、选中项高亮全部由浏览器画，无法与主页面一致
               （上一版把 select 塞进 .pill 里，结果那个胶囊是空的、宽度随文字跳动，
               观感与主页面明显不同）。因此这里照 ChatHeader.vue 的做法：
               <button class="pill"> 显示当前值 + 自绘下拉菜单。 -->
          <div v-if="options?.models?.length" class="header-pills">
            <div class="pill-group">
              <div class="pill-wrap">
                <button
                  class="pill"
                  :disabled="sending"
                  :title="sending ? '生成中不可切换模型' : '选择模型'"
                  @click="toggleModelMenu"
                >
                  <AppIcon name="sparkles" :size="13" />
                  <span>{{ selectedModel || '跟随当前提供商' }}</span>
                  <AppIcon name="chevron-down" :size="12" />
                </button>
                <transition name="menu">
                  <div v-if="modelMenuOpen" class="pill-menu">
                    <button
                      v-for="m in options.models"
                      :key="m"
                      class="pill-menu-item"
                      :class="{ selected: m === selectedModel }"
                      @click="chooseModel(m)"
                    >
                      <span class="pill-menu-text">{{ m }}</span>
                      <AppIcon v-if="m === selectedModel" name="check" :size="14" />
                    </button>
                  </div>
                </transition>
              </div>
            </div>
            <span v-if="options?.permissionCeiling" class="header-hint">
              能力上限：{{ options.permissionCeiling }}
            </span>
          </div>
        </template>
      </header>

      <!-- 会话内搜索面板：沿用老页面 ChatSearchBar 的视觉语言 -->
      <div v-if="searchOpen" class="chat-search">
        <AppIcon name="search" :size="14" />
        <input
          v-model="searchKeyword"
          type="text"
          placeholder="在本对话中搜索"
          @keydown.esc.prevent="toggleSearch"
        />
        <span class="search-count">
          {{ searchKeyword.trim() ? `${searchHits.length} 处` : '' }}
        </span>
        <button class="icon-btn" title="关闭搜索" @click="toggleSearch">
          <AppIcon name="x" :size="14" />
        </button>
        <div v-if="searchKeyword.trim()" class="chat-search-hits">
          <p v-if="!searchHits.length" class="search-empty">没有匹配内容</p>
          <button
            v-for="hit in searchHits"
            :key="hit.id"
            class="search-hit"
            @click="jumpToHit(hit)"
          >
            <span class="search-hit-role">{{ hit.role === 'user' ? '我' : 'AI' }}</span>
            <span class="search-hit-text">{{ hit.snippet }}</span>
          </button>
        </div>
      </div>

      <!-- ===== 消息区：结构照 App.vue 的 chat-scroll / message-list / message-column ===== -->
      <div class="chat-scroll">
        <div ref="listEl" class="message-list">
          <div class="message-column">
            <div v-if="loading" class="loading-hint">加载中…</div>

            <div v-else-if="!activeAgentId" class="ws-welcome">
              <div class="ws-welcome-icon">
                <AppIcon name="sparkles" :size="34" />
              </div>
              <p class="ws-welcome-title">还没有可用的 Agent</p>
              <p class="ws-welcome-desc">
                你可以把自己的会话转成 Agent（在会话页顶栏「转为 Agent」），
                或等管理员发布一个给你。
              </p>
            </div>

            <div v-else-if="!messageList.length" class="ws-welcome">
              <div class="ws-welcome-icon">{{ activeAgent?.avatar || '🤖' }}</div>
              <p class="ws-welcome-title">{{ activeAgent?.name }}</p>
              <p class="ws-welcome-desc">{{ activeAgent?.description || '有什么可以帮你？' }}</p>
            </div>

            <div v-else class="messages">
              <div v-for="(m, i) in messageList" :key="m.id" :data-mid="m.id">
                <MessageItem
                  :message="m"
                  :show-head="i === 0 || messageList[i - 1]?.role !== 'assistant'"
                />
              </div>
            </div>
          </div>
        </div>
      </div>

      <!-- ===== 输入区：结构照 Composer.vue，去掉目录/引用/压缩/上传 =====
           保留的每一项都是「打字 → 发送」这条主链路必需的：
             .composer-wrap / .composer（圆角边框 + 聚焦发光，与老页面同一观感）
             .composer-input textarea（field-sizing: content 自适应高度）
             .composer-toolbar（左提示 + 右发送/停止）
             .send-btn / .send-stop-active（发送与停止是同一个按钮的两种状态）
           刻意不带：folder-chip（Agent 目录由服务端建）、attachments、context-bar、
           compress-btn、supplement-btn、mention-panel。 -->
      <footer class="composer-wrap">
        <div class="composer" :class="{ 'is-readonly': readOnly }">
          <div class="composer-input">
            <textarea
              ref="composerEl"
              v-model="input"
              rows="1"
              :placeholder="
                readOnly
                  ? '该 Agent 已停止服务，只能查看历史对话'
                  : '输入消息，Enter 发送，Shift+Enter 换行'
              "
              :disabled="readOnly"
              @keydown="onComposerKeydown"
            ></textarea>
          </div>
          <div class="composer-toolbar">
            <div class="composer-tools-left">
              <span class="composer-note">
                {{ readOnly ? '只读模式' : '能力边界由 Agent 配置决定，此处不可调整' }}
              </span>
            </div>
            <!-- 发送与停止是同一个按钮的两种状态（与 Composer.vue 一致）：
                 这样按钮位置固定，生成中点「停止」不会因为换了按钮而点空。 -->
            <button
              class="send-btn"
              :class="sending ? 'send-stop-active' : { disabled: !canSend }"
              :title="sending ? '停止生成' : '发送（Enter）'"
              :disabled="!sending && !canSend"
              @click="sending ? onStop() : onSend()"
            >
              <span v-if="sending" class="send-stop"><AppIcon name="stop" :size="14" /></span>
              <AppIcon v-else name="send" :size="15" />
            </button>
          </div>
        </div>

        <!-- 底部提示：与 Composer.vue 同文案；移动端不展示（触屏没有键盘快捷键概念） -->
        <div v-if="!isMobile" class="composer-footer">
          <span>DeepSeek Harness · 内容由 AI 生成，请注意甄别</span>
          <span class="composer-shortcuts">
            <kbd>Enter</kbd> 发送 · <kbd>Shift</kbd> + <kbd>Enter</kbd> 换行
          </span>
        </div>
      </footer>
    </main>
  </div>

  <FeedbackHost />
</template>

<style scoped>
/* ============================================================================
   以下样式全部从 App.vue / ChatHeader.vue / Composer.vue 复制而来，
   只删掉与服务端 SSE、工作区、项目群、弹窗相关的部分。
   class 名与源头保持一致，因此视觉与老页面完全相同。
   ============================================================================ */

/* ---------- 来自 App.vue ---------- */
.auth-checking {
  height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--dsw-bg-base);
}

@supports (height: 100dvh) {
  .auth-checking {
    height: 100dvh;
  }
}

.auth-checking-text {
  font-size: 13px;
  color: var(--dsw-text-3);
}

.app {
  display: flex;
  height: 100vh;
  overflow: hidden;
}

@supports (height: 100dvh) {
  .app {
    height: 100dvh;
  }
}

.nav-scrim {
  position: fixed;
  inset: 0;
  z-index: 55;
  background: rgba(0, 0, 0, 0.45);
  backdrop-filter: blur(2px);
}

.main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  background: var(--dsw-bg-base);
}

.chat-scroll {
  flex: 1;
  min-height: 0;
  position: relative;
}

.message-list {
  height: 100%;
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

/* 空状态：沿用 App.vue 的 .ws-welcome 排版（图标 + 标题 + 说明） */
.ws-welcome {
  padding: 96px 24px 40px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
}

.ws-welcome-icon {
  font-size: 34px;
  line-height: 1;
  color: var(--dsw-text-3);
  opacity: 0.8;
}

.ws-welcome-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.ws-welcome-desc {
  max-width: 460px;
  font-size: 13px;
  line-height: 1.7;
  color: var(--dsw-text-3);
}

.messages {
  padding-bottom: 8px;
}

/* ---------- 来自 ChatHeader.vue ---------- */
.chat-header {
  position: relative;
  padding: 12px 20px 10px;
  border-bottom: 1px solid var(--dsw-border);
  background: var(--dsw-bg-header);
  backdrop-filter: blur(10px);
  z-index: 20;
}

.header-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 10px;
}

.header-title-wrap {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.agent-head-emoji {
  font-size: 18px;
  line-height: 1;
  flex-shrink: 0;
}

.header-title {
  font-size: 15px;
  font-weight: 600;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  max-width: 420px;
}

/* 「只读」小标签：与老页面的「临时」标签同一套样式 */
.title-temp-tag {
  flex-shrink: 0;
  padding: 0 5px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-surface-2);
  font-size: 10px;
  line-height: 15px;
  font-weight: 400;
  color: var(--dsw-text-3);
}

/* Agent 名作为副标识：低对比度，不与主标题争 */
.agent-head-name {
  font-size: 12.5px;
  color: var(--dsw-text-3);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.header-actions .icon-btn:disabled {
  opacity: 0.35;
  cursor: default;
}

.header-pills {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.pill-group {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

/* ---------- 模型胶囊 ----------
   下面这段刻意**不再**重复定义 .pill：它已经是 theme.css 里的全局样式
   （带边框、hover、12.5px 字号、bg-surface 底色）。
   上一版在这里又写了一份 .pill，把边框、hover 全丢了、底色也换成了更暗的
   bg-surface-2，于是那个胶囊和主页面的四个胶囊明显不是一套东西。
   现在只补 Agent 页特有的部分：作为下拉锚点、菜单、当前项高亮。 */

/* 每个 pill 作为其下拉框的定位锚点（与 ChatHeader.vue 一致） */
.pill-wrap {
  position: relative;
}

/* 生成中禁止切模型：降透明度并去掉 hover 反馈，避免「看起来能点但其实不行」 */
.pill:disabled {
  opacity: 0.5;
  cursor: default;
}

.pill-menu {
  position: absolute;
  top: calc(100% + 6px);
  left: 0;
  z-index: 30;
  min-width: 190px;
  max-height: 320px;
  overflow-y: auto;
  padding: 5px;
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  border-radius: var(--dsw-radius-md);
  box-shadow: var(--dsw-shadow-pop);
}

.pill-menu-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  width: 100%;
  padding: 7px 10px;
  border-radius: 6px;
  font-size: 13px;
  color: var(--dsw-text-2);
  text-align: left;
  transition:
    background 0.13s,
    color 0.13s;
}

.pill-menu-item:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

/* 当前选中的模型：左侧留一条主色标记，与 hover 区分开
   （只靠文字加粗在深色下不够明显） */
.pill-menu-item.selected {
  color: var(--dsw-accent-hover);
}

.pill-menu-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 菜单出现/消失：与 ChatHeader.vue 同一动效，避免两处手感不同 */
.menu-enter-active,
.menu-leave-active {
  transition:
    opacity 0.12s,
    transform 0.12s;
}

.menu-enter-from,
.menu-leave-to {
  opacity: 0;
  transform: translateY(-4px);
}

/* 能力上限提示：与 ChatHeader.vue 的 .header-hint 同名同形
   （右对齐、小字、弱化），这样「模型胶囊 + 右侧说明」这一行与主页面一致。 */
.header-hint {
  font-size: 12px;
  color: var(--dsw-text-3);
  white-space: nowrap;
  flex: 1;
  text-align: right;
}

/* 移动端单行顶栏（照 ChatHeader 的 .header-bar） */
.header-bar {
  display: flex;
  align-items: center;
  gap: 6px;
}

.header-bar-title {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 6px;
  justify-content: center;
}

.header-bar-title .header-title {
  font-size: 14px;
  max-width: none;
}

/* ---------- 会话内搜索 ---------- */
.chat-search {
  position: relative;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 20px;
  border-bottom: 1px solid var(--dsw-border);
  background: var(--dsw-bg-surface);
  color: var(--dsw-text-3);
  z-index: 15;
}

.chat-search input {
  flex: 1;
  min-width: 0;
  background: none;
  border: none;
  outline: none;
  font-size: 13px;
  color: var(--dsw-text-1);
}

.chat-search input::placeholder {
  color: var(--dsw-text-3);
}

.search-count {
  font-size: 11.5px;
  color: var(--dsw-text-3);
  white-space: nowrap;
}

.chat-search-hits {
  position: absolute;
  top: 100%;
  left: 20px;
  right: 20px;
  max-height: 260px;
  overflow-y: auto;
  padding: 4px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface-2);
  box-shadow: var(--dsw-shadow-pop);
  z-index: 30;
}

.search-empty {
  padding: 10px;
  font-size: 12px;
  color: var(--dsw-text-3);
}

.search-hit {
  display: flex;
  gap: 8px;
  width: 100%;
  padding: 6px 8px;
  border-radius: var(--dsw-radius-sm);
  text-align: left;
  font-size: 12px;
  color: var(--dsw-text-2);
}

.search-hit:hover {
  background: var(--dsw-bg-hover);
}

.search-hit-role {
  flex-shrink: 0;
  color: var(--dsw-accent-hover);
}

.search-hit-text {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* ---------- 来自 Composer.vue ---------- */
.composer-wrap {
  padding: 10px 20px 14px;
  position: relative;
}

.composer {
  max-width: 760px;
  margin: 0 auto;
  position: relative;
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

.composer-input {
  padding: 12px 14px 8px;
  position: relative;
}

.composer-input textarea {
  display: block;
  width: 100%;
  min-height: 26px;
  max-height: 100px;
  resize: none;
  background: none;
  border: none;
  outline: none;
  font-size: 14.5px;
  line-height: 1.6;
  color: var(--dsw-text-1);
  font-family: inherit;
  overflow-y: auto;
}

/* 内容自适应高度（与 Composer.vue 完全相同的纯 CSS 方案）：
   textarea 高度由内容自然排版决定，中文输入法组合期间不会出现行高闪跳；
   内容超过 max-height 上限后转为内部滚动。
   不用 JS 测量 scrollHeight：那会在每次输入时触发一次布局读取，
   且组合期的高度会来回抖。 */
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
  justify-content: space-between;
  gap: 8px;
  padding: 0 10px 10px;
}

.composer-tools-left {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

/* 输入区的说明文字：解释「为什么这里没有权限调节」 */
.composer-note {
  font-size: 11.5px;
  color: var(--dsw-text-3);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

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

.send-btn.send-stop-active {
  background: var(--dsw-red);
}

.send-btn.send-stop-active:hover {
  background: var(--dsw-red);
  box-shadow: 0 2px 12px rgba(229, 83, 75, 0.35);
}

/* ============================================================
   底部提示：与 Composer.vue 同一条文案与同一排版
   ------------------------------------------------------------
   「内容由 AI 生成，请注意甄别」这句不只是装饰：本页面允许 Agent 跑工具、
   改文件，用户需要知道输出未必正确。
   ============================================================ */
.composer-footer {
  max-width: 760px;
  margin: 6px auto 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

.composer-shortcuts {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  flex-shrink: 0;
}

.composer-footer kbd {
  display: inline-block;
  padding: 1px 5px;
  border-radius: 4px;
  border: 1px solid var(--dsw-border-strong);
  background: var(--dsw-bg-surface-2);
  font-family: var(--dsw-font-mono, monospace);
  font-size: 10.5px;
  line-height: 1.5;
  color: var(--dsw-text-2);
}

/* 只读态（Agent 已下架）：给输入区一个明确但克制的视觉差异，
   让人一眼看出「这里打不了字」而不是以为输入框坏了。 */
.composer.is-readonly {
  opacity: 0.7;
}

@media (max-width: 768px) {
  .chat-header {
    padding: 10px 14px 8px;
  }

  .message-column {
    padding: 8px 14px 16px;
  }

  .composer-wrap {
    padding: 8px 14px 12px;
  }
}
</style>
