<script>
export default {
  name: 'ChatSidebar',
}
</script>

<script setup>
import { ref, reactive, computed, nextTick, watch, onMounted, onBeforeUnmount } from 'vue'
import AppIcon from './AppIcon.vue'
import { api } from '../api/index.js'
import { confirmDialog } from '../utils/modal.js'
import { showMessage } from '../utils/message.js'

const props = defineProps({
  activeSessionId: { type: [String, Number], default: null },
  // 会话/工作区列表由父组件（App）统一管理并在刷新后下发，避免两侧数据不同步
  sessions: { type: Array, default: () => [] },
  workspaces: { type: Array, default: () => [] },
  // 项目群列表（团队协作）：与会话是两条并行的线，群有自己的页面与长连接
  teams: { type: Array, default: () => [] },
  // 当前正在查看的项目群 uuid：群聊在右侧内容区页内展示，侧栏据此高亮对应项
  activeTeamUuid: { type: String, default: '' },
  // 当前是否正停在群视图（右侧内容区展示的是项目群，而不是某个会话）
  //
  // 为什么需要它：进入群聊时 App 会刻意保留 sessionId（退出群聊要回到原来那个会话），
  // 若侧栏只按 sessionId 判断选中态，普通会话就会和群同时高亮，让人误判在看哪个。
  inTeamView: { type: Boolean, default: false },
  // 当前登录用户是否管理员：决定侧栏底部是否显示「管理后台」入口。
  isAdmin: { type: Boolean, default: false },
  // 当前登录用户：用于侧栏底部的头像/名称展示（只做展示，不参与业务判断）
  user: { type: Object, default: null },
  isMobile: { type: Boolean, default: false },
})

const emit = defineEmits([
  'select',
  'new-session',
  'new-temp-session',
  'new-team',
  'open-team',
  'delete-team',
  'new-workspace-session',
  'export-workspace',
  'delete',
  'delete-many',
  'rename',
  // 打开管理后台（桌面版没有地址栏，必须由界面提供入口）
  'open-admin',
  // 打开 Agent 对话页（/agent）。与「管理后台」并列：都是「离开当前会话去别处」的入口
  'open-agent',
  // 打开个人中心
  'open-profile',
  // 退出登录
  'logout',
  // 请求关闭移动端侧栏抽屉（桌面端无副作用）。
  //
  // 三处会触发它：打开项目群、聚焦搜索框、点右上角关闭按钮。
  // 之前漏在 defineEmits 里声明，eslint 的 vue/require-explicit-emits 会持续报警——
  // 这类警告平时只是噪音，但一旦与真正的错误混在一起就很难扫出来，所以补齐。
  'close-nav',
])
const keyword = ref('')
// 搜索框元素引用：供 Ctrl+K 快捷键聚焦（见 defineExpose 的 focusSearch）
const searchEl = ref(null)
// 批量删除选择模式
const selectionMode = ref(false)
// 侧栏底部「更多操作」菜单是否展开（个人中心 / 管理后台 / 退出登录）
const menuOpen = ref(false)

/** 侧栏底部展示的名字：优先昵称，退回用户名。 */
const userDisplayName = computed(() => {
  const u = props.user
  return u?.displayName || u?.username || '未登录'
})

/** 头像占位字符：取名字首字符（中文取第一个字，英文取首字母）。 */
const userInitial = computed(() => {
  const name = userDisplayName.value
  return name && name !== '未登录' ? name.slice(0, 1).toUpperCase() : '?'
})

/**
 * 点菜单项：先收起菜单再抛事件。
 *
 * <p>不收起的话，用户点了「个人中心」进入新页面后菜单仍是展开态，
 * 再回侧栏会看到一个莫名其妙的展开面板。
 */
function onMenuClose(event) {
  menuOpen.value = false
  emit(event)
}

// ---------- 会话置顶 ----------
//
// 为什么存本地而不是落库：置顶是「我这台机器上想先看到哪几个会话」的个人视图偏好，
// 与后端数据模型无关；而给 chat_session 加一列会让没有执行迁移语句的旧库直接报错，
// 影响面远大于收益（会话列表是首屏，读失败整页不可用）。
const PIN_KEY = 'dsw-pinned-sessions'
const pinnedIds = ref(loadPinned())

function loadPinned() {
  try {
    const raw = localStorage.getItem(PIN_KEY)
    const list = raw ? JSON.parse(raw) : []
    return Array.isArray(list) ? list.map(Number).filter((x) => Number.isFinite(x)) : []
  } catch {
    return []
  }
}

function savePinned() {
  try {
    localStorage.setItem(PIN_KEY, JSON.stringify(pinnedIds.value))
  } catch {
    /* 存储不可用（隐私模式）时只在本次会话内生效 */
  }
}

function isPinned(id) {
  return pinnedIds.value.includes(Number(id))
}

/** 切换置顶：仅在本地生效，不改后端。 */
function togglePin(s) {
  const id = Number(s?.id)
  if (!Number.isFinite(id)) return
  pinnedIds.value = isPinned(id)
    ? pinnedIds.value.filter((x) => x !== id)
    : [...pinnedIds.value, id]
  savePinned()
}
const selectedIds = ref([])
// 各工作区分组的**展开**状态（key = 工作区 id 或 'orphan'）
//
// 默认全部收起：一进首页时侧栏只该有几行分组头，而不是把所有会话一次性铺满。
// 打开某个会话时会自动展开它所在的分组，但**不会收起别的分组**——
// 这些分组之间没有互斥理由，用户手动展开过的应当一直开着。
// （早期是手风琴语义，切个会话就把其余分组全关了，很别扭。）
const expandedKeys = reactive(new Set())
// 项目群分组默认收起：它是「另一条工作线」，不该一进页面就把半个侧栏占满
const teamsCollapsed = ref(true)

// 已展开的角色会话列表属于哪个群（key = 群 id）。
//
// 为什么也默认收起：一个群有 10 个角色会话，全部展开同样会把侧栏铺满。
// 用户真正要进的是「群」本身，角色会话只是「我想单独看看某个 agent 的历史」时的次要入口。
const expandedTeamKeys = reactive(new Set())

/**
 * 项目群 + 群内角色会话（第三层）。
 *
 * <p>角色会话由后端随群自动创建，<b>已从普通会话列表中排除</b>（否则每建一个群，
 * 侧栏就凭空多出十几个同名会话与同名工作区分组）。它们在这里按群归拢展示，
 * 既保住了「能找到某个角色的历史」的能力，又不会污染主会话列表。
 *
 * <p>搜索时：群名命中就整组保留（它下面所有角色一起显示）；群名没命中但某个角色名命中，
 * 也只保留命中的那个角色——避免出现「搜了关键词却整组都在」的噪声。
 */
const teamViews = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  const out = []
  for (const t of props.teams) {
    const title = (t.title || '新项目').toLowerCase()
    const all = t.sessions || []
    const titleHit = !!kw && title.includes(kw)
    const matched = kw ? all.filter((s) => (s.displayName || '').toLowerCase().includes(kw)) : all
    if (kw && !titleHit && !matched.length) continue
    out.push({ team: t, sessions: titleHit ? all : matched, total: all.length })
  }
  return out
})
// ---------- 底部“后端连接状态”：定时轻量探测，避免断连时仍显示“已连接” ----------
const online = ref(true)
let healthTimer = null
async function checkHealth() {
  try {
    await api.getConfig()
    online.value = true
  } catch {
    online.value = false
  }
}
onMounted(() => {
  checkHealth()
  healthTimer = setInterval(() => {
    if (document.hidden) return // 页面不可见时不探测
    checkHealth()
  }, 12000)
  // 相对时间（「3 分钟前」）会随时间失真：页面开着不动半小时，仍显示「3 分钟前」。
  // 这里每分钟推进一次「当前时刻」，让展示文案跟着走。
  timeTickTimer = setInterval(() => {
    if (!document.hidden) nowTick.value = Date.now()
  }, 60000)
})
onBeforeUnmount(() => {
  if (healthTimer) {
    clearInterval(healthTimer)
    healthTimer = null
  }
  if (timeTickTimer) {
    clearInterval(timeTickTimer)
    timeTickTimer = null
  }
})

// ---------- 相对时间展示 ----------

/** 当前时刻（每分钟推进一次，用于重算相对时间文案）。 */
const nowTick = ref(Date.now())
let timeTickTimer = null

/**
 * 会话的时间文案：优先用 updatedAt 现算，拿不到时退回后端下发的 time 字符串。
 *
 * <p>算法与后端 SessionService#relativeTime 保持一致：两端口径不同会让
 * 「刷新前 5 分钟前、刷新后 4 分钟前」这类抖动变得莫名其妙。
 */
function timeLabel(s) {
  const raw = s?.updatedAt
  if (!raw) return s?.time || ''
  const d = new Date(String(raw).replace(' ', 'T'))
  if (Number.isNaN(d.getTime())) return s?.time || ''
  const minutes = Math.floor((nowTick.value - d.getTime()) / 60000)
  if (minutes < 1) return '刚刚'
  if (minutes < 60) return `${minutes} 分钟前`
  const hours = Math.floor(minutes / 60)
  if (hours < 24) return `${hours} 小时前`
  const days = Math.floor(hours / 24)
  if (days < 7) return `${days} 天前`
  return '上周'
}

/** 按工作区分组的会话：工作区为只读分组头，会话挂在各自工作区下。 */
const groups = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  const byWs = new Map()
  const orphans = []
  for (const s of props.sessions) {
    const title = s.title || '新会话'
    if (kw && !title.toLowerCase().includes(kw)) continue
    const ws = s.workspaceId != null ? props.workspaces.find((w) => w.id === s.workspaceId) : null
    if (ws) {
      const arr = byWs.get(ws.id) || []
      arr.push(s)
      byWs.set(ws.id, arr)
    } else {
      orphans.push(s)
    }
  }
  // 置顶的排到所属分组最前面：分组内顺序本就按最近活跃倒序，
  // 但「我常看的那几个」不该被新会话一直挤下去
  const pinSort = (items) => {
    const pinned = items.filter((s) => isPinned(s.id))
    if (!pinned.length) return items
    return [...pinned, ...items.filter((s) => !isPinned(s.id))]
  }
  const out = []
  for (const w of props.workspaces) {
    const items = byWs.get(w.id) || []
    // 没有会话的工作区分组一律不渲染（不只是搜索时）：
    // 项目群每个角色都有一个沙箱工作区，若照常渲染，每建一个群就会多出十几个同名空分组头，
    // 与「项目群」栏目里的角色会话重复。真正的会话列表只该出现「有东西可点」的分组。
    if (!items.length) continue
    out.push({ key: w.id, ws: w, items: pinSort(items) })
  }
  if (orphans.length) out.push({ key: 'orphan', ws: null, items: pinSort(orphans) })
  return out
})

/**
 * 是否有会话可展示（决定要不要显示空状态引导）。
 *
 * <p>取「实际渲染出来的分组」而不是原始 sessions 数量：
 * 分组会因为「该工作区没有会话」而被跳过，也可能因为搜索没命中而为空。
 * 只看 sessions.length 会在这些情况下显示「暂无会话」，与用户的认知冲突。
 */
const hasAnySession = computed(() => groups.value.length > 0)

/**
 * 搜索是否真的什么都没命中（会话与项目群两条线合起来看）。
 *
 * <p>为什么要和「暂无会话」分开：搜索无命中时若沿用「暂无会话 / 点右上角新建」的引导，
 * 用户搜一个记错字的词就会以为自己的会话被删了——这是会真实吓到人的误导。
 * 无命中只该说「没搜到」，并给一个清空搜索的出口。
 */
const searchMissed = computed(
  () => !!keyword.value.trim() && !hasAnySession.value && !teamViews.value.length
)

/**
 * 当前会话落在哪个分组（工作区 id 或 'orphan'；没有会话时为空串）。
 *
 * <p>这是「只展开当前聚焦分组」的唯一依据：会话切换时分组跟着换，用户不必自己去找。
 */
const activeGroupKey = computed(() => {
  const sid = props.activeSessionId
  if (sid == null) return ''
  const s = props.sessions.find((x) => x.id === sid)
  if (!s) return ''
  const ws = s.workspaceId != null ? props.workspaces.find((w) => w.id === s.workspaceId) : null
  return ws ? ws.id : 'orphan'
})

/** 搜索时临时展开所有命中分组：否则关键词命中的会话都被折叠在分组里，等于白搜。 */
const searching = computed(() => !!keyword.value.trim())

/** 分组是否收起：搜索中一律展开，否则看用户手动状态。 */
function isCollapsed(key) {
  if (searching.value) return false
  return !expandedKeys.has(key)
}

/** 点分组头：普通的手动展开/收起（搜索状态下不响应折叠，避免与命中展示打架）。 */
function toggleGroup(key) {
  if (searching.value) return
  if (expandedKeys.has(key)) expandedKeys.delete(key)
  else expandedKeys.add(key)
}

/**
 * 确保「新会话所在的分组」是展开的；<b>只加不减</b>。
 *
 * <p>不收起其它分组：这些分组之间没有任何互斥理由，用户手动展开过的应当一直开着。
 * 早期是手风琴语义（切换会话就 clear 掉其余），表现为「切个会话，刚展开的分组全没了」。
 *
 * <p><b>key 为空时也什么都不做</b>。空 key 出现在两种情况，都不该触发收起：
 *   · 删除会话后当前会话变空；
 *   · 切到项目群的角色会话——它不在 props.sessions 里，算不出分组。
 * 这两种都是「切换/删除动作的副作用」，不是「用户要回到首页」。
 * 默认全收起由 expandedKeys 的初始空 Set 保证，不需要靠 clear 维持。
 */
function focusGroupOf(key) {
  if (!key) return
  expandedKeys.add(key)
}

watch(
  () => activeGroupKey.value,
  (key) => focusGroupOf(key),
  { immediate: true }
)

/** 进入/退出批量选择：进入时展开全部分组，否则用户看不到待勾选的会话。 */
function toggleSelectionMode() {
  selectionMode.value = !selectionMode.value
  selectedIds.value = []
  if (selectionMode.value) expandAllGroups()
  else focusGroupOf(activeGroupKey.value) // 只补开当前分组，不关闭用户已展开的（展开状态一律保留）
}

/** 一次性展开所有分组（仅批量选择模式使用；退出时收回到当前聚焦分组）。 */
function expandAllGroups() {
  expandedKeys.clear()
  for (const g of groups.value) expandedKeys.add(g.key)
}

function toggleSelect(id) {
  selectedIds.value = selectedIds.value.includes(id)
    ? selectedIds.value.filter((x) => x !== id)
    : [...selectedIds.value, id]
}

function isSelected(id) {
  return selectedIds.value.includes(id)
}

/** 会话项点击：选择模式下切换勾选，否则进入会话。 */
function onItemClick(s) {
  if (selectionMode.value) {
    toggleSelect(s.id)
    return
  }
  emit('select', s.id)
}

/**
 * 删除单个会话的确认。
 *
 * <p>临时会话要额外说清楚「会连目录里的文件一起删」：它的产物只在临时目录里，
 * 删会话就真的没了。只说「删除后不可恢复」等于没说清删的是什么。
 */
async function onSingleDelete(s) {
  const name = s.title || '新会话'
  const ok = await confirmDialog({
    title: '删除会话',
    message: deleteMessage(s, name),
    danger: true,
    confirmText: '删除',
  })
  if (ok) emit('delete', s.id)
}

/** 删除确认文案：临时会话补上「会一并删掉多少文件」。 */
function deleteMessage(s, name) {
  const base = `删除会话「${name}」？删除后不可恢复。`
  if (!s?.temp) return base
  const count = Number(s.tempFileCount) || 0
  const bytes = Number(s.tempTotalBytes) || 0
  if (!count) {
    return `${base}\n\n这是临时会话：它的工作目录会一并被清理（目前目录里没有文件）。`
  }
  return `${base}\n\n这是临时会话：它的工作目录会一并被删除，其中 ${count} 个文件（共 ${formatBytes(bytes)}）将一起消失。如需保留产物，请先点输入区上方的「转为项目」。`
}

/** 字节数转可读文本（删除提示里只需粗略量级）。 */
function formatBytes(bytes) {
  if (!bytes || bytes <= 0) return '0 B'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / 1024 / 1024).toFixed(1)} MB`
  return `${(bytes / 1024 / 1024 / 1024).toFixed(1)} GB`
}

// ---------- 会话重命名（会话项内就地编辑） ----------
// 正在编辑的会话 id 与编辑框内容；同一时刻只允许编辑一项
const renameId = ref(null)
const renameText = ref('')
const renameEl = ref(null)

/**
 * 函数式 ref：编辑框渲染在 v-for 内，字符串 ref 会被收集成数组；
 * 同一时刻最多只有一个编辑框，这里直接记录该元素即可。
 */
function setRenameEl(el) {
  if (el) renameEl.value = el
}
/** 进入某会话的重命名态：预填当前标题并聚焦全选；不触发进入会话。 */
async function startRename(s) {
  renameId.value = s.id
  renameText.value = s.title || ''
  await nextTick()
  renameEl.value?.focus()
  renameEl.value?.select()
}

function cancelRename() {
  renameId.value = null
  renameText.value = ''
}

/** 提交重命名：空内容或与原标题相同视为取消；持久化由父组件完成。 */
function commitRename(s) {
  if (renameId.value !== s.id) return
  const next = renameText.value.trim()
  const current = (s.title || '').trim()
  renameId.value = null
  renameText.value = ''
  if (!next || next === current) return
  emit('rename', s.id, next)
}

async function onDeleteSelected() {
  const ids = [...selectedIds.value]
  if (!ids.length) return
  const ok = await confirmDialog({
    title: '批量删除会话',
    message: `确定删除选中的 ${ids.length} 个会话？删除后不可恢复。`,
    danger: true,
    confirmText: '删除',
  })
  if (ok) {
    emit('delete-many', ids)
    selectionMode.value = false
    selectedIds.value = []
    // 退出批量选择：只保证当前聚焦的分组是展开的，不强行把其它分组收起。
    // 「凡是刚动过就全收起」会让用户丢掉自己摊开的视野，比留一屏展开更烦人。
    focusGroupOf(activeGroupKey.value)
  }
}

/**
 * 当前正在看的群必须可见。
 *
 * <p>分组默认收起（不抢会话列表的位置），但若用户此刻就在某个群里（侧栏点过，
 * 或直接打开的 /team/{uuid} 深链），收起它会让「我在哪儿」失去参照，
 * 所以一旦有 activeTeamUuid 就自动展开。
 */
watch(
  () => props.activeTeamUuid,
  (uuid) => {
    if (uuid) teamsCollapsed.value = false
  },
  { immediate: true }
)

/**
 * 打开项目群：只在右侧内容区切换视图（与打开会话同一条交互路径）。
 *
 * <p>不再整页跳转：老街机式的整页跳转会丢掉侧栏、丢掉正在输入的草稿，
 * 也让浏览器后退变成"退出应用"而不是"回到上一个会话"。这里统一交给 App 处理路由。
 */
function onOpenTeam(team) {
  if (!team?.uuid) return
  emit('close-nav')
  emit('open-team', team.uuid)
}

/** 展开/收起某个群的角色会话列表。 */
function toggleTeamSessions(teamId) {
  if (expandedTeamKeys.has(teamId)) expandedTeamKeys.delete(teamId)
  else expandedTeamKeys.add(teamId)
}
/**
 * 群条目副标题：显示「当前在做什么 + 第几步 / 共几步」。
 *
 * <p>为什么不直接显示里程碑标题：侧栏只有一行宽度，标题一长就被截断，
 * 用户看到的会是「帮我出一份云南 7 天自…」，反而不知道整体进度。
 * 用「第 2/5 步 · 正在做什么」这种固定形状，一眼就能扫出哪个群卡住了。
 *
 * <p>没有计划时退回 running 文案：群里可能还在商量（或组长刚拟计划），
 * 这时显示「整理中」比显示空白更有信息量。
 */
function teamProgressText(team) {
  const plan = team?.plan
  const items = Array.isArray(plan?.milestones) ? plan.milestones : []
  if (items.length) {
    const done = items.filter((m) => m.status === 'done').length
    const current = plan.current || ''
    const step = `第 ${Math.min(done + 1, items.length)}/${items.length} 步`
    return current ? `${step} · ${current}` : step
  }
  return team?.running ? '正在整理计划…' : ''
}

/** 某个群的角色会话是否展开；搜索时强制展开（否则命中的结果被折叠等于白搜）。 */
function isTeamExpanded(teamId) {
  return !!keyword.value.trim() || expandedTeamKeys.has(teamId)
}

/**
 * 删除项目群：确认后交给父组件调接口。
 *
 * <p>群是软删除——删除只是把它移入「最近删除」，成员、消息、任务、产物与工作目录都还在，
 * 随时可恢复。因此文案不能说「不可恢复」，那会让人以为点下去就再也找不回来了。
 */
async function onDeleteTeam(team) {
  const name = team.title || '该项目群'
  const ok = await confirmDialog({
    title: '删除项目群',
    message:
      `将项目群「${name}」移入最近删除？\n\n` +
      '群内成员、消息、任务与交付产物都会保留，可随时在「最近删除」里恢复。',
    danger: true,
    confirmText: '删除',
  })
  if (ok) emit('delete-team', team)
}

/**
 * 聚焦侧栏搜索框（App 的 Ctrl+K 快捷键调用）。
 *
 * <p>移动端侧栏是抽屉：聚焦前得先让抽屉出来，否则输入焦点落在一个不可见的元素上。
 * 这里通过 open-nav 事件交给父组件打开抽屉，再由下一次 tick 聚焦。
 */
async function focusSearch() {
  emit('close-nav') // 桌面端无副作用；移动端避免"抽屉关着却聚焦"的错位
  await nextTick()
  searchEl.value?.focus()
  searchEl.value?.select()
}

defineExpose({ focusSearch })
</script>

<template>
  <aside class="sidebar">
    <!-- 顶部：Logo + 操作（批量选择 / 新建会话） -->
    <div class="sidebar-header">
      <div class="brand">
        <span class="brand-logo"><AppIcon name="whale" :size="18" /></span>
        <span class="brand-name">DeepSeek Harness</span>
      </div>
      <div class="sidebar-actions">
        <button
          class="icon-btn new-session"
          :class="{ active: selectionMode }"
          :title="selectionMode ? '退出批量选择' : '批量删除'"
          @click="toggleSelectionMode"
        >
          <AppIcon name="check-square" :size="16" />
        </button>
        <button class="icon-btn new-session" title="新建会话" @click="emit('new-session')">
          <AppIcon name="plus" :size="18" />
        </button>
        <button
          class="icon-btn new-session"
          title="新建临时会话（自动创建临时目录，不占用项目文件夹）"
          @click="emit('new-temp-session')"
        >
          <AppIcon name="sparkles" :size="17" />
        </button>
        <!-- 新建项目群：团队协作入口（9 个角色 agent 在一个群里协作推进整个开发周期） -->
        <button
          class="icon-btn new-session"
          title="新建项目群（团队协作：需求→设计→代码→测试→部署→验收）"
          @click="emit('new-team')"
        >
          <AppIcon name="users" :size="17" />
        </button>
        <!-- 移动端抽屉：多一个显式关闭入口（点遮罩、选中会话也会自动收起） -->
        <button
          v-if="isMobile"
          class="icon-btn new-session"
          title="收起会话列表"
          @click="emit('close-nav')"
        >
          <AppIcon name="x" :size="16" />
        </button>
      </div>
    </div>

    <!-- 搜索：按会话标题 / 项目群名 / 角色名过滤（过滤规则见 groups 与 teamViews） -->
    <div class="sidebar-search">
      <AppIcon name="search" :size="14" />
      <input
        ref="searchEl"
        v-model="keyword"
        type="text"
        placeholder="搜索会话、项目群"
        aria-label="搜索会话、项目群"
        @keydown.esc.prevent="keyword = ''"
      />
      <button
        v-if="keyword"
        type="button"
        class="search-clear"
        title="清空搜索"
        @click="keyword = ''"
      >
        <AppIcon name="x" :size="12" />
      </button>
    </div>
    <!-- 项目群（团队协作）：与会话并列但默认收起——它是另一条工作线，
         一进页面就铺开会把会话列表挤到下面去；点分组头展开，展开状态在本次会话内保持 -->
    <div v-if="teams.length" class="team-group">
      <div class="team-group-title">
        <button type="button" class="team-group-toggle" @click="teamsCollapsed = !teamsCollapsed">
          <AppIcon :name="teamsCollapsed ? 'chevron-right' : 'chevron-down'" :size="14" />
          <AppIcon name="users" :size="13" />
          <span class="team-group-label">项目群</span>
          <span class="nav-group-count">{{ teamViews.length }}</span>
        </button>
        <button
          type="button"
          class="nav-group-add"
          title="新建项目群（团队协作：需求→设计→代码→测试→部署→验收）"
          @click.stop="emit('new-team')"
        >
          <AppIcon name="plus" :size="13" />
        </button>
      </div>

      <div v-show="!teamsCollapsed" class="team-items">
        <div v-for="v in teamViews" :key="v.team.id" class="team-block">
          <div
            class="team-item"
            :class="{ active: activeTeamUuid && v.team.uuid === activeTeamUuid }"
            :title="v.team.goal || v.team.title || '项目群'"
            @click="onOpenTeam(v.team)"
          >
            <!-- 展开箭头单独成一个按钮：点它只展开角色会话，点整行才是进群 -->
            <button
              v-if="v.total"
              type="button"
              class="team-item-caret"
              :title="isTeamExpanded(v.team.id) ? '收起角色会话' : '展开角色会话'"
              @click.stop="toggleTeamSessions(v.team.id)"
            >
              <AppIcon
                :name="isTeamExpanded(v.team.id) ? 'chevron-down' : 'chevron-right'"
                :size="12"
              />
            </button>
            <span v-else class="team-item-caret"></span>
            <span class="team-item-emoji">🧭</span>
            <span class="team-item-main">
              <span class="team-item-title">{{ v.team.title || '新项目' }}</span>
              <span class="team-item-stage">{{ teamProgressText(v.team) }}</span>
            </span>
            <span v-if="v.team.running" class="team-item-dot" title="正在处理"></span>
            <span class="team-item-delete" title="删除项目群" @click.stop="onDeleteTeam(v.team)">
              <AppIcon name="trash" :size="13" />
            </span>
          </div>

          <!-- 第三层：该群各角色 agent 的会话。默认收起，点群项左侧箭头展开 -->
          <div v-show="isTeamExpanded(v.team.id)" class="team-sessions">
            <button
              v-for="s in v.sessions"
              :key="s.id"
              type="button"
              class="team-session-item"
              :class="{ active: !inTeamView && s.id === activeSessionId }"
              :title="`打开「${s.displayName}」的会话记录`"
              @click="emit('select', s.id)"
            >
              <span class="team-session-emoji">{{ s.emoji || '🤖' }}</span>
              <span class="team-session-label">{{ s.displayName }}</span>
              <span v-if="s.isManager" class="team-session-tag">调度</span>
              <span
                v-if="s.status === 'working'"
                class="team-session-working"
                title="正在处理"
              ></span>
            </button>
            <div v-if="!v.sessions.length" class="team-sessions-empty">（没有匹配的角色会话）</div>
          </div>
        </div>
      </div>
    </div>

    <!-- 按工作区分组的会话 -->
    <nav class="sidebar-nav">
      <!-- 搜索无命中：只说明「没搜到」，不要复用「暂无会话」的引导（会被误读成会话被删了） -->
      <div v-if="searchMissed" class="sidebar-empty">
        <AppIcon name="search" :size="20" class="sidebar-empty-icon" />
        <span>没有匹配「{{ keyword.trim() }}」的会话</span>
        <span class="sidebar-empty-sub">换个关键词试试</span>
        <button type="button" class="sidebar-empty-btn" @click="keyword = ''">清空搜索</button>
      </div>

      <div v-else-if="!hasAnySession" class="sidebar-empty">
        <AppIcon name="message" :size="20" class="sidebar-empty-icon" />
        <span>暂无会话</span>
        <span class="sidebar-empty-sub">点击右上角 + 新建会话，先选择一个文件夹作为工作区</span>
      </div>

      <template v-else>
        <div v-for="g in groups" :key="g.key" class="nav-group">
          <!-- 工作区分组头（只读展示，点击展开/收起；可快捷在该工作区下新建会话） -->
          <div class="nav-group-title" :title="g.ws?.path || ''">
            <button type="button" class="nav-group-toggle" @click="toggleGroup(g.key)">
              <AppIcon :name="isCollapsed(g.key) ? 'chevron-right' : 'chevron-down'" :size="14" />
              <AppIcon
                name="folder"
                :size="14"
                class="ws-header-icon"
                :class="{ temp: g.ws?.temp }"
              />
              <span class="nav-group-label">{{ g.ws ? g.ws.name : '未关联工作区' }}</span>
              <span
                v-if="g.ws?.temp"
                class="ws-temp-tag"
                title="临时工作区：产物在临时目录中，删除会话时一并清理"
                >临时</span
              >
              <span class="nav-group-count">{{ g.items.length }}</span>
            </button>
            <button
              v-if="g.ws && !selectionMode"
              type="button"
              class="nav-group-add"
              title="在此工作区新建会话"
              @click.stop="emit('new-workspace-session', g.ws)"
            >
              <AppIcon name="plus" :size="13" />
            </button>
          </div>

          <div v-show="!isCollapsed(g.key)" class="nav-items">
            <div v-if="g.ws?.path" class="ws-path" :title="g.ws.path">
              <span>{{ g.ws.path }}</span>
            </div>
            <div v-if="!g.items.length" class="ws-empty-hint">（该工作区暂无会话）</div>

            <template v-for="s in g.items" :key="s.id">
              <!-- 重命名态：input 不能嵌在 button 内，故与普通会话项互斥渲染 -->
              <div v-if="renameId === s.id" class="nav-item nav-item-editing">
                <AppIcon name="message" :size="15" class="nav-item-icon" />
                <input
                  :ref="setRenameEl"
                  v-model="renameText"
                  class="nav-item-input"
                  type="text"
                  maxlength="100"
                  placeholder="会话标题"
                  @click.stop
                  @keydown.enter.prevent="commitRename(s)"
                  @keydown.esc.prevent="cancelRename"
                  @blur="commitRename(s)"
                />
              </div>
              <button
                v-else
                class="nav-item"
                :class="{ active: !selectionMode && !inTeamView && s.id === activeSessionId }"
                @click="onItemClick(s)"
              >
                <span
                  v-if="selectionMode"
                  class="nav-item-check"
                  :class="{ checked: isSelected(s.id) }"
                >
                  <AppIcon v-if="isSelected(s.id)" name="check" :size="12" />
                </span>
                <AppIcon v-else name="message" :size="15" class="nav-item-icon" />
                <span class="nav-item-label">{{ s.title || '新会话' }}</span>
                <!-- 临时会话标记：产物在临时目录里，删会话会连目录一起清，需要能一眼分辨 -->
                <span
                  v-if="!selectionMode && s.temp"
                  class="nav-item-temp"
                  title="临时会话：产物在临时目录中，删除会话时一并清理"
                  >临时</span
                >
                <!-- 正在后台生成：切走不会中断任务，但必须能看见「还有谁在跑」 -->
                <span
                  v-if="!selectionMode && s.running"
                  class="nav-item-running"
                  title="正在生成"
                ></span>
                <span v-if="!selectionMode" class="nav-item-time">{{ timeLabel(s) }}</span>
                <!-- 置顶：常看的会话钉在分组最上面（本地偏好，不影响其他人/其它机器） -->
                <span
                  v-if="!selectionMode"
                  class="nav-item-pin"
                  :class="{ pinned: isPinned(s.id) }"
                  :title="isPinned(s.id) ? '取消置顶' : '置顶这个会话'"
                  @click.stop="togglePin(s)"
                >
                  <AppIcon name="pin" :size="13" />
                </span>
                <span
                  v-if="!selectionMode"
                  class="nav-item-rename"
                  title="重命名会话"
                  @click.stop="startRename(s)"
                >
                  <AppIcon name="pencil" :size="13" />
                </span>
                <span
                  v-if="!selectionMode"
                  class="nav-item-delete"
                  title="删除会话"
                  @click.stop="onSingleDelete(s)"
                >
                  <AppIcon name="trash" :size="13" />
                </span>
              </button>
            </template>
          </div>
        </div>
      </template>
    </nav>

    <!-- 批量删除操作栏 -->
    <div v-if="selectionMode" class="batch-bar">
      <span class="batch-count">已选 {{ selectedIds.length }} 项</span>
      <button class="batch-btn danger" :disabled="!selectedIds.length" @click="onDeleteSelected">
        删除
      </button>
      <button class="batch-btn" @click="toggleSelectionMode">取消</button>
    </div>

    <!--
      底部：用户区（个人中心 / 管理后台 / 退出登录）+ 连接状态
      把这三项收在用户信息下面：它们都是「跟账号相关」的操作，
      放在侧栏底部既符合习惯，也不会挤占会话列表的空间。
    -->
    <div class="sidebar-footer">
      <div class="user-box">
        <button type="button" class="user-main" title="个人中心" @click="emit('open-profile')">
          <span class="user-avatar">{{ userInitial }}</span>
          <span class="user-text">
            <span class="user-name">{{ userDisplayName }}</span>
            <span class="user-role">{{ isAdmin ? '管理员' : '普通用户' }}</span>
          </span>
          <AppIcon name="arrowRight" :size="13" class="user-arrow" />
        </button>

        <!-- 账号级操作：默认收起，点「更多」才展开，避免侧栏底部堆成一列按钮 -->
        <button
          type="button"
          class="user-more"
          :title="menuOpen ? '收起' : '更多操作'"
          @click="menuOpen = !menuOpen"
        >
          <AppIcon :name="menuOpen ? 'chevronUp' : 'more-horizontal'" :size="15" />
        </button>
      </div>
      <!-- /user-box -->

      <div v-if="menuOpen" class="user-menu">
        <button type="button" class="menu-item" @click="onMenuClose('open-profile')">
          <AppIcon name="user" :size="14" />
          <span>个人中心</span>
        </button>
        <button type="button" class="menu-item" @click="onMenuClose('open-agent')">
          <AppIcon name="sparkles" :size="14" />
          <span>Agent 对话</span>
        </button>
        <button v-if="isAdmin" type="button" class="menu-item" @click="onMenuClose('open-admin')">
          <AppIcon name="shield" :size="14" />
          <span>管理后台</span>
        </button>
        <button type="button" class="menu-item danger" @click="onMenuClose('logout')">
          <AppIcon name="logout" :size="14" />
          <span>退出登录</span>
        </button>
      </div>

      <div class="status-row">
        <span class="status-dot" :class="{ off: !online }"></span>
        <span class="status-text">localhost{{ online ? ' · 已连接' : ' · 未连接' }}</span>
      </div>
    </div>
    <!-- /sidebar-footer -->
  </aside>
</template>

<style scoped>
.sidebar {
  width: 264px;
  flex-shrink: 0;
  height: 100%;
  background: var(--dsw-bg-sidebar);
  border-right: 1px solid var(--dsw-border);
  display: flex;
  flex-direction: column;
}

/* 顶部 */
.sidebar-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 14px 10px;
}

.brand {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.brand-logo {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border-radius: 8px;
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
  flex-shrink: 0;
}

.brand-name {
  font-size: 14px;
  font-weight: 600;
  letter-spacing: 0.2px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.new-session {
  width: 30px;
  height: 30px;
  border-radius: 8px;
  color: var(--dsw-text-2);
}

.sidebar-actions {
  display: flex;
  align-items: center;
  gap: 4px;
}

.new-session:hover {
  color: var(--dsw-accent-hover);
  background: var(--dsw-accent-softer);
}

.new-session.active {
  color: var(--dsw-accent-hover);
  background: var(--dsw-accent-softer);
}

/* 搜索 */
.sidebar-search {
  margin: 2px 12px 10px;
  display: flex;
  align-items: center;
  gap: 7px;
  height: 32px;
  padding: 0 10px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface);
  border: 1px solid var(--dsw-border);
  color: var(--dsw-text-3);
  transition: border-color 0.15s;
}

.sidebar-search:focus-within {
  border-color: var(--dsw-border-accent);
  color: var(--dsw-text-2);
}

.sidebar-search input {
  flex: 1;
  min-width: 0;
  background: none;
  border: none;
  outline: none;
  font-size: 13px;
  color: var(--dsw-text-1);
}

.sidebar-search input::placeholder {
  color: var(--dsw-text-3);
}
/* 清空按钮：只在有关键词时出现，点击后恢复完整列表 */
.search-clear {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  flex-shrink: 0;
  border: none;
  border-radius: 4px;
  background: none;
  color: var(--dsw-text-3);
  cursor: pointer;
  transition:
    background 0.13s,
    color 0.13s;
}

.search-clear:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

/* 导航 */
.sidebar-nav {
  flex: 1;
  overflow-y: auto;
  padding: 0 8px;
}

.nav-group {
  margin-bottom: 2px;
}
/* ---------- 项目群（团队协作） ---------- */
.team-group {
  padding: 0 8px 6px;
  border-bottom: 1px solid var(--dsw-border);
  margin-bottom: 4px;
  flex-shrink: 0;
}

.team-group-title {
  display: flex;
  align-items: center;
  gap: 2px;
  padding: 1px 4px 1px 8px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-2);
  font-size: 13px;
  font-weight: 500;
  transition: all 0.15s;
}

.team-group-title:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

/* 分组头就是一个折叠开关：与工作区分组头保持同样的排版与手感冒 */
.team-group-toggle {
  display: flex;
  align-items: center;
  gap: 6px;
  flex: 1;
  min-width: 0;
  padding: 6px 0;
  border: none;
  background: none;
  font: inherit;
  color: inherit;
  text-align: left;
  cursor: pointer;
  border-radius: var(--dsw-radius-sm);
}

.team-group-label {
  flex: 1;
  min-width: 0;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.team-items {
  display: flex;
  flex-direction: column;
  gap: 1px;
  padding-left: 10px;
}

.team-confirm {
  padding: 2px 6px 8px;
}

/* 一个「群 + 它的角色会话」的整体容器：角色会话要贴着它所属的群，
   否则三层结构在视觉上会连成一片，分不清哪几个属于谁 */
.team-block {
  display: flex;
  flex-direction: column;
  gap: 1px;
}

/* 群项左侧的展开箭头。只有真的存在角色会话时才可点（否则留一个占位保持对齐） */
.team-item-caret {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 14px;
  height: 14px;
  flex-shrink: 0;
  border-radius: 3px;
  color: var(--dsw-text-3);
  transition:
    background 0.13s,
    color 0.13s;
}

button.team-item-caret:hover {
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-1);
}

/* 第三层：该群各角色 agent 的会话。缩进 + 左侧细线，明确「隶属于上面那个群」 */
.team-sessions {
  display: flex;
  flex-direction: column;
  gap: 1px;
  margin: 1px 0 3px 27px;
  padding-left: 7px;
  border-left: 1px solid var(--dsw-border);
}

.team-session-item {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  padding: 4px 7px;
  border-radius: var(--dsw-radius-sm);
  text-align: left;
  font-size: 12px;
  color: var(--dsw-text-3);
  transition:
    background 0.13s,
    color 0.13s;
}

.team-session-item:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.team-session-item.active {
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-1);
}

.team-session-emoji {
  flex-shrink: 0;
  font-size: 12px;
}

.team-session-label {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 「调度」小标签：项目经理和其他 9 个角色在侧栏里长得一样，需要一眼区分 */
.team-session-tag {
  flex-shrink: 0;
  padding: 0 5px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-accent-soft);
  font-size: 10px;
  color: var(--dsw-accent-hover);
}

/* 该角色正在干活：与会话列表里「正在生成」用同一个视觉语言 */
.team-session-working {
  width: 5px;
  height: 5px;
  flex-shrink: 0;
  border-radius: 50%;
  background: var(--dsw-green);
  animation: team-session-pulse 1.3s infinite;
}

@keyframes team-session-pulse {
  0%,
  100% {
    opacity: 1;
  }
  50% {
    opacity: 0.3;
  }
}

.team-sessions-empty {
  padding: 3px 7px;
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

.team-item {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 6px 8px;
  border-radius: var(--dsw-radius-md);
  text-align: left;
  color: var(--dsw-text-2);
  cursor: pointer;
  transition:
    background 0.14s,
    color 0.14s;
}

.team-item:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

/* 当前正在看这个群：与会话项选中态一致，避免「不知道自己在哪儿」 */
.team-item.active {
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-1);
}

.team-item-emoji {
  flex-shrink: 0;
  font-size: 14px;
}

.team-item-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.team-item-title {
  font-size: 12.5px;
  color: var(--dsw-text-1);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.team-item-stage {
  font-size: 10.5px;
  color: var(--dsw-text-3);
}

.team-item-dot {
  flex-shrink: 0;
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--dsw-green);
  animation: team-blink 1.3s infinite;
}

/* 删除入口：与会话项一样悬浮显示，触屏下常显（见文末 hover: none 分支） */
.team-item-delete {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  border-radius: 4px;
  color: var(--dsw-text-3);
  opacity: 0;
  flex-shrink: 0;
  cursor: pointer;
  transition:
    opacity 0.13s,
    color 0.13s,
    background 0.13s;
}

.team-item:hover .team-item-delete {
  opacity: 1;
}

.team-item-delete:hover {
  color: var(--dsw-red);
  background: var(--dsw-red-soft);
}

@keyframes team-blink {
  0%,
  100% {
    opacity: 1;
  }
  50% {
    opacity: 0.25;
  }
}

.nav-group-title {
  display: flex;
  align-items: center;
  gap: 2px;
  width: 100%;
  padding: 1px 4px 1px 8px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-2);
  font-size: 13px;
  font-weight: 500;
  transition: all 0.15s;
}

.nav-group-title:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.nav-group-toggle {
  display: flex;
  align-items: center;
  gap: 6px;
  flex: 1;
  min-width: 0;
  padding: 6px 0;
  border: none;
  background: none;
  font: inherit;
  color: inherit;
  text-align: left;
  cursor: pointer;
  border-radius: var(--dsw-radius-sm);
}

/* 工作区分组快捷新建会话按钮：悬浮显示 */
.nav-group-add {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  border: none;
  border-radius: 5px;
  background: none;
  font: inherit;
  color: var(--dsw-text-3);
  cursor: pointer;
  flex-shrink: 0;
  opacity: 0;
  transition:
    opacity 0.13s,
    color 0.13s,
    background 0.13s;
}

.nav-group-title:hover .nav-group-add {
  opacity: 1;
}

.nav-group-add:hover {
  color: var(--dsw-accent-hover);
  background: var(--dsw-accent-softer);
}

.ws-header-icon {
  color: var(--dsw-amber);
  flex-shrink: 0;
}

/* 临时工作区：图标与标签都用中性色，与真实项目文件夹的琥珀色区分开 */
.ws-header-icon.temp {
  color: var(--dsw-text-3);
}

.ws-temp-tag {
  flex-shrink: 0;
  padding: 0 4px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-surface-2);
  font-size: 9.5px;
  line-height: 14px;
  color: var(--dsw-text-3);
}

.nav-group-label {
  flex: 1;
  min-width: 0;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.nav-group-count {
  font-size: 11px;
  color: var(--dsw-text-3);
  background: var(--dsw-overlay-strong);
  padding: 0 6px;
  border-radius: var(--dsw-radius-pill);
  line-height: 16px;
  flex-shrink: 0;
}

.nav-items {
  display: flex;
  flex-direction: column;
  gap: 1px;
  padding-left: 10px;
}

.ws-path {
  padding: 3px 9px 5px;
  font-family: var(--dsw-font-mono);
  font-size: 10.5px;
  color: var(--dsw-text-3);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.ws-empty-hint {
  padding: 4px 9px 6px;
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 7px 9px;
  border-radius: var(--dsw-radius-md);
  color: var(--dsw-text-2);
  font-size: 14px;
  text-align: left;
  transition:
    background 0.13s,
    color 0.13s;
  position: relative;
}

.nav-item:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.nav-item.active {
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-1);
}

.nav-item-icon {
  color: var(--dsw-text-3);
  flex-shrink: 0;
}

.nav-item.active .nav-item-icon {
  color: var(--dsw-accent-hover);
}

.nav-item-label {
  flex: 1;
  min-width: 0;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.nav-item-time {
  font-size: 11px;
  color: var(--dsw-text-3);
  flex-shrink: 0;
}

/* 置顶按钮：已置顶的常显（便于看出「为什么它在上面」），未置顶的 hover 才出现 */
.nav-item-pin {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  border-radius: 4px;
  color: var(--dsw-text-3);
  opacity: 0;
  flex-shrink: 0;
  cursor: pointer;
  transition:
    opacity 0.13s,
    color 0.13s,
    background 0.13s;
}

.nav-item:hover .nav-item-pin {
  opacity: 1;
}

.nav-item-pin.pinned {
  opacity: 1;
  color: var(--dsw-accent-hover);
}

.nav-item-pin:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-accent-hover);
}

/* 临时会话小标签：与会话标题抢宽度，因此只有两字、且不换行 */
.nav-item-temp {
  flex-shrink: 0;
  padding: 0 4px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-surface-2);
  font-size: 9.5px;
  line-height: 14px;
  color: var(--dsw-text-3);
}

/* 正在生成：与会话项的选中态、群的运行点用同一套视觉语言（绿色呼吸点） */
.nav-item-running {
  width: 6px;
  height: 6px;
  flex-shrink: 0;
  border-radius: 50%;
  background: var(--dsw-green);
  animation: nav-item-pulse 1.3s infinite;
}

@keyframes nav-item-pulse {
  0%,
  100% {
    opacity: 1;
  }
  50% {
    opacity: 0.3;
  }
}

/* 单选删除按钮：悬浮显示 */
.nav-item-delete {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  border-radius: 4px;
  color: var(--dsw-text-3);
  opacity: 0;
  flex-shrink: 0;
  cursor: pointer;
  transition:
    opacity 0.13s,
    color 0.13s,
    background 0.13s;
}

.nav-item:hover .nav-item-delete {
  opacity: 1;
}

.nav-item-delete:hover {
  color: var(--dsw-red);
  background: var(--dsw-red-soft);
}

/* 重命名入口：与删除按钮同样悬浮显示（编辑态为常显的输入框） */
.nav-item-rename {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  border-radius: 4px;
  color: var(--dsw-text-3);
  opacity: 0;
  flex-shrink: 0;
  cursor: pointer;
  transition:
    opacity 0.13s,
    color 0.13s,
    background 0.13s;
}

.nav-item:hover .nav-item-rename {
  opacity: 1;
}

.nav-item-rename:hover {
  color: var(--dsw-accent-hover);
  background: var(--dsw-accent-softer);
}

/* 重命名编辑态：占位与会话项一致，避免切换时列表高度抖动 */
.nav-item-editing {
  cursor: default;
}

.nav-item-editing:hover {
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-1);
}

.nav-item-input {
  flex: 1;
  min-width: 0;
  padding: 1px 6px;
  border: 1px solid var(--dsw-border-accent);
  border-radius: 5px;
  background: var(--dsw-bg-surface);
  color: var(--dsw-text-1);
  font-size: 13.5px;
  font-family: inherit;
  outline: none;
}

/* 批量选择复选框 */
.nav-item-check {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  border-radius: 4px;
  border: 1px solid var(--dsw-border-strong);
  background: var(--dsw-bg-surface);
  color: #fff;
  flex-shrink: 0;
  transition: all 0.13s;
}

.nav-item-check.checked {
  background: var(--dsw-accent);
  border-color: var(--dsw-accent);
}

/* 空状态 */
.sidebar-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  padding: 48px 16px;
  text-align: center;
  font-size: 13px;
  color: var(--dsw-text-3);
}

.sidebar-empty-icon {
  color: var(--dsw-text-3);
  opacity: 0.6;
}

.sidebar-empty-sub {
  font-size: 11.5px;
  line-height: 1.6;
}

/* 空状态里的动作（如「清空搜索」）：低干扰的小按钮，但要点得到 */
.sidebar-empty-btn {
  margin-top: 2px;
  padding: 4px 12px;
  border-radius: var(--dsw-radius-sm);
  border: 1px solid var(--dsw-border);
  background: none;
  font-size: 12px;
  color: var(--dsw-text-2);
  cursor: pointer;
  transition:
    border-color 0.13s,
    color 0.13s,
    background 0.13s;
}

.sidebar-empty-btn:hover {
  border-color: var(--dsw-border-accent);
  color: var(--dsw-accent-hover);
  background: var(--dsw-accent-softer);
}

/* 批量删除操作栏 */
.batch-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 14px;
  border-top: 1px solid var(--dsw-border);
  background: var(--dsw-bg-surface);
}

.batch-count {
  flex: 1;
  font-size: 12px;
  color: var(--dsw-text-3);
  white-space: nowrap;
}

.batch-btn {
  padding: 4px 12px;
  border-radius: 6px;
  font-size: 12.5px;
  color: var(--dsw-text-2);
  border: 1px solid var(--dsw-border);
  transition: all 0.15s;
}

.batch-btn:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.batch-btn.danger {
  color: var(--dsw-red);
  border-color: var(--dsw-red-soft);
  background: var(--dsw-red-soft);
}

.batch-btn.danger:hover {
  background: var(--dsw-red);
  color: #fff;
}

.batch-btn:disabled {
  opacity: 0.4;
  cursor: default;
}

/* 底部状态 */
.sidebar-footer {
  display: flex;
  /* 纵向：管理后台入口在上，连接状态在下 */
  flex-direction: column;
  align-items: stretch;
  gap: 2px;
  padding: 8px 10px 10px;
  border-top: 1px solid var(--dsw-border);
  font-size: 12px;
  color: var(--dsw-text-3);
}

/* 连接状态这一行仍按横向排列（与改动前一致） */
.status-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 6px;
}
/* ============================================================
   底部用户区：用户信息 + 更多操作菜单
   ------------------------------------------------------------
   把「个人中心 / 管理后台 / 退出登录」收在用户信息下，
   而不是在侧栏里平铺三个按钮：底部是会话列表的尽头，
   平铺多个按钮会把列表挤得更短，也容易误点「退出登录」。
   ============================================================ */
.user-box {
  display: flex;
  align-items: center;
  gap: 2px;
}

/* 用户信息主体：点它进个人中心（最高频的动作，直接可点） */
.user-main {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 6px 8px;
  border-radius: var(--dsw-radius-sm);
  text-align: left;
  transition: background 0.13s;
}

.user-main:hover {
  background: var(--dsw-bg-hover);
}

.user-avatar {
  flex-shrink: 0;
  width: 26px;
  height: 26px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
  font-size: 12.5px;
  font-weight: 600;
}

.user-text {
  min-width: 0;
  display: flex;
  flex-direction: column;
  line-height: 1.3;
}

.user-name {
  font-size: 12.5px;
  color: var(--dsw-text-1);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.user-role {
  font-size: 11px;
  color: var(--dsw-text-3);
}

.user-arrow {
  flex-shrink: 0;
  margin-left: auto;
  color: var(--dsw-text-3);
  opacity: 0.6;
}

/* 「更多操作」小按钮 */
.user-more {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  transition:
    background 0.13s,
    color 0.13s;
}

.user-more:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

/* 展开的菜单：向上弹出，符合「底部按钮」的直觉 */
.user-menu {
  display: flex;
  flex-direction: column;
  gap: 1px;
  margin-top: 2px;
  padding: 4px;
  border-radius: var(--dsw-radius-sm);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border);
}

.menu-item {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  min-height: 30px;
  padding: 0 8px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-2);
  font-size: 12.5px;
  text-align: left;
  transition:
    background 0.13s,
    color 0.13s;
}

.menu-item:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

/* 退出登录用红色：与其它项明确区分，避免误点 */
.menu-item.danger:hover {
  background: var(--dsw-red-soft);
  color: var(--dsw-red);
}

.status-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--dsw-green);
  box-shadow: 0 0 0 3px var(--dsw-green-soft);
}

.status-dot.off {
  background: var(--dsw-red);
  box-shadow: 0 0 0 3px var(--dsw-red-soft);
}

/* ============================================================
   窄屏适配（断点与 src/utils/device.js 保持一致）
   侧栏的定位/抽屉动画由 App.vue 的 .app-sidebar 负责，这里只调整内部排版。
   ============================================================ */

/* 平板/窄窗口（≤1024px）：略收窄侧栏，给正文让出横向空间 */
@media (max-width: 1024px) {
  .sidebar {
    width: 232px;
  }
}

/* 移动端（≤768px）：变成抽屉后按屏宽取宽，并把会话项放大到适合手指点击 */
@media (max-width: 768px) {
  .sidebar {
    width: min(84vw, 320px);
    height: 100%;
    border-right: 1px solid var(--dsw-border-strong);
  }

  .sidebar-header {
    padding: 14px 14px 10px;
    padding-top: calc(14px + env(safe-area-inset-top, 0px));
  }

  .sidebar-search {
    height: 38px;
  }

  .sidebar-search input {
    /* 16px 以下 iOS 聚焦时会自动放大页面，输入框统一用 16px 规避 */
    font-size: 16px;
  }

  .sidebar-nav {
    -webkit-overflow-scrolling: touch;
    overscroll-behavior: contain;
  }

  /* 会话项：加高到 44px 左右的触控目标 */
  .nav-item {
    min-height: 44px;
    padding: 10px 9px;
  }

  .nav-group-toggle {
    padding: 9px 0;
  }

  /* 触屏没有 hover：重命名/删除/分组新建按钮改为常显，否则手机上点不到 */
  .nav-item-rename,
  .nav-item-delete,
  .nav-group-add,
  .team-item-delete {
    opacity: 1;
  }

  .nav-item-rename,
  .nav-item-delete,
  .team-item-delete {
    width: 26px;
    height: 26px;
  }

  .nav-group-add {
    width: 26px;
    height: 26px;
  }
  .nav-group-count {
    line-height: 18px;
  }

  /* 项目群项与分组头同样放大到适合手指点击 */
  .team-item {
    min-height: 44px;
    padding: 8px 9px;
  }

  .team-group-toggle {
    padding: 9px 0;
  }

  .batch-bar {
    padding: 8px 14px;
    padding-bottom: calc(8px + env(safe-area-inset-bottom, 0px));
  }

  .batch-btn {
    padding: 7px 14px;
  }

  .sidebar-footer {
    padding-bottom: calc(10px + env(safe-area-inset-bottom, 0px));
  }
}
/* 触屏设备（手机与触屏平板）没有 hover：重命名/删除/分组头「新建会话」
   默认 opacity: 0 且只由 :hover 显示。手机断点内已处理，但触屏平板（769–1024px）
   不在宽度断点里，会留下永远点不到的隐形按钮；这里用 (hover: none) 补齐。
   放在移动端断点之外，两个断点都能命中（媒体查询彼此独立、可同时生效）。 */
@media (hover: none) {
  .nav-item-rename,
  .nav-item-delete,
  .nav-group-add,
  .team-item-delete {
    opacity: 1;
    width: 26px;
    height: 26px;
  }
}
</style>
