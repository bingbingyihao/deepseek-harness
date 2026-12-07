<script>
// 与 Sidebar.vue 保持同样的组件声明方式（多词组件名 + name 选项），
// 便于调试工具里区分两个侧栏。
export default {
  name: 'AgentChatSidebar',
}
</script>

<script setup>
// Agent 对话页的左侧栏。
//
// ============================================================================
// 这个文件是「从 components/Sidebar.vue 移过来再删功能」的产物，
// 不是另写一个简化版。保留与删除的清单如下，改样式时请对齐原文件。
// ============================================================================
//
// 保留（结构与 class 名都照搬，因此视觉完全一致）：
//   .sidebar / .sidebar-header / .brand / .brand-logo / .brand-name
//   .sidebar-actions / .icon-btn / .new-session
//   .sidebar-search（搜索会话）
//   .sidebar-nav / .nav-group / .nav-group-title / .nav-group-toggle
//   .nav-group-label / .nav-group-count / .nav-items
//   .nav-item / .nav-item-icon / .nav-item-label / .nav-item-time
//   .nav-item-pin（置顶）/ .nav-item-rename（重命名）/ .nav-item-delete（删除）
//   .nav-item-running（生成中绿点）
//   .sidebar-empty / .sidebar-empty-icon / .sidebar-empty-sub / .sidebar-empty-btn
//   .sidebar-footer / .user-box / .user-main / .user-avatar / .user-text
//   .user-name / .user-role / .user-arrow / .user-more / .user-menu / .menu-item
//   .status-row / .status-dot / .status-text
//
// 删除（每一项都同时是「复杂度来源」与「绕过 Agent 能力上限的入口」）：
//   工作区/文件夹树（.ws-path、按 workspace 分组）→ Agent 目录由服务端自动创建
//   项目群（.team-group、.team-item）→ 团队协作与 Agent 无关
//   临时会话（.nav-item-temp）→ Agent 会话本就是独立目录
//   批量删除（.batch-bar、selectionMode）→ 简化，单条删除够用
//   新建临时会话 / 新建项目群按钮
//
// 新增：
//   顶部「当前 Agent」切换区（.agent-switch）——这是 Agent 页特有的东西，
//   用与 .nav-group-title 一致的排版，避免看起来是外来控件。
//
// 变量：一律用 --dsw-*（theme.css 里真实定义的那套）。
// 上一版误用了 --panel/--border/--text/--accent 等不存在的变量名，
// 全靠 fallback 值硬撑，导致与老页面观感对不上——这是本次重写的主因。
import { computed, nextTick, ref } from 'vue'
import AppIcon from '../components/AppIcon.vue'
import { getTheme, setTheme } from '../utils/theme.js'

const props = defineProps({
  agents: { type: Array, default: () => [] },
  activeAgentId: { type: Number, default: null },
  sessions: { type: Array, default: () => [] },
  activeSessionId: { type: Number, default: null },
  user: { type: Object, default: null },
  isAdmin: { type: Boolean, default: false },
  isMobile: { type: Boolean, default: false },
  // 移动端抽屉是否展开（由父组件持有，保证与遮罩互斥）
  navOpen: { type: Boolean, default: false },
})

const emit = defineEmits([
  'select-agent',
  'select',
  'new-session',
  'delete',
  'rename',
  'open-admin',
  'open-profile',
  'logout',
  'close-nav',
])

// ---------- 搜索（照搬 Sidebar 的行为） ----------
const keyword = ref('')
const searchEl = ref(null)

// ---------- 底部用户菜单 ----------
const menuOpen = ref(false)

// ---------- 主题 ----------
const theme = ref(getTheme())
const themeLabel = computed(() => (theme.value === 'dark' ? '浅色主题' : '深色主题'))

/**
 * 点「主题」菜单项：先切换再收起菜单。
 *
 * <p>为什么收成函数而不是在模板里写两条语句：内联多语句在格式化后会拆成多行，
 * 而 Vue 的表达式解析器不接受那种形态（本次就因此导致 SFC 解析失败）。
 */
function onToggleTheme() {
  toggleTheme()
  menuOpen.value = false
}

function toggleTheme() {
  theme.value = theme.value === 'dark' ? 'light' : 'dark'
  setTheme(theme.value)
}

// ---------- Agent 切换区折叠 ----------
// 与会话列表的「分组折叠」同一套手感冒；默认展开（Agent 数量通常很少，展开不占地方）
const agentsCollapsed = ref(false)

const activeAgent = computed(() => props.agents.find((a) => a.id === props.activeAgentId) || null)

// ---------- 会话过滤与置顶（逻辑与 Sidebar 一致，只是不按工作区分组） ----------
const PIN_KEY = 'dsw-agent-pinned-sessions'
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

function togglePin(s) {
  const id = Number(s.id)
  if (isPinned(id)) {
    pinnedIds.value = pinnedIds.value.filter((x) => x !== id)
  } else {
    pinnedIds.value = [...pinnedIds.value, id]
  }
  savePinned()
}

/**
 * 展示用的会话列表：搜索过滤 + 置顶排前。
 *
 * <p>与 Sidebar 的差别只有「不分组」：Agent 会话没有工作区维度，
 * 它们都在服务端自动创建的独立目录里，按工作区分组只会得到一堆无意义的组。
 */
const visibleSessions = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  let list = props.sessions
  if (q) {
    list = list.filter((s) =>
      String(s.title || '')
        .toLowerCase()
        .includes(q)
    )
  }
  // 置顶在前，其余保持后端给的顺序（按 updated_at 倒序）
  const pinned = list.filter((s) => isPinned(s.id))
  const rest = list.filter((s) => !isPinned(s.id))
  return [...pinned, ...rest]
})

/** 会话列表是否因搜索而空（用于区分「没有会话」与「没搜到」两种空状态）。 */
const searchMissed = computed(
  () => !!keyword.value.trim() && props.sessions.length > 0 && !visibleSessions.value.length
)

// ---------- 重命名（就地编辑，与 Sidebar 同一交互） ----------
const renameId = ref(null)
const renameText = ref('')
let renameEl = null

function setRenameEl(el) {
  if (el) renameEl = el
}

async function startRename(s) {
  renameId.value = s.id
  renameText.value = s.title || ''
  await nextTick()
  renameEl?.focus()
  renameEl?.select?.()
}

function commitRename(s) {
  // 失焦与回车都会走到这里，用 renameId 判重避免提交两次
  if (renameId.value !== s.id) return
  const next = renameText.value.trim()
  renameId.value = null
  if (!next || next === s.title) return
  emit('rename', { session: s, title: next })
}

function cancelRename() {
  renameId.value = null
}

// ---------- 展示辅助 ----------

/** 侧栏底部展示的名字：优先昵称，退回用户名（与 Sidebar 一致）。 */
const userDisplayName = computed(() => {
  const u = props.user
  return u?.displayName || u?.username || '未登录'
})

/** 头像占位字符：取名字首字符。 */
const userInitial = computed(() => {
  const name = userDisplayName.value
  return name && name !== '未登录' ? name.slice(0, 1).toUpperCase() : '?'
})

/** 会话标题：后端会按首条消息自动命名，未命名时给个可读占位。 */
function sessionTitle(s) {
  const t = String(s?.title || '').trim()
  return t || '新会话'
}

/**
 * 相对时间（与 Sidebar 的 timeLabel 同口径）。
 *
 * <p>后端 date-format 是 "yyyy-MM-dd HH:mm:ss"，Safari 解析不了带空格的形式，
 * 因此统一把空格换成 T 再交给 Date。
 */
function timeLabel(s) {
  const raw = s?.updatedAt
  if (!raw) return ''
  const d = new Date(String(raw).replace(' ', 'T'))
  if (Number.isNaN(d.getTime())) return ''
  const mins = Math.floor((Date.now() - d.getTime()) / 60000)
  if (mins < 1) return '刚刚'
  if (mins < 60) return `${mins} 分钟前`
  const hours = Math.floor(mins / 60)
  if (hours < 24) return `${hours} 小时前`
  const days = Math.floor(hours / 24)
  if (days < 30) return `${days} 天前`
  return `${d.getMonth() + 1}-${d.getDate()}`
}

/** 点菜单项：先收起菜单再抛事件（与 Sidebar 的 onMenuClose 一致）。 */
function onMenuClose(event) {
  menuOpen.value = false
  emit(event)
}

function onSelectAgent(id) {
  if (id === props.activeAgentId) return
  emit('select-agent', id)
  emit('close-nav')
}

function onSelectSession(id) {
  emit('select', id)
  emit('close-nav')
}

function focusSearch() {
  searchEl.value?.focus()
}

defineExpose({ focusSearch })
</script>

<template>
  <aside class="sidebar" :class="{ 'nav-open': navOpen }">
    <!-- 顶部：Logo + 操作（新建对话）。结构与 Sidebar 的 .sidebar-header 一致，
         只去掉「批量选择 / 新建临时会话 / 新建项目群」三个按钮。 -->
    <div class="sidebar-header">
      <div class="brand">
        <span class="brand-logo"><AppIcon name="whale" :size="18" /></span>
        <span class="brand-name">{{ activeAgent?.name || 'Agent' }}</span>
      </div>
      <div class="sidebar-actions">
        <button class="icon-btn new-session" title="新建对话" @click="emit('new-session')">
          <AppIcon name="plus" :size="18" />
        </button>
        <!-- 移动端抽屉：显式关闭入口（点遮罩、选中会话也会自动收起） -->
        <button
          v-if="isMobile"
          class="icon-btn new-session"
          title="收起列表"
          @click="emit('close-nav')"
        >
          <AppIcon name="x" :size="16" />
        </button>
      </div>
    </div>

    <!-- 当前 Agent 切换：Agent 页特有。用 .nav-group-title 那套排版，
         因此它看起来仍然是侧栏的一部分，而不是外挂控件。 -->
    <div v-if="agents.length > 1" class="nav-group agent-switch">
      <div class="nav-group-title">
        <button type="button" class="nav-group-toggle" @click="agentsCollapsed = !agentsCollapsed">
          <AppIcon :name="agentsCollapsed ? 'chevron-right' : 'chevron-down'" :size="14" />
          <span class="agent-switch-emoji">{{ activeAgent?.avatar || '🤖' }}</span>
          <span class="nav-group-label">切换 Agent</span>
          <span class="nav-group-count">{{ agents.length }}</span>
        </button>
      </div>
      <div v-show="!agentsCollapsed" class="nav-items">
        <button
          v-for="a in agents"
          :key="a.id"
          type="button"
          class="nav-item"
          :class="{ active: a.id === activeAgentId }"
          :title="a.description || a.name"
          @click="onSelectAgent(a.id)"
        >
          <span class="agent-switch-emoji nav-item-icon">{{ a.avatar || '🤖' }}</span>
          <span class="nav-item-label">{{ a.name }}</span>
        </button>
      </div>
    </div>

    <!-- 搜索：按对话标题过滤（与 Sidebar 的搜索框同一套样式与交互） -->
    <div class="sidebar-search">
      <AppIcon name="search" :size="14" />
      <input
        ref="searchEl"
        v-model="keyword"
        type="text"
        placeholder="搜索对话"
        aria-label="搜索对话"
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

    <!-- 对话列表。与 Sidebar 的 .sidebar-nav 同结构，只是不按工作区分组。 -->
    <nav class="sidebar-nav">
      <div v-if="searchMissed" class="sidebar-empty">
        <AppIcon name="search" :size="20" class="sidebar-empty-icon" />
        <span>没有匹配「{{ keyword.trim() }}」的对话</span>
        <span class="sidebar-empty-sub">换个关键词试试</span>
        <button type="button" class="sidebar-empty-btn" @click="keyword = ''">清空搜索</button>
      </div>

      <div v-else-if="!sessions.length" class="sidebar-empty">
        <AppIcon name="message" :size="20" class="sidebar-empty-icon" />
        <span>暂无对话</span>
        <span class="sidebar-empty-sub">点击右上角 + 新建一个对话</span>
      </div>

      <div v-else class="nav-group">
        <div class="nav-group-title">
          <button type="button" class="nav-group-toggle">
            <AppIcon name="message" :size="14" class="ws-header-icon" />
            <span class="nav-group-label">对话</span>
            <span class="nav-group-count">{{ visibleSessions.length }}</span>
          </button>
        </div>
        <div class="nav-items">
          <template v-for="s in visibleSessions" :key="s.id">
            <!-- 重命名态：input 不能嵌在 button 内，故与普通项互斥渲染（同 Sidebar） -->
            <div v-if="renameId === s.id" class="nav-item nav-item-editing">
              <AppIcon name="message" :size="15" class="nav-item-icon" />
              <input
                :ref="setRenameEl"
                v-model="renameText"
                class="nav-item-input"
                type="text"
                maxlength="100"
                placeholder="对话标题"
                @click.stop
                @keydown.enter.prevent="commitRename(s)"
                @keydown.esc.prevent="cancelRename"
                @blur="commitRename(s)"
              />
            </div>
            <button
              v-else
              class="nav-item"
              :class="{ active: s.id === activeSessionId }"
              @click="onSelectSession(s.id)"
            >
              <AppIcon name="message" :size="15" class="nav-item-icon" />
              <span class="nav-item-label">{{ sessionTitle(s) }}</span>
              <!-- 正在生成：切走不会中断任务，但必须能看见「还有谁在跑」 -->
              <span v-if="s.running" class="nav-item-running" title="正在生成"></span>
              <span class="nav-item-time">{{ timeLabel(s) }}</span>
              <span
                class="nav-item-pin"
                :class="{ pinned: isPinned(s.id) }"
                :title="isPinned(s.id) ? '取消置顶' : '置顶这个对话'"
                @click.stop="togglePin(s)"
              >
                <AppIcon name="pin" :size="13" />
              </span>
              <span class="nav-item-rename" title="重命名对话" @click.stop="startRename(s)">
                <AppIcon name="pencil" :size="13" />
              </span>
              <span class="nav-item-delete" title="删除对话" @click.stop="emit('delete', s.id)">
                <AppIcon name="trash" :size="13" />
              </span>
            </button>
          </template>
        </div>
      </div>
    </nav>

    <!-- 底部用户区：结构与 Sidebar 完全一致（用户信息 + 更多操作菜单 + 连接状态） -->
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

        <button
          type="button"
          class="user-more"
          :title="menuOpen ? '收起' : '更多操作'"
          @click="menuOpen = !menuOpen"
        >
          <AppIcon :name="menuOpen ? 'chevronUp' : 'more-horizontal'" :size="15" />
        </button>
      </div>

      <div v-if="menuOpen" class="user-menu">
        <button type="button" class="menu-item" @click="onMenuClose('open-profile')">
          <AppIcon name="user" :size="14" />
          <span>个人中心</span>
        </button>
        <button type="button" class="menu-item" @click="onToggleTheme">
          <AppIcon :name="theme === 'dark' ? 'moon' : 'sun'" :size="14" />
          <span>{{ themeLabel }}</span>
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
        <span class="status-dot"></span>
        <span class="status-text">Agent 模式</span>
      </div>
    </div>
  </aside>
</template>

<style scoped>
/* ============================================================================
   样式来源：frontend/src/components/Sidebar.vue（同名 class 逐一照搬）。
   改这里之前请先看一眼原文件，避免两个侧栏走偏。
   变量一律用 --dsw-*：theme.css 里真实定义的就是这一套。
   ============================================================================ */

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

.sidebar-actions {
  display: flex;
  align-items: center;
  gap: 4px;
}

.icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: none;
  background: none;
  color: var(--dsw-text-2);
  cursor: pointer;
  border-radius: var(--dsw-radius-sm);
  transition:
    background 0.13s,
    color 0.13s;
}

.new-session {
  width: 30px;
  height: 30px;
  border-radius: 8px;
  color: var(--dsw-text-2);
}

.new-session:hover {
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

.nav-group-title {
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

.nav-group-label {
  flex: 1;
  min-width: 0;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.nav-group-count {
  flex-shrink: 0;
  font-size: 11px;
  color: var(--dsw-text-3);
}

.ws-header-icon {
  color: var(--dsw-text-3);
  flex-shrink: 0;
}

.nav-items {
  display: flex;
  flex-direction: column;
  gap: 1px;
  padding-left: 10px;
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 7px 9px;
  border: none;
  background: none;
  border-radius: var(--dsw-radius-md);
  color: var(--dsw-text-2);
  font-size: 14px;
  text-align: left;
  cursor: pointer;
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

/* 正在生成：与会话项的选中态用同一套视觉语言（绿色呼吸点） */
.nav-item-running {
  width: 6px;
  height: 6px;
  flex-shrink: 0;
  border-radius: 50%;
  background: var(--dsw-green);
  box-shadow: 0 0 0 3px var(--dsw-green-soft);
  animation: nav-dot-pulse 1.2s ease-in-out infinite;
}

@keyframes nav-dot-pulse {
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

.nav-item-rename,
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

.nav-item:hover .nav-item-rename,
.nav-item:hover .nav-item-delete {
  opacity: 1;
}

.nav-item-rename:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-accent-hover);
}

.nav-item-delete:hover {
  background: var(--dsw-red-soft);
  color: var(--dsw-red);
}

/* 重命名态：外观贴近普通项，避免编辑时布局跳动 */
.nav-item-editing {
  background: var(--dsw-bg-surface-2);
}

.nav-item-editing:hover {
  background: var(--dsw-bg-surface-2);
}

.nav-item-input {
  flex: 1;
  min-width: 0;
  padding: 2px 6px;
  border: 1px solid var(--dsw-border-accent);
  border-radius: var(--dsw-radius-sm);
  background: var(--dsw-bg-surface);
  color: var(--dsw-text-1);
  font-size: 13px;
  outline: none;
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

/* 当前 Agent 切换区：复用分组排版的紧凑变体 */
.agent-switch {
  padding: 0 8px 4px;
  flex-shrink: 0;
}

.agent-switch-emoji {
  font-size: 14px;
  line-height: 1;
  flex-shrink: 0;
}

/* 底部用户区（与 Sidebar 完全一致） */
.sidebar-footer {
  display: flex;
  flex-direction: column;
  align-items: stretch;
  gap: 2px;
  padding: 8px 10px 10px;
  border-top: 1px solid var(--dsw-border);
  font-size: 12px;
  color: var(--dsw-text-3);
}

.status-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 6px;
}

.user-box {
  display: flex;
  align-items: center;
  gap: 2px;
}

.user-main {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 6px 8px;
  border: none;
  background: none;
  border-radius: var(--dsw-radius-sm);
  text-align: left;
  cursor: pointer;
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

.user-more {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border: none;
  background: none;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  cursor: pointer;
  transition:
    background 0.13s,
    color 0.13s;
}

.user-more:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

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
  border: none;
  background: none;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-2);
  font-size: 12.5px;
  text-align: left;
  cursor: pointer;
  transition:
    background 0.13s,
    color 0.13s;
}

.menu-item:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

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

.status-text {
  font-size: 12px;
  color: var(--dsw-text-3);
}

/* 窄屏：侧栏变成抽屉（与 App.vue 的 .nav-scrim 配合） */
@media (max-width: 768px) {
  .sidebar {
    position: fixed;
    top: 0;
    bottom: 0;
    left: 0;
    z-index: 60;
    transform: translateX(-100%);
    transition: transform 0.2s ease;
  }

  .sidebar.nav-open {
    transform: translateX(0);
  }
}
</style>
