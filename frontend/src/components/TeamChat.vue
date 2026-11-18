<script>
// 群聊视图：作为「右侧内容区」的一块面板渲染（不接管整页）
//
// 交互沿用聊天软件的习惯：
//   · 上方一条紧凑信息栏（群名 / 成员头像条 / 进行中状态 / 返回）
//   · 中间是气泡式消息流，同一个人的连续发言合并成一组，跨时段插时间分隔
//   · 计划卡钉在消息流里，随时能看到「到哪一步了」
//   · 下方是输入区，Enter 发送、Shift+Enter 换行，进行中显示「停止」
//   · 成员与产物收进右侧可滑出的抽屉，默认收起——聊天时不该被侧栏挤窄
export default {
  name: 'TeamChat',
}
</script>

<script setup>
import { ref, computed, watch, onMounted, onBeforeUnmount, nextTick } from 'vue'
import { api, streamTeamEvents } from '../api/index.js'
import { showMessage } from '../utils/message.js'
import { confirmDialog } from '../utils/modal.js'
import { findAndHighlight, clearFind, scrollToHit } from '../utils/finder.js'
import AppIcon from './AppIcon.vue'
import BottomSheet from './BottomSheet.vue'
import ChatSearchBar from './ChatSearchBar.vue'
import TeamMemberPanel from './TeamMemberPanel.vue'
import TeamMessageItem from './TeamMessageItem.vue'
import TeamSidePanel from './TeamSidePanel.vue'

const props = defineProps({
  // 群 uuid（侧栏选中项 / URL 深链 /team/{uuid}）
  teamUuid: { type: String, default: '' },
  // 移动端（≤768px）：成员与产物收进底部抽屉，信息栏精简
  isMobile: { type: Boolean, default: false },
})

// open-nav：移动端请求打开左侧会话抽屉（从群聊退回会话列表的唯一入口）
// team-update：本群的计划/运行状态/成员状态有变化（侧栏据此实时更新，不必等手动刷新）
const emit = defineEmits(['open-nav', 'close', 'team-update'])

const team = ref(null)
const members = ref([])
const messages = ref([])
const tasks = ref([])
const artifacts = ref([])
const plan = ref(null)
const loading = ref(true)
const sending = ref(false)
const running = ref(false)
const draft = ref('')
// 正在干活的人（并行时可能多个）：只有它们才显示「正在输入」
const workingMembers = ref([])

// 右侧抽屉（桌面端）：'' | 'members' | 'work'
const drawer = ref('')
// 移动端底部抽屉：'' | 'members' | 'work'
const sheet = ref('')

const listEl = ref(null)
const inputEl = ref(null)
const autoFollow = ref(true)
const showJump = ref(false)

// ---------- 群内搜索（Ctrl/Cmd+F）----------
//
// 群消息往往比单会话更长（谁说了什么、预算多少），更需要搜索；此前这里刻意放行给浏览器
// 原生查找，结果是「同一个应用里会话能搜、群不能搜」。复用会话侧同一套 finder 与搜索条，
// 标记逻辑（只标可见节点、编号按文档顺序）完全一致。
const searchOpen = ref(false)
const searchKeyword = ref('')
const searchTotal = ref(0)
const searchCurrent = ref(0) // 1 起；0 = 尚未定位
const searchBarEl = ref(null)

/** 执行一次搜索：清旧标记 → 打新标记 → 定位到第 1 个命中。 */
function runTeamSearch(query) {
  const root = listEl.value
  if (!root) return
  const q = String(query || '').trim()
  searchKeyword.value = q
  if (!q) {
    clearFind(root)
    searchTotal.value = 0
    searchCurrent.value = 0
    return
  }
  const { total } = findAndHighlight(root, q)
  searchTotal.value = total
  if (!total) {
    searchCurrent.value = 0
    return
  }
  searchCurrent.value = 1
  scrollToHit(root, 1)
}

/** 上一个 / 下一个命中（循环）。 */
function stepTeamSearch(step) {
  const root = listEl.value
  const total = searchTotal.value
  if (!root || !total) return
  const next = ((searchCurrent.value - 1 + step + total) % total) + 1
  searchCurrent.value = next
  scrollToHit(root, next)
}

/** 打开搜索条（Ctrl+F 或顶栏按钮）。 */
function openSearch() {
  searchOpen.value = true
  nextTick(() => searchBarEl.value?.focus?.())
}

/** 关闭搜索条：顺手清掉所有高亮，避免留在页面上。 */
function closeSearch() {
  searchOpen.value = false
  searchKeyword.value = ''
  searchTotal.value = 0
  searchCurrent.value = 0
  if (listEl.value) clearFind(listEl.value)
}

// 可选模型清单：让用户按活儿的轻重给不同成员配不同模型（后端 updateTeamMember 支持 model 字段）
const modelOptions = ref([])

// ---------- 群消息分页 ----------
// 每页条数：群消息比单会话更容易堆积，首屏只取最近若干条
const TEAM_MESSAGE_PAGE_SIZE = 50
const hasEarlierMessages = ref(false)
const earlierCursor = ref(null)
const loadingEarlier = ref(false)

/**
 * 往上游时加载更早的群消息，并保持当前阅读位置。
 *
 * <p>和会话侧同一套做法：插入前后各记一次滚动高度，把差值补回 scrollTop，
 * 否则用户刚才看的那段会被顶走。
 */
async function loadEarlierMessages() {
  const id = teamId.value
  const before = earlierCursor.value
  if (!id || before == null || loadingEarlier.value || !hasEarlierMessages.value) return
  loadingEarlier.value = true
  const el = listEl.value
  const prevHeight = el ? el.scrollHeight : 0
  const prevTop = el ? el.scrollTop : 0
  try {
    const page = await api.getTeamMessagesPage(id, { before, limit: TEAM_MESSAGE_PAGE_SIZE })
    if (disposed || id !== teamId.value) return
    const older = page?.items || []
    if (older.length) {
      messages.value = [...older, ...messages.value]
      await nextTick()
      if (el) el.scrollTop = prevTop + (el.scrollHeight - prevHeight)
    }
    hasEarlierMessages.value = !!page?.hasMore
    earlierCursor.value = page?.nextBefore ?? null
  } catch (e) {
    showMessage(e.message || '加载更早的消息失败', 'error')
  } finally {
    loadingEarlier.value = false
  }
}

// 事件流与定时器句柄：SSE 断开重连、调度结束后的防抖重拉
let eventsAbort = null
let reloadTimer = null
let reconnectTimer = null
let disposed = false

// ---------- 群名就地重命名 ----------
const renaming = ref(false)
const renameText = ref('')
const renameEl = ref(null)

/** 进入重命名态：预填当前群名并聚焦全选。 */
async function startRename() {
  if (!team.value || isArchived.value) return
  renaming.value = true
  renameText.value = team.value.title || ''
  await nextTick()
  renameEl.value?.focus()
  renameEl.value?.select()
}

function cancelRename() {
  renaming.value = false
  renameText.value = ''
}

/**
 * 提交群名：空内容或未改动视为取消。
 *
 * <p>成功后同步更新本地 team 与侧栏（notifyTeamUpdate）：侧栏那条读的是 App 里的 teams，
 * 不主动上报就会停在旧名字上，用户只能刷新整页才能看到新名。
 */
async function commitRename() {
  if (!renaming.value) return
  const id = teamId.value
  const next = renameText.value.trim()
  const current = (team.value?.title || '').trim()
  renaming.value = false
  renameText.value = ''
  if (!id || !next || next === current) return
  try {
    const updated = await api.renameTeam(id, next)
    if (updated) team.value = { ...team.value, ...updated }
    notifyTeamUpdate()
    showMessage('已重命名这个群')
  } catch (e) {
    showMessage(e.message || '重命名失败', 'error')
  }
}

const teamId = computed(() => team.value?.id || null)
const isArchived = computed(() => team.value?.status === 'archived')
const memberMap = computed(() => {
  const map = new Map()
  for (const m of members.value) map.set(m.roleKey, m)
  return map
})

/** 组内除组长外的帮手（信息栏头像条只展示真正干活的人）。 */
const workers = computed(() => members.value.filter((m) => !m.isManager))
const managerMember = computed(() => members.value.find((m) => m.isManager) || null)

/** 头像条最多显示几个（再多就折叠成 +N，避免顶栏被撑爆）。 */
const AVATAR_LIMIT = 6
const visibleWorkers = computed(() => workers.value.slice(0, AVATAR_LIMIT))
const hiddenWorkerCount = computed(() => Math.max(0, workers.value.length - AVATAR_LIMIT))

/** 正在输入的人（并行时会同时出现多个）。 */
const typingList = computed(() => {
  const list = workingMembers.value.map((key) => memberMap.value.get(key)).filter(Boolean)
  return list
})

const canSend = computed(() => {
  const text = draft.value.trim()
  return !!text && !sending.value && !isArchived.value
})

function hhmm(value) {
  const d = parseDate(value)
  if (!d) return ''
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
}

function parseDate(value) {
  if (!value) return null
  const d = new Date(String(value).replace(' ', 'T'))
  return Number.isNaN(d.getTime()) ? null : d
}

/** 时间分隔条文案：今天只显示时间，跨天补上日期。 */
function dividerText(value) {
  const d = parseDate(value)
  if (!d) return ''
  const now = new Date()
  const sameDay =
    d.getFullYear() === now.getFullYear() &&
    d.getMonth() === now.getMonth() &&
    d.getDate() === now.getDate()
  if (sameDay) return hhmm(value)
  return `${d.getMonth() + 1}月${d.getDate()}日 ${hhmm(value)}`
}

// ---------- 消息分组：同一个人的连续发言合并，跨时段插时间分隔 ----------
const GROUP_GAP_MS = 5 * 60 * 1000

/**
 * 渲染用的消息序列：每条带上 grouped（合并到上一条）与 divider（是否插入时间分隔）。
 *
 * <p>为什么要分组：群里的消息大多是「几个人各说一段」，不合并的话每一行都要重复
 * 头像 + 名字 + 时间，一屏能看到的有效内容被挤掉一半；合并后视觉上就是一段对话。
 *
 * <p>计划卡与系统事件不参与合并：它们是结构化的节点，单独成块才看得清。
 */
const renderedMessages = computed(() => {
  const out = []
  let prev = null
  let prevTs = 0
  for (const m of messages.value) {
    const ts = parseDate(m.createdAt)?.getTime() || 0
    const blocking = m.role === 'system' || m.role === 'plan'
    const prevBlocking = !!prev && (prev.role === 'system' || prev.role === 'plan')
    const sameSender =
      !!prev &&
      !blocking &&
      !prevBlocking &&
      prev.role === m.role &&
      (m.senderRoleKey || '') === (prev.senderRoleKey || '')
    const gap = ts && prevTs ? ts - prevTs : 0
    const grouped = sameSender && gap >= 0 && gap <= GROUP_GAP_MS
    const divider = !prev || gap > GROUP_GAP_MS || blocking || prevBlocking
    out.push({
      message: m,
      grouped,
      divider,
      dividerLabel: divider ? dividerText(m.createdAt) : '',
      time: hhmm(m.createdAt),
    })
    prev = m
    prevTs = ts
  }
  return out
})

function scrollToBottom() {
  nextTick(() => {
    const el = listEl.value
    if (el) el.scrollTop = el.scrollHeight
  })
}

function onListScroll() {
  const el = listEl.value
  if (!el) return
  const gap = el.scrollHeight - el.scrollTop - el.clientHeight
  autoFollow.value = gap <= 60
  showJump.value = gap > 200
  // 滚到接近顶部时预取更早的一页（真滚到 0 再加载会让用户先看到一段空白）
  if (el.scrollTop < 120 && hasEarlierMessages.value && !loadingEarlier.value) {
    loadEarlierMessages()
  }
}

function jumpToBottom() {
  autoFollow.value = true
  showJump.value = false
  nextTick(() => {
    listEl.value?.scrollTo({ top: listEl.value.scrollHeight, behavior: 'smooth' })
  })
}

/** 从成员表里算出「谁正在忙」（断线重连后也能立刻恢复正确的状态）。 */
function syncWorkingMembers() {
  workingMembers.value = members.value.filter((m) => m.status === 'working').map((m) => m.roleKey)
}

/** 加载群详情 + 消息 + 任务 + 产物（进页面、切换群、调度结束后都走这里）。 */
async function loadAll() {
  if (!props.teamUuid) {
    loading.value = false
    return
  }
  loading.value = true
  try {
    const detail = await api.getTeamByUuid(props.teamUuid)
    if (disposed) return
    team.value = detail
    members.value = detail.members || []
    plan.value = detail.plan || null
    running.value = !!detail.running
    const [msgRes, taskRes, artRes] = await Promise.all([
      api.getTeamMessagesPage(detail.id, { limit: TEAM_MESSAGE_PAGE_SIZE }),
      api.getTeamTasks(detail.id),
      api.getTeamArtifacts(detail.id),
    ])
    if (disposed) return
    messages.value = msgRes.items || []
    hasEarlierMessages.value = !!msgRes.hasMore
    earlierCursor.value = msgRes.nextBefore ?? null
    tasks.value = taskRes.items || []
    artifacts.value = artRes.items || []
    syncWorkingMembers()
    loading.value = false
    autoFollow.value = true
    scrollToBottom()
    // 以接口返回为准校正一次侧栏：刷新页面/切群进来时，侧栏也该是这份数据
    notifyTeamUpdate()
  } catch (e) {
    loading.value = false
    showMessage(e.message || '加载群失败', 'error')
  }
}

/**
 * 追加一条消息（带 id 去重：SSE 推送与主动刷新可能重复到同一条）。
 *
 * <p>若本地已有同内容的「乐观回显」用户消息，用这条真实消息替换它而不是再追加一条：
 * 否则用户发一句话会在消息流里看到两遍（一遍本地占位、一遍后端推回）。
 */
function appendMessage(message) {
  if (!message || message.id == null) return
  if (messages.value.some((m) => m.id === message.id)) return
  if (message.role === 'user') {
    const pendingIndex = messages.value.findIndex(
      (m) => m.pending && m.role === 'user' && m.content === message.content
    )
    if (pendingIndex !== -1) {
      messages.value.splice(pendingIndex, 1, message)
      if (autoFollow.value) scrollToBottom()
      return
    }
  }
  messages.value.push(message)
  // 计划卡自带最新计划快照：把它同步到头部，用户不必往上翻
  if (message.role === 'plan' && message.meta?.plan) {
    plan.value = message.meta.plan
  }
  if (autoFollow.value) scrollToBottom()
}

/**
 * 把本群的实时状态告诉父组件（App → 侧栏）。
 *
 * <p>为什么必须上报：侧栏的群分组读的是 App 里的 teams 列表，
 * 只有本组件多接了一条 SSE。不把计划/运行状态/成员状态传出去，
 * 侧栏就会停在进入群那一刻的旧值，用户只能刷新整页才对得上。
 *
 * <p>只传增量字段：父组件按 uuid 合并进已有条目，不整条替换，
 * 免得把侧栏里的 sessions 等字段覆盖掉。
 */
function notifyTeamUpdate() {
  if (!team.value) return
  emit('team-update', {
    id: team.value.id,
    uuid: team.value.uuid,
    title: team.value.title,
    running: running.value,
    workingRoles: [...workingMembers.value],
    plan: plan.value,
    // 整份成员名单一起上报：侧栏第三层是按「成员会话」渲染的，
    // 只传 workingRoles 的话，组长新点名的帮手在侧栏根本不出现（没有可落的行），
    // 绿点自然也没地方画。这里传全量，父组件据此「增删改」侧栏那份会话列表。
    members: members.value.map((m) => ({
      roleKey: m.roleKey,
      displayName: m.displayName,
      emoji: m.emoji,
      status: m.status,
      isManager: m.isManager,
      enabled: m.enabled,
      sessionId: m.sessionId,
    })),
  })
}

/** 接上群事件流：谁接手、谁干完、计划变化都由它推送。 */
async function connectEvents() {
  const id = teamId.value
  if (!id) return
  disconnectEvents()
  const ac = new AbortController()
  eventsAbort = ac
  try {
    await streamTeamEvents(
      id,
      {
        hello: (d) => {
          running.value = !!d?.running
          notifyTeamUpdate()
        },
        message: (d) => appendMessage(d),
        member: (d) => {
          const target = members.value.find((m) => m.roleKey === d?.roleKey)
          if (target) {
            target.status = d.status
            // 新点名的帮手会先以 member 事件出现，本地列表要及时补上
            if (d.displayName && !target.displayName) target.displayName = d.displayName
          } else if (d?.roleKey) {
            members.value.push({
              roleKey: d.roleKey,
              displayName: d.displayName,
              emoji: d.emoji,
              status: d.status,
              duty: d.duty,
              enabled: d.enabled,
              isManager: d.isManager,
              // 侧栏要靠它把这位新帮手渲染成一行会话，缺了就只能等刷新整页
              sessionId: d.sessionId ?? null,
            })
          }
          syncWorkingMembers()
          notifyTeamUpdate()
        },
        plan: (d) => {
          if (d) {
            plan.value = d
            notifyTeamUpdate()
          }
        },
        task_start: () => {
          running.value = true
          notifyTeamUpdate()
        },
        task: () => refreshTasks(),
        notice: (d) => {
          if (d?.message) showMessage(d.message, 'info')
        },
        done: () => {
          running.value = false
          workingMembers.value = []
          notifyTeamUpdate()
          scheduleReload()
        },
      },
      { signal: ac.signal }
    )
  } catch (e) {
    if (disposed || ac.signal.aborted) return
    // 连接断了（网络抖动/服务重启）：稍后重连，群页面不该因此变成死页面
    if (reconnectTimer) clearTimeout(reconnectTimer)
    reconnectTimer = setTimeout(() => {
      reconnectTimer = null
      if (!disposed) connectEvents()
    }, 3000)
  }
}

function disconnectEvents() {
  if (eventsAbort) {
    eventsAbort.abort()
    eventsAbort = null
  }
}

/** 调度结束后统一重拉（防抖：一轮可能连发多个 done 相关事件）。 */
function scheduleReload() {
  if (reloadTimer) clearTimeout(reloadTimer)
  reloadTimer = setTimeout(() => {
    reloadTimer = null
    reload()
  }, 400)
}

/** 轻量刷新（不动 loading 骨架）：消息、任务、产物一起对齐。 */
async function reload() {
  const id = teamId.value
  if (!id) return
  try {
    const [msgRes, taskRes, artRes, detail] = await Promise.all([
      api.getTeamMessages(id),
      api.getTeamTasks(id),
      api.getTeamArtifacts(id),
      api.getTeam(id),
    ])
    if (disposed) return
    messages.value = msgRes.items || []
    tasks.value = taskRes.items || []
    artifacts.value = artRes.items || []
    team.value = detail
    members.value = detail.members || []
    plan.value = detail.plan || plan.value
    running.value = !!detail.running
    syncWorkingMembers()
    if (autoFollow.value) scrollToBottom()
    // 重拉后以库里的状态为准再同步一次侧栏（覆盖 SSE 漏收/重连的情况）
    notifyTeamUpdate()
  } catch (e) {
    // 静默失败：下一次事件会再触发刷新
  }
}

async function refreshTasks() {
  const id = teamId.value
  if (!id) return
  try {
    const res = await api.getTeamTasks(id)
    if (!disposed) tasks.value = res.items || []
  } catch (e) {
    /* 任务面板刷新失败不影响主流程 */
  }
}

// ---------- 输入草稿：按群持久化，切换群 / 刷新页面都不丢 ----------
const DRAFT_PREFIX = 'dsw-team-draft:'
function draftKey() {
  return `${DRAFT_PREFIX}${props.teamUuid || ''}`
}
function loadDraft() {
  try {
    return localStorage.getItem(draftKey()) || ''
  } catch {
    return ''
  }
}
function saveDraft(text) {
  try {
    if (text) localStorage.setItem(draftKey(), text)
    else localStorage.removeItem(draftKey())
  } catch {
    /* 存储不可用时忽略 */
  }
}

/**
 * 发言：立即返回（调度在后台跑），过程通过事件流回来。
 *
 * <p>群里已经有人在干活时也照常发送：后端会把它当「插话」处理
 * （落库 + 注入正在干活的成员 + 并入下一次决策），行为与普通会话的生成中补充说明一致。
 * 因此这里不再拦截，只是按返回的 mode 给出不同提示。
 */
async function onSend() {
  const content = draft.value.trim()
  const id = teamId.value
  if (!content || !id || sending.value) return
  sending.value = true
  draft.value = ''
  saveDraft('')
  autoFollow.value = true
  // 乐观回显：立刻把这条用户消息摆进消息流，不等后端 SSE 推回来。
  // 此前要等一轮往返（慢网络下能感觉到 1 秒空白），用户会以为没发出去而重复发送。
  // pending: true 只是本地标记，后端推回同内容的消息后由 appendMessage 替换掉。
  const pendingId = `pending-${Date.now()}`
  messages.value.push({
    id: pendingId,
    role: 'user',
    content,
    senderName: '我',
    createdAt: new Date().toISOString(),
    pending: true,
  })
  scrollToBottom()
  const wasRunning = running.value
  try {
    const res = await api.sendTeamMessage(id, content)
    running.value = true
    // 立刻上报一次：侧栏的小绿点与「第几步」不该等到下一条 SSE 事件才亮起来。
    // 发送接口返回即代表后端已受理并开始调度，这是最早能确定 running 的时刻。
    notifyTeamUpdate()
    if (res?.mode === 'supplement' || wasRunning) {
      // 插进了正在跑的那一轮：不新开一轮，别显示「正在安排…」误导用户
      showMessage('已插进当前这轮，会接着你的意思往前走', 'info')
    }
    // 用户消息由后端落库后经事件流推回；推送迟迟不来时兜底刷新
    setTimeout(() => {
      if (!disposed && !messages.value.some((m) => m.role === 'user' && m.content === content)) {
        reload()
      }
    }, 1500)
  } catch (e) {
    // 发送失败：撤掉乐观回显，并把内容放回输入框，避免用户以为已经发出去了
    messages.value = messages.value.filter((m) => m.id !== pendingId)
    draft.value = content
    saveDraft(content)
    showMessage(e.message || '发送失败', 'error')
  } finally {
    sending.value = false
    nextTick(() => inputEl.value?.focus())
  }
}

/**
 * 把某个失败任务交给组长重新安排。
 *
 * <p>为什么不直接「重跑这个任务」：平台里派活是组长的职责，绕过它命令某个成员会让计划
 * 与执行脱节（它可能已经改了方向）。这里只是替用户把「这件事没做成 + 原因」说清楚，
 * 由组长决定换人、换做法还是先补前置条件。
 */
async function onRetryTask(task) {
  const id = teamId.value
  if (!id || !task || running.value) return
  const who = task.roleName || '成员'
  const reason = (task.error || '').trim()
  const content = [
    `「${who}」这件事没做成${reason ? `：${reason}` : '。'}`,
    task.instruction ? `原任务：${String(task.instruction).slice(0, 300)}` : '',
    '麻烦你重新安排一下：可以换个人，也可以换个做法，必要时先补前置条件。',
  ]
    .filter(Boolean)
    .join('\n')
  sending.value = true
  try {
    await api.sendTeamMessage(id, content)
    running.value = true
    notifyTeamUpdate()
    showMessage('已把失败情况交给组长，它会重新安排')
  } catch (e) {
    showMessage(e.message || '重派失败', 'error')
  } finally {
    sending.value = false
  }
}

function onKeydown(event) {
  // Enter 发送，Shift+Enter 换行（与主对话页一致）；输入法组合中不拦截
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault()
    onSend()
  }
}

/** 输入框随内容长高（最多 160px），避免长指令只看到一行。 */
function autoGrow() {
  const el = inputEl.value
  if (!el) return
  el.style.height = 'auto'
  el.style.height = `${Math.min(el.scrollHeight, 160)}px`
}

async function onStop() {
  const id = teamId.value
  if (!id) return
  try {
    await api.stopTeam(id)
    running.value = false
    workingMembers.value = []
    showMessage('已停下', 'info')
    reload()
  } catch (e) {
    showMessage(e.message || '停止失败', 'error')
  }
}

async function onToggleMember(member) {
  const id = teamId.value
  if (!id) return
  try {
    await api.updateTeamMember(id, member.roleKey, { enabled: !member.enabled })
    await reload()
  } catch (e) {
    showMessage(e.message || '调整失败', 'error')
  }
}

/**
 * 给某个成员换模型（空串 = 跟随全局）。
 *
 * <p>就地更新本地那一条而不是整体 reload：换模型不影响群消息与任务列表，
 * 整页重拉会让抽屉闪一下，还可能把正在展开的成员收起。
 */
async function onMemberModel({ member, model }) {
  const id = teamId.value
  if (!id || !member?.roleKey) return
  try {
    const updated = await api.updateTeamMember(id, member.roleKey, { model })
    if (updated) Object.assign(member, updated)
    showMessage(
      model
        ? `已让「${member.displayName}」使用 ${model}`
        : `「${member.displayName}」已改为跟随全局模型`
    )
  } catch (e) {
    showMessage(e.message || '切换模型失败', 'error')
    await reload()
  }
}

async function onRemoveMember(member) {
  const id = teamId.value
  if (!id) return
  const ok = await confirmDialog({
    title: `让「${member.displayName}」离开这个组？`,
    message: '他之前的产出会留在工作目录里，不会丢。之后组长也不会再派活给他。',
    confirmText: '让他离开',
  })
  if (!ok) return
  try {
    await api.removeTeamMember(id, member.roleKey)
    await reload()
    showMessage('已移出这个组', 'success')
  } catch (e) {
    showMessage(e.message || '移除失败', 'error')
  }
}

async function onArchive() {
  const id = teamId.value
  if (!id) return
  const archiving = !isArchived.value
  const ok = await confirmDialog({
    title: archiving ? '封存这个群？' : '解封这个群？',
    message: archiving
      ? '封存后转为只读，不能再发消息。记录与产出都会保留，可随时导出归档。'
      : '解封后可以继续在群里推进。',
    confirmText: archiving ? '封存' : '解封',
  })
  if (!ok) return
  try {
    if (archiving) await api.archiveTeam(id)
    else await api.unarchiveTeam(id)
    await reload()
    showMessage(archiving ? '已封存' : '已解封', 'success')
  } catch (e) {
    showMessage(e.message || '操作失败', 'error')
  }
}

function onExport() {
  const id = teamId.value
  if (!id) return
  window.location.href = api.exportTeamUrl(id)
}

/** 收起抽屉（桌面右侧抽屉与移动端底部抽屉共用）。 */
function closePanels() {
  drawer.value = ''
  sheet.value = ''
}

/** 空群引导里的示例诉求：点一下直接填进输入框，省去用户想措辞。 */
const SUGGESTIONS = [
  '帮我出一份云南 7 天自驾的行程，含预算',
  '把我这篇论文的结构理一下，缺什么资料也告诉我',
  '帮我把这个项目的接口设计整理成文档',
  '做一份给新人看的入职指引',
]

function useSuggestion(text) {
  draft.value = text
  nextTick(() => {
    autoGrow()
    inputEl.value?.focus()
  })
}

/**
 * 拉一次可选模型清单（供成员面板的模型下拉用）。
 *
 * <p>失败只打日志：模型清单是「锦上添花」的配置能力，拿不到时下拉只剩「跟随全局」，
 * 群聊本身必须照常可用。
 */
async function loadModelOptions() {
  try {
    const res = await api.getProviders()
    const list = res?.items || []
    modelOptions.value = [
      ...new Set(list.map((p) => p.model).filter((m) => !!m && String(m).trim())),
    ]
  } catch (e) {
    console.warn('loadModelOptions failed:', e)
  }
}

onMounted(async () => {
  draft.value = loadDraft()
  window.addEventListener('keydown', onWindowKeydown)
  await Promise.all([loadAll(), loadModelOptions()])
  if (teamId.value) connectEvents()
  nextTick(autoGrow)
})

onBeforeUnmount(() => {
  disposed = true
  window.removeEventListener('keydown', onWindowKeydown)
  disconnectEvents()
  if (reloadTimer) clearTimeout(reloadTimer)
  if (reconnectTimer) clearTimeout(reconnectTimer)
})

/**
 * 窗口级快捷键。
 *
 * <p>Ctrl/Cmd+F：打开群内搜索。此前这里刻意放行给浏览器原生查找（那时没有搜索条），
 * 但结果是「会话能搜、群不能搜」——群消息往往更长，反而更需要搜索。
 * 现在有搜索条了，接管它才是一致的做法。
 *
 * <p>Esc：逐层收起（搜索条 → 抽屉）。不顺手「退出群聊」：Esc 在浏览器里语义很轻，
 * 用它把用户从群里踢回会话区太粗暴；退出走顶栏返回按钮或点侧栏会话。
 */
function onWindowKeydown(e) {
  const key = String(e.key || '').toLowerCase()
  if ((e.ctrlKey || e.metaKey) && !e.shiftKey && !e.altKey && key === 'f') {
    e.preventDefault()
    openSearch()
    return
  }
  if (e.key === 'Escape') {
    if (searchOpen.value) {
      closeSearch()
      return
    }
    if (drawer.value || sheet.value) closePanels()
  }
}

// 输入内容实时落到「本群」的草稿槽位：切群 / 刷新都不丢半截指令
watch(draft, (text) => saveDraft(text))

// 切换群（侧栏点另一个群 / 浏览器前进后退）时重新加载，不必刷新整页
watch(
  () => props.teamUuid,
  async (next, prev) => {
    if (!next || next === prev) return
    loading.value = true
    messages.value = []
    tasks.value = []
    artifacts.value = []
    plan.value = null
    workingMembers.value = []
    team.value = null
    drawer.value = ''
    // 换群后旧的搜索命中已经不存在：关掉搜索条，免得残留一个「1 / 12」却什么都没高亮
    // 分页状态也要复位：否则新群会带着上一群的游标去取更早的消息
    if (searchOpen.value) closeSearch()
    hasEarlierMessages.value = false
    earlierCursor.value = null
    loadingEarlier.value = false
    draft.value = loadDraft()
    await loadAll()
    connectEvents()
    nextTick(() => {
      autoGrow()
      scrollToBottom()
    })
  }
)

// 尺寸变化把底部抽屉收掉：切到桌面宽度时不该留一个移动端面板挂在屏幕上
watch(
  () => props.isMobile,
  (mobile) => {
    if (!mobile) sheet.value = ''
  }
)
</script>
<template>
  <div class="team-view">
    <!-- 顶部信息栏：群名 + 成员头像条 + 进行中状态 + 操作。高度与对话页顶栏接近，切换时不会"跳一下" -->
    <header class="team-head">
      <button v-if="isMobile" class="head-icon" title="打开会话列表" @click="emit('open-nav')">
        <AppIcon name="menu" :size="18" />
      </button>
      <!-- 桌面端：返回会话区。群聊只是内容区的另一种视图，需要一个显式的"回到对话"出口 -->
      <button v-else class="head-icon" title="返回到会话" @click="emit('close')">
        <AppIcon name="chevron-left" :size="18" />
      </button>
      <div class="head-avatar">🧭</div>
      <div class="head-main">
        <div class="head-title-row">
          <!-- 群名支持就地重命名：群名默认取自第一条消息的截断，起错了此前只能重建群 -->
          <input
            v-if="renaming"
            ref="renameEl"
            v-model="renameText"
            class="head-title-input"
            maxlength="100"
            placeholder="群名称"
            @keydown.enter.prevent="commitRename"
            @keydown.esc.prevent="cancelRename"
            @blur="commitRename"
          />
          <template v-else>
            <span class="head-title" :title="team?.title || '群聊'">{{
              team?.title || '群聊'
            }}</span>
            <button v-if="!isArchived" class="title-edit" title="重命名这个群" @click="startRename">
              <AppIcon name="pencil" :size="12" />
            </button>
          </template>
          <span v-if="isArchived" class="head-badge">已封存</span>
          <span v-else-if="running" class="head-badge running">
            <i class="head-dot"></i>
            进行中
          </span>
        </div>
        <div class="head-sub">
          <span class="head-stage">{{ plan?.current || team?.goal || '随时可以把事交给他' }}</span>
          <span v-if="plan?.total" class="head-progress"
            >· {{ plan.doneCount }}/{{ plan.total }} 步</span
          >
          <!--
            群内权限说明：群里所有成员一律「全部允许」，删文件/跑命令都不会逐条弹审批。
            这是刻意的设计（全组共用同一工作目录，逐条卡在谁身上都会让任务交不出文件），
            但用户必须能看见——否则会以为和普通会话一样有审批，出事后才发现没有。
          -->
          <span
            class="head-auto"
            title="群内所有 agent 都在共享工作目录里自动执行，写文件/跑命令不会逐条向你确认；只想审慎操作请改用普通会话"
            >· 群内自动执行</span
          >
        </div>
      </div>

      <!-- 成员头像条：一眼看出这个组里有谁、谁正在忙 -->
      <div
        v-if="workers.length && !isMobile"
        class="head-avatars"
        :title="`组里有 ${workers.length} 位帮手`"
        @click="drawer = drawer === 'members' ? '' : 'members'"
      >
        <div
          v-for="w in visibleWorkers"
          :key="w.roleKey"
          class="head-mini"
          :class="{ busy: w.status === 'working', off: !w.enabled }"
          :title="`${w.displayName}${w.duty ? ' · ' + w.duty : ''}`"
        >
          {{ w.emoji || '🙋' }}
        </div>
        <div v-if="hiddenWorkerCount" class="head-mini more">+{{ hiddenWorkerCount }}</div>
      </div>

      <div class="head-actions">
        <button
          class="head-btn"
          :class="{ active: drawer === 'members' || sheet === 'members' }"
          title="组里的人"
          @click="
            isMobile
              ? (sheet = sheet === 'members' ? '' : 'members')
              : (drawer = drawer === 'members' ? '' : 'members')
          "
        >
          <AppIcon name="users" :size="16" />
          <span class="head-btn-label">成员</span>
        </button>
        <button
          class="head-btn"
          :class="{ active: drawer === 'work' || sheet === 'work' }"
          title="在做的事与产出"
          @click="
            isMobile
              ? (sheet = sheet === 'work' ? '' : 'work')
              : (drawer = drawer === 'work' ? '' : 'work')
          "
        >
          <AppIcon name="list" :size="16" />
          <span class="head-btn-label">产出</span>
        </button>
        <!-- 群内搜索：Ctrl/Cmd+F 的等价入口，触屏用户没有键盘也点得到 -->
        <button
          class="head-btn"
          :class="{ active: searchOpen }"
          title="在群里查找（Ctrl+F）"
          @click="searchOpen ? closeSearch() : openSearch()"
        >
          <AppIcon name="search" :size="16" />
        </button>
        <button
          class="head-btn"
          :title="isArchived ? '解封' : '封存（转为只读）'"
          @click="onArchive"
        >
          <AppIcon :name="isArchived ? 'unlock' : 'archive'" :size="16" />
        </button>
        <button class="head-btn" title="导出群记录（zip）" @click="onExport">
          <AppIcon name="download" :size="16" />
        </button>
      </div>
    </header>

    <div class="team-body">
      <main class="team-chat">
        <div ref="listEl" class="msg-stream" @scroll.passive="onListScroll">
          <div v-if="loading" class="stream-hint">加载中…</div>

          <div v-else-if="!messages.length" class="stream-empty">
            <div class="empty-icon">🧭</div>
            <p class="empty-title">组长已就位</p>
            <p class="empty-desc">
              直接说你想做什么，他会判断该怎么做、需要找谁来帮忙。<br />
              写方案、做行程、整文档、查资料、写代码都行——组里的人是他按需找的。
            </p>
            <div class="empty-chips">
              <button
                v-for="s in SUGGESTIONS"
                :key="s"
                class="empty-chip"
                @click="useSuggestion(s)"
              >
                {{ s }}
              </button>
            </div>
          </div>

          <div v-else class="stream-inner">
            <!-- 更早的群消息按需加载：长群首屏不再一次拉全量 -->
            <div v-if="hasEarlierMessages" class="earlier-hint">
              <button
                type="button"
                class="earlier-btn"
                :disabled="loadingEarlier"
                @click="loadEarlierMessages"
              >
                {{ loadingEarlier ? '加载中…' : '加载更早的消息' }}
              </button>
            </div>
            <template v-for="item in renderedMessages" :key="item.message.id">
              <div v-if="item.divider" class="time-divider">
                <span>{{ item.dividerLabel }}</span>
              </div>
              <TeamMessageItem
                :message="item.message"
                :time="item.time"
                :member="memberMap.get(item.message.senderRoleKey)"
                :grouped="item.grouped"
              />
            </template>

            <!-- 正在处理：并行时同时显示多个人 -->
            <div v-if="running" class="typing-wrap">
              <div v-if="typingList.length" class="typing-list">
                <div v-for="m in typingList" :key="m.roleKey" class="typing">
                  <span class="typing-avatar">{{ m.emoji || '🙋' }}</span>
                  <span class="typing-name">{{ m.displayName }}</span>
                  <span class="typing-dots">
                    <i class="typing-dot"></i>
                    <i class="typing-dot"></i>
                    <i class="typing-dot"></i>
                  </span>
                  <span class="typing-text">正在忙</span>
                </div>
              </div>
              <div v-else class="typing">
                <span class="typing-avatar">🧭</span>
                <span class="typing-name">组长</span>
                <span class="typing-dots">
                  <i class="typing-dot"></i>
                  <i class="typing-dot"></i>
                  <i class="typing-dot"></i>
                </span>
                <span class="typing-text">在安排</span>
              </div>
            </div>
          </div>
        </div>

        <transition name="jump-fade">
          <button v-if="showJump" class="jump-bottom" title="回到最新消息" @click="jumpToBottom">
            <AppIcon name="chevron-down" :size="18" />
          </button>
        </transition>

        <!-- 群内搜索条：Ctrl/Cmd+F 或顶栏放大镜打开，与会话内搜索同一套交互 -->
        <ChatSearchBar
          ref="searchBarEl"
          v-model="searchOpen"
          :total="searchTotal"
          :current="searchCurrent"
          @search="runTeamSearch"
          @step="stepTeamSearch"
          @close="closeSearch"
        />

        <!-- 输入区：与对话页输入区的观感保持一致（圆角框 + 右下角发送） -->
        <div class="team-composer">
          <div v-if="isArchived" class="composer-locked">
            这个群已封存，转为只读。可点右上角「解封」继续推进，或「导出」归档。
          </div>
          <template v-else>
            <div class="composer-box">
              <textarea
                ref="inputEl"
                v-model="draft"
                class="composer-input"
                rows="1"
                :placeholder="
                  running
                    ? '他们在忙，你也可以直接说，会并进这一轮一起考虑（Enter 发送）'
                    : '说说你想做什么，或者对刚做的结果提意见（Enter 发送，Shift+Enter 换行）'
                "
                @input="autoGrow"
                @keydown="onKeydown"
              />
              <div class="composer-tools">
                <span class="composer-hint">
                  {{ running ? '有补充随时说，会被一起考虑' : '说一句，组长安排人干活' }}
                </span>
                <button v-if="running" class="stop-btn" title="停下" @click="onStop">
                  <AppIcon name="stop" :size="14" />
                  停止
                </button>
                <button class="send-btn" :disabled="!canSend" title="发送（Enter）" @click="onSend">
                  <AppIcon name="send" :size="16" />
                </button>
              </div>
            </div>
          </template>
        </div>
      </main>

      <!-- 桌面端右侧抽屉：成员 / 在做的事与产出。默认收起，只在需要时展开 -->
      <transition name="drawer">
        <aside v-if="!isMobile && drawer" class="team-drawer">
          <div class="drawer-head">
            <span class="drawer-title">{{
              drawer === 'members' ? '组里的人' : '在做的事与产出'
            }}</span>
            <button class="head-icon" title="收起" @click="drawer = ''">
              <AppIcon name="x" :size="15" />
            </button>
          </div>
          <div class="drawer-body">
            <TeamMemberPanel
              v-if="drawer === 'members'"
              :members="members"
              :team-id="teamId"
              :running="running"
              :model-options="modelOptions"
              @toggle="onToggleMember"
              @remove="onRemoveMember"
              @model="onMemberModel"
            />
            <TeamSidePanel
              v-else
              :tasks="tasks"
              :artifacts="artifacts"
              :team-id="teamId"
              :running="running"
              @retry-task="onRetryTask"
            />
          </div>
        </aside>
      </transition>
    </div>

    <!-- 移动端：成员与产出收进底部抽屉 -->
    <BottomSheet
      v-if="isMobile"
      :model-value="!!sheet"
      :title="sheet === 'members' ? '组里的人' : '在做的事与产出'"
      @update:model-value="(v) => (sheet = v ? sheet : '')"
    >
      <TeamMemberPanel
        v-if="sheet === 'members'"
        :members="members"
        :team-id="teamId"
        :running="running"
        :model-options="modelOptions"
        @toggle="onToggleMember"
        @remove="onRemoveMember"
        @model="onMemberModel"
      />
      <TeamSidePanel
        v-else
        :tasks="tasks"
        :artifacts="artifacts"
        :team-id="teamId"
        :running="running"
        @retry-task="onRetryTask"
      />
    </BottomSheet>
  </div>
</template>
<style scoped>
/* 整块视图占据 main 的全部空间：侧栏与页面框架由 App 负责，这里只管对话区 */
.team-view {
  flex: 1;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  background: var(--dsw-bg-base);
}

/* ---------- 顶部信息栏 ---------- */
.team-head {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 16px;
  border-bottom: 1px solid var(--dsw-border);
  background: var(--dsw-bg-header);
  backdrop-filter: blur(10px);
  flex-shrink: 0;
  z-index: 5;
}

.head-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-2);
  flex-shrink: 0;
  transition:
    background 0.13s,
    color 0.13s;
}

.head-icon:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.head-avatar {
  width: 30px;
  height: 30px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--dsw-accent-soft);
  font-size: 15px;
  flex-shrink: 0;
}

.head-main {
  flex: 1;
  min-width: 0;
}

.head-title-row {
  display: flex;
  align-items: center;
  gap: 7px;
}

.head-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--dsw-text-1);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
}

/* 群名重命名：按钮平时几乎隐形，hover 群名行时才出现，避免顶栏多一排图标 */
.title-edit {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  flex-shrink: 0;
  border-radius: 4px;
  color: var(--dsw-text-3);
  opacity: 0;
  cursor: pointer;
  transition:
    opacity 0.13s,
    color 0.13s,
    background 0.13s;
}

.head-title-row:hover .title-edit {
  opacity: 1;
}

.title-edit:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.head-title-input {
  min-width: 160px;
  max-width: 320px;
  padding: 2px 7px;
  border-radius: var(--dsw-radius-sm);
  border: 1px solid var(--dsw-border-accent);
  background: var(--dsw-bg-surface);
  font-size: 14px;
  font-weight: 600;
  color: var(--dsw-text-1);
  outline: none;
}

.head-badge {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 0 7px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-3);
  font-size: 10.5px;
  line-height: 17px;
  flex-shrink: 0;
}

.head-badge.running {
  background: var(--dsw-green-soft, rgba(34, 197, 94, 0.12));
  color: var(--dsw-green);
}

.head-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--dsw-green);
  animation: head-pulse 1.4s infinite;
}

@keyframes head-pulse {
  0%,
  100% {
    opacity: 1;
  }
  50% {
    opacity: 0.3;
  }
}

.head-sub {
  display: flex;
  align-items: center;
  gap: 5px;
  margin-top: 1px;
  font-size: 11.5px;
  color: var(--dsw-text-3);
  overflow: hidden;
}

.head-stage {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 「群内自动执行」提示：弱化的等宽小字，常驻但不抢主文案的注意力 */
.head-auto {
  flex-shrink: 0;
  color: var(--dsw-text-3);
  cursor: help;
}

.head-progress {
  flex-shrink: 0;
}

/* 成员头像条：小圆点堆叠，忙的人带呼吸光环 */
.head-avatars {
  display: flex;
  align-items: center;
  flex-shrink: 0;
  cursor: pointer;
  padding: 2px 4px;
  border-radius: var(--dsw-radius-pill);
  transition: background 0.13s;
}

.head-avatars:hover {
  background: var(--dsw-bg-hover);
}

.head-mini {
  width: 24px;
  height: 24px;
  margin-left: -6px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--dsw-bg-surface-2);
  border: 1.5px solid var(--dsw-bg-header);
  font-size: 12px;
  transition: transform 0.15s;
}

.head-mini:first-child {
  margin-left: 0;
}

.head-avatars:hover .head-mini {
  transform: translateY(-1px);
}

.head-mini.busy {
  box-shadow: 0 0 0 2px var(--dsw-green);
}

.head-mini.off {
  opacity: 0.4;
}

.head-mini.more {
  background: var(--dsw-bg-surface);
  color: var(--dsw-text-3);
  font-size: 10px;
  font-weight: 600;
}

.head-actions {
  display: flex;
  align-items: center;
  gap: 2px;
  flex-shrink: 0;
}

.head-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 5px 9px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-2);
  font-size: 12px;
  transition:
    background 0.13s,
    color 0.13s;
}

.head-btn:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.head-btn.active {
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
}

/* ---------- 主体：对话区 + 右侧抽屉 ---------- */
.team-body {
  flex: 1;
  min-height: 0;
  display: flex;
}

.team-chat {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  position: relative;
}

.msg-stream {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 14px 20px 8px;
  scroll-behavior: smooth;
}

.stream-inner {
  max-width: 820px;
  margin: 0 auto;
}

/* 「加载更早的消息」：贴在消息流顶部，样式克制 */
.earlier-hint {
  display: flex;
  justify-content: center;
  padding: 8px 0 4px;
}

.earlier-btn {
  padding: 4px 14px;
  border-radius: var(--dsw-radius-pill);
  border: 1px solid var(--dsw-border);
  background: none;
  font-size: 12px;
  color: var(--dsw-text-3);
  cursor: pointer;
  transition:
    border-color 0.13s,
    color 0.13s,
    background 0.13s;
}

.earlier-btn:hover:not(:disabled) {
  border-color: var(--dsw-border-accent);
  color: var(--dsw-accent-hover);
  background: var(--dsw-accent-softer);
}

.earlier-btn:disabled {
  opacity: 0.6;
  cursor: default;
}

.stream-hint,
.stream-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  height: 100%;
  min-height: 240px;
  color: var(--dsw-text-3);
  font-size: 13px;
  gap: 6px;
}

.empty-icon {
  font-size: 30px;
  margin-bottom: 4px;
}

.empty-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--dsw-text-2);
}

.empty-desc {
  max-width: 420px;
  text-align: center;
  line-height: 1.75;
  font-size: 12.5px;
}

.empty-chips {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 7px;
  margin-top: 12px;
  max-width: 520px;
}

.empty-chip {
  padding: 6px 12px;
  border-radius: var(--dsw-radius-pill);
  border: 1px solid var(--dsw-border);
  background: var(--dsw-bg-surface);
  color: var(--dsw-text-2);
  font-size: 12px;
  transition: all 0.14s;
}

.empty-chip:hover {
  border-color: var(--dsw-border-accent);
  background: var(--dsw-accent-softer);
  color: var(--dsw-accent-hover);
}

/* 时间分隔 */
.time-divider {
  display: flex;
  justify-content: center;
  padding: 8px 0 4px;
}

.time-divider span {
  padding: 2px 10px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-3);
  font-size: 10.5px;
}

/* ---------- 正在输入（并行时多条并排） ---------- */
.typing-wrap {
  padding: 6px 0 2px;
}

.typing-list {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.typing {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 11px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-3);
  font-size: 11.5px;
  width: fit-content;
  max-width: 100%;
}

.typing-avatar {
  font-size: 12px;
  flex-shrink: 0;
}

.typing-name {
  color: var(--dsw-text-2);
  font-weight: 500;
  flex-shrink: 0;
}

.typing-dots {
  display: inline-flex;
  gap: 2px;
  align-items: center;
}

.typing-dot {
  width: 3.5px;
  height: 3.5px;
  border-radius: 50%;
  background: var(--dsw-text-3);
  animation: typing-bounce 1.2s infinite;
}

.typing-dot:nth-child(2) {
  animation-delay: 0.15s;
}

.typing-dot:nth-child(3) {
  animation-delay: 0.3s;
}

@keyframes typing-bounce {
  0%,
  60%,
  100% {
    transform: translateY(0);
    opacity: 0.5;
  }
  30% {
    transform: translateY(-3px);
    opacity: 1;
  }
}

.typing-text {
  flex-shrink: 0;
}

/* 回到最新 */
.jump-bottom {
  position: absolute;
  right: 20px;
  bottom: 96px;
  width: 32px;
  height: 32px;
  border-radius: 50%;
  background: var(--dsw-bg-surface);
  border: 1px solid var(--dsw-border);
  color: var(--dsw-text-2);
  display: flex;
  align-items: center;
  justify-content: center;
  box-shadow: 0 2px 8px rgba(0, 0, 0, 0.12);
  z-index: 4;
}

.jump-fade-enter-active,
.jump-fade-leave-active {
  transition: opacity 0.16s;
}

.jump-fade-enter-from,
.jump-fade-leave-to {
  opacity: 0;
}

/* ---------- 输入区 ---------- */
.team-composer {
  flex-shrink: 0;
  padding: 8px 20px 14px;
  border-top: 1px solid var(--dsw-border);
  background: var(--dsw-bg-base);
}

.composer-locked {
  max-width: 820px;
  margin: 0 auto;
  padding: 12px 14px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-3);
  font-size: 12.5px;
  text-align: center;
  line-height: 1.6;
}

.composer-box {
  max-width: 820px;
  margin: 0 auto;
  border-radius: var(--dsw-radius-lg);
  border: 1px solid var(--dsw-border);
  background: var(--dsw-bg-input);
  padding: 8px 10px 6px;
  transition: border-color 0.14s;
}

.composer-box:focus-within {
  border-color: var(--dsw-border-accent);
}

.composer-input {
  width: 100%;
  border: none;
  outline: none;
  resize: none;
  background: transparent;
  color: var(--dsw-text-1);
  font-size: 13.5px;
  line-height: 1.65;
  font-family: inherit;
  max-height: 160px;
}

.composer-input::placeholder {
  color: var(--dsw-text-3);
}

.composer-tools {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 4px;
}

.composer-hint {
  flex: 1;
  font-size: 11px;
  color: var(--dsw-text-3);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.stop-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 5px 11px;
  border-radius: var(--dsw-radius-pill);
  border: 1px solid var(--dsw-border);
  color: var(--dsw-text-2);
  font-size: 12px;
  transition: all 0.14s;
}

.stop-btn:hover {
  background: var(--dsw-red-soft);
  border-color: var(--dsw-red);
  color: var(--dsw-red);
}

.send-btn {
  width: 30px;
  height: 30px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--dsw-accent);
  color: #fff;
  transition: opacity 0.14s;
}

.send-btn:disabled {
  opacity: 0.35;
  cursor: not-allowed;
}

/* ---------- 右侧抽屉 ---------- */
.team-drawer {
  width: 290px;
  flex-shrink: 0;
  border-left: 1px solid var(--dsw-border);
  background: var(--dsw-bg-sidebar);
  display: flex;
  flex-direction: column;
  min-height: 0;
}

.drawer-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 12px;
  border-bottom: 1px solid var(--dsw-border);
  flex-shrink: 0;
}

.drawer-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--dsw-text-2);
}

.drawer-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
}

.drawer-enter-active,
.drawer-leave-active {
  transition:
    width 0.18s ease,
    opacity 0.18s ease;
  overflow: hidden;
}

.drawer-enter-from,
.drawer-leave-to {
  width: 0;
  opacity: 0;
}

@media (max-width: 768px) {
  .team-head {
    padding: 8px 10px;
    gap: 7px;
  }

  .head-btn-label {
    display: none;
  }

  .head-btn {
    padding: 5px 7px;
  }

  .msg-stream {
    padding: 10px 12px 6px;
  }

  .team-composer {
    padding: 6px 12px 10px;
  }

  .jump-bottom {
    right: 12px;
    bottom: 88px;
  }
}
</style>
