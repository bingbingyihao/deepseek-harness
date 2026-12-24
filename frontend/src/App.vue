<script setup>
import {
  ref,
  reactive,
  computed,
  watch,
  nextTick,
  defineAsyncComponent,
  onMounted,
  onBeforeUnmount,
  provide,
} from 'vue'
import Sidebar from './components/Sidebar.vue'
import ChatHeader from './components/ChatHeader.vue'
import MessageItem from './components/MessageItem.vue'
import Composer from './components/Composer.vue'
import DirectoryPicker from './components/DirectoryPicker.vue'
import FeedbackHost from './components/FeedbackHost.vue'
import TaskProgressHost from './components/TaskProgressHost.vue'
import SettingsDialog from './components/SettingsDialog.vue'
import DeletedSessionsDialog from './components/DeletedSessionsDialog.vue'
import WorkspaceExportDialog from './components/WorkspaceExportDialog.vue'
import SessionStatsDialog from './components/SessionStatsDialog.vue'
import LoginPage from './components/LoginPage.vue'
import ProfilePage from './components/ProfilePage.vue'
import { isLoggedIn, fetchMe, clearAuth, logout } from './utils/auth.js'
import AppIcon from './components/AppIcon.vue'
import ConversationRail from './components/ConversationRail.vue'
import ChatSearchBar from './components/ChatSearchBar.vue'
import { api, streamChat, resumeChat, streamAllTeamEvents } from './api/index.js'
import { showMessage } from './utils/message.js'
import {
  appendText,
  appendThink,
  appendTool,
  closeLastRow,
  ensureOpenRow,
  insertSupplementRow,
  isEmptyRow,
} from './utils/streamRows.js'
import { confirmDialog } from './utils/modal.js'
import { startTask, clearTasks } from './utils/taskProgress.js'
import { useIsMobile } from './utils/device.js'
import { resolveToolImage } from './utils/toolImage.js'
import {
  findAndHighlight,
  clearFind,
  highlightHit,
  scrollToHit,
  scrollIntoContainer,
  cancelScrollSettle,
  cssEscape,
} from './utils/finder.js'

// 文件编辑器（含 monaco）体积较大：按需懒加载，仅在 /editor 新标签页中加载
const FileEditor = defineAsyncComponent(() => import('./components/FileEditor.vue'))

// 版本历史对话框同样依赖 monaco（DiffEditor）：懒加载，只有真正打开时才下载编辑器代码，
// 不影响对话首屏体积与首次加载速度。
const VersionHistoryDialog = defineAsyncComponent(
  () => import('./components/VersionHistoryDialog.vue')
)
// 项目群聊页：只在 /team/{uuid} 路由下加载（群聊页体积不小，且绝大多数访问不会进它）
const TeamChat = defineAsyncComponent(() => import('./components/TeamChat.vue'))

// ---------- 移动端（≤768px）：侧栏改为左侧抽屉，顶栏与输入区的次要操作收进底部抽屉 ----------
// 以下状态纯 UI，不参与会话/生成流程；桌面端（isMobile=false）不渲染相关节点，行为与改动前一致。
const isMobile = useIsMobile() // 抽屉式布局开关，断点与 theme.css 的媒体查询保持一致
const navOpen = ref(false) // 左侧会话抽屉是否展开

// ---------- 登录态 ----------
// needLogin=true 时整页只渲染登录卡片，不初始化任何业务请求。
// 初值取「本地没有令牌」。
const needLogin = ref(!isLoggedIn())

/**
 * 服务暂时不可用的提示文案（空串表示没有该状态）。
 *
 * <p>与「登录失效」严格区分：Redis 故障时会话校验返回 503，此时令牌是好的，
 * 不该清登录态、也不该让用户重新输口令——只提示稍后重试。
 * 若把它当 401 处理，Redis 抖动几秒就会让所有在线用户被踢回登录页。
 */
const serviceUnavailable = ref('')

/**
 * 是否正在向后端校验令牌（只在「本地有令牌」时为 true）。
 *
 * <p><b>为什么需要这个中间态</b>：此前初值只看「本地有没有令牌」，于是本地留着一个
 * 失效令牌（后端重启后必然如此，见 TokenService#resolveKey）时，needLogin 立刻为 false，
 * 业务界面在 /auth/me 返回之前就被挂载了。ChatHeader 的 onMounted 会立刻请求配置接口，
 * 拿到 401 抛成「未处理的 Promise 拒绝」，被全局兜底转成一条红条
 * 「异步操作出错了：未登录或登录已过期」——正是用户看到的那条。
 *
 * <p>加了这一态之后，校验期间只渲染一个占位，业务组件根本不挂载，
 * 也就不会有一串注定 401 的请求。校验失败则静默落到登录页，一句提示都不弹。
 *
 * <p>编辑器页是独立新标签页、自带页面，不参与对话页的登录闸门
 * （见 onMounted 的分支），因此它不该停在占位屏上——挂载后立刻置 false。
 */
const authChecking = ref(isLoggedIn())
// 当前登录用户：只用于展示（侧栏、个人中心），不参与业务逻辑
const currentUser = ref(null)
const isAdmin = ref(false) // 是否管理员：用于显示「管理后台」入口
// 个人中心是否打开：与项目群同一模式，只替换右侧内容区（侧栏与会话状态保留）
const profileOpen = ref(false)
// 底部抽屉当前内容：'' 未打开 / 'actions' 顶栏「更多」/ 'status' 模型·预设·权限·推理 / 'composer' 输入区工具。
// 由 App 统一持有并下发给顶栏与输入区，保证任何时刻最多只开一个抽屉。
const sheet = ref('')

// 尺寸跨过移动端断点（旋转屏幕 / 拖动窗口）时，抽屉会随 v-if 一起从 DOM 移除，
// 但 navOpen/sheet 里的「打开」状态会留着：切回移动端布局时抽屉会「自己弹出来」，
// 而且 BottomSheet 的 body 滚动锁是按状态加的，残留状态会让页面滚不动。这里统一复位。
watch(isMobile, (mobile) => {
  if (!mobile) {
    navOpen.value = false
    sheet.value = ''
  }
})

const listEl = ref(null)
const composerEl = ref(null)
// 侧栏实例：Ctrl+K 聚焦搜索框要用它的 focusSearch（见 onGlobalKeydown）
const sidebarEl = ref(null)
const sessionId = ref(null) // 当前会话 id；未创建会话（空会话草稿）时为 null
const sessions = ref([])
const workspaces = ref([])
// 项目群（团队协作）列表：与会话并列展示在侧栏，但走独立页面与独立事件流
const teams = ref([])
const messageList = ref([])
const loading = ref(false)
const sending = ref(false)
const turnStopped = ref(false) // 本轮回合是否被用户手动停止
const bgRunning = ref(false) // 当前会话是否仍有后台生成任务（刷新/断线重连场景）
let bgPollTimer = null
// 正在执行「停止后同步轮询」的会话 id：期间普通 startBgPoll 不应再叠加，避免轮询被互相覆盖
let stopSyncSid = null
let streamAbort = null // 当前流式请求的中断控制器（停止兜底用）
const resumeActive = ref(false) // 是否正在通过 resume 续播某个后台生成任务
let resumeAbort = null
// 发送/流式序号：切会话、停止、清空都会自增；过期请求的收尾不得复位 sending / 清理他人控制器
let sendSeq = 0
// 消息列表加载序号：切会话/重新拉取都会自增，过期请求的返回结果直接丢弃，避免跨会话写串
let messageLoadSeq = 0
/**
 * 各会话在本端「已经收到哪个事件」的游标（形如 `<runId>-<seq>`）。
 *
 * <p>为什么必须记：后端为本轮每条业务事件分配了序号，续播时按游标只补缺失片段；
 * 不带游标就是「整轮重放」，会与刚从库里拉下来的过程行重叠（用户看到的那次重叠）。
 * 按会话分开存：切走的会话可能还在后台跑，回来时要用它自己那份游标。
 *
 * <p>只存内存：刷新页面后拿不到它，此时后端按「新客户端」回放全量，
 * 而刷新后本地列表本来就是干净的，全量回放刚好合适。
 */
const streamCursors = new Map()
// 「停止」的兜底定时器句柄：重发/切会话/删除时须先清除，避免误杀新请求
let stopFallbackTimer = null
const pickerOpen = ref(false) // 文件夹选择器（新会话选择工作区用）
const pendingPath = ref('') // 已选但尚未绑定到会话的文件夹路径
// 正在转正的会话 id（非空表示这次打开文件夹选择器是为了「临时会话转正」而非选工作区）
const promoteTarget = ref(null)
const settingsOpen = ref(false) // 设置弹窗（右上角设置按钮）
/** 顶栏组件引用：设置页改完提供商后调它的 reload() 让胶囊同步 */
const chatHeaderEl = ref(null)

/**
 * 设置页改了会影响顶栏的配置 → 让顶栏重载一次。
 *
 * <p>目前只有模型提供商的增删/激活/启停会触发：顶栏的「模型」下拉读的
 * 就是这份数据。不刷新的话用户会在设置里切换模型后看到顶栏仍是旧值。
 */
function onConfigChanged() {
  chatHeaderEl.value?.reload?.()
}
// 最近删除弹窗（回收站）：删除是软删除，这里可以恢复或彻底删除
const deletedOpen = ref(false)
const exportTarget = ref(null)
const exportOpen = ref(false)
// 版本历史弹窗（顶栏 history 入口）：查看每轮对话前后的文件变更快照。
// 同样是纯只读展示，不触碰会话/生成状态，与导出弹窗互不影响。
const versionOpen = ref(false)
// 打开弹窗时要定位到的目标：{ hash, path }（由聊天区域的「本轮改动」提示带入）。
// 为空表示按默认规则选中最新一条快照的第一个文件。
const versionFocus = ref(null)
// 会话统计弹窗（顶栏 gauge 入口）：汇总当前会话已落库的各轮 stats；上下文占用由弹窗自行拉取
const statsOpen = ref(false)
// 正在创建临时会话（含后端建目录的往返）：只用于防连点重入——每次点击都会新建一个
// 临时目录与会话记录，连点两次就会留下一个没人用的空会话。与当前会话是否在生成无关。
const creatingTemp = ref(false)
// 正在压缩上下文的会话 id（null = 当前没有压缩任务在跑）：压缩状态必须按会话归属，
// 否则一个会话在压缩时，切到其它会话也会显示「压缩中…」
const compressingSessionId = ref(null)
// 当前会话是否正在压缩：只有它自己展示「压缩中…」进度
const compressingCurrent = computed(
  () => compressingSessionId.value != null && compressingSessionId.value === sessionId.value
)
// 是否有「其它会话」正在压缩：同一时刻只跑一个压缩任务，此时本会话按钮置灰并说明原因
const compressingElsewhere = computed(
  () => compressingSessionId.value != null && compressingSessionId.value !== sessionId.value
)

// ---------- 上下文占用实时刷新：生成过程中按节流刷新，让占比随输出实时增长 ----------
const CONTEXT_REFRESH_MS = 1000 // 两次刷新之间的最小间隔，避免每个 token 都打后端
let contextRefreshTimer = null
let lastContextRefresh = 0

/** 立即刷新上下文占用（Composer 内部会丢弃过期响应，切换会话不会写串）。 */
function refreshContextNow() {
  lastContextRefresh = Date.now()
  composerEl.value?.refreshContext()
}

/**
 * 生成/续播过程中的上下文占用刷新：距上次刷新已超过间隔则立即刷新，
 * 否则安排一次尾随刷新——保证最后一段增量也能落到界面上，同时不打爆后端。
 */
function scheduleContextRefresh() {
  if (contextRefreshTimer) return
  const wait = CONTEXT_REFRESH_MS - (Date.now() - lastContextRefresh)
  if (wait <= 0) {
    refreshContextNow()
    return
  }
  contextRefreshTimer = setTimeout(() => {
    contextRefreshTimer = null
    refreshContextNow()
  }, wait)
}

/** 丢弃待执行的尾随刷新（切会话/卸载时调用，避免为旧会话多打一次请求）。 */
function clearContextRefresh() {
  if (contextRefreshTimer) {
    clearTimeout(contextRefreshTimer)
    contextRefreshTimer = null
  }
}

// ---------- 滚动策略：仅“钉在底部”时才自动跟随；用户一旦上滑立即释放，避免和 AI 输出抢滚动条 ----------
const FOLLOW_PX = 24 // 距底部 ≤ 此值视为钉在底部（新内容自动跟随）
const JUMP_PX = 160 // 超出此距离才显示“回到底部”按钮
const autoFollow = ref(true)
const showJump = ref(false)
let lastUserScroll = 0 // 用户最近一次手动滚动的时刻，用于避免与自动滚动互抢
let listElReady = null

/** 到底部后，等待中的「高度校正」观察器句柄与超时兜底。 */
let settleObserver = null
let settleTimer = null

/**
 * 停止正在进行的「到底部校正」。
 *
 * <p>切换会话、用户手动滚动时都要先停掉它：否则上一次会话的校正会在
 * 新会话里继续把滚动条往下拽，把用户正在看的位置抢走。
 */
function stopBottomSettle() {
  if (settleObserver) {
    settleObserver.disconnect()
    settleObserver = null
  }
  if (settleTimer) {
    clearTimeout(settleTimer)
    settleTimer = null
  }
}

/**
 * 滚到消息列表底部，并在布局稳定后重新校正。
 *
 * <p><b>为什么设一次 scrollTop 不够</b>：消息节点用了
 * {@code content-visibility: auto}（见 MessageItem 的样式说明），离屏内容的高度
 * 是 {@code contain-intrinsic-size} 给的<b>估算值</b>。因此设 scrollTop 的那一刻，
 * {@code scrollHeight} 是按估算值算出来的；浏览器随后才把视口附近真正渲染出来，
 * 实际高度往往更大，而 scrollTop 不会自动跟着变——于是就停在离底部一段距离的地方。
 * 来回切会话时每次都是全新节点，这个偏差每次都会出现，只是随内容长短而不同，
 * 看起来就像「有时离底部有点距离」。
 *
 * <p><b>为什么不用固定 setTimeout 补偿</b>：需要等多久取决于内容量与设备性能，
 * 猜短了还是会偏、猜长了又会让用户看到一次迟到的跳动。这里改用 ResizeObserver
 * 观测内容区高度：每次高度变化都重新贴到底部，直到高度不再变化为止。
 *
 * <p>只在原本就「跟随底部」时校正（{@code autoFollow}）：用户主动往上翻时不能抢滚动条。
 */
function scrollToBottom() {
  stopBottomSettle()
  nextTick(() => {
    const el = listEl.value
    if (!el) return
    el.scrollTop = el.scrollHeight
    // 高度稳定前持续校正。用 ResizeObserver 监听内容容器而不是列表本身：
    // 列表高度由布局决定，内容高度才是「离屏消息真正渲染出来」时会变的那一侧。
    const content = el.firstElementChild
    if (!content || typeof ResizeObserver === 'undefined') return
    settleObserver = new ResizeObserver(() => {
      // 校正期间用户可能自己滚上去了：跟随已解除，就不该再拽回底部
      if (!autoFollow.value) {
        stopBottomSettle()
        return
      }
      const box = listEl.value
      if (!box) {
        stopBottomSettle()
        return
      }
      // 只在确实离底部有距离时补，避免无谓的赋值触发额外滚动事件
      const gap = box.scrollHeight - box.scrollTop - box.clientHeight
      if (gap > 1) box.scrollTop = box.scrollHeight
    })
    settleObserver.observe(content)
    // 兜底：内容极高时浏览器可能持续上报尺寸变化（懒加载图片等），
    // 不能让观察器一直挂着——800ms 后无论是否稳定都收掉，之后再变就交给用户操作触发。
    settleTimer = setTimeout(stopBottomSettle, 800)
  })
}

function onListScroll() {
  const el = listEl.value
  if (!el) return
  const dist = el.scrollHeight - el.scrollTop - el.clientHeight
  const following = dist <= FOLLOW_PX
  // 从「跟随」变为「不跟随」= 用户自己滚走了：收掉校正，别再抢滚动条
  if (autoFollow.value && !following) stopBottomSettle()
  autoFollow.value = following
  showJump.value = dist > JUMP_PX
  if (autoFollow.value) lastUserScroll = 0 // 回到底部后恢复跟随
  scheduleSyncActiveAnchor() // 右侧提问导航的「当前阅读位置」跟着滚动走
}

// 用户手动上滑（滚轮）时立刻解除跟随，不等 scroll 事件，避免下一帧被强制拉回底部
function onListWheel(e) {
  if (e.deltaY < 0) {
    autoFollow.value = false
    // 用户开始上翻：立即收掉「到底部校正」，否则它会在下一次尺寸变化时
    // 把滚动条拽回底部，变成「滚上去又被弹下来」
    stopBottomSettle()
  }
  // 手动滚动优先于程序化的落点校正：否则跳转动画还在跑时用户滚不回去
  cancelScrollSettle()
  lastUserScroll = Date.now()
}

function onListTouchStart() {
  cancelScrollSettle()
  lastUserScroll = Date.now()
}

function onListPointerDown() {
  cancelScrollSettle()
  lastUserScroll = Date.now()
}

function jumpToBottom() {
  autoFollow.value = true
  showJump.value = false
  lastUserScroll = Date.now()
  // 与「跳转到某条提问」的落点校正互斥：两套滚动同时跑会互相拉扯
  cancelScrollSettle()
  nextTick(() => {
    const el = listEl.value
    if (el) el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' })
  })
}

function bindListEvents() {
  const el = listEl.value
  if (!el || listElReady) return
  listElReady = true
  el.addEventListener('wheel', onListWheel, { passive: true })
  el.addEventListener('touchstart', onListTouchStart, { passive: true })
  el.addEventListener('pointerdown', onListPointerDown, { passive: true })
}

watch(
  () => messageList.value,
  () => {
    // 消息内容变了：重打搜索高亮（保持当前定位项），并刷新右侧导航的当前项
    scheduleSearchRefresh()
    scheduleSyncActiveAnchor()
    // 距上次用户操作过近时不强拉（用户在滚动/拖动时 AI 仍在输出也不互抢）
    if (!autoFollow.value) return
    if (Date.now() - lastUserScroll < 160) return
    scrollToBottom()
  },
  { deep: true }
)
// ============================================================
// 提问导航（右侧小圆点）与当前阅读位置
// ------------------------------------------------------------
// 每个「用户提问」是一个锚点：右侧一列小点 = 提问地图，
// 悬停看摘要、点击跳转。当前视口里的那条提问高亮成小胶囊。
// ============================================================
const ACTIVE_LINE_PX = 96 // 取「距顶部该距离内」的第一条提问作为当前阅读位置（略低于顶栏）

/** 所有提问锚点的 id（与模板上的 :data-msg-anchor 一一对应）。 */
const userAnchors = computed(() =>
  (messageList.value || []).filter((m) => m?.role === 'user' && m?.content).map((m) => m.id)
)

/** 消息 id → 提问序号（1 起；非提问为 0），用于在 DOM 上打锚点标记。 */
const anchorIndexMap = computed(() => {
  const map = new Map()
  userAnchors.value.forEach((id, i) => map.set(id, i + 1))
  return map
})

/**
 * 右侧导航条目：直接由消息列表派生。
 *
 * <p>为什么不再单独维护一份「提问锚点」：消息已全量加载，messageList 本身就是完整且
 * 与 DOM 一一对应的数据源。之前那套独立锚点会引入更麻烦的问题——新提问先以本地占位 id
 * 进入导航（此时 DOM 上还没有对应节点），等落库后才换成真实 id，中间这段时间
 * 导航末尾会挂着一个点了没反应的幽灵圆点，而且序号也会整体错位。
 *
 * <p>直接派生则不存在同步问题：消息一进列表，导航立刻就有，且 id 必然是真实的。
 */
const railItems = computed(() => {
  // 单次遍历生成：长会话里提问可能上百条，避免在 map 里反复 find（O(n²)）
  const out = []
  for (const msg of messageList.value || []) {
    if (msg?.role !== 'user' || !msg?.content) continue
    const text = String(msg.content).trim()
    const firstLine = text.split('\n')[0].trim()
    out.push({
      id: msg.id,
      index: out.length + 1,
      label: firstLine.length > 40 ? `${firstLine.slice(0, 40)}…` : firstLine,
      excerpt: text.length > 120 ? `${text.slice(0, 120)}…` : text,
      time: msg.time || '',
    })
  }
  return out
})

// 当前阅读到的提问序号（1 起；0 = 不在任何提问处）
const railActiveIndex = ref(0)

/** 同步「当前阅读到第几问」：取视口顶部第一条已滚过的提问序号。 */
function syncActiveAnchor() {
  const el = listEl.value
  if (!el || !userAnchors.value.length) {
    railActiveIndex.value = 0
    return
  }
  const nodes = el.querySelectorAll('[data-msg-anchor]')
  if (!nodes.length) {
    railActiveIndex.value = 0
    return
  }
  const top = el.getBoundingClientRect().top + ACTIVE_LINE_PX
  let index = 0
  nodes.forEach((node) => {
    if (node.getBoundingClientRect().top <= top)
      index = Number(node.dataset.msgAnchorIndex) || index
  })
  railActiveIndex.value = index
}

// 滚动节流：滚动事件很密集，这里用 rAF 合并到每帧最多一次
let activeSyncRaf = 0
function scheduleSyncActiveAnchor() {
  if (activeSyncRaf) return
  activeSyncRaf = requestAnimationFrame(() => {
    activeSyncRaf = 0
    syncActiveAnchor()
  })
}

/** 高亮闪烁：跳转后让目标消息短暂描边，便于在长列表里确认落点。 */
const flashAnchorId = ref(null)
let flashTimer = null
function flashAnchor(id) {
  flashAnchorId.value = null
  if (flashTimer) clearTimeout(flashTimer)
  // 先清空再赋值：连续点同一个点时也能重新触发动画
  nextTick(() => {
    flashAnchorId.value = id
    flashTimer = setTimeout(() => {
      flashAnchorId.value = null
      flashTimer = null
    }, 1200)
  })
}

/**
 * 点击右侧小点：滚到对应提问并高亮闪烁。
 *
 * <p>滚动本身交给 {@code scrollIntoContainer}，它会逐帧重新测量目标位置并逼近
 * （原因见 utils/finder.js 里「落点校正」的说明）：历史会话刚加载时目标上方那些
 * 消息的真实高度还没算出来，一次性算出的落点必然偏上，且偏多少不固定。
 */
function onJumpToQuestion(item) {
  const el = listEl.value
  if (!el || !item?.id) return
  const target = el.querySelector(`[data-msg-anchor="${cssEscape(item.id)}"]`)
  if (!target) return
  // 手动跳转：先解除「钉在底部」的自动跟随，否则下一帧会被拉回底部
  autoFollow.value = false
  showJump.value = true
  lastUserScroll = Date.now()
  // 关掉可能在跑的「到底部校正」，否则它会把滚动条往底部拽
  stopBottomSettle()
  scrollIntoContainer(el, target, { align: 'start', smooth: true })
  flashAnchor(item.id)
  railActiveIndex.value = item.index
}

// ============================================================
// 会话内搜索（Ctrl/Cmd+F）
// ------------------------------------------------------------
// 高亮直接打在已渲染的 DOM 上（见 utils/finder.js），不进入响应式数据，
// 因此不会和流式输出 / v-html 重渲染互相干扰：内容一变就重新打点。
// ============================================================
const searchOpen = ref(false)
const searchKeyword = ref('')
const searchTotal = ref(0)
const searchCurrent = ref(0) // 1 起；0 = 尚未定位
const searchBarEl = ref(null) // 搜索条组件实例：切换会话时用它清空输入框
let searchRaf = 0

/**
 * 包一层「查找自身改 DOM」的操作：期间屏蔽 MutationObserver，避免自激。
 *
 * <p>不能在内部同步改完就立刻复位标志：MutationObserver 的回调是异步批量投递的，
 * 复位后回调才触发，看到的标志又会是 false。所以这里改为「操作后微任务再释放」。
 */
let suppressDepth = 0
function withoutObserving(fn) {
  suppressDepth += 1
  findSelfMutating = true
  try {
    return fn()
  } finally {
    suppressDepth -= 1
    if (suppressDepth <= 0) {
      suppressDepth = 0
      // 延到下一个微任务再解除，确保本次 DOM 变化对应的回调被忽略
      Promise.resolve().then(() => {
        if (suppressDepth === 0) findSelfMutating = false
      })
    }
  }
}

/** 重新按当前关键词打点，并尽量保持原来定位到的那一项。 */
function applySearchHighlight({ keepCurrent = true } = {}) {
  const el = listEl.value
  if (!el) return
  if (!searchKeyword.value) {
    withoutObserving(() => clearFind(el))
    searchTotal.value = 0
    searchCurrent.value = 0
    return
  }
  const prev = keepCurrent ? searchCurrent.value : 0
  const { total, wrapped } = withoutObserving(() => findAndHighlight(el, searchKeyword.value))
  searchTotal.value = total
  if (!total) {
    searchCurrent.value = 0
    return
  }
  // 夹在「已落标记」范围内：短关键词超过上限时，尾部命中没有标记可定位
  searchCurrent.value = Math.min(Math.max(prev || 1, 1), Math.max(wrapped, 1))
  highlightHit(el, searchCurrent.value)
}

/** 展开搜索条（Ctrl+F / 顶栏按钮）。 */
function openSearch() {
  if (!isEditorRoute.value) searchOpen.value = true
}
/** 关闭搜索条并清除全部高亮。 */
function closeSearch() {
  searchOpen.value = false
  searchKeyword.value = ''
  searchTotal.value = 0
  searchCurrent.value = 0
  withoutObserving(() => clearFind(listEl.value))
}

/**
 * 切换会话 / 回到空会话时复位查找与导航状态。
 *
 * <p>消息列表会被整块重建：旧会话的命中计数与「当前第 n 个」若留着，
 * 会与新的 DOM 对不上（显示 3/6 但页面上一个 mark 都没有）。
 * 搜索条本身保持展开，只是输入框一并清空，避免「有关键词却显示无结果」的歧义。
 */
function resetFindState() {
  if (searchRaf) {
    clearTimeout(searchRaf)
    searchRaf = 0
  }
  searchKeyword.value = ''
  searchTotal.value = 0
  searchCurrent.value = 0
  railActiveIndex.value = 0
  flashAnchorId.value = null
  withoutObserving(() => clearFind(listEl.value))
  searchBarEl.value?.resetInput()
}

/** 搜索条输入变化：重新打点并定位到第一处（找不到时给出提示样式）。 */
function onSearch(query) {
  searchKeyword.value = query || ''
  if (!searchKeyword.value) {
    applySearchHighlight({ keepCurrent: false })
    return
  }
  const el = listEl.value
  if (!el) return
  const { total } = withoutObserving(() => findAndHighlight(el, searchKeyword.value))
  searchTotal.value = total
  if (!total) {
    searchCurrent.value = 0
    return
  }
  searchCurrent.value = 1
  // 手动跳到命中处：解除自动跟随，避免被流式输出拉回底部
  autoFollow.value = false
  lastUserScroll = Date.now()
  // 关掉可能在跑的「到底部校正」，避免两套滚动互相拉扯
  stopBottomSettle()
  scrollToHit(el, 1)
}

/** 上一个 / 下一个命中（step = -1 / 1），首尾循环。 */
function onSearchStep(step) {
  if (!searchTotal.value) return
  // 以实际落标记的个数为循环长度：total 可能大于已标记数（超 MAX_HITS 的部分）
  const el = listEl.value
  if (!el) return
  const marks = el.querySelectorAll('mark[data-dsw-find-hit]')
  const span = marks.length || 1
  const next = ((searchCurrent.value - 1 + step + span) % span) + 1
  searchCurrent.value = next
  autoFollow.value = false
  lastUserScroll = Date.now()
  // 同上：先收掉「到底部校正」，否则查找定位会被拽回底部
  stopBottomSettle()
  scrollToHit(el, next)
}

/**
 * 流式输出 / 消息重载后重新打点。
 *
 * <p>只 debounce 一次并保持当前定位项：否则每来一个 token 都把高亮重建一遍，
 * 既浪费性能，也会让「当前命中」在用户眼前乱跳。
 */
function scheduleSearchRefresh() {
  if (!searchKeyword.value) return
  if (searchRaf) return
  searchRaf = setTimeout(() => {
    searchRaf = 0
    applySearchHighlight()
    scheduleSyncActiveAnchor()
  }, 400)
}

// 全局快捷键：都限定「没有其他修饰键」，避免与浏览器/系统快捷键打架
function onGlobalKeydown(e) {
  const key = String(e.key || '').toLowerCase()
  const mod = (e.ctrlKey || e.metaKey) && !e.shiftKey && !e.altKey

  // Ctrl/Cmd+F：打开会话内搜索（接管浏览器自带查找，它搜不到折叠内容且没有计数）
  if (mod && key === 'f') {
    if (isEditorRoute.value) return // 编辑器页有 Monaco 自己的查找
    // 群聊视图下有群内搜索条（见 TeamChat），这里不再抢；交给团队侧处理
    if (inTeamView.value) return
    e.preventDefault()
    openSearch()
    return
  }

  // Ctrl/Cmd+K：聚焦侧栏搜索框（会话多时比用鼠标去点快得多）
  if (mod && key === 'k') {
    if (isEditorRoute.value) return
    e.preventDefault()
    sidebarEl.value?.focusSearch?.()
    return
  }

  // Ctrl/Cmd+N：新建会话（浏览器默认是开新标签页，这里拦下来更符合「在这个应用里工作」的预期）。
  // 只在对话视图生效：编辑器页整页是新标签，不该被抢。
  if (mod && key === 'n') {
    if (isEditorRoute.value) return
    e.preventDefault()
    onNewSession()
    return
  }

  // Esc：逐层收起浮层（搜索条 → 侧栏抽屉 → 设置等弹窗各自的 Esc 由组件自理）
  if (key === 'escape') {
    if (searchOpen.value) {
      closeSearch()
      return
    }
    if (navOpen.value) {
      closeNav()
    }
  }
}
// ---------- 展开/折叠内容后重打标记 ----------
// 思考过程与工具结果用 v-show 折叠：展开后里面的文字应当能被搜到，
// 收起后这些命中又该消失。v-show 切换改的是 style.display，不会重建消息节点，
// 因此这里监听属性变化，变化后重建一次标记。
let findObserver = null
// 抑制标志：我们自己打/清标记也会触发 MutationObserver，
// 不拦住会「标记 → 观察器 → 再标记」无限循环。打点期间置位，结束后释放。
let findSelfMutating = false
function startFindObserver() {
  const el = listEl.value
  if (!el || findObserver || typeof MutationObserver === 'undefined') return
  findObserver = new MutationObserver(() => {
    if (findSelfMutating) return // 本次变化由查找自身造成，忽略
    if (!searchKeyword.value) return // 无搜索词时不做事
    scheduleSearchRefresh()
  })
  findObserver.observe(el, {
    childList: true,
    subtree: true,
    attributeFilter: ['style', 'class'], // v-show 折叠切换改的就是 style.display
  })
}

function stopFindObserver() {
  if (findObserver) {
    findObserver.disconnect()
    findObserver = null
  }
}

// 当前打开的那条会话对象（来自后端，可能是主列表里没有的角色会话）
//
// 为什么不直接从 sessions 里 find：项目群的角色会话被刻意排除在主列表之外
// （否则每建一个群，侧栏就凭空多出十几条同名会话）。但用户点开它时，顶栏、
// 工作区判断、权限显示都需要它自己的信息，所以单独记一份。
const openedSession = ref(null)

const currentSession = computed(() => {
  const opened = openedSession.value
  if (opened && opened.id === sessionId.value) return opened
  return sessions.value.find((s) => s.id === sessionId.value) || null
})
// 当前会话是否处于「生成/输出中」：本端流式发送(sending)、resume 续播或后台轮询到任务时，
// 输入框主按钮应切换为「停止」，让用户切会话回来也能随时中断后台生成
const outputting = computed(() => sending.value || resumeActive.value || bgRunning.value)
// 压缩点之后是否还有新对话：最后一条是压缩摘要时说明没有新内容（避免白点一次「压缩」）
const hasCompressibleContext = computed(() => {
  const list = messageList.value
  if (!list.length) return true // 消息未加载完：交由后端判断
  return list[list.length - 1].role !== 'summary'
})
// 生效的工作区：仅当会话绑定了带根目录路径的工作区（无路径的旧工作区视为未绑定）
//
// 两条来源，顺序不能反：
//   1. 工作区列表里的对象 —— 能拿到 id 与展示名，顶栏、导出等地方都要用；
//   2. 会话自带的 workspacePath —— 项目群的角色会话走这条。它们的沙箱工作区
//      被刻意排除在列表之外（否则侧栏每建一个群就多出十几个同名空分组），
//      只看列表会把它们误判成「未绑定工作区」，界面退回「选择文件夹」引导，
//      输入框也跟着消失。
const currentWorkspace = computed(() => {
  const session = currentSession.value
  const wsId = session?.workspaceId
  if (wsId != null) {
    const ws = workspaces.value.find((w) => w.id === wsId)
    if (ws && ws.path) return ws
  }
  const path = session?.workspacePath
  if (path) {
    // 列表里没有（角色沙箱）：用会话自带的路径兜一个最小可用对象，
    // name 取目录名，与工作区自动命名规则一致
    return { id: wsId ?? null, path, name: path.split(/[\\/]/).filter(Boolean).pop() || path }
  }
  return null
})
// 当前上下文是否缺少工作区文件夹（此时聊天框切换为“选择文件夹”）
const folderPath = computed(() => currentWorkspace.value?.path || pendingPath.value || '')
const needsFolder = computed(() => !folderPath.value)
// 是否允许更换文件夹：
//   · 已选未绑定（草稿态）：直接换掉待绑定的路径；
//   · 已有绑定会话：允许更换（后端 POST /sessions/{id}/workspace 支持改绑）。
//     此前这里只放开草稿态，导致「选错文件夹就只能重建会话重聊」——而选错目录是常事；
//   · 临时会话例外：它的路径由后端生成，换文件夹的语义应走「转正」（Composer 里的独立入口），
//     否则用户会把临时会话直接指到项目目录，看起来像转正但产物并没搬过去。
const folderChangeable = computed(() => {
  if (!folderPath.value) return false
  if (currentSession.value?.temp) return false
  return true
})

// ---------- 文件编辑器页路由：/editor（新标签页打开，?root= 带入工作区目录） ----------
// 它是真正独立的一页：有自己的 monaco 实例与编辑态，不该被对话页的框架与状态机包住，
// 所以仍走整页切换（新标签页打开）。项目群则不同，见下面的 activeTeamUuid。
const isEditorRoute = computed(() => window.location.pathname.startsWith('/editor'))
const editorRoot = computed(() => new URLSearchParams(window.location.search).get('root') || '')

/**
 * 个人中心路由：/profile。
 *
 * <p><b>为什么改用真实路径而不是页面内状态</b>：之前用 profileOpen 这个 ref，
 * 一旦刷新就回到会话页——用户正看着用量统计，一按 F5 就被弹走，很违反直觉。
 * 放进地址栏后刷新、收藏、把链接发给同事都会落到同一页。
 *
 * <p>不用 hash（如 /#/profile）：用户端本来就靠 pathname 做会话/群的路由
 * （见 uuidFromUrl / teamUuidFromUrl），再混一套 hash 会让「后退」行为
 * 出现两种规则；统一走 pathname 只需要在 onPopState 里多一个分支。
 */
const isProfileRoute = computed(() => window.location.pathname === '/profile')

/** 右侧内容区的分栏：概览 / 用量。两者都是 /profile 下的子视图，不影响深链。 */
const profileTab = ref('overview')
/** 右上角「文件编辑器」入口：优先携带当前会话工作区目录，未绑定则打开后自选文件夹。 */
function openEditor() {
  const root = folderPath.value
  const base = location.origin + (import.meta.env.BASE_URL || '/')
  const url = `${base}editor${root ? `?root=${encodeURIComponent(root)}` : ''}`
  window.open(url, '_blank')
}

// ---------- 项目群（团队协作）：在「右侧内容区」内切换，而不是整页跳转 ----------
//
// 为什么不做整页路由：群聊和会话是同一个应用里的两条工作线，用户会在两者之间来回切。
// 整页跳转会把左侧会话列表、输入草稿、滚动位置全部推倒重来，浏览器后退也变成「退出应用」。
// 因此这里只替换 <main> 里的内容区：侧栏、路由栈、会话状态全部保留。
// 地址栏仍然带 /team/{uuid}，深链与刷新都能回到同一个群。
const activeTeamUuid = ref('')
/** 当前是否正在看某个项目群（决定内容区渲染对话区还是群聊）。 */
const inTeamView = computed(() => !!activeTeamUuid.value)

// ---------- 视图切换后的重新绑定 ----------
//
// 群聊与对话区是 v-if / v-else 互斥渲染的：切到群聊时消息列表节点被销毁，切回来是**新的** DOM 节点。
// 而 listElReady 与 findObserver 记的都是旧节点：不复位就会出现「切回会话后滚轮不再解除自动跟随、
// 展开折叠后搜索高亮不再重打」这类只有来回切过才复现的问题。
watch(inTeamView, (inTeam) => {
  if (inTeam) {
    // 离开对话区：旧节点即将销毁，先把观察器与绑定标记复位
    stopFindObserver()
    listElReady = null
    return
  }
  // 回到对话区：等新节点挂载后重新绑定事件与观察器
  nextTick(() => {
    bindListEvents()
    startFindObserver()
  })
})

/**
 * 进入某个项目群：断开会话侧的后台流，其余状态（会话列表/草稿）原样保留。
 *
 * <p>点同一个群时不重复做一遍断开动作：否则用户在群视图里连点两下侧栏，
 * 会把正在 resume/轮询中的会话任务莫名断掉（后端还在跑，但本端状态被清）。
 */
async function openTeam(uuid) {
  if (!uuid || uuid === activeTeamUuid.value) return
  closeNav()
  // 会话侧的后台生成在群聊里没有展示位：这里只断开本端读取，后端任务照常跑完落库
  stopResume()
  stopBgPoll()
  stopLocalStream()
  activeTeamUuid.value = uuid
  pushPath(`/team/${uuid}`)
  // 记下「上次停在哪个群」：下次直接打开首页（根路径）时据此回到同一个群
  saveLastView({ type: 'team', uuid })
}

/**
 * 退出群聊回到对话区。
 *
 * <p>回到「进入群聊前停留的那个会话」，而不是列表里最新的一条：
 * 进群时会刻意保留 sessionId（见 openTeam），就是为了退出时能原地返回。
 * 若退回「最新会话」，用户从会话 A 进群再退出会莫名落到另一个会话上，
 * 原本的对话上下文当场丢失，只能自己在侧栏里重新找回来。
 *
 * <p>原会话已不可用（被删 / 后端查不到）时才退回最新会话，再不行回到新建草稿。
 * 退出后地址栏由 openSession / resetToEmpty 改成 /session/{uuid} 或 /，
 * 所以用户按后退键仍能回到刚才那个群。
 */
async function closeTeam() {
  if (!activeTeamUuid.value) return
  activeTeamUuid.value = ''
  const back = sessionId.value
  if (back != null) {
    const local = sessions.value.find((s) => s.id === back)
    if (local) {
      await openSession(local)
      return
    }
    // 角色会话不在主列表里：按 id 取一次，取不到再走兜底
    try {
      const fetched = await api.getSession(back)
      if (fetched) {
        await openSession(fetched)
        return
      }
    } catch (e) {
      console.warn('closeTeam: 恢复原会话失败，回退到最新会话:', e)
    }
  }
  const latest = sessions.value[0]
  if (latest) await openSession(latest)
  else resetToEmpty()
}

/** 打开工作区导出弹窗：入口来自顶栏（当前会话工作区）或侧栏工作区分组头。 */
function onOpenExport(ws) {
  const path = ws?.path || currentWorkspace.value?.path || ''
  if (!path) {
    showMessage('请先为会话选择工作区文件夹，再导出', 'error')
    return
  }
  exportTarget.value = {
    path,
    // 侧栏传入的是工作区对象；顶栏入口用当前工作区名兜底
    name: ws?.name || currentWorkspace.value?.name || '',
  }
  exportOpen.value = true
}

const headerTitle = computed(() => {
  if (currentSession.value) return currentSession.value.title || '新会话'
  const parts = folderPath.value.split(/[\\/]/).filter(Boolean)
  return parts.length ? parts[parts.length - 1] : '新会话'
})

// ---------- 地址栏路由：/ 空会话（草稿），/session/:uuid 指定会话，/team/:uuid 项目群 ----------
function uuidFromUrl() {
  const m = window.location.pathname.match(/^\/session\/([0-9a-fA-F-]{36})$/)
  return m ? m[1] : null
}

/** 路由里的项目群 uuid（/team/{uuid}）：用于刷新页面或深链直接回到该群。 */
function teamUuidFromUrl() {
  const m = window.location.pathname.match(/^\/team\/([0-9a-fA-F-]{36})$/)
  return m ? m[1] : ''
}

/** 统一的地址栏写入：同路径不重复 push，避免后退键里塞满重复项。 */
function pushPath(path) {
  if (window.location.pathname !== path) {
    history.pushState(null, '', path)
  }
}

function navigateTo(uuid) {
  pushPath(uuid ? `/session/${uuid}` : '/')
}

// ---------- 上次访问的视图：重新打开首页时回到同一处 ----------
//
// 为什么需要它：地址栏已经能表达「当前在哪个视图」，但用户常常直接访问根路径 /
// （收藏夹、输入域名、关掉标签页后重新打开），此时 URL 里没有任何 uuid。
// 若一律回退到「最近一个普通会话」，一直在项目群里干活的人每次打开都得重新找回位置。
// 这里把最近一次真正进入的视图记下来，只在 URL 没有指定目标时生效。
const LAST_VIEW_KEY = 'dsw-last-view'

/** 记录上次访问的视图（{ type: 'team'|'session', uuid }；传 null 清除）。 */
function saveLastView(view) {
  try {
    if (view && view.uuid) localStorage.setItem(LAST_VIEW_KEY, JSON.stringify(view))
    else localStorage.removeItem(LAST_VIEW_KEY)
  } catch {
    /* 存储不可用（隐私模式等）时忽略：只是少一次自动恢复 */
  }
}

/** 读取上次访问的视图；内容不合法或不存在时返回 null。 */
function loadLastView() {
  try {
    const raw = localStorage.getItem(LAST_VIEW_KEY)
    if (!raw) return null
    const view = JSON.parse(raw)
    if (!view || typeof view.uuid !== 'string' || !view.uuid) return null
    if (view.type !== 'team' && view.type !== 'session') return null
    return view
  } catch {
    return null
  }
}

/**
 * 按上次访问的视图恢复；目标已不存在（被删除、群表未建）时返回 false，
 * 由调用方继续走原有默认规则，避免把用户卡在一个空视图上。
 */
async function restoreLastView() {
  const view = loadLastView()
  if (!view) return false
  if (view.type === 'team') {
    if (!teams.value.some((t) => t.uuid === view.uuid)) return false
    await openTeam(view.uuid)
    return true
  }
  const session = sessions.value.find((s) => s.uuid === view.uuid)
  if (!session) return false
  await openSession(session)
  return true
}

function hhmm() {
  return new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
}
/**
 * 首屏加载会话消息（一次取全量）。
 *
 * <p>曾试过改成游标分页以缩小首屏响应体，但分页会牵出多处耦合问题
 * （「加载更早」与消息列表的分支互斥、提问导航覆盖不全、跳转目标未加载等），
 * 实际可用性反而下降。这里改回全量加载：逻辑最简单、行为最可预期。
 */
async function loadMessages(id) {
  if (!id) return
  const seq = ++messageLoadSeq
  loading.value = true
  try {
    const { items } = await api.getMessages(id)
    // 请求返回时若已切到其它会话（或又发起了更新的加载），本次结果直接丢弃：
    // 否则上一个会话的消息（如刚落库的压缩摘要卡片）会被写进当前会话，造成跨会话串数据
    if (seq !== messageLoadSeq || id !== sessionId.value) return
    messageList.value = items || []
    // 提问导航由 messageList 直接派生（见 railItems），这里无需额外同步
    // 新加载的会话默认展示最新消息
    autoFollow.value = true
    showJump.value = false
    lastUserScroll = 0
    scrollToBottom()
    // 消息就绪（含后台任务结束后的重新拉取）：同步一次上下文占用
    refreshContextNow()
    // 尝试续播该会话的后台生成任务（页面刷新 / 切会话回来）。
    // 传 true：本次 messageList 刚由 loadMessages 用库内容重建，后端应从「已落库水位」续播，
    // 否则会把整轮事件从头重放，与库内过程行叠成两份。
    startResume(id, true)
    // 消息就绪后同步该会话的版本快照：让「本轮改动」提示与回复一起出现，
    // 而不是等用户去点顶栏历史才发现有变更
    refreshTurnCommits()
  } catch (e) {
    if (seq !== messageLoadSeq || id !== sessionId.value) return
    // 加载失败：清空并复位，避免残留上一会话的消息造成跨会话数据可见
    console.warn('loadMessages failed:', e)
    messageList.value = []
    stopBgPoll()
    stopResume()
  } finally {
    // 仅最新一次加载负责收起「加载中」提示，过期请求不得改写
    if (seq === messageLoadSeq) loading.value = false
  }
}

// 为什么按消息 id 而不是按时间：同一会话可能有多轮、甚至一轮里多条过程行，
// 只有消息 id 能精确表达「这条回复总共改了哪些文件」。快照提交时后端会把消息 id
// 写进提交尾注（见 VersionControlService#endTurn），这里据此建立映射。
//
// 数据来源是 /version/session-commits：一次请求拿全该会话的快照（含 fileCount），
// 不需要为每条快照再查一次文件清单——长会话下这点尤其重要。

/** messageId → 快照概要（仅在当前会话内有效，切换会话时整体替换）。 */
const turnCommits = ref(new Map())
// 拉取序号：切会话/连续刷新时丢弃过期响应，避免把上一个会话的映射写进来
let turnCommitsSeq = 0

/**
 * 拉取当前会话的版本快照并按消息 id 建索引。
 *
 * <p>全程静默失败：版本管理是旁路能力，没装 git、仓库未初始化、接口报错都不应
 * 在对话界面留下任何痕迹（用户仍然可以点顶栏「版本历史」手动查看）。
 */
async function refreshTurnCommits() {
  const sid = sessionId.value
  const wsPath = currentWorkspace.value?.path || ''
  if (!sid || !wsPath) {
    turnCommits.value = new Map()
    return
  }
  const seq = ++turnCommitsSeq
  try {
    const data = await api.getSessionCommits(wsPath, sid, 0)
    if (seq !== turnCommitsSeq || sid !== sessionId.value) return
    const map = new Map()
    for (const c of data?.commits || []) {
      // 只有带 messageId 的快照才能落到具体回复上；旧快照没有该尾注，直接跳过
      if (c?.messageId == null) continue
      map.set(String(c.messageId), c)
    }
    turnCommits.value = map
  } catch (e) {
    if (seq === turnCommitsSeq) turnCommits.value = new Map()
    console.warn('getSessionCommits failed:', e)
  }
}

// 轮次结束后等待快照的重试节奏（毫秒）。
//
// 为什么需要重试：后端为了不拖慢对话，是在 SSE 收尾之后才异步提交 git 快照的
// （见 ChatStreamService#snapshotAfterTurn），因此前端收到 done 的瞬间快照通常还没落库。
// 只查一次会让「本轮改动」提示在最该出现的时刻恰好不出现，过一会儿刷新才冒出来。
const TURN_COMMIT_RETRY_DELAYS = [600, 1400, 2600]

/**
 * 轮次结束后刷新快照映射，直到出现「本轮新快照」或重试用尽。
 *
 * @param sid 归属会话：期间切走则立即停止，避免为旧会话反复打接口
 * @param baseCount 本轮开始前该会话的快照条数（用于判断是否出现了新快照）
 */
async function refreshTurnCommitsAfterTurn(sid, baseCount) {
  for (const delay of TURN_COMMIT_RETRY_DELAYS) {
    await new Promise((resolve) => setTimeout(resolve, delay))
    if (sid !== sessionId.value) return
    await refreshTurnCommits()
    if (sid !== sessionId.value) return
    if (turnCommits.value.size > baseCount) return // 新快照已出现，无需继续等待
  }
}

/**
 * 某条消息对应的变更快照概要；没有则返回 null（模板据此不渲染提示）。
 *
 * <p>用 computed 不行——它是按 message.id 动态取值的，这里用普通函数即可，
 * 通过 turnCommits 的响应式依赖触发重渲染。
 */
function turnCommitOf(message) {
  if (!message?.id) return null
  return turnCommits.value.get(String(message.id)) || null
}

/**
 * 惰性拉取某条快照的变更文件清单（供聊天区域的变更提示卡展开时使用）。
 *
 * <p>只在用户点开时才调用：多数用户只看一眼「改了几个文件」，
 * 没必要为每条历史回复都发一次请求。
 */
async function loadTurnFiles(commit) {
  const wsPath = currentWorkspace.value?.path || ''
  if (!wsPath || !commit?.hash) return []
  const detail = await api.getVersionCommit(wsPath, commit.hash)
  return detail?.files || []
}

function onOpenVersionFromMessage(payload) {
  const hash = String(payload?.hash || '')
  versionFocus.value = hash ? { hash, path: String(payload?.path || '') } : null
  versionOpen.value = true
}

/**
 * 顶栏「版本历史」入口：不带定位目标，由弹窗按默认规则选中最新一条对话快照。
 *
 * <p>必须先清掉 versionFocus：否则从某轮回复点开后再关闭、改点顶栏，
 * 弹窗会仍然停在上一次定位的那条旧快照，看起来像「刷新没生效」。
 */
function onOpenVersionFromHeader() {
  versionFocus.value = null
  versionOpen.value = true
}

// ---------- 后台生成任务追踪：断线/刷新后的降级兜底（resume 续播不可用时轮询） ----------
function stopBgPoll() {
  stopSyncSid = null // 停止任意轮询即视为「停止后同步」结束
  if (bgPollTimer) {
    clearInterval(bgPollTimer)
    bgPollTimer = null
  }
  bgRunning.value = false
}

/**
 * 查询该会话后端是否仍有进行中的生成任务。
 *
 * <p>用于「流在没有任何终止事件的情况下结束」的兜底判断：任务还在跑就接续展示，
 * 已结束则直接与库内状态对齐（见 onSend 的收尾）。
 */
async function currentRunning(sid) {
  if (!sid) return false
  try {
    return !!(await api.getCurrentStatus(sid))?.running
  } catch (e) {
    console.warn('getCurrentStatus failed:', e)
    return false
  }
}

function startBgPoll(sid) {
  // 已有更积极的停止后同步轮询（startBgPollThenSync）在跑时，不再叠加普通轮询
  if (stopSyncSid === sid) return
  stopBgPoll()
  if (sid !== sessionId.value) return
  const tick = async () => {
    if (!bgPollTimer || resumeActive.value) return
    if (sid !== sessionId.value || sending.value) return
    let running = false
    try {
      running = !!(await api.getCurrentStatus(sid))?.running
    } catch (e) {
      running = false
    }
    if (running) {
      bgRunning.value = true
      return
    }
    if (bgRunning.value) {
      // 后台任务已结束：拉取最新消息（含刚落库的回复），随后可继续对话
      stopBgPoll()
      await loadMessages(sid)
      refreshSessions()
      return
    }
    stopBgPoll()
  }
  bgPollTimer = setInterval(tick, 2500)
  tick()
}

/**
 * 停止后台生成后等待任务真正结束（较常规轮询更积极）：running 一结束就拉取最新消息，
 * 用后端已落库的内容替换界面上的 resume 占位/部分内容，避免中断后本地占位残留。
 */
function startBgPollThenSync(sid) {
  stopBgPoll()
  if (!sid || sid !== sessionId.value) return
  stopSyncSid = sid
  const tick = async () => {
    if (!bgPollTimer || resumeActive.value) return
    if (sid !== sessionId.value || sending.value) return
    let running = false
    try {
      running = !!(await api.getCurrentStatus(sid))?.running
    } catch (e) {
      running = false
    }
    if (running) {
      bgRunning.value = true
      return
    }
    // 任务已结束：拉取最新消息（含中断时已落库的内容）并刷新会话列表
    stopBgPoll()
    await loadMessages(sid)
    refreshSessions()
  }
  bgPollTimer = setInterval(tick, 800)
  tick()
}

// ---------- resume 续播：把正在后台生成的这一轮“接着展示”（先回放已产生事件，再继续实时增量） ----------
function stopResume() {
  if (resumeAbort) {
    resumeAbort.abort()
    resumeAbort = null
  }
  resumeActive.value = false
}

/** 清除「停止」的兜底定时器（重发 / 切会话 / 删除时必须先取消，否则会误杀新请求）。 */
function clearStopFallback() {
  if (stopFallbackTimer) {
    clearTimeout(stopFallbackTimer)
    stopFallbackTimer = null
  }
}

/**
 * 断开本地进行中的流式读取并复位发送状态（不通知后端取消）：
 * 后台生成任务会继续执行并落库，切回该会话时由 resume / 轮询继续展示。
 * 同时令旧请求的收尾不再影响新请求（seq 失效）。
 */
function stopLocalStream() {
  clearStopFallback()
  sendSeq += 1
  if (streamAbort) {
    streamAbort.abort()
    streamAbort = null
  }
  const cur = messageList.value.find((m) => m.streaming)
  if (cur) {
    cur.streaming = false
    cur.stopped = true
  }
  sending.value = false
}

function listSignature(list) {
  return list.map((m) => `${String(m.id)}:${(m.content || '').length}`).join('|')
}

// ---------- 直播过程行：按 SSE round_start 把每轮模型增量归组成一行（思考/播报/工具） ----------
// 归组规则本身在 utils/streamRows.js 里（含四条不变量），这里只负责把它接到响应式数组上。

/** 行的稳定 key 生成器：单调递增，保证同一行自始至终不变。
 *
 * <p>不能用数组下标：插入补充行会让下标整体位移，Vue 按 key 复用 DOM 时
 * 就会把「新第 3 行」接到「旧第 3 行」的节点上，于是思考块的展开状态、滚动位置
 * 甚至文本都会串位（补充说明重叠就是这么来的）。
 */
let streamRowSeq = 0
function nextRowKey() {
  streamRowSeq += 1
  return `row-${streamRowSeq}`
}

// 以下四个包装只做「拿到 rows 数组」这一步，其余逻辑全在 streamRows.js。
// 保留包装而不是在调用点直接调模块：rows 需要懒初始化（首条事件到达时才建），
// 把这段样板收在这里，调用点就只剩一行、也更容易看出「这一行在做什么」。

function rowsOf(m) {
  if (!Array.isArray(m.rows)) m.rows = []
  return m.rows
}

function ensureStreamRow(m) {
  return ensureOpenRow(rowsOf(m), nextRowKey)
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
async function syncIfChanged(sid, preSig) {
  if (!sid || sid !== sessionId.value) return false
  try {
    const { items } = await api.getMessages(sid)
    if (listSignature(items) !== preSig) {
      messageList.value = items
      return true
    }
  } catch (e) {
    // 拉取失败忽略
  }
  return false
}

function ensureResumePlaceholder() {
  const ph = reactive({
    id: `r-${Date.now()}`,
    role: 'assistant',
    model: 'deepseek-v4-flash',
    time: hhmm(),
    content: '',
    reasoning: null,
    tools: null,
    stats: null,
    deliverables: null,
    sshSummary: null,
    streaming: true,
    stopped: false,
  })
  messageList.value.push(ph)
  return ph
}

/**
 * 续播某个会话正在后台跑的回合。
 *
 * @param {number} sid 会话 id
 * @param {boolean} [loadedFromDb] 调用方是否刚拉过该会话的消息列表。
 *   切走又切回时 messageList 已经是库内内容，此时必须传 true：后端据此从「已落库水位」
 *   续播，只补还没落库的那一段；否则会把整轮事件从头重放，与库内过程行叠成两份
 *   （就是「输出增量之后又把全量会话记录输出一遍」）。
 */
async function startResume(sid, loadedFromDb = false) {
  stopResume()
  stopBgPoll()
  if (!sid || sending.value) return
  resumeActive.value = true
  const preSig = listSignature(messageList.value)
  // 本端已经收到哪个事件：带上它，后端只补缺失的那一段，而不是整轮重放
  const cursor = streamCursors.get(sid) || ''
  let ph = null
  let settled = false
  const ac = new AbortController()
  resumeAbort = ac

  const ensurePh = () => {
    if (!ph) ph = ensureResumePlaceholder()
    return ph
  }

  const handlers = {
    // 游标：后端每条业务事件都带 id（<runId>-<seq>），收到就记下来，
    // 下次断线/切会话回来时只补缺口。
    __cursor: (id) => streamCursors.set(sid, id),
    round_start: () => {
      beginStreamRound(ensurePh())
      scheduleContextRefresh()
    },
    reasoning_start: (d) => {
      ensurePh().reasoning = { summary: d.summary }
    },
    reasoning_step: (d) => {
      pushThinkLine(ensurePh(), d.detail)
      scheduleContextRefresh()
    },
    tool: (d) => {
      pushStreamTool(ensurePh(), d)
      scheduleContextRefresh()
    },
    message_delta: (d) => {
      pushStreamText(ensurePh(), d.text)
      scheduleContextRefresh()
    },
    // 生成过程中追加的补充说明：由后端广播（带内容），直播与续播都走这里插入。
    // 以前这句只有「发送方本地插一行」，一旦切走会话就再也找不到，只能等本轮结束做全量同步。
    supplement: (d) => {
      if (!d?.content) return
      insertSupplementInto(ensurePh(), d.content)
    },
    // 远程操作总结（断线续播时同样要能看到）
    ssh_summary: (d) => {
      if (d?.summary) ensurePh().sshSummary = d.summary
    },
    stats: (d) => {
      if (ph) ph.stats = d
    },
    // 心跳仅保活，界面无需呈现
    heartbeat: () => {},
    // 续播缓冲被环形上限截断：本地拼出来的内容已缺少开头一段，
    // 直接与服务端对齐（拉一次全量消息），而不是继续用不完整的过程行往下拼
    log_truncated: () => {
      logTruncatedAlign(sid)
    },
    // 断线期间的游标已不在服务端的回放缓冲里：缺口内容只能以库为准。
    // 此时若还没有直播占位，直接拉一次全量；有占位则等本轮结束由收尾同步对齐。
    replay_gap: (d) => {
      console.warn('resume gap:', d)
      logTruncatedAlign(sid)
    },
    // 非致命提示（如输出被长度上限截断）
    notice: (d) => {
      if (ph && d?.message) pushStreamText(ph, `\n\n> ${d.message}`)
    },
    done: () => {
      settled = true
      if (ph) ph.streaming = false
      streamCursors.delete(sid) // 本轮结束：游标作废，下一轮从头开始
    },
    stopped: () => {
      settled = true
      if (ph) {
        ph.streaming = false
        ph.stopped = true
      }
      streamCursors.delete(sid)
    },
    error: (d) => {
      settled = true
      if (ph) {
        ph.streaming = false
        ph.content += `\n\n> 出错了：${d.message}`
      }
      streamCursors.delete(sid)
    },
  }

  try {
    await resumeChat(sid, handlers, { signal: ac.signal, cursor, loaded: loadedFromDb })
  } catch (e) {
    // 连接被中止或后端不支持续播：退回轮询兜底
    if (resumeAbort === ac) startBgPoll(sid)
  } finally {
    resumeActive.value = false
    resumeAbort = null
    if (!ph) {
      // 无进行中任务：若 DB 恰好在加载后新增了回复，做一次同步保持一致
      syncIfChanged(sid, preSig)
      return
    }
    if (settled) {
      // 续播收尾：改用服务端落库的过程式消息展示，保证与刷新后一致
      await syncMessagesToServer(sid)
      refreshContextNow() // 续播收尾：占用以后端落库的最终内容为准
      refreshSessions()
      // 续播结束同样补一次快照同步：用户可能是刷新页面后回来接续的，
      // 此时本轮快照刚提交不久，正好借这次机会挂到对应回复下
      refreshTurnCommits()
      return
    }
    // 异常收尾（如被取消/断连）：先强制与库对齐。
    //
    // 为什么从「syncIfChanged 有条件替换」改成「对齐优先」：续播占位里的内容与库里
    // 本轮已落库的过程行是两份来源，一旦连接异常结束、而库里内容恰好没变化，
    // 有条件替换不会触发，屏幕上就留着两份并存的内容——正是「重叠」最难消失的形态。
    setTimeout(async () => {
      if (sid !== sessionId.value) return
      await syncMessagesToServer(sid)
      const stillRunning = await currentRunning(sid)
      if (stillRunning) startBgPoll(sid)
    }, 300)
  }
}

/** 打开指定会话并同步地址栏；深链会话不在本地列表时补插，保证分组与标题一致。 */
async function openSession(session) {
  // 从群聊点回某个会话：内容区要先退出群视图，否则会话会渲染在隐藏的对话区里
  activeTeamUuid.value = ''
  stopResume()
  stopBgPoll()
  stopLocalStream() // 断开当前会话的本地流式读取（后台任务继续，切回时经 resume 续播）
  clearContextRefresh() // 切换会话：丢弃旧会话待执行的占用刷新
  resetFindState() // 消息列表将重建：旧的查找计数/高亮不能带过来
  sessionId.value = session.id
  openedSession.value = session
  pendingPath.value = ''
  // 刚创建的会话要立刻出现在侧栏，所以不在列表里就补进去；
  // 但项目群的角色会话例外：它属于「项目群 → 某个群」这一层，混进主列表就会
  // 变成用户点一次就永久多出一条的脏数据（正是这次要根治的问题）。
  if (!isTeamRoleSession(session.id) && !sessions.value.some((s) => s.id === session.id)) {
    sessions.value.unshift(session)
  }
  navigateTo(session.uuid)
  // 记下「上次停在哪个会话」：下次直接打开首页（根路径）时据此回到同一个会话
  saveLastView({ type: 'session', uuid: session.uuid })
  await loadMessages(session.id)
}

/** 回到空会话（新会话草稿）：仅清空本地状态并跳转 /，不创建后端记录。 */
function resetToEmpty() {
  activeTeamUuid.value = ''
  stopResume()
  stopBgPoll()
  stopLocalStream()
  sessionId.value = null
  openedSession.value = null
  clearContextRefresh() // 回到空会话草稿：不再刷新上一个会话的占用
  resetFindState() // 消息已清空：右侧导航与查找命中一并复位
  pendingPath.value = ''
  messageList.value = []
  autoFollow.value = true
  autoFollow.value = true
  showJump.value = false
  // 令仍在飞的会话消息加载请求作废，并收起「加载中」（否则它的收尾会被序号守卫拦下）
  messageLoadSeq += 1
  loading.value = false
  // 回到空会话草稿：清掉游标缓存，避免同一会话后来新一轮时误用旧游标
  streamCursors.clear()
  navigateTo(null)
}

async function refreshSessions() {
  try {
    const { items } = await api.getSessions()
    sessions.value = items
    // 当前打开的会话若在主列表里，用最新数据覆盖（重命名/改权限后顶栏才不会显示旧值）。
    const opened = openedSession.value
    if (opened) {
      const fresh = items.find((s) => s.id === opened.id)
      if (fresh) {
        openedSession.value = fresh
      } else {
        // 主列表里找不到。但这不能直接判定为「被删除」：
        // 项目群的角色沙箱会话本来就被后端排除在主列表之外（SessionService.excludeTeamSessions），
        // 而 SessionVO 里也没有可用于区分的字段。
        // 因此改为「直接问后端这个会话还在不在」——权威、且对沙箱会话同样成立。
        await verifyOpenedSessionStillExists(opened)
      }
    }
  } catch (e) {
    console.warn('getSessions failed:', e)
  }
}

/**
 * 核实当前打开的会话是否仍然存在。
 * 核实当前打开的会话是否仍然存在。
 *
 * <p>为什么不靠主列表判断：群角色沙箱会话不在列表里，会被误判成已删除。
 * 直接查单条（GET /sessions/{id}）才能区分「被删了」与「本来就不在列表里」。
 *
 * <p>注意后端 {@code SessionService.get} 不检查 deleted_at（它在「最近删除」里仍要可见），
 * 所以「查得到」不等于「还活着」：还要看返回的 deletedAt。
 * 但 SessionVO 目前没有把 deletedAt 下发，因此这里用「列表里没有 + 单条查得到」
 * 作为「多半是沙箱会话」的判据，只有 404 才确定是彻底删除。
 */
async function verifyOpenedSessionStillExists(opened) {
  try {
    // 注意：后端把「软删除」等同于「不存在」——SessionService.require 对
    // deleted_at 非空的记录直接抛 404。所以管理员删掉的会话在这里会得到 404，
    // 不需要再判断什么 deleted 标记（VO 上那个字段留给列表场景，此处用不到）。
    const fresh = await api.getSession(opened.id)
    // 仍在（多半是群沙箱会话，它本来就不在主列表里）：只更新数据，不退出
    openedSession.value = fresh
  } catch (e) {
    if (e.status === 404) {
      handleCurrentSessionRemoved(opened)
      return
    }
    // 其它错误（网络抖动等）不做处理：不能因为一次请求失败就把用户踢出会话
    console.warn('核实会话是否存在失败:', e)
  }
}
/**
 * 当前打开的会话已被删除：退出该会话、刷新列表、提示用户。
 *
 * <p>为什么要「退出该会话」而不是留在原地：会话已经不存在，
 * 后续任何操作（发消息、导出、看上下文占用）都会 404。
 * 留在原地只会让用户反复撞到"未知错误"。
 *
 * <p>复用 {@link resetToEmpty} 而不是自己拼清理：它已经处理了
 * 停止续播/后台轮询/本地流、清空消息、复位查找状态、作废在途加载等一整套收尾，
 * 手写一遍必然漏项（这正是「删除后界面还能继续用」的成因之一）。
 */
function handleCurrentSessionRemoved(removed) {
  const title = removed.title ? `「${removed.title}」` : '当前会话'
  resetToEmpty()
  showMessage(`${title}已被删除，已为你退出该会话`, 'info')
  // 主动再拉一次列表，让侧栏立刻反映删除（轮询可能有几秒延迟）
  refreshSessions()
}

// ---------- 会话运行状态兜底轮询 ----------
//
// 侧栏的「正在生成」小绿点读的是后端下发的 running 字段，而切换会话本身不会中断后台生成：
// 用户切走后，本端既没有那条 SSE 也没有轮询，绿点就会一直停在切走那一刻。
// 这里与项目群的兜底轮询同一套思路——只要还有会话在跑就定时重拉列表，全停下自动收手；
// 代价是一次轻量 GET，换来「哪个会话还在干活」始终准确。
const SESSION_POLL_MS = 4000
let sessionPollTimer = null

/** 是否还有任意一个会话在后台生成（决定兜底轮询要不要继续跑）。 */
function anySessionRunning() {
  return sessions.value.some((s) => !!s.running)
}

function stopSessionPoll() {
  if (sessionPollTimer) {
    clearInterval(sessionPollTimer)
    sessionPollTimer = null
  }
}

function startSessionPoll() {
  if (sessionPollTimer) return
  sessionPollTimer = setInterval(async () => {
    if (document.hidden) return // 后台标签页不轮询，回来时由 visibilitychange 补一次
    await refreshSessions()
    if (!anySessionRunning()) stopSessionPoll() // 全部跑完：自行收手
  }, SESSION_POLL_MS)
}

/**
 * 有会话开始生成就启动轮询，全部停下就停止。
 *
 * <p>本端自己发消息时要立刻置位（见 markSessionRunning），否则要等一次后端往返
 * 才会亮起绿点；本端结束后同样立刻清除，不必等下一次轮询。
 */
watch(anySessionRunning, (running) => {
  if (running) startSessionPoll()
  else stopSessionPoll()
})

/**
 * 本地即时更新某个会话的「正在生成」标记。
 *
 * <p>只改内存里的列表项：真正的权威状态在后端，下一次 refreshSessions 会覆盖它。
 * 这样做是为了让绿点在点击发送的瞬间就亮起/熄灭，而不是等 4 秒轮询。
 */
function markSessionRunning(id, running) {
  if (id == null) return
  const target = sessions.value.find((s) => s.id === id)
  if (target) target.running = !!running
  const opened = openedSession.value
  if (opened && opened.id === id) opened.running = !!running
}

/**
 * 按后端同样的规则生成标题（首行、最多 20 字）：用于发送瞬间即时更新侧栏标题，
 * 不必等这一轮回复结束（后端在收到消息时就已完成命名，见 SessionService#onMessage）。
 */
function summarizeTitle(text) {
  const firstLine = String(text || '')
    .split('\n')[0]
    .trim()
  if (!firstLine) return ''
  return firstLine.length > 20 ? firstLine.slice(0, 20) + '…' : firstLine
}

/** 未命名会话在用户发出第一条消息时本地即时命名；服务端标题随后拉取回来时与之相同。 */
function applyLocalTitle(id, text) {
  const session = sessions.value.find((s) => s.id === id)
  if (!session || (session.title && session.title !== '新会话')) return
  const title = summarizeTitle(text)
  if (title) session.title = title
}

/** 回复结束后用服务端落库的消息替换本地占位：过程式行（思考/播报/工具逐轮）以真实顺序展示。 */
async function syncMessagesToServer(sid) {
  if (!sid || sid !== sessionId.value) return
  try {
    const { items } = await api.getMessages(sid)
    messageList.value = items
    autoFollow.value = true
    showJump.value = false
    scrollToBottom()
  } catch (e) {
    console.warn('syncMessagesToServer failed:', e)
  }
}

/**
 * 后端续播缓冲被环形上限截断时的对齐。
 *
 * <p>为什么需要「对齐」而不是简单忽略：{@code log_truncated} 表示本轮产生的事件数超过了
 * 进程内事件日志的上限，更早的那些事件在断线重连时<b>不会</b>再被回放。直播时看不出问题
 * （事件是逐条推来的，本地状态是完整的），但用户一刷新，拼出来的过程就少了开头一段——
 * 表现为「刚才明明看到一大段思考和一串工具卡，刷新后没了」。
 *
 * <p>处理方式是拉一次全量消息：进程内事件日志只是续播用的临时缓冲，
 * 真正持久化的始终是 {@code chat_message}，以它为准即可对齐。
 *
 * <p>不打断正在进行的直播：只在直播之外把列表替换成服务端版本，随后的增量事件
 * 仍会正常追加到最新的那条消息上。每个会话每次运行最多触发一次，因为后端也只通知一次。
 */
function logTruncatedAlign(sid) {
  if (!sid || sid !== sessionId.value) return
  // 本轮已经有本地的流式占位行：此时整体替换会打断正在显示的直播内容，
  // 因此只在「当前没有流式占位」时直接替换；有占位时留到本轮结束由 syncMessagesToServer 收尾。
  const streaming = messageList.value.some((m) => m.streaming)
  if (streaming) {
    // 让用户知道「更早的过程不会再回放」，不必去反复刷新排查
    showMessage('本轮内容较多，较早的过程已不再用于断线续播；如需完整内容请查看会话记录')
    return
  }
  syncMessagesToServer(sid)
}

async function refreshWorkspaces() {
  try {
    const { items } = await api.getWorkspaces()
    workspaces.value = items
  } catch (e) {
    console.warn('getWorkspaces failed:', e)
  }
}
/**
 * 刷新项目群列表（团队协作）。
 *
 * <p>失败只打日志：团队协作是「加分项」能力，后端未执行 team_* 建表脚本时该接口会 500，
 * 此时对话主流程必须照常可用，不能因为侧栏拉不到群列表就整页报错。
 *
 * <p><b>失败时保留上一次的列表，不清空</b>：这个函数现在会被群进度兜底轮询反复调用，
 * 一旦把「接口抖动」当成「一个群都没有」，侧栏就会每隔几秒闪一次空列表——
 * 比停在旧数据上难受得多。真的没有群时接口会正常返回空数组，那条路径照样能清空。
 */
async function refreshTeams() {
  try {
    const { items } = await api.getTeams()
    teams.value = items || []
  } catch (e) {
    console.warn('getTeams failed（保留上一份群列表）:', e)
  }
}

// ---------- 群进度兜底轮询 ----------
//
// 侧栏的群进度（「第 2/5 步 · 正在做什么」+ 小绿点）只有一条数据通路：
// 当前打开的那个群页面用 SSE 推 team-update。于是有两个覆盖不到的缺口：
//   ① 用户切到别的会话/别的群时，原群页面被卸载、SSE 断开，而后端调度还在跑——
//      进度就冻在离开那一刻（即用户反馈的「左边不动」）；
//   ② 多个群同时推进时，只有正看着的那个能实时更新。
//
// 这里补一条兜底：只要还有群在跑，就定时重拉一次群列表。后端 /teams 已经把
// running / plan / sessions 一起下发，一次请求就能校正所有群，代价很小；
// 全部群都停下后自动收手，不做长期空转，也不与群页面的 SSE 抢着更新。
const TEAM_POLL_MS = 4000
let teamPollTimer = null

/** 是否还有任意一个群在推进（决定兜底轮询要不要继续跑）。 */
function anyTeamRunning() {
  return teams.value.some((t) => !!t.running)
}

function stopTeamPoll() {
  if (teamPollTimer) {
    clearInterval(teamPollTimer)
    teamPollTimer = null
  }
}

function startTeamPoll() {
  if (teamPollTimer) return
  teamPollTimer = setInterval(async () => {
    if (document.hidden) return // 后台标签页不轮询，回来时由 visibilitychange 补一次
    await refreshTeams()
    if (!anyTeamRunning()) stopTeamPoll() // 全部跑完：自行收手
  }, TEAM_POLL_MS)
}

watch(anyTeamRunning, (running) => {
  if (running) startTeamPoll()
  else stopTeamPoll()
})

/**
 * 页面重新可见时对齐一次。
 *
 * <p>后台标签页期间轮询是暂停的（没必要为一个看不见的界面每秒打后端），
 * 但用户切回来的第一眼必须是新数据，不能让他盯着离开时的旧进度猜。
 */
function onVisibilityChange() {
  if (document.hidden) return
  if (anyTeamRunning()) refreshTeams()
  if (anySessionRunning()) refreshSessions()
  // 切回前台立刻补一次登录态与「当前会话还在不在」的校验：
  // 后台标签页期间心跳是跳过的，不补这一下最多要等一个心跳间隔
  // （AUTH_HEARTBEAT_MS，当前 1 秒）才发现被踢或被删。
  checkSession()
}

// ---------- 全局群事件流：侧栏进度不再依赖「用户正看着哪个群」 ----------
//
// 这是方案 A（兜底轮询）之上的正解。轮询能保证「不落后太多」，但每 4 秒一次、
// 且多群并行时仍会滞后几拍；而群页面自带的 SSE 又只覆盖当前打开的那个群。
// 这里接一条覆盖所有群的常驻流：任何群的状态变化都会立刻到 App，由它落到侧栏对应行。
//
// 与 TeamChat 的 team-update 是互补而非重复：那条只在群页面打开时有，
// 提供的是「本群的完整成员名单」；这条永远在，提供的是「所有群的增量」。
let allEventsAbort = null
let allEventsReconnectTimer = null

/** 全局事件里我们能安全应用的字段（其余字段以 REST 全量为准，避免增量把数据改瘦）。 */
function applyTeamEvent(groupId, name, data) {
  if (groupId == null) return
  const idx = teams.value.findIndex((t) => t.id === groupId)
  if (idx < 0) return // 群还没进列表（列表尚未拉到/刚建）：跳过，下一次 REST 会补上
  const prev = teams.value[idx]
  let next = null

  if (name === 'plan') {
    if (!data) return
    next = { ...prev, plan: data }
  } else if (name === 'member') {
    // 成员状态变化：只改对应那一行的 status（新成员的出现由 REST 拉全量兜住）
    if (!data?.roleKey) return
    const sessions = Array.isArray(prev.sessions) ? prev.sessions : []
    const hit = sessions.some((s) => s.roleKey === data.roleKey)
    if (!hit) {
      // 名单里没有这位（组长刚点名）：交给兜底轮询/下一次进群拉全量，
      // 在这里凭空插一行拿不到 sessionId，插了也点不开。
      return
    }
    next = {
      ...prev,
      sessions: sessions.map((s) =>
        s.roleKey === data.roleKey ? { ...s, status: data.status || s.status } : s
      ),
    }
  } else if (name === 'task_start') {
    next = { ...prev, running: true }
  } else if (name === 'done') {
    next = {
      ...prev,
      running: false,
      // 一轮结束时把还在 working 的成员一并落回 idle：done 之后不会再有 member 事件，
      // 不在这里收尾，侧栏的小绿点会一直亮到下次刷新。
      sessions: (prev.sessions || []).map((s) =>
        s.status === 'working' ? { ...s, status: 'idle' } : s
      ),
    }
  }
  if (!next) return
  const copy = teams.value.slice()
  copy[idx] = next
  teams.value = copy
}

/**
 * 接上全局事件流；断开后自动重连。
 *
 * <p>重连间隔取 3s，与群页面的 SSE 保持一致：后端重启、网络抖动都不该让侧栏停止更新。
 * 重连成功后顺手重拉一次群列表——断线期间漏掉的增量不会回放，只能靠全量对齐。
 */
async function connectAllTeamEvents() {
  if (allEventsAbort) return // 已有连接在跑
  const ac = new AbortController()
  allEventsAbort = ac
  try {
    await streamAllTeamEvents(
      {
        hello: () => {
          // 连上即对齐一次：断开期间可能漏了若干增量（全局流不做回放）
          refreshTeams()
        },
        'team-event': (env) => {
          if (!env?.name) return
          applyTeamEvent(env.groupId, env.name, env.data)
        },
      },
      { signal: ac.signal }
    )
  } catch (e) {
    // 连接异常/服务重启：交给下面的重连逻辑
  } finally {
    if (allEventsAbort === ac) allEventsAbort = null
    if (ac.signal.aborted) return // 主动断开（组件销毁）：不再重连
    if (allEventsReconnectTimer) clearTimeout(allEventsReconnectTimer)
    allEventsReconnectTimer = setTimeout(() => {
      allEventsReconnectTimer = null
      connectAllTeamEvents()
    }, 3000)
  }
}

function disconnectAllTeamEvents() {
  if (allEventsReconnectTimer) {
    clearTimeout(allEventsReconnectTimer)
    allEventsReconnectTimer = null
  }
  if (allEventsAbort) {
    allEventsAbort.abort()
    allEventsAbort = null
  }
}

/**
 * 群页面推送来的实时状态：原地更新侧栏那一条，不重拉整个列表。
 *
 * <p>为什么不用 refreshTeams 了事：一轮调度会连续推十几条事件（谁被点名、谁开始干活、
 * 谁干完了），每来一条就重拉一次群列表，等于把侧栏当轮询接口用。这里只改变化的那几个字段，
 * 侧栏就能「进度文字跟着走、小绿点落到正在干活的那个成员上」。
 *
 * <p>两件事必须一起做，否则会出现用户反馈的「左边不动」：
 * ① 成员名单要能**增删** —— 组长中途点名的帮手原本不在 sessions 里，只更新已有行永远不会出现；
 * ② 状态要就地更新 —— 绿点靠 status，靠重新拉列表则要等下一次手动刷新。
 *
 * <p>用 map + 整体替换触发响应式：直接改 teams.value[i].xxx 在元素被冻结/包装过时
 * 不一定能触发视图更新，替换成新数组最稳妥。
 */
function onTeamUpdate(payload) {
  const uuid = payload?.uuid || ''
  if (!uuid) return
  const idx = teams.value.findIndex((t) => t.uuid === uuid)
  if (idx < 0) return
  const prev = teams.value[idx]
  const next = {
    ...prev,
    title: payload.title || prev.title,
    running: !!payload.running,
  }
  if (payload.plan) next.plan = payload.plan
  next.sessions = mergeTeamSessions(prev.sessions, payload)
  const copy = teams.value.slice()
  copy[idx] = next
  teams.value = copy
}

/**
 * 把群页面推来的成员状态合并进侧栏那份「成员会话」列表。
 *
 * <p>入参 payload.members 是群里的**全量**成员（含刚点名的帮手），workingRoles 是正在干活的人。
 * 合并规则：
 *   · 以 members 为准补齐缺失的行（新帮手立刻出现在侧栏，这是原来最缺的一环）；
 *   · 沿用 members 的顺序（组长规划顺序），同时保留仅存在于旧数据里的行——
 *     万一某次推送不完整，也不该让侧栏突然少掉几行，那比显示旧状态更让人困惑；
 *   · 状态优先取成员自身的 status（后端已落库，SSE 与刷新读的是同一份）。
 */
function mergeTeamSessions(existing, payload) {
  const oldList = Array.isArray(existing) ? existing : []
  const byRole = new Map(oldList.map((s) => [s.roleKey, s]))
  const members = Array.isArray(payload?.members) ? payload.members : []
  const working = new Set(Array.isArray(payload?.workingRoles) ? payload.workingRoles : [])

  const merged = []
  const used = new Set()
  for (const m of members) {
    if (!m?.roleKey) continue
    const old = byRole.get(m.roleKey) || {}
    used.add(m.roleKey)
    // 会话 id：新成员由后端在成员视图里带下来；万一是旧数据没带，就退回旧值
    const sessionId = m.sessionId ?? old.id ?? null
    if (sessionId == null) continue // 还没有隐藏会话（建人失败/尚未落库）：先不展示这一行
    merged.push({
      id: sessionId,
      roleKey: m.roleKey,
      displayName: m.displayName || old.displayName || m.roleKey,
      emoji: m.emoji || old.emoji || '',
      isManager: !!m.isManager,
      // 状态以推送的成员状态为准；workingRoles 作为兜底（成员状态偶尔滞后于事件）
      status: m.status || (working.has(m.roleKey) ? 'working' : old.status || 'idle'),
    })
  }
  // 旧数据里存在、这次推送没提到的行：原样保留（避免侧栏突然少行）
  for (const s of oldList) {
    if (s?.roleKey && !used.has(s.roleKey)) merged.push(s)
  }
  // 状态兜底：成员状态没变但 workingRoles 表明他在干活时，补上绿点
  return merged.map((s) => {
    const status = working.has(s.roleKey) ? 'working' : s.status
    return status === s.status ? s : { ...s, status }
  })
}

/**
 * 新建项目群：建好后直接进入群视图（用户下一步就是在群里说需求）。
 *
 * <p>同时刷新会话与工作区：建群会给每个角色各建一个沙箱工作区与会话，
 * 侧栏的工作区分组与此相关（例如沙箱目录下的会话计数）。只刷群列表会让这两处保持陈旧，
 * 用户得手动刷新页面才对得上。
 */
async function onNewTeam() {
  try {
    const team = await api.createTeam()
    await Promise.all([refreshTeams(), refreshSessions(), refreshWorkspaces()])
    await openTeam(team.uuid)
  } catch (e) {
    showMessage(e.message || '新建项目群失败', 'error')
  }
}

/**
 * 删除项目群：确认由侧栏完成，这里只负责调接口与收尾。
 *
 * <p>群是<b>软删除</b>（进「最近删除」，可恢复），但删掉后它就不可访问了，
 * 因此「当前正在看的群」被删时要退回对话区——否则内容区停在已不可访问的群上，
 * 后续任何刷新都会 404。想找回就去最近删除里恢复。
 */
async function onDeleteTeam(team) {
  const uuid = team?.uuid || ''
  try {
    await api.deleteTeam(team.id)
  } catch (e) {
    showMessage(e.message || '删除项目群失败', 'error')
    return
  }
  showMessage(`已将项目群「${team.title || '新项目'}」移入最近删除`)
  // 群现在是软删除：数据都还在，只是从主列表里消失。
  // 刷新群列表即可；会话/工作区列表不必重拉（角色会话仍属于该群，不单独展示）。
  await refreshTeams()
  if (uuid && uuid === activeTeamUuid.value) closeTeam()
}

async function init() {
  await Promise.all([refreshSessions(), refreshWorkspaces(), refreshTeams()])

  // 深链 /profile：刷新后仍停在该页（这是本次改动的主要目的）
  if (isProfileRoute.value) {
    profileOpen.value = true
    return
  }

  // 深链 /team/{uuid}：刷新页面或从别处直接打开时，仍回到同一个群
  const teamUuid = teamUuidFromUrl()
  if (teamUuid) {
    const known = teams.value.some((t) => t.uuid === teamUuid)
    if (known) {
      await openTeam(teamUuid)
      return
    }
    // 群列表里没有（刚被删除 / 后端 team 表未建 / 接口失败）：
    // 退回对话区并纠正地址栏——否则用户会停在一个指向不存在群的 URL 上，
    // 之后每次刷新都重新走一遍失败流程。
    showMessage('该项目群不存在或已删除', 'error')
    activeTeamUuid.value = ''
    const fallback = sessions.value[0]
    if (fallback) await openSession(fallback)
    else resetToEmpty()
    return
  }

  const uuid = uuidFromUrl()
  if (!uuid) {
    // 首页（无 uuid）：优先回到上次真正停留过的视图（项目群或某个会话）。
    // 这条分支只处理「URL 里没有指定目标」的直接访问（收藏夹 / 输入域名 / 重开标签页），
    // 深链仍然严格按 URL 走，不会被历史记录劫持。
    if (await restoreLastView()) return
    // 没有历史记录或目标已失效：回到最近活跃的会话（列表按更新时间倒序，首个即最近）；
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

/** 关闭移动端左侧抽屉（桌面端侧栏常驻，此调用无副作用）。 */
function closeNav() {
  navOpen.value = false
}

/**
 * 打开管理后台。
 *
 * <p><b>为什么要分两种情况</b>：这个入口在两种运行环境下意义完全不同。
 * <ul>
 *   <li>桌面版（Electron）：没有地址栏，用户没法自己输入 /admin/。
 *       而且管理端是 Electron 里的一个<b>独立窗口</b>（见 desktop/main.js），
 *       用 location.href 跳转会把当前对话主窗口顶掉——正是要避免的事。
 *       因此改为在新窗口打开，Electron 的 window.open 同源放行后会开子窗口。
 *   <li>浏览器（Vite 开发 / Nginx 部署）：管理端和用户端是同一站点的不同路径，
 *       新标签页打开最自然，也不影响当前对话。
 * </ul>
 *
 * <p>两种情况下 URL 都由当前页面推导（origin + /admin/），不写死端口，
 * 因此桌面端 WEB_PORT 回退到 48038 之类时依然正确。
 */
function onOpenAdmin() {
  closeNav()
  const adminUrl = new URL('/admin/', window.location.origin).href
  // noopener：新页面拿不到本页的 window 引用，避免它反向操作当前页面
  window.open(adminUrl, '_blank', 'noopener')
}

/**
 * 打开个人中心。
 *
 * <p>写进地址栏（/profile）而不是只切页面内状态：之前用 ref 控制，
 * 一刷新就掉回会话页——用户正看着用量统计按 F5 就被弹走，很违反直觉。
 * 写进 URL 后刷新/收藏/分享都落到同一页。
 *
 * <p>打开时不停止任何后台轮询：正在生成的会话在个人中心期间仍需继续接收事件，
 * 返回后才能看到完整结果。个人中心只是换了主区域视图，不是「离开会话」。
 */
function openProfile() {
  closeNav()
  profileTab.value = 'overview'
  pushPath('/profile')
  profileOpen.value = true
}

/**
 * 打开 Agent 对话页。
 *
 * <p>与管理后台一样走<b>整页跳转</b>（不是弹窗、也不是页内切换）：
 * Agent 页有自己的侧栏与状态机，塞进当前页面会和这套管理工作区的逻辑打架。
 *
 * <p><b>用新标签页打开（window.open），不要把当前页面刷掉</b>：
 * 用户在会话页的上下文是他的对话与工作区，正看着的东西不该因为「去试试 Agent」而消失。
 * 之前用 location.href 直接跳走，回来还要重新找回那个会话——这是本次修的问题。
 *
 * <p>noopener：新页面拿不到本页的 window 引用，避免它反向操作当前页面
 * （与「打开管理后台」采用同一策略）。
 *
 * @param {number|null|undefined} agentId 落地到哪个 Agent；为空则落到 Agent 页的默认选择
 */
function openAgentPage(agentId) {
  closeNav()
  const path = agentId ? `/agent/${agentId}` : '/agent'
  const url = new URL(path, window.location.origin).href
  window.open(url, '_blank', 'noopener')
}

/** 从个人中心返回：回到进入前的会话（有 uuid 就回该会话，否则回首页）。 */
function closeProfile() {
  profileOpen.value = false
  const uuid = openedSession.value?.uuid
  pushPath(uuid ? `/session/${uuid}` : '/')
}

/**
 * 退出登录。
 *
 * <p>{@code logout()} 内部已经做了「后端不可达也要清本地令牌」，
 * 因此这里不需要额外兜底：无论后端是否成功，本地登录态都会被清掉。
 */
async function onLogout() {
  closeNav()
  profileOpen.value = false
  try {
    await logout()
  } finally {
    // 与「会话失效」走同一套收尾：停掉所有后台轮询、清用户、回登录页。
    // 复用同一函数可以保证两条路径不会出现行为差异
    // （例如漏停某个定时器，导致登录页背后还在打接口）。
    handleSessionExpired('')
    // 后台任务进度是全局状态：退出后必须清掉，
    // 否则下一个账号登录进来会看到「上一个人正在创建 Agent」的幽灵进度条。
    clearTasks()
  }
}
async function onSelectSession(id) {
  closeNav() // 移动端：选中会话后立即让位给内容区，省掉一次手动关闭
  // 同一个会话通常无需重复打开，但「当前正停在项目群」时必须放行：
  // 进入群聊不会清空 sessionId（为了返回时保留原会话状态），
  // 若这里一律短路，用户从群聊点回原来那个会话就会毫无反应——界面仍停在群上。
  if (id === sessionId.value && !inTeamView.value) return

  const local = sessions.value.find((s) => s.id === id)
  if (local) {
    await openSession(local)
    return
  }

  // 不在主列表里：多半是项目群的角色会话（它们被刻意排除在主列表之外）。
  // 这类会话底层仍是普通会话，必须有完整信息才能正常对话——尤其是 workspacePath，
  // 缺了它界面会误判成「未绑定工作区」，于是显示「选择文件夹」引导、把输入框也换掉。
  try {
    const fetched = await api.getSession(id)
    if (fetched) {
      await openSession(fetched)
      return
    }
  } catch (e) {
    // 取不到就退回本地兜底（会话可能刚被删，或后端暂时不可用）
    const fallback = sessionById(id)
    if (fallback) {
      await openSession(fallback)
      return
    }
    showMessage(e.message || '打开会话失败', 'error')
  }
}

/** 该 id 是否为某个项目群的角色会话（这类会话只属于群，不进主会话列表）。 */
function isTeamRoleSession(id) {
  for (const t of teams.value) {
    if ((t.sessions || []).some((s) => s.id === id)) return true
  }
  return false
}

/**
 * 按 id 找会话对象：先查主列表，再查各项目群的角色会话。
 *
 * <p>角色会话由群自动创建，已被后端从主列表里排除（否则每建一个群，
 * 侧栏就会凭空多出十几个同名会话与同名工作区分组）。但用户仍可能从
 * 「项目群 → 某个群 → 角色会话」这一层点进去看它的历史，因此需要在这里能找得到。
 */
function sessionById(id) {
  const hit = sessions.value.find((s) => s.id === id)
  if (hit) return hit
  for (const t of teams.value) {
    const s = (t.sessions || []).find((x) => x.id === id)
    if (s) {
      // 角色会话没有独立的标题与 uuid：用角色名与 id 兜一个最小可用对象。
      // 不写进 sessions 列表——它属于群，不该占主列表的位置。
      return {
        id: s.id,
        uuid: s.uuid || `team-session-${s.id}`,
        title: `${t.title || '新项目'} · ${s.displayName || s.roleKey}`,
        workspaceId: s.workspaceId ?? null,
      }
    }
  }
  return null
}

// 新建会话：进入空会话草稿；真正创建发生在用户选好文件夹发出首条消息时
function onNewSession() {
  closeNav()
  resetToEmpty()
}

/**
 * 新建临时会话：后端在配置的父目录下按会话 uuid 建一个独立子目录，直接进入该会话。
 *
 * <p>省掉「先选文件夹」这一步：临时会话的产物随处可弃，删除会话时目录会被一并清理
 * （仅限位于临时父目录内的路径，不会波及用户自己的项目目录）。
 *
 * <p>不因「当前会话正在生成」而拦截：新旧会话是彼此独立的实体，建会话 + 切过去走的仍是
 * {@link openSession}——它只断开本端对该会话 SSE 的读取（后端生成任务继续跑完并落库，
 * 切回时经 resume/轮询续上），与「侧栏点选另一个会话」是同一条路径。此前这里单独加了
 * sending 判断，反而比切会话还严格：正在生成时连新开临时会话都做不了。
 */
async function onNewTempSession() {
  closeNav()
  // 只防连点重入（每次点击都会真的新建一个临时目录和会话），与生成状态无关
  if (creatingTemp.value) return
  creatingTemp.value = true
  try {
    let session
    try {
      session = await api.createTempSession()
    } catch (e) {
      console.warn('createTempSession failed:', e)
      showMessage(`新建临时会话失败：${e.message}`, 'error')
      return
    }
    await openSession(session)
    await Promise.all([refreshSessions(), refreshWorkspaces()])
    showMessage('已创建临时会话，产物在临时目录中，删除会话时会一并清理')
  } finally {
    creatingTemp.value = false
  }
}

/** 在某工作区下快捷新建会话：复用该工作区已绑定的目录直接创建并打开，无需再次选择文件夹。 */
async function onNewWorkspaceSession(ws) {
  closeNav()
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
  sheet.value = '' // 从抽屉里点「选择文件夹」：先收起抽屉，避免与选择器弹窗叠在一起
  pickerOpen.value = true
}

/**
 * 文件夹选择完成。
 *
 * <p>三种用途共用一个选择器：
 * <ul>
 *   <li>临时会话转正（promoteTarget 非空）：拿到路径立刻执行，用户点「转为项目」时
 *       已经在心里选好了目标，多一步确认反而啰嗦；
 *   <li>已有绑定会话「更换文件夹」：立刻改绑并提示，不必等用户发下一条消息才发现生效；
 *   <li>新会话草稿：仅暂存路径，等首条消息时随会话创建一起绑。
 * </ul>
 */
async function onFolderPick(path) {
  pickerOpen.value = false
  const promoteId = promoteTarget.value
  if (promoteId != null) {
    promoteTarget.value = null
    await runPromote(promoteId, path)
    return
  }
  // 已有绑定会话：换目录要立刻生效，否则界面显示新路径、实际还在写老目录
  const sid = sessionId.value
  const current = currentWorkspace.value?.path || ''
  if (sid != null && current && path && path !== current) {
    try {
      const updated = await api.bindSessionWorkspace(sid, path)
      if (updated) openedSession.value = updated
      pendingPath.value = ''
      await Promise.all([refreshSessions(), refreshWorkspaces()])
      showMessage('已更换工作区文件夹')
    } catch (e) {
      console.warn('bindSessionWorkspace failed:', e)
      showMessage(`更换文件夹失败：${e.message}`, 'error')
    }
    return
  }
  pendingPath.value = path
}

/**
 * 执行临时会话转正。
 *
 * <p>失败时保留会话原样并如实说明原因（目录不可访问、复制失败等）：
 * 这是「把东西搬到别的地方」，失败绝不能留下半截状态或悄悄改绑。
 */
async function runPromote(id, path) {
  if (!id || !path) return
  try {
    const res = await api.promoteSession(id, path)
    if (res?.session) await openSession(res.session)
    await Promise.all([refreshSessions(), refreshWorkspaces()])
    const copied = res?.copied ?? 0
    const skipped = res?.skipped ?? 0
    if (skipped > 0) {
      showMessage(`已转为项目会话，复制 ${copied} 个文件（${skipped} 个同名文件已跳过，未覆盖）`)
    } else {
      showMessage(`已转为项目会话，复制 ${copied} 个文件到 ${res?.targetPath || path}`)
    }
  } catch (e) {
    console.warn('promoteSession failed:', e)
    showMessage(`转为项目会话失败：${e.message}`, 'error')
  }
}

/** 删除单个会话；若删除的是当前会话则回到空会话。 */
async function onDeleteSession(id) {
  closeNav()
  const session = sessions.value.find((s) => s.id === id)

  // 这里只是「删除到回收站」，是可恢复的，因此**不**提示会连带删除 Agent。
  //
  // 为什么：Agent 删掉就回不来，而会话能从回收站恢复。若在这一步就删 Agent，
  // 用户恢复会话后会得到一个「知识库没了、关联也没了」的残缺状态。
  // 真正不可恢复的是「彻底删除」，那里的确认框才说明会一并删掉哪些 Agent
  // （见 DeletedSessionsDialog 的 onPurge）。
  try {
    await api.deleteSession(id)
  } catch (e) {
    console.warn('deleteSession failed:', e)
    showMessage(`删除失败：${e.message}`, 'error')
    return
  }
  // 说明「可恢复」：用户以为删了就没了，就不会想到去最近删除里找
  showMessage(`已删除会话「${session?.title || '新会话'}」，可在「最近删除」里恢复`)
  composerEl.value?.discardDraft(id)
  if (id === sessionId.value) resetToEmpty()
  await refreshSessions()
  await refreshWorkspaces() // 工作区随会话清理
}

/**
 * 重命名会话（顶栏就地编辑与侧栏会话项共用）。
 *
 * <p>单字段幂等更新，不影响会话消息与生成状态；成功后本地展示与列表同步刷新。
 * 失败时回滚本地标题并重新拉取列表，避免界面上留下未落库的标题。
 */
/**
 * 从「最近删除」恢复了会话：刷新侧栏并给出提示。
 *
 * <p>不自动打开恢复的那个会话：用户可能一次恢复好几个，
 * 每次恢复都跳转会让界面反复横跳。它已经出现在侧栏里，点一下即可。
 */
async function onSessionsRestored() {
  await refreshSessions()
}

async function onRenameSession(id, title) {
  const next = String(title || '').trim()
  if (!id || !next) return
  const session = sessions.value.find((s) => s.id === id)
  if (session && (session.title || '') === next) return
  // 乐观更新：先改本地展示，避免等待往返期间标题看起来没反应
  const previous = session ? session.title : undefined
  if (session) session.title = next
  try {
    const updated = await api.renameSession(id, next)
    // 以服务端返回为准（后端可能对标题做裁剪），保证两侧一致
    if (session && updated) session.title = updated.title
    showMessage('已重命名会话')
  } catch (e) {
    console.warn('renameSession failed:', e)
    if (session) session.title = previous
    showMessage(`重命名失败：${e.message}`, 'error')
    refreshSessions()
  }
}

/** 清空当前会话的全部消息（保留会话与工作区，进行中的生成会被后端中断）。 */
async function onClearMessages() {
  const sid = sessionId.value
  if (!sid) return
  const ok = await confirmDialog({
    title: '清空会话记录',
    message: '将删除该会话的全部对话记录（会话与工作区保留），且无法恢复。确定清空吗？',
    danger: true,
    confirmText: '清空',
  })
  if (!ok) return
  try {
    await api.clearMessages(sid)
  } catch (e) {
    console.warn('clearMessages failed:', e)
    showMessage(`清空失败：${e.message}`, 'error')
    return
  }
  stopResume()
  stopBgPoll()
  stopLocalStream() // 后端已中断生成，本地流式读取一并断开（含 seq 失效，防止旧流收尾干扰）
  messageList.value = []
  showMessage('已清空会话记录')
  refreshContextNow()
}

/**
 * 把这个会话转成一个可复用的 Agent（草稿态，只有自己能用）。
 *
 * <p><b>为什么从这里发起</b>：用户的真实路径是「聊着聊着发现这套设定挺好用，
 * 想固化下来反复用」。让他去另一个页面从空白表单重新填一遍，等于要求他回忆
 * 自己刚才用了什么权限、哪个模型——而这些信息本来就在这条会话上。
 * 因此入口放在会话页顶栏，点一下、改个名字就完成。
 *
 * <p><b>转出来的为什么是草稿</b>：草稿只有创建者本人能打开（见后端
 * AgentAccessService#requireUsable 的 owner 例外），正好是「先自己用用看」。
 * 想给别人用必须由管理员在后台发布——发布是跨用户授权，不能让作者自己决定，
 * 否则任何人都能造一个「全部允许 + 全套技能」的 Agent 授权给自己。
 *
 * <p>转完不跳走：用户的会话还在原处、上下文没变，跳走反而打断他。
 */
async function onConvertToAgent() {
  const sid = sessionId.value
  if (!sid) return
  const suggested = String(headerTitle.value || '').trim()
  const ok = await confirmDialog({
    title: '转为 Agent',
    message:
      '把这个会话固化成一个 Agent，之后可以在 Agent 页反复使用同一套设定。\n\n' +
      '转出的 Agent 是草稿态，只有你自己能用；要让别人用，需要管理员在后台发布给它。\n\n' +
      `会话标题：${suggested || '（暂无）'}`,
    confirmText: '转为 Agent',
  })
  if (!ok) return

  // 转出要跑几步：复制会话产物 → 让模型生成 README → 让模型挑工具。
  // 模型那两步可能各要十几秒，全程阻塞界面并不合理：用户在这段时间里
  // 完全可能想翻历史、切会话、甚至去看别的 Agent。
  //
  // 因此改成「右上角进度条 + 完成后弹一条提示」：
  //   · 进度卡片由 utils/taskProgress.js 管理，全局反馈层渲染（TaskProgressHost）；
  //   · 任务本身仍然在后台轮询，这里不 await 它的完成 —— 用户可以继续用界面。
  //
  // 早期版本用全屏遮罩（setLongTask）等它跑完，带来两个真实问题：
  //   ① 遮罩期间整页不可用，而任务本身并不需要独占界面；
  //   ② 遮罩必须在「请求期间」精确关闭，稍有不慎（比如把它放在包住整个流程的
  //      finally 里、而后面又弹了一个 confirmDialog）就会形成互相等待，loading 永不消失。
  // 现在任务收尾只发生在 done/fail 两个回调里，不存在这个耦合。
  const task = startTask({
    title: '正在创建 Agent',
    step: '正在读取会话内容并生成说明文档',
    percent: 5,
  })
  const created = { id: null, name: '' }

  // 注意：这里刻意不 await —— 一旦 await，「用户可以继续用界面」就无从谈起
  // （虽然界面本身没被遮住，但调用方的后续代码会一直挂着）。
  void (async () => {
    try {
      // 异步任务：立刻拿到 taskId，然后轮询进度。
      //
      // 为什么不再等一个长请求：转出要跑两次模型调用（生成 README + 挑工具），
      // 最坏接近两分钟，会被 Nginx 的 60 秒读超时掐断——而服务端其实还在跑，
      // 用户重试就会造出第二个 Agent。现在每个请求都是毫秒级，怎么配超时都不会误伤。
      const submitted = await api.createAgentFromSession(sid, null)
      const taskId = submitted?.taskId
      if (!taskId) throw new Error('服务端未返回任务 id')

      const deadline = Date.now() + 5 * 60 * 1000 // 5 分钟总上限，防前端无限轮询
      let done = false
      while (Date.now() < deadline) {
        const row = await api.agentCreateTask(taskId)
        // 把服务端上报的步骤与百分比显示出来：「正在生成说明文档 45%」比一个转圈有信息量
        if (row?.step || typeof row?.percent === 'number') {
          task.update(row.step, row.percent)
        }
        if (row?.status === 'DONE') {
          created.id = row.agentId
          created.name = row.agentName
          done = true
          break
        }
        if (row?.status === 'FAILED') {
          throw new Error(row.error || '创建失败')
        }
        // 1 秒一次：任务本身要几十秒，再密只是浪费请求
        await new Promise((r) => setTimeout(r, 1000))
      }
      if (!done) throw new Error('创建超时，请稍后到 Agent 列表查看')

      // 完成：卡片转绿并自行收起，同时弹一条会自动消失的完成提示。
      // 这里不跳转、不弹确认框：用户可能正在别的会话里做事，
      // 完成任务只该「告诉他一声」，不该打断他。入口在左侧「Agent 对话」。
      task.done(`已创建 Agent「${created.name || ''}」`)
    } catch (e) {
      console.warn('createAgentFromSession failed:', e)
      task.fail(`转为 Agent 失败：${e.message || '未知错误'}`)
    }
  })()
}

/**
 * 手动压缩上下文：不限占用率，用户点「压缩」即把当前上下文里的对话汇总成一条摘要。
 *
 * 后端会把摘要落库为会话的压缩点（role=summary），之后模型只看到摘要 + 新消息，
 * 原会话与全部历史记录保持不变（摘要卡片会出现在记录中，可展开查看）。
 */
async function onCompress() {
  const sid = sessionId.value
  // 同一时刻只跑一个压缩任务：别的会话正在压缩时不再重复发起
  if (!sid || compressingSessionId.value != null || outputting.value) return
  compressingSessionId.value = sid
  try {
    const res = await api.compressContext(sid)
    // 压缩期间用户可能已切走：只有仍停留在该会话时才重新拉取并刷新占用。
    // 否则（切到了别的会话）当前聊天区展示的是别的会话，不应把本次压缩结果放上去
    const stillHere = sessionId.value === sid
    if (stillHere) {
      await loadMessages(sid) // 重新拉取：压缩摘要以卡片形式出现在记录中
      refreshContextNow()
    }
    const used = `${res?.used ?? 0}k / ${res?.total ?? 0}k tokens`
    if (stillHere) {
      showMessage(`上下文已压缩：当前占用 ${used}`)
    } else {
      // 已切走：提示里带上归属会话，避免误以为压缩的是当前会话
      const title = sessions.value.find((s) => s.id === sid)?.title || '新会话'
      showMessage(`会话「${title}」上下文已压缩：当前占用 ${used}`)
    }
  } catch (e) {
    console.warn('compressContext failed:', e)
    showMessage(`压缩失败：${e.message}`, 'error')
  } finally {
    // 仅本次压缩仍持有状态时才复位，避免覆盖其它会话后续发起的压缩
    if (compressingSessionId.value === sid) compressingSessionId.value = null
  }
}

/**
 * 导入到新对话继续：上下文接近上限时开一个新会话接着聊。
 *
 * 后端只把「对话正文」（用户提问 + 最终回复）复制过去，思考过程与工具调用结果不带，
 * 原会话完整保留；新会话的每一轮输入因此显著变小。
 */
async function onHandoff() {
  const sid = sessionId.value
  if (!sid || sending.value) return
  const source = sessions.value.find((s) => s.id === sid)
  let session
  try {
    session = await api.handoffSession(sid)
  } catch (e) {
    console.warn('handoffSession failed:', e)
    showMessage(`导入到新对话失败：${e.message}`, 'error')
    return
  }
  await openSession(session)
  await Promise.all([refreshSessions(), refreshWorkspaces()])
  showMessage(`已把「${source?.title || '新会话'}」的对话正文导入新会话，可继续聊`)
}

/**
 * 临时会话转正：选一个项目文件夹，把产物复制过去并改绑到该文件夹。
 *
 * <p>只做「搬」这件事：原临时目录完全不动，用户可以对照着看，确认无误后再自己删掉那个临时会话
 * （删除时按既有规则清理临时目录）。跳过同名文件而不是覆盖——目标目录里可能正是用户自己的代码。
 */
async function onPromoteTemp() {
  const sid = sessionId.value
  if (!sid) return
  promoteTarget.value = sid
  pickerOpen.value = true
}

/** 批量删除会话；若包含当前会话则回到空会话。 */
async function onDeleteSessions(ids) {
  closeNav()
  try {
    await Promise.all(ids.map((id) => api.deleteSession(id)))
  } catch (e) {
    console.warn('deleteSessions failed:', e)
    showMessage(`删除失败：${e.message}`, 'error')
    return
  }
  ids.forEach((id) => composerEl.value?.discardDraft(id))
  showMessage(`已删除 ${ids.length} 个会话，可在「最近删除」里恢复`)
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
    // pendingPath 与当前绑定路径不同，说明用户「换了文件夹」：改绑。
    // 仅判断「没有工作区」会把换目录这件事悄悄吞掉——用户以为换了，实际仍旧写在老目录里。
    const current = currentWorkspace.value?.path || ''
    if (pendingPath.value && pendingPath.value !== current) {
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
  if (resumeActive.value || bgRunning.value) {
    showMessage('上一条回复仍在生成中，完成后即可继续发送', 'error')
    return
  }
  // 先同步置位再进入首个 await：避免会话创建/绑定的网络往返窗口内连按两次双发
  clearStopFallback()
  turnStopped.value = false
  const seq = ++sendSeq
  sending.value = true
  let id
  try {
    id = await ensureSession()
  } catch (e) {
    if (seq === sendSeq) {
      sending.value = false
      streamAbort = null
    }
    console.warn('ensureSession failed:', e)
    showMessage(e.message, 'error')
    return
  }
  // 等待会话就绪期间用户可能已点了「停止」或切了会话：不再继续发起本次流
  if (turnStopped.value || seq !== sendSeq) {
    if (seq === sendSeq) {
      sending.value = false
      streamAbort = null
    }
    return
  }
  const time = hhmm()

  // 记录本轮开始前的快照条数：收尾时用它判断「是否出现了本轮的新快照」，
  // 从而决定还要不要继续等（见 refreshTurnCommitsAfterTurn）
  const commitsBeforeTurn = turnCommits.value.size

  // 每次提问默认开启自动跟随滚动
  autoFollow.value = true
  showJump.value = false
  lastUserScroll = 0
  stopBgPoll()
  stopResume()

  // 追加用户消息
  messageList.value.push({ id: `u-${Date.now()}-${seq}`, role: 'user', time, content: text })
  scrollToBottom()

  // 侧栏标题即时更新：未命名会话先按首条消息在本地命名（与后端同一规则），
  // 首个 SSE 事件到达后再拉一次服务端标题与活跃时间，不必等这一轮回复结束
  applyLocalTitle(id, text)
  // 侧栏绿点立刻亮起：后端其实已经开跑，但本端不该等下一次轮询才显示「在生成」
  markSessionRunning(id, true)

  // 创建助手占位消息，随 SSE 事件增量更新
  const assistant = reactive({
    id: `a-${Date.now()}-${seq}`,
    role: 'assistant',
    model: 'deepseek-v4-flash',
    time,
    content: '',
    reasoning: null,
    sshSummary: null,
    tools: null,
    stats: null,
    deliverables: null,
    streaming: true,
    stopped: false,
  })
  messageList.value.push(assistant)
  const ac = new AbortController()
  streamAbort = ac
  let settledBy = '' // 收到 done/stopped 事件时记录，决定结束后是否用服务端消息替换占位
  let sideSynced = false // 首个事件到达时同步一次侧栏（标题/排序），而不是等回复结束
  // 新一轮开始：清掉上一轮留下的游标。后端每轮重新取 runId，
  // 带着旧游标续播只会被判为「跨轮」而回放全量，留着没有意义还多一次分支判断。
  streamCursors.delete(id)
  /** 首个 SSE 事件到达即拉取会话列表：此时用户消息已落库、标题已由后端命名。 */
  const syncSidebarEarly = () => {
    if (sideSynced) return
    sideSynced = true
    refreshSessions()
  }

  try {
    await streamChat(
      id,
      text,
      {
        // 每个事件的游标记下来：中途切走再回来时带上它，后端只补缺口，不整轮重放
        __cursor: (cid) => streamCursors.set(id, cid),
        round_start: () => {
          syncSidebarEarly()
          scheduleContextRefresh()
          beginStreamRound(assistant)
        },
        reasoning_start: (d) => {
          assistant.reasoning = { summary: d.summary }
        },
        reasoning_step: (d) => {
          // 思考行进入“当前轮”过程行，直播即可看到思考与工具/正文穿插
          pushThinkLine(assistant, d.detail)
          scheduleContextRefresh()
        },
        reasoning_end: () => {},
        tool: (d) => {
          // 同一工具会先收到 running 再收到 done，按 id 合并到当前轮
          pushStreamTool(assistant, d)
          scheduleContextRefresh()
        },
        message_delta: (d) => {
          pushStreamText(assistant, d.text)
          scheduleContextRefresh()
        },
        // 用户追加的补充说明：由后端广播（带内容），这里按事件插入到本轮过程行里。
        // 与续播路径共用同一个插入函数，保证两条通路落点一致、不会重复显示。
        supplement: (d) => {
          if (d?.content) insertSupplementInto(assistant, d.content)
        },
        // 补充说明已被 agent 接收（在后端轮次边界注入，前端只需提示）
        supplement_applied: (d) => {
          if (d?.count) showMessage(`agent 已收到你的补充（${d.count} 条），正在调整后续步骤`)
        },
        // 远程操作总结：由后端从审计表确定性生成（不是模型自述），挂到本轮消息上展示
        ssh_summary: (d) => {
          if (d?.summary) assistant.sshSummary = d.summary
        },
        // 非致命提示（后端 notice 事件）：如「等待响应超时，正在重试」「输出达到长度上限」
        // 「已达到最大工具轮次」「某条记录未能落库」等。
        // 必须在这里处理：续播路径早已注册了它，而发送路径漏了——后端的提示一直发、
        // 前端却无人接收，于是重试、截断、轮次耗尽这些情况在界面上完全静默，
        // 用户只看到「生成莫名其妙停了」，正是最难排查的那种观感。
        notice: (d) => {
          if (d?.message) pushStreamText(assistant, `\n\n> ${d.message}`)
        },
        // 事件缓冲被截断：本轮过程超出续播上限。直播视角看到的仍是完整的（事件是逐条推来的），
        // 但断线重连的回放会缺开头；这里主动与后端对齐一次，保证刷新前看到的内容
        // 与刷新后拉到的内容一致。不打断直播，只是把已落库的部分同步过来。
        log_truncated: () => {
          logTruncatedAlign(id)
        },
        done: () => {
          settledBy = 'done'
          assistant.streaming = false
          // 流结束后刷新：会话标题（首条消息自动命名）/ 列表顺序 + 上下文占用
          refreshSessions()
          refreshContextNow()
        },
        stopped: () => {
          settledBy = 'stopped'
          assistant.streaming = false
          assistant.stopped = true
          refreshSessions()
          refreshContextNow()
        },
        error: (d) => {
          settledBy = 'error'
          assistant.streaming = false
          // 用户主动停止导致的断流不应展示为错误
          if (!turnStopped.value) {
            pushStreamText(assistant, `\n\n> 出错了：${d.message}`)
          }
          refreshContextNow()
        },
      },
      { signal: ac.signal }
    )
    if (seq !== sendSeq) return // 期间被切会话/停止，占位已随列表清空，无需收尾
    // 后端取消时可能直接结束连接（无 stopped/done 事件），此处兜底复位
    assistant.streaming = false
    if (settledBy) {
      // 以服务端落库的过程式消息替换本地占位，展示逐轮“思考/播报/工具”的真实顺序
      await syncMessagesToServer(id)
    } else if (!turnStopped.value) {
      // 关键兜底：连接在没有任何终止事件（done/stopped/error）的情况下结束，
      // 说明是中途断流（中间层掐断、网络抖动等），此前这里什么都不做，界面只是静默复位，
      // 用户完全无从知道发生了什么。此处主动与后端对齐，并给出可感知的提示。
      const running = await currentRunning(id)
      if (running) {
        assistant.streaming = true
        showMessage('连接中断，正在从后台继续接收本轮回复…')
        // 这里传 false：本地占位是本次刚流出来的内容，不是从库里拉回来的，
        // 后端仍需把「已落库区间」之外的内容补齐，不能跳过。
        startResume(id, false)
      } else {
        showMessage('连接中断，本轮生成已结束，请查看最新内容', 'error')
        await syncMessagesToServer(id)
      }
    }
    // 本轮结束后把「改动了哪些文件」挂回这条回复：
    // 后端快照在 SSE 收尾之后才异步提交，所以这里带重试（见 refreshTurnCommitsAfterTurn）。
    // 不 await：提示晚一两秒出现即可，不能让用户等在这里。
    if (!turnStopped.value) refreshTurnCommitsAfterTurn(id, commitsBeforeTurn)
  } catch (e) {
    assistant.streaming = false
    if (!turnStopped.value) {
      assistant.content += `\n\n> 发送失败：${e.message}`
      refreshContextNow()
    }
    // 发送失败（如会话已存在生成任务）：拉回服务端状态，避免本地即时标题残留
    refreshSessions()
  } finally {
    clearStopFallback()
    if (seq === sendSeq) {
      sending.value = false
      streamAbort = null
    }
  }
}

/** 用户点击「停止」：通知后端中断生成，本地立即结束占位消息。
 *  覆盖三种“输出中”形态：本端流式发送(sending)、resume 续播(resumeActive)、后台轮询(bgRunning)。 */
function onStop() {
  const sid = sessionId.value
  if (!sending.value && !resumeActive.value && !bgRunning.value) return
  turnStopped.value = true
  // 后端收尾落库（正文/思考/工具卡）有延迟：稍后再刷两次占用，让停止后的占比对齐最终落库内容
  clearContextRefresh()
  setTimeout(refreshContextNow, 800)
  setTimeout(refreshContextNow, 2000)
  // 本地占位消息立即呈现“已停止”，不等后端
  const cur = messageList.value.find((m) => m.streaming)
  if (cur) {
    cur.streaming = false
    cur.stopped = true
  }
  clearStopFallback()
  if (!sid) {
    // 极窄兜底：无会话却仍在本端发送中（理论不出现），直接断开本地流
    streamAbort?.abort()
    sending.value = false
    return
  }
  // 通知后端中断（后台 run 线程收尾时会落库已产生的部分内容）
  api.stopChat(sid).catch((e) => {
    console.warn('stopChat failed:', e)
  })
  if (resumeActive.value) {
    // 续播中：立即断开本地续播连接，随后轮询等待任务结束并自动拉取最新消息对齐
    stopResume()
    startBgPollThenSync(sid)
    return
  }
  if (bgRunning.value) {
    // 后台轮询态：现有轮询会等到任务结束后自动 loadMessages 收尾，无需额外处理
    return
  }
  // 本端流式发送中：兜底，后端迟迟未结束（如服务不可达）时本地断开流式读取
  stopFallbackTimer = setTimeout(() => {
    stopFallbackTimer = null
    if (sending.value) streamAbort?.abort()
  }, 3000)
}

/**
 * Ask 权限：处理工具卡上的一次审批。
 *
 * <p>三态 action：allow=让 agent 执行 / manual=用户自己执行 / deny=拒绝。
 * 远程工具不提供「本次任务都允许」，后端也会忽略该字段（远程操作必须逐条确认）。
 */
async function onToolDecide({ askId, action, alwaysAllow = false, manualOutput = '' }) {
  const sid = sessionId.value
  if (!sid || askId == null) return
  try {
    await api.decideTool(sid, askId, action, { alwaysAllow, manualOutput })
  } catch (e) {
    console.warn('tool decision failed:', e)
    showMessage(e.message, 'error')
  }
}

/** 「我来执行」后回填终端输出：agent 下次继续排查时能看到它。 */
async function onManualOutput({ askId, manualOutput }) {
  const sid = sessionId.value
  if (!sid || askId == null || !manualOutput?.trim()) return
  try {
    await api.submitManualOutput(sid, askId, manualOutput)
  } catch (e) {
    console.warn('manual output submit failed:', e)
    showMessage(e.message, 'error')
    throw e
  }
}

/** 找到正在直播的助手消息（末尾回溯：列表里可能有多条助手消息）。 */
function streamingAssistant() {
  for (let i = messageList.value.length - 1; i >= 0; i--) {
    const m = messageList.value[i]
    if (m.role === 'assistant' && m.streaming) return m
  }
  return null
}

/**
 * 把补充内容插进当前直播中的助手回复「当时那个位置」，而不是追加到消息列表末尾。
 *
 * <p>为什么不能 push 到 messageList：助手占位消息本身就是列表最后一条，
 * 往后 push 只会让它跑到整轮回复的下方，而流式正文继续在它上方增长，
 * 于是补充一直停在最底部、看起来与上下文脱节；刷新后后端按 id 落库的顺序
 * 又是「提问 → 过程 → 补充 → 后续过程」，前后不一致。
 *
 * <p>这里的做法与落库后的真实顺序对齐：收束当前过程行，把一个补充行插进去，
 * 之后的流式增量自然落在新行里，也就排在补充之后了。
 */
function insertLiveSupplement(content) {
  const target = streamingAssistant()
  if (target) {
    insertSupplementInto(target, content)
    return
  }
  // 没有直播中的回复（如后台轮询态、或续播占位尚未建立）：
  // 不能在这里再 push 一条本地 user 消息——后端 supplement() 已经把它落库了，
  // 本地再加一份就会出现「同一条补充显示两遍」（本地副本 + 拉回来的 DB 副本），
  // 而且本地副本没有 id，后续按 id 去重也拦不住它。
  // 这里改为直接与后端对齐，让补充以它真实的落库位置出现。
  if (sessionId.value) {
    syncMessagesToServer(sessionId.value)
  }
}

/**
 * 把一条补充说明插进指定消息的过程行里（直播与续播共用）。
 *
 * <p>两条通路的插入位置规则必须一致，否则同一句话在「发送方视角」和「切回来之后」
 * 会落在不同位置，看起来就像重复/错位。
 */
function insertSupplementInto(target, content) {
  // 收束当前行 + 插入补充行（含「先清掉末尾空占位」的处理），细节见 utils/streamRows.js
  // 补充行只承载用户那句话：若复用当前行，后续模型正文会写进气泡里，视觉上就叠在一起了。
  insertSupplementRow(rowsOf(target), nextRowKey, { content, time: hhmm() })
  autoFollow.value = true
  scrollToBottom()
}

/**
 * 生成过程中追加补充说明：不中断本轮，后端会在下一个轮次边界注入模型上下文。
 *
 * <p>本地不再直接插行：这句话由后端广播成一条带内容 {@code supplement} 事件
 * （见 ChatStreamService#supplement），发送方与续播方都按事件插入。
 * 好处是「用户补了什么」不再依赖本地状态——切走会话、刷新页面之后依然能看到它，
 * 也不会因为本地插一份、拉库又回来一份而重复显示。
 *
 * <p>若当前没有在跑的任务，提示用户直接正常发送即可。
 */
async function onSupplement(text) {
  const sid = sessionId.value
  const content = String(text || '').trim()
  if (!sid || !content) return
  try {
    const res = await api.supplement(sid, content)
    if (res?.applied) {
      showMessage('已补充，agent 会在下一步看到')
    } else {
      showMessage('当前没有正在执行的任务，请直接发送', 'error')
    }
  } catch (e) {
    console.warn('supplement failed:', e)
    showMessage(e.message, 'error')
  }
}

/** 工具卡「AI 解释命令」：基于当前会话让模型解释一条命令，返回解释文本。 */
/**
 * 会话绑定服务器变更后刷新会话信息（服务器名要显示在顶栏）。
 *
 * <p>绑定本身由 ChatHeader 调接口完成，这里只做同步：重新拉取会话详情，
 * 让 currentSession.serverName 立即更新，不必刷新整页。
 */
/**
 * 导出当前会话的对话记录（markdown）。
 *
 * <p>为什么不走 api.request + Blob：对话可能很长，走 fetch 要把整份内容读进内存
 * 再拼 Blob，浏览器还拿不到下载进度；直接用直链交给浏览器下载即可，
 * 后端已经设好 Content-Disposition 与编码后的文件名。
 */
async function onExportSession() {
  const sid = sessionId.value
  if (!sid) {
    showMessage('新会话还没有可导出的内容', 'error')
    return
  }
  // 导航式下载带不上 X-Auth-Token，先取短时效令牌拼进 URL
  try {
    const { token } = await api.createDownloadToken()
    window.location.href = api.exportSessionUrl(sid, token)
  } catch (e) {
    showMessage(e.message || '导出失败', 'error')
  }
}

async function onServerChanged() {
  const sid = sessionId.value
  if (!sid) return
  try {
    const s = await api.getSession(sid)
    if (s && sessionId.value === sid) {
      const idx = sessions.value.findIndex((x) => x.id === sid)
      if (idx >= 0) sessions.value.splice(idx, 1, s)
    }
  } catch (e) {
    console.warn('refresh session after server bind failed:', e)
  }
}
async function onExplainCommand(command, refresh = false) {
  const sid = sessionId.value
  if (!sid) throw new Error('当前没有可用会话')
  return await api.explainCommand(sid, command, refresh)
}

/**
 * 解析「待识别图片」的引用，取回可直接放进 <img src> 的地址。
 *
 * <p>取图细节（工作区路径 / 附件 / 公网 URL / 内联图四种）收在 utils/toolImage.js：
 * Agent 页同样会渲染工具卡，两处各写一份必然漂移。
 *
 * <p>这里只负责补上 App 才知道的那一项：当前会话的工作区根目录。
 *
 * @param {{kind: string, ref?: string}} imageRef 后端随工具卡下发的图片引用
 */
async function onResolveToolImage(imageRef) {
  return resolveToolImage(imageRef, { root: currentWorkspace.value?.path || '' })
}

// 供 MessageItem -> ToolCallCard 使用
provide('onToolDecide', onToolDecide)
// 供 ToolCallCard 的「AI 解释命令」使用
provide('onExplainCommand', onExplainCommand)
// 供 ToolCallCard 的「回填手动执行输出」使用
provide('onManualOutput', onManualOutput)
// 供 ToolCallCard 的「查看待识别图片」使用（见 onResolveToolImage）
provide('onResolveToolImage', onResolveToolImage)

// 浏览器前进 / 后退时同步路由（仅对话页与群聊；编辑器新标签页内无导航需求）
function onPopState() {
  if (isEditorRoute.value) return
  // 后退到 /team/{uuid}：直接切回群视图（不重新拉取列表，群组件自己会加载）
  const teamUuid = teamUuidFromUrl()
  if (teamUuid) {
    if (teamUuid !== activeTeamUuid.value) {
      activeTeamUuid.value = teamUuid
    }
    return
  }
  // 从群视图后退到会话/首页：先退出群视图，再按地址栏恢复会话
  if (activeTeamUuid.value) activeTeamUuid.value = ''
  // 后退进入 /profile：直接显示个人中心（不重新拉列表，用量由组件自己加载）
  if (isProfileRoute.value) {
    profileOpen.value = true
    return
  }
  // 从 /profile 后退到会话/首页：先退出个人中心
  if (profileOpen.value) profileOpen.value = false
  const uuid = uuidFromUrl()
  if (!uuid) {
    resetToEmpty()
    return
  }
  const hit = sessions.value.find((s) => s.uuid === uuid)
  if (hit) openSession(hit)
}

onMounted(async () => {
  window.addEventListener('popstate', onPopState)
  window.addEventListener('keydown', onGlobalKeydown)
  document.addEventListener('visibilitychange', onVisibilityChange)
  if (isEditorRoute.value) {
    // 编辑器新标签页：跳过对话初始化（也不该停在登录态占位屏上）
    authChecking.value = false
    return
  }
  // 登录校验必须在 init() 之前：init() 会打一串业务接口，
  // 未登录时它们会全部 401，界面上就是一片报错而不是登录框。
  // 校验期间 authChecking 为 true，模板只渲染占位，业务组件（ChatHeader 等）
  // 不会挂载——否则它们会在 /auth/me 返回前抢跑，把 401 抛成未处理的拒绝。
  const ok = await ensureLoggedIn()
  authChecking.value = false
  if (!ok) {
    return
  }
  await startApp()
})

/**
 * 确认登录态：本地有令牌还要回后端验证一次。
 *
 * <p>为什么不信本地「有令牌就算登录」：令牌可能已过期、账号可能已被停用或删除。
 * 只靠本地判断会让用户先看到完整界面、再被一堆 401 顶回来，体验很差。
 */
async function ensureLoggedIn() {
  if (!isLoggedIn()) {
    needLogin.value = true
    return false
  }
  try {
    const data = await fetchMe()
    authFailCount = 0
    currentUser.value = data.user
    isAdmin.value = !!data.isAdmin
    needLogin.value = false
    return true
  } catch (e) {
    // 先分清「登录真的失效」与「服务暂时不可用」——这两者必须区别对待：
    //
    //   · 401/403：令牌确实无效（登出、被吊销、改密、停用）→ 清登录态、回登录页；
    //   · 503：会话/限流服务暂时不可用（Redis 故障）→ **保留令牌**，提示稍后重试。
    //     若这里也 clearAuth()，Redis 抖动几秒就会让所有用户被踢回登录页，
    //     而他们的令牌其实完好——误导，且造成集体重新登录。
    //   · 其它（网络中断、后端重启中）→ 同样保留令牌，回登录页只会让用户白输一次口令。
    if (e.status === 401 || e.status === 403) {
      clearAuth()
      serviceUnavailable.value = ''
      needLogin.value = true
      return false
    }
    if (e.status === 503) {
      // 服务不可用：保留令牌、不跳登录页。整页会渲染「服务暂时不可用」提示，
      // 用户可以手动重试；恢复后无需重新输口令。
      serviceUnavailable.value = e.message || '服务暂时不可用，请稍后重试'
      needLogin.value = false
      return false
    }
    // 网络层失败：本地有令牌就仍进界面，让后续请求自行报错；
    // 没有令牌则只能回登录页。
    needLogin.value = !isLoggedIn()
    return false
  }
}

/** 登录成功后启动业务界面。 */
async function onLoginSuccess(data) {
  currentUser.value = data.user
  isAdmin.value = !!data.isAdmin
  needLogin.value = false
  await startApp()
}

/** 启动对话界面（原本 onMounted 里的一段，抽出以便登录后复用）。 */
async function startApp() {
  init()
  bindListEvents()
  startFindObserver() // 展开/折叠思考与工具结果后重新打标记
  // 全局群事件流：让侧栏的群进度不依赖「用户正打开哪个群」
  connectAllTeamEvents()
  startAuthHeartbeat()
}

// ---------- 登录态心跳 ----------
//
// 令牌是无状态的：管理员重置了这个用户的口令（或停用了账号）之后，
// 服务端无法「通知」已经打开的页面。如果只在「用户下次操作时」才发现 401，
// 那么一个开着页面看历史记录的人会一直以为自己还在登录态。
//
// 这里定时问一次 /auth/me（按主键查一行，代价极低），失配就退回登录页。
// 与 admin 端保持同一间隔，两端行为一致、便于解释。
//
// 间隔刻意取 1 秒（而不是 30 秒）：这一项优先保证「管理员重置口令 / 停用账号后，
// 用户端能尽快自动退回登录页」，而不是节省请求量。
// 代价是每个打开的页面每分钟约 60 次 /auth/me；用户端的心跳还顺带探测
// 「当前会话是否已被删除」，合计约 120 请求/分钟。每次只是按主键查一行，
// 这个量级可以接受。若将来用户规模大到轮询成为负担，正确做法是改成服务端
// 主动推送（SSE 通知下线），而不是调大间隔——那会让「被踢」延迟又变回几十秒。
const AUTH_HEARTBEAT_MS = 1000
let authHeartbeatTimer = null

function startAuthHeartbeat() {
  stopAuthHeartbeat()
  authHeartbeatTimer = setInterval(() => {
    if (document.hidden) return // 后台标签页跳过，回前台时由 visibilitychange 补
    checkSession()
  }, AUTH_HEARTBEAT_MS)
}

function stopAuthHeartbeat() {
  if (authHeartbeatTimer) {
    clearInterval(authHeartbeatTimer)
    authHeartbeatTimer = null
  }
}

/** 主动校验一次登录态。网络抖动不踢人——只有明确的「登录失效」才回登录页。 */
async function checkSession() {
  if (needLogin.value || !isLoggedIn()) return
  try {
    const data = await fetchMe()
    authFailCount = 0
    currentUser.value = data.user
    isAdmin.value = !!data.isAdmin
    // 借这次心跳顺带核实「当前正看着的会话还在不在」：
    // 管理员可能在后台把它删了，而本端既没有 SSE 也没有轮询能感知到。
    // 放在心跳里是因为它本来就每秒跑一次，不额外增加定时器，
    // 也让「会话被删」能在一秒左右被发现，而不是等用户下次发消息才知道。
    if (openedSession.value) await verifyOpenedSessionStillExists(openedSession.value)
  } catch (e) {
    // 401/403 说明令牌真的失效了（改密、停用、删除），必须退出；
    // 其它错误（网络中断、后端重启中）留到下一轮再试。
    //
    // 连错两次才踢人：过滤掉单次网络抖动，避免一瞬间的请求失败就把人踢掉。
    // 注意间隔是 1 秒，所以「连续两次」实际只多等约 1 秒——这是刻意的：
    // 后端重启导致的掉线本来就会让旧令牌失效（未配 harness.auth-token 时
    // 签名密钥是随机的），退回登录页正是正确结果，不该为此拖延。
    if (e.status === 401 || e.status === 403) {
      authFailCount++
      if (authFailCount >= AUTH_FAIL_THRESHOLD) {
        // 不传 reason：回登录页本身已经足够明确，不必再弹「已失效」
        serviceUnavailable.value = ''
        handleSessionExpired('')
      }
      return
    }
    if (e.status === 503) {
      // 服务不可用：只展示提示，**不踢人**、不清登录态。
      // 心跳会继续每秒跑，服务恢复后自动清掉提示——用户无需手动刷新。
      serviceUnavailable.value = e.message || '服务暂时不可用，请稍后重试'
      return
    }
    // 其它错误（网络中断等）：留到下一轮再试，同时清掉可能已过期的提示
    serviceUnavailable.value = ''
  }
}

/** 心跳连续失败多少次才踢人（见 checkSession 的说明）。 */
const AUTH_FAIL_THRESHOLD = 2
/** 连续登录失效计数（成功一次即清零）。 */
let authFailCount = 0

/**
 * 会话失效处理：清登录态、停掉所有后台轮询、回登录页。
 *
 * <p>必须停轮询：否则登录页背后还在定时打接口，每个请求都 401，
 * 控制台会被刷满，服务端也多一堆无效请求。
 *
 * <p><b>为什么默认不弹提示</b>（{@code reason} 传空）：
 * 回登录页本身就是最明确的信号——用户看到登录框就知道要重新登录了。
 * 此前「登录已过期」每次都弹，出现在两种场景里，都是纯噪音：
 * <ul>
 *   <li>后端重启。未配置固定 {@code harness.auth-token} 时签名密钥是随机的
 *       （见 TokenService#resolveKey），重启即所有令牌失效——这是开发与
 *       桌面版的常态，不是用户做错了什么；</li>
 *   <li>令牌自然到期，用户本来就得重新登录。</li>
 * </ul>
 * 真正需要多说一句的只有「被动下线」（口令被管理员改了），
 * 那种情况由调用方显式传 reason。
 */
function handleSessionExpired(reason) {
  authFailCount = 0
  stopAuthHeartbeat()
  stopBgPoll()
  stopSessionPoll()
  stopTeamPoll()
  stopResume()
  clearAuth()
  currentUser.value = null
  isAdmin.value = false
  needLogin.value = true
  // 清掉「属于上一个用户」的本地残留。
  //
  // 配置（模型/工作模式/权限）本身已经按用户存在后端，但前端还有几处
  // localStorage 缓存是「按会话/按设备」而非按用户存的：
  //   · 上次访问的视图（可能指向别人的会话 uuid，登录后会被服务端拒掉）；
  //   · 会话草稿、置顶列表 —— 换个人登录还能看到上一位的输入内容。
  // 这些不清，多用户共用一个浏览器时就会出现「看到别人东西」的观感问题。
  clearUserScopedLocalState()
  if (reason) showMessage(reason, 'error')
}

/**
 * 清理与「当前登录用户」绑定的浏览器本地状态。
 *
 * <p>只清与身份相关的键，<b>不动</b>主题、字号等纯设备级偏好——
 * 那些是同一个人在这台机器上的使用习惯，换账号也不该重置。
 */
function clearUserScopedLocalState() {
  try {
    // 上次访问的视图：指向具体会话/项目群，换用户后该 uuid 不属于他
    localStorage.removeItem(LAST_VIEW_KEY)
    // 会话草稿、置顶、消息反馈：都是「上一位用户的内容」
    // 会话草稿、置顶、消息反馈：都是「上一位用户的内容」。
    // 前缀必须与各处定义保持一致（见 Composer.DRAFT_PREFIX、TeamChat.DRAFT_PREFIX、
    // Sidebar.PIN_KEY、MessageItem.FEEDBACK_PREFIX），否则清不干净。
    const dropPrefixes = ['dsw-composer-draft:', 'dsw-team-draft:', 'dsw-feedback:']
    const dropExact = ['dsw-pinned-sessions']
    const dropKeys = []
    for (let i = 0; i < localStorage.length; i++) {
      const k = localStorage.key(i)
      if (!k) continue
      if (dropExact.includes(k) || dropPrefixes.some((p) => k.startsWith(p))) dropKeys.push(k)
    }
    dropKeys.forEach((k) => localStorage.removeItem(k))
  } catch {
    /* 隐私模式/禁用存储：忽略即可，这些只是体验优化 */
  }
}

onBeforeUnmount(() => {
  window.removeEventListener('popstate', onPopState)
  window.removeEventListener('keydown', onGlobalKeydown)
  document.removeEventListener('visibilitychange', onVisibilityChange)
  stopTeamPoll() // 群进度兜底轮询：组件销毁后不该继续打后端
  stopSessionPoll() // 会话运行状态兜底轮询：同上
  disconnectAllTeamEvents() // 全局群事件流
  clearContextRefresh()

  stopBgPoll()
  stopResume()
  // 「到底部校正」的 ResizeObserver / 定时器：组件销毁后不该继续持有
  stopBottomSettle()
  // 查找相关的定时器 / 帧回调：不清理会在组件销毁后继续跑
  if (searchRaf) {
    clearTimeout(searchRaf)
    searchRaf = 0
  }
  if (flashTimer) {
    clearTimeout(flashTimer)
    flashTimer = null
  }
  if (activeSyncRaf) {
    cancelAnimationFrame(activeSyncRaf)
    activeSyncRaf = 0
  }
  stopFindObserver()
  const el = listEl.value
  if (el) {
    el.removeEventListener('wheel', onListWheel)
    el.removeEventListener('touchstart', onListTouchStart)
    el.removeEventListener('pointerdown', onListPointerDown)
    clearFind(el) // 拆掉 mark 标记，还原 DOM 文本节点
  }
  listElReady = null
})
</script>

<template>
  <!--
    登录态校验中：只渲染一个最小占位，不挂载任何业务组件。

    必要性：本地可能留着已失效的令牌（后端重启后必然如此）。若此时直接挂载
    业务界面，ChatHeader 等组件的 onMounted 会抢在 /auth/me 之前请求接口，
    401 抛成未处理的 Promise 拒绝，被全局兜底转成红条
    「异步操作出错了：未登录或登录已过期」——看起来像应用出错，实际只是要登录。

    占位样式沿用登录页的底色，切换时不闪白。
  -->
  <div v-if="authChecking" class="auth-checking">
    <span class="auth-checking-text">正在恢复登录状态…</span>
  </div>
  <!-- 服务暂时不可用（会话/限流服务故障）：不渲染业务界面，也不跳登录页 -->
  <div v-else-if="serviceUnavailable" class="auth-checking">
    <span class="auth-checking-text">{{ serviceUnavailable }}</span>
  </div>
  <!-- 未登录：整页只显示登录卡片，不渲染任何业务界面 -->
  <LoginPage v-else-if="needLogin" @success="onLoginSuccess" />
  <!-- 文件编辑器页：独立新标签页路由 /editor，左右风格沿用全局深浅主题 -->
  <FileEditor v-else-if="isEditorRoute" :initial-root="editorRoot" />
  <!--
    个人中心：/profile 路由，左侧菜单 + 右侧内容区。

    结构上仍是「侧栏 + 主区域」，与对话页保持一致：
    - 左侧菜单承担「返回会话」「概览/用量切换」「管理后台」「退出登录」；
    - 右侧内容区由 ProfilePage 渲染，滚动与布局规则和对话主区相同。

    与对话页的差异只有侧栏内容：这里列的是账号相关入口，不是会话列表——
    把会话列表放在个人中心旁边会让人误以为「用量和这些会话有关」。
  -->
  <div v-else-if="profileOpen" class="app">
    <!--
      不传 online：连接状态由 ProfilePage 自己探测。
      该状态原本只是 Sidebar 的局部 ref，App 上并没有这个名字——
      之前写成 :online="online" 会让 Vue 在渲染时告警「online is not defined」。
    -->
    <ProfilePage
      :user="currentUser"
      :is-admin="isAdmin"
      :active-tab="profileTab"
      @select-tab="profileTab = $event"
      @close="closeProfile"
      @logout="onLogout"
      @open-admin="onOpenAdmin"
      @open-agent="openAgentPage()"
    />
  </div>
  <div v-else class="app" :class="{ 'nav-open': navOpen }">
    <!-- 移动端：侧栏抽屉遮罩（桌面端侧栏常驻，不渲染遮罩） -->
    <Sidebar
      ref="sidebarEl"
      class="app-sidebar"
      :active-session-id="sessionId"
      :sessions="sessions"
      :workspaces="workspaces"
      :teams="teams"
      :active-team-uuid="activeTeamUuid"
      :in-team-view="inTeamView"
      :is-mobile="isMobile"
      :is-admin="isAdmin"
      :user="currentUser"
      @select="onSelectSession"
      @open-admin="onOpenAdmin"
      @open-agent="openAgentPage()"
      @open-profile="openProfile"
      @logout="onLogout"
      @new-session="onNewSession"
      @new-temp-session="onNewTempSession"
      @new-team="onNewTeam"
      @open-team="openTeam"
      @delete-team="onDeleteTeam"
      @new-workspace-session="onNewWorkspaceSession"
      @export-workspace="onOpenExport"
      @delete="onDeleteSession"
      @delete-many="onDeleteSessions"
      @rename="onRenameSession"
      @close-nav="closeNav"
    />
    <!-- 项目群：只替换右侧内容区（侧栏与会话状态原样保留），交互上与打开会话一致 -->
    <TeamChat
      v-if="inTeamView"
      :team-uuid="activeTeamUuid"
      :is-mobile="isMobile"
      @open-nav="navOpen = true"
      @close="closeTeam"
      @team-update="onTeamUpdate"
    />
    <main v-else class="main">
      <ChatHeader
        ref="chatHeaderEl"
        :title="headerTitle"
        :session-id="sessionId"
        :session-permission="currentSession?.permission || null"
        :workspace-path="currentWorkspace?.path || ''"
        :is-mobile="isMobile"
        :sheet="sheet"
        :session-server-id="currentSession?.serverId || null"
        :session-server-name="currentSession?.serverName || ''"
        :session-temp="currentSession?.temp || false"
        @update:sheet="sheet = $event"
        @open-editor="openEditor"
        @open-settings="settingsOpen = true"
        @open-deleted="deletedOpen = true"
        @export-workspace="onOpenExport"
        @export-session="onExportSession"
        @clear-messages="onClearMessages"
        @convert-to-agent="onConvertToAgent"
        @permission-changed="refreshSessions"
        @server-changed="onServerChanged"
        @rename="(title) => sessionId && onRenameSession(sessionId, title)"
        @open-stats="statsOpen = true"
        @open-version="onOpenVersionFromHeader"
        @open-nav="navOpen = true"
      />
      <div class="chat-scroll">
        <div ref="listEl" class="message-list" @scroll.passive="onListScroll">
          <div class="message-column" :class="{ 'has-rail': railItems.length }">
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
              <MessageItem
                v-for="(m, i) in messageList"
                :key="m.id"
                :message="m"
                :show-head="i === 0 || messageList[i - 1]?.role !== 'assistant'"
                :anchor-index="anchorIndexMap.get(m.id) || 0"
                :flash="flashAnchorId === m.id"
                :turn-commit="turnCommitOf(m)"
                :load-turn-files="() => loadTurnFiles(turnCommitOf(m))"
                @open-version="onOpenVersionFromMessage"
              />
            </template>
          </div>
        </div>
        <!-- 用户向上浏览时提供“回到底部”按钮 -->
        <transition name="jump-fade">
          <button v-if="showJump" class="jump-bottom" title="回到底部" @click="jumpToBottom">
            <AppIcon name="chevron-down" :size="18" />
          </button>
        </transition>
        <!-- 断线/刷新后后台仍在生成：展示状态提示 -->
        <transition name="jump-fade">
          <div v-if="bgRunning" class="bg-run-banner">
            <span class="bg-run-dot"></span>
            上一轮回复仍在后台生成，完成后将自动更新…
          </div>
        </transition>
        <!-- 右侧提问导航：一列小点 = 提问地图，悬停看摘要、点击跳转（长会话快速回看） -->
        <ConversationRail
          :items="railItems"
          :active-index="railActiveIndex"
          :compact="isMobile"
          @jump="onJumpToQuestion"
        />
        <ChatSearchBar
          ref="searchBarEl"
          v-model="searchOpen"
          :total="searchTotal"
          :current="searchCurrent"
          @search="onSearch"
          @step="onSearchStep"
          @close="closeSearch"
        />
      </div>
      <Composer
        ref="composerEl"
        :sending="outputting"
        :compressing="compressingCurrent"
        :compress-busy="compressingElsewhere"
        :compressable="hasCompressibleContext"
        :session-id="sessionId"
        :needs-folder="needsFolder"
        :folder-path="folderPath"
        :folder-changeable="folderChangeable"
        :session-temp="currentSession?.temp || false"
        :is-mobile="isMobile"
        :sheet="sheet"
        @update:sheet="sheet = $event"
        @send="onSend"
        @stop="onStop"
        @supplement="onSupplement"
        @pick-folder="onOpenPicker"
        @handoff="onHandoff"
        @compress="onCompress"
        @promote="onPromoteTemp"
      />
    </main>
    <DirectoryPicker v-model="pickerOpen" @select="onFolderPick" />
    <!--
      设置弹窗。
      config-changed：设置页改了模型提供商（增删/激活/启停）后通知顶栏重载，
      否则顶栏的「模型」胶囊会停在旧值，得刷新整页才同步。
    -->
    <SettingsDialog v-model="settingsOpen" @config-changed="onConfigChanged" />
    <!-- 最近删除：软删除的会话在这里恢复或彻底删除 -->
    <DeletedSessionsDialog
      :open="deletedOpen"
      @close="deletedOpen = false"
      @restored="onSessionsRestored"
    />
    <WorkspaceExportDialog
      v-model="exportOpen"
      :root="exportTarget?.path || ''"
      :name="exportTarget?.name || ''"
    />
    <SessionStatsDialog
      v-model="statsOpen"
      :session-id="sessionId"
      :title="headerTitle"
      :messages="messageList"
    />
    <!-- 版本历史：查看每轮对话前后的文件变更（懒加载，只有打开时才拉入 diff 组件） -->
    <VersionHistoryDialog
      v-model="versionOpen"
      :workspace-path="currentWorkspace?.path || ''"
      :name="currentWorkspace?.name || ''"
      :session-id="sessionId"
      :focus="versionFocus"
      @close="versionFocus = null"
    />
  </div>
  <!-- 全局反馈层（确认弹窗 + 轻提示）：对话页与编辑器页共用 -->
  <FeedbackHost />
  <!-- 右上角后台任务进度：与轻提示分开（进度需要持续可见、不自动消失） -->
  <TaskProgressHost />
</template>

<style scoped>
/* 登录态校验中的占位：只用底色 + 一句说明，避免白屏闪烁 */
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

/* 支持 dvh 时跟随移动浏览器可视高度（地址栏/键盘收放不再溢出），与 theme.css 保持一致 */
@supports (height: 100dvh) {
  .app {
    height: 100dvh;
  }
}

/* 侧栏抽屉遮罩：仅移动端渲染（见模板 v-if），桌面端侧栏常驻无需遮罩 */
.nav-scrim {
  position: fixed;
  inset: 0;
  z-index: 55;
  background: rgba(0, 0, 0, 0.45);
  backdrop-filter: blur(2px);
}

.scrim-enter-active,
.scrim-leave-active {
  transition: opacity 0.2s ease;
}

.scrim-enter-from,
.scrim-leave-to {
  opacity: 0;
}

.main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  background: var(--dsw-bg-base);
}

/* 聊天滚动区域：内部列表滚动，悬浮按钮相对该区域定位（不随内容滚动） */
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

/* 回到底部按钮 */
.jump-bottom {
  position: absolute;
  right: 26px;
  bottom: 22px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 36px;
  height: 36px;
  border-radius: 50%;
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  color: var(--dsw-text-2);
  box-shadow: var(--dsw-shadow-pop);
  cursor: pointer;
  z-index: 10;
  transition:
    background 0.15s,
    color 0.15s,
    border-color 0.15s,
    transform 0.15s;
}

.jump-bottom:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
  border-color: var(--dsw-border-accent);
  transform: translateY(-1px);
}

/* 后台生成状态横幅 */
.bg-run-banner {
  position: absolute;
  top: 16px;
  left: 50%;
  transform: translateX(-50%);
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 6px 14px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  color: var(--dsw-text-2);
  font-size: 12.5px;
  box-shadow: var(--dsw-shadow-pop);
  white-space: nowrap;
  z-index: 10;
}

.bg-run-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--dsw-accent);
  animation: bg-dot-pulse 1.2s ease-in-out infinite;
}

@keyframes bg-dot-pulse {
  0%,
  100% {
    opacity: 0.35;
    transform: scale(0.85);
  }
  50% {
    opacity: 1;
    transform: scale(1.15);
  }
}

.jump-fade-enter-active,
.jump-fade-leave-active {
  transition:
    opacity 0.18s,
    transform 0.18s;
}

.jump-fade-enter-from,
.jump-fade-leave-to {
  opacity: 0;
  transform: translateY(8px);
}

.message-column {
  max-width: 760px;
  margin: 0 auto;
  padding: 8px 24px 20px;
}
/* 有提问时给右缘多留一条窄通道，让右侧导航的小点不骑在文字上（窄屏尤其明显）。
   用 padding 而不是其它手段，正文换行宽度会真正变窄。 */
.message-column.has-rail {
  padding-right: 40px;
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

/* ============================================================
   窄屏适配（断点与 src/utils/device.js 保持一致）
   ============================================================ */

/* 平板 / 窄窗口（≤1024px）：仍是双栏，只收窄留白，把横向空间还给正文 */
@media (max-width: 1024px) {
  .message-column {
    padding: 8px 16px 20px;
  }

  /* 平板宽度同样需要为右侧导航留通道 */
  .message-column.has-rail {
    padding-right: 34px;
  }

  .ws-welcome {
    padding: 72px 20px 32px;
  }
}

/* 移动端（≤768px）：侧栏变左侧抽屉，主区全宽 */
@media (max-width: 768px) {
  /* 抽屉态侧栏：脱离文档流覆盖在内容之上，默认左移出屏，展开时滑入。
     宽度与内部排版由 Sidebar 的窄屏样式负责，这里只管定位与动画。 */
  .app-sidebar {
    position: fixed;
    top: 0;
    bottom: 0;
    left: 0;
    z-index: 60;
    transform: translateX(-100%);
    transition: transform 0.24s cubic-bezier(0.32, 0.72, 0, 1);
    box-shadow: none;
    /* 横屏刘海机在左侧时的安全区留白 */
    padding-left: env(safe-area-inset-left, 0px);
  }

  .app.nav-open .app-sidebar {
    transform: none;
    box-shadow: var(--dsw-shadow-pop);
  }

  /* 尊重系统「减少动态效果」设置 */
  @media (prefers-reduced-motion: reduce) {
    .app-sidebar {
      transition: none;
    }
  }

  .message-column {
    max-width: 100%;
    padding: 6px 12px 16px;
  }

  /* 窄屏右缘通道收窄（小点本身也更紧凑），避免正文被挤得太窄 */
  .message-column.has-rail {
    padding-right: 26px;
  }

  /* 「回到底部」抬高，避开输入区与手势条 */
  .jump-bottom {
    right: 14px;
    bottom: calc(14px + env(safe-area-inset-bottom, 0px));
  }

  /* 后台生成提示：窄屏不再强制单行，避免长文案溢出 */
  .bg-run-banner {
    top: 10px;
    max-width: calc(100% - 20px);
    white-space: normal;
    text-align: center;
    line-height: 1.45;
  }

  .ws-welcome {
    padding: 48px 16px 24px;
  }

  .ws-welcome-icon {
    width: 60px;
    height: 60px;
    border-radius: 18px;
  }

  .loading-hint {
    padding: 28px 0;
  }
}
</style>
