<script setup>
import { ref, onMounted, onBeforeUnmount, computed } from 'vue'
import AdminIcon from './components/AdminIcon.vue'
import AdminLogin from './components/AdminLogin.vue'
import ConfirmHost from './components/ConfirmHost.vue'
import OverviewPage from './components/OverviewPage.vue'
import UsersPage from './components/UsersPage.vue'
import SessionsPage from './components/SessionsPage.vue'
import AgentsPage from './components/AgentsPage.vue'
import TokenUsagePage from './components/TokenUsagePage.vue'
import ToastHost from './components/ToastHost.vue'
import { getToken, clearAuth, fetchMe, logout, setUnauthorizedHandler } from './api/index.js'
import { registerConfirmHost } from './utils/modal.js'
import { getTheme, setTheme } from './utils/theme.js'
import { showError } from './utils/message.js'

const NAV = [
  { key: 'overview', label: '概览', icon: 'dashboard' },
  { key: 'users', label: '用户管理', icon: 'users' },
  { key: 'sessions', label: '会话管理', icon: 'message' },
  { key: 'agents', label: 'Agent', icon: 'sparkles' },
  { key: 'tokens', label: 'Token 消耗', icon: 'gauge' },
]
const NAV_KEYS = NAV.map((n) => n.key)
const DEFAULT_KEY = NAV[0].key

const needLogin = ref(!getToken())
const currentUser = ref(null)
const confirmHost = ref(null)
const bootError = ref('')
const theme = ref(getTheme())

/**
 * 登录态心跳间隔。
 *
 * <p>为什么需要它：令牌是无状态的，服务端没有「主动推给客户端」的通道。
 * 口令被管理员重置、账号被停用、令牌版本被顶掉时，用户端并不会自己知道——
 * 如果只在「用户操作时」才发现 401，那么一个开着页面发呆的人会一直以为自己还在登录态。
 *
 * <p>间隔刻意取 1 秒（而不是 30 秒）：优先保证「口令被重置 / 账号被停用后，
 * 后台能尽快自动退回登录页」，而不是节省请求量。代价是每个打开的后台页面
 * 每分钟约 60 次 /auth/me——每次只是按主键查一行，这个量级可以接受。
 * 若将来轮询成为负担，正确做法是改成服务端主动推送（SSE 通知下线），
 * 而不是调大间隔：那会让「被踢」延迟又变回几十秒，等于退回原问题。
 *
 * <p>必须与用户端 frontend/App.vue 的 AUTH_HEARTBEAT_MS 保持一致，
 * 否则同一套令牌在两端会「一边被踢、一边还能用」。
 */
const AUTH_HEARTBEAT_MS = 1000

/** 心跳定时器句柄（null 表示未启动）。 */
let authHeartbeatTimer = null

/**
 * 当前页签，唯一数据源是地址栏 hash。
 *
 * <p>为什么不用 ref + 手动同步：地址栏才是「用户看到的当前位置」。
 * 用 hash 做单一数据源后，刷新、前进/后退、把链接发给同事，三种场景自动一致，
 * 不需要额外写「反向同步」的逻辑（那类逻辑最容易漏掉 popstate）。
 */
const activeKey = ref(readKeyFromHash())

// 各页面的实例 ref：切换页签时刷新目标页数据
const overviewRef = ref(null)
const usersRef = ref(null)
const sessionsRef = ref(null)
const agentsRef = ref(null)
const tokensRef = ref(null)
const pageRefs = {
  overview: overviewRef,
  users: usersRef,
  sessions: sessionsRef,
  agents: agentsRef,
  tokens: tokensRef,
}

/** 当前导航项（用于顶部标题）。找不到时兜底到第一项，避免新增/改名的 key 让整页渲染炸掉。 */
const currentMeta = computed(() => NAV.find((n) => n.key === activeKey.value) || NAV[0])

/** 从地址栏 hash 里读页签 key（非法值一律回落默认页）。 */
function readKeyFromHash() {
  const raw = (window.location.hash || '').replace(/^#\/?/, '').trim()
  return NAV_KEYS.includes(raw) ? raw : DEFAULT_KEY
}

/** 地址栏变了（前进/后退/手改 URL）→ 同步到状态并刷新该页数据。 */
function onHashChange() {
  const key = readKeyFromHash()
  if (key === activeKey.value) return
  activeKey.value = key
  refreshActive()
}

/**
 * 切换页签：写地址栏 + 刷新数据。
 *
 * <p>用 location.hash 赋值而不是 pushState：hash 变化会自动产生一条历史记录并触发
 * popstate/hashchange，前进后退天然可用；也不需要服务端配合 rewrite
 * （管理端挂在静态目录下时，深链接会 404 的正是 path 路由）。
 */
function switchTo(key) {
  if (!NAV_KEYS.includes(key)) return
  if (activeKey.value === key) {
    // 重复点当前项：仍刷新一次，符合「再点一下刷新」的直觉
    refreshActive()
    return
  }
  window.location.hash = `#/${key}`
  // hashchange 会异步触发 onHashChange；这里先同步更新，避免界面有可感知的延迟
  activeKey.value = key
  refreshActive()
}

function refreshActive() {
  const r = pageRefs[activeKey.value]
  if (r && r.value && typeof r.value.load === 'function') {
    r.value.load()
  }
}

function toggleTheme() {
  theme.value = theme.value === 'dark' ? 'light' : 'dark'
  setTheme(theme.value)
}

onMounted(async () => {
  // 把确认框宿主注册给 utils/modal.js（用户管理/会话管理里用 await confirmDialog）
  registerConfirmHost(confirmHost.value)
  // 令牌过期/口令变更统一回登录页，避免每个页面各自处理
  setUnauthorizedHandler(() => {
    handleSessionExpired('登录状态已失效，请重新登录')
  })
  window.addEventListener('hashchange', onHashChange)
  document.addEventListener('visibilitychange', onVisibilityChange)

  if (!needLogin.value) {
    try {
      const data = await fetchMe()
      if (!data.isAdmin) {
        // 令牌有效但不是管理员：直接清掉，不要让他在后台里点什么都 403
        clearAuth()
        bootError.value = '该账号不是管理员，无法进入后台'
        needLogin.value = true
        return
      }
      currentUser.value = data.user
      // 已登录：首屏加载当前页签（地址栏已指定哪一页）
      refreshActive()
      startAuthHeartbeat()
    } catch (e) {
      clearAuth()
      needLogin.value = true
    }
  }
})

onBeforeUnmount(() => {
  window.removeEventListener('hashchange', onHashChange)
  document.removeEventListener('visibilitychange', onVisibilityChange)
  stopAuthHeartbeat()
})

/**
 * 登录态心跳：定时问一次「我还登录着吗」。
 *
 * <p>只在已登录时跑；令牌失效时 api 层的 401 回调会把人送回登录页并停掉心跳。
 * 后台标签页不轮询（跳过一次即可，回到前台时由 visibilitychange 立刻补一次）。
 */
function startAuthHeartbeat() {
  stopAuthHeartbeat()
  authHeartbeatTimer = setInterval(() => {
    if (document.hidden) return
    checkSession()
  }, AUTH_HEARTBEAT_MS)
}

function stopAuthHeartbeat() {
  if (authHeartbeatTimer) {
    clearInterval(authHeartbeatTimer)
    authHeartbeatTimer = null
  }
}

/** 主动校验一次登录态（心跳与「切回标签页」共用）。 */
async function checkSession() {
  if (needLogin.value || !getToken()) return
  try {
    const data = await fetchMe()
    // 角色被降级也要立刻赶出去，否则他只会在下一次点后台接口时吃 403
    if (!data.isAdmin) {
      handleSessionExpired('你的管理员权限已被移除，请重新登录')
      return
    }
    currentUser.value = data.user
  } catch (e) {
    // 401 已由 api 层的统一回调处理；其它错误（网络抖动）不打扰用户，
    // 下一轮心跳会再试——一次网络闪断就把人踢下线是很糟的体验。
  }
}

/** 回到前台时立刻补一次校验（后台标签页期间心跳是跳过的）。 */
function onVisibilityChange() {
  if (!document.hidden) checkSession()
}

/** 统一的「会话已失效」处理：清登录态、回登录页、给一句可读的原因。 */
function handleSessionExpired(reason) {
  stopAuthHeartbeat()
  clearAuth()
  currentUser.value = null
  needLogin.value = true
  if (reason) showError(reason)
}

function onLoginSuccess(data) {
  currentUser.value = data.user
  needLogin.value = false
  bootError.value = ''
  // 登录后让当前页签拉一次数据
  refreshActive()
  startAuthHeartbeat()
}

async function doLogout() {
  await logout()
  stopAuthHeartbeat()
  currentUser.value = null
  needLogin.value = true
}
</script>

<template>
  <AdminLogin v-if="needLogin" @success="onLoginSuccess" />

  <div v-else class="admin-shell">
    <nav class="admin-nav">
      <div class="admin-nav-brand">
        <span class="brand-dot"><AdminIcon name="sparkles" :size="15" /></span>
        <span>管理后台</span>
      </div>

      <button
        v-for="item in NAV"
        :key="item.key"
        class="admin-nav-item"
        :class="{ 'is-active': activeKey === item.key }"
        @click="switchTo(item.key)"
      >
        <AdminIcon :name="item.icon" :size="16" />
        <span>{{ item.label }}</span>
      </button>

      <div class="admin-nav-foot">
        <button
          class="admin-nav-item"
          :title="theme === 'dark' ? '切换到浅色主题' : '切换到深色主题'"
          @click="toggleTheme"
        >
          <AdminIcon :name="theme === 'dark' ? 'moon' : 'sun'" :size="16" />
          <span>{{ theme === 'dark' ? '浅色主题' : '深色主题' }}</span>
        </button>
        <button class="admin-nav-item" @click="doLogout">
          <AdminIcon name="logout" :size="16" />
          <span>退出登录</span>
        </button>
      </div>
    </nav>

    <main class="admin-main">
      <header class="admin-header">
        <div>
          <h2>{{ currentMeta.label }}</h2>
          <div class="sub">
            {{ currentUser?.displayName || currentUser?.username || '管理员' }}
            <span
              v-if="currentUser?.role === 'admin'"
              class="badge badge-accent"
              style="margin-left: 6px"
              >管理员</span
            >
          </div>
        </div>
        <div class="toolbar">
          <button
            class="btn btn-sm"
            :title="theme === 'dark' ? '切换到浅色主题' : '切换到深色主题'"
            @click="toggleTheme"
          >
            <AdminIcon :name="theme === 'dark' ? 'moon' : 'sun'" :size="14" />
            {{ theme === 'dark' ? '浅色' : '深色' }}
          </button>
          <button class="btn btn-sm" @click="refreshActive">
            <AdminIcon name="refresh" :size="14" />刷新
          </button>
        </div>
      </header>

      <div class="admin-body">
        <div v-if="bootError" class="error-tip">{{ bootError }}</div>
        <!-- 用 v-show 而不是 v-if：切页签时不销毁组件，避免每次都重新拉一遍数据 -->
        <OverviewPage v-show="activeKey === 'overview'" ref="overviewRef" />
        <UsersPage v-show="activeKey === 'users'" ref="usersRef" />
        <SessionsPage v-show="activeKey === 'sessions'" ref="sessionsRef" />
        <AgentsPage v-show="activeKey === 'agents'" ref="agentsRef" />
        <TokenUsagePage v-show="activeKey === 'tokens'" ref="tokensRef" />
      </div>
    </main>

    <ConfirmHost ref="confirmHost" />
    <ToastHost />
  </div>
</template>
