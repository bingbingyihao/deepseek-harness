<script setup>
// 个人中心：左侧菜单 + 右侧内容区（/profile 路由）
//
// 结构上刻意与对话页保持一致（侧栏 + 主区域），只是侧栏内容不同：
// 对话页列会话，这里列账号相关入口。这样两页的骨架、间距、滚动行为是同一套，
// 来回切换时不会有「换了个应用」的割裂感。
//
// 数据：账号信息来自登录态（user prop），用量数据由本组件自行请求
// /api/v1/me/token-usage。刻意不在 App.vue 里请求后传下来：
// 个人中心是唯一消费者，把它自己的数据请求留在自己内部，
// 避免 App.vue 那个已经很大的组件再多一份「只在某页用得上」的状态。
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import AppIcon from './AppIcon.vue'
import { api } from '../api'
import { changePassword } from '../utils/auth'

const props = defineProps({
  // 当前登录用户（来自 /auth/me）。可能为 null——首次进入时还在加载。
  user: { type: Object, default: null },
  // 是否管理员：决定是否显示「管理后台」入口
  isAdmin: { type: Boolean, default: false },
  // 当前选中的菜单项：overview（概览）/ usage（用量）
  activeTab: { type: String, default: 'overview' },
})

const emit = defineEmits(['close', 'logout', 'open-admin', 'select-tab'])

// ---------- 底部「后端连接状态」 ----------
//
// 自己探测而不从 App 传下来：该状态原本只存在于 Sidebar 内部（它是 Sidebar 的局部 ref），
// 而个人中心不渲染 Sidebar。之前写成 :online="online" 导致 App 上根本没有这个名字，
// Vue 在渲染时直接告警「Property "online" was accessed during render but is not defined」。
// 探测用的仍是同一个轻量接口（/config），与 Sidebar 的判据一致。
const online = ref(true)
let healthTimer = null

async function checkHealth() {
  try {
    await api.getConfig()
    online.value = true
  } catch {
    // 连不上就如实显示「未连接」；不提示错误——这只是个状态指示，
    // 真正的网络问题会在用户操作时以具体错误的形式告诉他。
    online.value = false
  }
}

// ---------- 修改口令 ----------
//
// 默认管理员是固定的 admin / admin123（见后端 SysUserSeeder），因此「能自己改口令」
// 是这套默认凭据得以成立的前提——没有这个入口，默认口令就只能靠直连数据库来改。
//
// 改密成功后后端会把 token_version +1，意味着**当前这枚令牌立即失效**。
// 所以这里必须主动清掉本地登录态并回到登录页，而不是提示「修改成功」后
// 让用户继续点别的按钮——那只会收到一串 401。
const pwdOpen = ref(false)
const pwdOld = ref('')
const pwdNew = ref('')
const pwdConfirm = ref('')
const pwdBusy = ref(false)
const pwdError = ref('')
const pwdDone = ref(false)

function openPasswordDialog() {
  pwdOld.value = ''
  pwdNew.value = ''
  pwdConfirm.value = ''
  pwdError.value = ''
  pwdDone.value = false
  pwdBusy.value = false
  pwdOpen.value = true
}

function closePasswordDialog() {
  // 改密成功后不允许用「关闭」逃回界面：此时令牌已失效，留着也是满屏 401
  if (pwdDone.value) return
  pwdOpen.value = false
}

/** 前端先做一次基础校验，把明显不合法的输入挡在请求之前（少一次往返、少一次失败计数）。 */
function validatePasswordInput() {
  if (!pwdOld.value) return '请输入当前口令'
  if (!pwdNew.value) return '请输入新口令'
  if (pwdNew.value.length < 6) return '新口令至少 6 位'
  if (pwdNew.value.length > 72) return '新口令不能超过 72 位'
  if (pwdNew.value !== pwdConfirm.value) return '两次输入的新口令不一致'
  if (pwdNew.value === pwdOld.value) return '新口令不能与当前口令相同'
  return ''
}

async function submitPassword() {
  const problem = validatePasswordInput()
  if (problem) {
    pwdError.value = problem
    return
  }
  pwdBusy.value = true
  pwdError.value = ''
  try {
    await changePassword(pwdOld.value, pwdNew.value)
    pwdDone.value = true
    // 后端已让当前令牌失效：稍等用户看清提示再踢回登录页
    setTimeout(() => emit('logout'), 1800)
  } catch (e) {
    // 429 / 503 / 400 的文案都由后端给出（「原口令不正确」「尝试次数过多」等），
    // 直接展示比前端猜一套话术准确得多。
    pwdError.value = e?.message || '修改失败，请稍后重试'
  } finally {
    pwdBusy.value = false
  }
}

/** 展示名：优先显示昵称，退回用户名，最后兜底一句占位文案。 */
const displayName = computed(() => {
  const u = props.user
  return u?.displayName || u?.username || '未登录'
})

/** 用户名（displayName 存在时才单独展示，否则会和标题重复）。 */
const username = computed(() => props.user?.username || '')

/** 账号角色文案。 */
const roleText = computed(() => (props.isAdmin ? '管理员' : '普通用户'))

/** 头像占位：取展示名首字符。中文取第一个字，英文取首字母。 */
const avatarText = computed(() => {
  const name = displayName.value
  return name && name !== '未登录' ? name.slice(0, 1).toUpperCase() : '?'
})

// ---------------- Token 消耗 ----------------

const loading = ref(true)
const loadError = ref('')
/** 汇总：{ totalTokens, totalPromptTokens, totalCompletionTokens, totalCacheHitTokens, totalCalls, totalDurationMs } */
const summary = ref({})
/** 最近 14 天趋势：[{ day, totalTokens, calls }] */
const trend = ref([])
/** 按模型：[{ model, totalTokens, calls }] */
const byModel = ref([])
/** 按会话：[{ sessionUuid, totalTokens, calls }] */
const bySession = ref([])

async function loadUsage() {
  loading.value = true
  loadError.value = ''
  try {
    const data = await api.myTokenUsage(14)
    summary.value = data?.summary || {}
    trend.value = Array.isArray(data?.trend) ? data.trend : []
    byModel.value = Array.isArray(data?.byModel) ? data.byModel : []
    bySession.value = Array.isArray(data?.bySession) ? data.bySession : []
  } catch (e) {
    // 用量拉取失败不该让整页不可用：账号信息与退出登录仍然要能用
    loadError.value = e?.message || '用量数据加载失败'
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  loadUsage()
  // 连接状态：挂载时探一次，之后每 12 秒一次（与 Sidebar 的节奏一致）。
  // 页面不可见时跳过——个人中心停在后标签页里没必要一直打接口。
  checkHealth()
  healthTimer = setInterval(() => {
    if (document.hidden) return
    checkHealth()
  }, 12000)
})

// 定时器必须随组件卸载清掉：个人中心来回进出，不清会累积成多个并行探活。
onBeforeUnmount(() => {
  if (healthTimer) {
    clearInterval(healthTimer)
    healthTimer = null
  }
})

/** 数字千分位。 */
function fmt(value) {
  const n = Number(value || 0)
  return Number.isFinite(n) ? n.toLocaleString('zh-CN') : '0'
}

/** 大数字缩写（token 数往往很大，卡片里不适宜放完整数字）。 */
function compact(value) {
  const n = Number(value || 0)
  if (!Number.isFinite(n)) return '0'
  if (n >= 1000000) return `${(n / 1000000).toFixed(1)}M`
  if (n >= 1000) return `${(n / 1000).toFixed(1)}k`
  return String(n)
}

/** 耗时展示：毫秒 → 「N 分 M 秒」或「M 秒」。 */
function duration(ms) {
  const n = Number(ms || 0)
  if (!Number.isFinite(n) || n <= 0) return '0 秒'
  const seconds = Math.round(n / 1000)
  if (seconds < 60) return `${seconds} 秒`
  const m = Math.floor(seconds / 60)
  return `${m} 分 ${seconds % 60} 秒`
}

/** 缓存命中率（命中数 / 输入 token）。无输入时为 0，避免除以零。 */
const cacheRate = computed(() => {
  const prompt = Number(summary.value?.totalPromptTokens || 0)
  const hit = Number(summary.value?.totalCacheHitTokens || 0)
  if (!prompt || prompt <= 0) return '—'
  return `${Math.round((hit / prompt) * 100)}%`
})

/**
 * 趋势柱状图的相对高度（百分比）。
 *
 * <p>用「占最大值的比例」而不是固定刻度：用量可能是几百也可能几百万，
 * 固定刻度要么全挤成一条线，要么全都顶到天花板。
 */
const trendMax = computed(() => {
  const values = trend.value.map((d) => Number(d.totalTokens || 0))
  return values.length ? Math.max(...values, 1) : 1
})

function barHeight(item) {
  const v = Number(item.totalTokens || 0)
  // 最小 3%：用量为 0 的那天也要留一条可见的底线，否则图表看起来像缺了一天
  return `${Math.max((v / trendMax.value) * 100, v > 0 ? 4 : 3)}%`
}

/** 天的显示：后端返回 2026-12-03，只留 12-03。 */
function shortDay(day) {
  const s = String(day || '')
  return s.length >= 10 ? s.slice(5, 10) : s
}

/** 模型名截断（长模型名会把分布行撑破）。 */
function shortModel(model) {
  const s = String(model || '')
  return s.length > 22 ? `${s.slice(0, 22)}…` : s
}

/** 按模型的相对占比（用于横条宽度）。 */
const modelMax = computed(() => {
  const values = byModel.value.map((d) => Number(d.totalTokens || 0))
  return values.length ? Math.max(...values, 1) : 1
})

function modelWidth(item) {
  const v = Number(item.totalTokens || 0)
  return `${Math.max((v / modelMax.value) * 100, 3)}%`
}
</script>

<template>
  <div class="profile-shell">
    <!-- 左侧菜单：与对话页侧栏同宽、同底色，底部固定账号级操作 -->
    <aside class="profile-sidebar">
      <div class="sidebar-header">
        <button class="back-btn" title="返回对话" @click="emit('close')">
          <AppIcon name="arrow-left" :size="16" />
          <span>返回对话</span>
        </button>
      </div>

      <div class="sidebar-title">个人中心</div>

      <nav class="sidebar-nav">
        <button
          type="button"
          class="nav-item"
          :class="{ active: activeTab === 'overview' }"
          @click="emit('select-tab', 'overview')"
        >
          <AppIcon name="user" :size="15" />
          <span>账号信息</span>
        </button>
        <button
          type="button"
          class="nav-item"
          :class="{ active: activeTab === 'usage' }"
          @click="emit('select-tab', 'usage')"
        >
          <AppIcon name="chart" :size="15" />
          <span>Token 消耗</span>
        </button>
      </nav>

      <!--
        底部：管理后台 + 退出登录。
        管理后台放左下角（而非右上角），与对话页侧栏的账号操作位置一致——
        同一个操作在两个页面处在同一位置，用户不需要重新找。
      -->
      <div class="sidebar-footer">
        <div class="user-box">
          <span class="user-avatar">{{ avatarText }}</span>
          <span class="user-text">
            <span class="user-name">{{ displayName }}</span>
            <span class="user-role">{{ roleText }}</span>
          </span>
        </div>

        <button type="button" class="menu-item" @click="openPasswordDialog">
          <AppIcon name="unlock" :size="14" />
          <span>修改口令</span>
        </button>
        <button v-if="isAdmin" type="button" class="menu-item" @click="emit('open-admin')">
          <AppIcon name="shield" :size="14" />
          <span>管理后台</span>
        </button>
        <button type="button" class="menu-item danger" @click="emit('logout')">
          <AppIcon name="logout" :size="14" />
          <span>退出登录</span>
        </button>

        <div class="status-row">
          <span class="status-dot" :class="{ off: !online }"></span>
          <span class="status-text">localhost{{ online ? ' · 已连接' : ' · 未连接' }}</span>
        </div>
      </div>
    </aside>

    <!-- 右侧内容区 -->
    <div class="profile-main">
      <header class="profile-head">
        <h1>{{ activeTab === 'usage' ? 'Token 消耗' : '账号信息' }}</h1>
      </header>

      <div class="profile-body">
        <!-- 概览：账号信息 -->
        <template v-if="activeTab === 'overview'">
          <section class="card">
            <div class="card-head">
              <h2>账号信息</h2>
            </div>
            <div class="account">
              <div class="avatar">{{ avatarText }}</div>
              <div class="account-text">
                <div class="account-name">{{ displayName }}</div>
                <div class="account-meta">
                  <span v-if="username" class="account-username">@{{ username }}</span>
                  <span class="badge" :class="isAdmin ? 'badge-accent' : 'badge-muted'">{{
                    roleText
                  }}</span>
                </div>
              </div>
            </div>
          </section>
        </template>

        <!-- 用量：Token 消耗 -->
        <section v-else class="card">
          <div class="card-head">
            <h2>Token 消耗</h2>
            <span class="card-note">最近 14 天</span>
          </div>

          <p v-if="loading" class="hint">正在加载用量数据…</p>

          <!--
          加载失败时保留一块可读的说明，而不是整页空白：
          用户仍能看到账号信息、退出登录，不必因为一个统计接口挂掉就卡在这一页。
        -->
          <div v-else-if="loadError" class="load-error">
            <span>{{ loadError }}</span>
            <button class="retry" @click="loadUsage">重试</button>
          </div>

          <template v-else>
            <!-- 汇总卡片 -->
            <div class="stats">
              <div class="stat">
                <div class="stat-value">{{ compact(summary.totalTokens) }}</div>
                <div class="stat-label">总消耗</div>
              </div>
              <div class="stat">
                <div class="stat-value">{{ fmt(summary.totalCalls) }}</div>
                <div class="stat-label">调用次数</div>
              </div>
              <div class="stat">
                <div class="stat-value">{{ cacheRate }}</div>
                <div class="stat-label">缓存命中率</div>
              </div>
              <div class="stat">
                <div class="stat-value">{{ duration(summary.totalDurationMs) }}</div>
                <div class="stat-label">累计耗时</div>
              </div>
            </div>

            <div class="split">
              <div class="detail-row">
                <span class="detail-key">输入</span>
                <span class="detail-val">{{ fmt(summary.totalPromptTokens) }}</span>
              </div>
              <div class="detail-row">
                <span class="detail-key">输出</span>
                <span class="detail-val">{{ fmt(summary.totalCompletionTokens) }}</span>
              </div>
              <div class="detail-row">
                <span class="detail-key">缓存命中</span>
                <span class="detail-val">{{ fmt(summary.totalCacheHitTokens) }}</span>
              </div>
            </div>

            <!-- 趋势 -->
            <div class="sub-head">近期趋势</div>
            <div v-if="trend.length" class="chart">
              <div
                v-for="item in trend"
                :key="item.day"
                class="bar-col"
                :title="`${item.day}：${fmt(item.totalTokens)} tokens`"
              >
                <div class="bar" :style="{ height: barHeight(item) }"></div>
                <div class="bar-day">{{ shortDay(item.day) }}</div>
              </div>
            </div>
            <p v-else class="hint">最近 14 天没有消耗记录。</p>

            <!-- 按模型 -->
            <div class="sub-head">按模型</div>
            <div v-if="byModel.length" class="model-list">
              <div v-for="item in byModel" :key="item.model" class="model-row">
                <div class="model-top">
                  <span class="model-name" :title="item.model">{{ shortModel(item.model) }}</span>
                  <span class="model-value">{{ compact(item.totalTokens) }}</span>
                </div>
                <div class="model-track">
                  <div class="model-fill" :style="{ width: modelWidth(item) }"></div>
                </div>
              </div>
            </div>
            <p v-else class="hint">还没有按模型的消耗记录。</p>

            <!-- 按会话 -->
            <div class="sub-head">消耗最多的会话</div>
            <div v-if="bySession.length" class="session-list">
              <div v-for="item in bySession" :key="item.sessionUuid" class="session-row">
                <span class="session-uuid" :title="item.sessionUuid">{{
                  item.sessionUuid ? item.sessionUuid.slice(0, 8) : '（未记录）'
                }}</span>
                <span class="session-calls">{{ fmt(item.calls) }} 次</span>
                <span class="session-value">{{ fmt(item.totalTokens) }}</span>
              </div>
            </div>
            <p v-else class="hint">还没有会话级的消耗记录。</p>
          </template>
        </section>
      </div>
    </div>
  </div>

    <!-- 修改口令弹层 -->
    <Teleport to="body">
      <div v-if="pwdOpen" class="pwd-mask" @click.self="closePasswordDialog">
        <div class="pwd-dialog" role="dialog" aria-modal="true">
          <div class="pwd-head">
            <h2>修改口令</h2>
            <button v-if="!pwdDone" class="pwd-close" title="关闭" @click="closePasswordDialog">
              <AppIcon name="x" :size="14" />
            </button>
          </div>

          <!-- 成功态：令牌已失效，必须重新登录 -->
          <template v-if="pwdDone">
            <p class="pwd-tip success">口令已修改，请使用新口令重新登录…</p>
            <div class="pwd-actions">
              <button class="pwd-btn primary" @click="emit('logout')">立即重新登录</button>
            </div>
          </template>

          <template v-else>
            <p class="pwd-tip">首次登录后请立即修改默认口令（admin123）。</p>

            <label class="pwd-field">
              <span>当前口令</span>
              <input
                v-model="pwdOld"
                type="password"
                autocomplete="current-password"
                :disabled="pwdBusy"
                @keyup.enter="submitPassword"
              />
            </label>
            <label class="pwd-field">
              <span>新口令</span>
              <input
                v-model="pwdNew"
                type="password"
                autocomplete="new-password"
                placeholder="至少 6 位"
                :disabled="pwdBusy"
                @keyup.enter="submitPassword"
              />
            </label>
            <label class="pwd-field">
              <span>确认新口令</span>
              <input
                v-model="pwdConfirm"
                type="password"
                autocomplete="new-password"
                :disabled="pwdBusy"
                @keyup.enter="submitPassword"
              />
            </label>

            <p v-if="pwdError" class="pwd-error">{{ pwdError }}</p>
            <p class="pwd-note">修改成功后当前登录状态会失效，需要用新口令重新登录。</p>

            <div class="pwd-actions">
              <button class="pwd-btn" :disabled="pwdBusy" @click="closePasswordDialog">取消</button>
              <button class="pwd-btn primary" :disabled="pwdBusy" @click="submitPassword">
                {{ pwdBusy ? '提交中…' : '确认修改' }}
              </button>
            </div>
          </template>
        </div>
      </div>
    </Teleport>

</template>

<style scoped>
/* 外层：左右分栏，骨架与对话页的 .app 一致（侧栏 + 主区域） */
.profile-shell {
  flex: 1;
  min-width: 0;
  display: flex;
  height: 100%;
  overflow: hidden;
}

/* ---------- 左侧菜单 ---------- */
.profile-sidebar {
  width: 264px;
  flex-shrink: 0;
  height: 100%;
  background: var(--dsw-bg-sidebar);
  border-right: 1px solid var(--dsw-border);
  display: flex;
  flex-direction: column;
}

.sidebar-header {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  padding: 14px 14px 10px;
}

.sidebar-title {
  flex-shrink: 0;
  padding: 0 18px 10px;
  font-size: 12px;
  font-weight: 600;
  color: var(--dsw-text-3);
  letter-spacing: 0.04em;
}

.sidebar-nav {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 4px 10px;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 9px;
  width: 100%;
  min-height: 34px;
  padding: 0 10px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-2);
  font-size: 13px;
  text-align: left;
  transition:
    background 0.13s,
    color 0.13s;
}

.nav-item:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.nav-item.active {
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
  font-weight: 600;
}

.sidebar-footer {
  flex-shrink: 0;
  padding: 10px;
  border-top: 1px solid var(--dsw-border);
}

.user-box {
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 6px 8px 8px;
}

.user-avatar {
  flex-shrink: 0;
  width: 28px;
  height: 28px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
  font-size: 13px;
  font-weight: 600;
}

.user-text {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.user-name {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.user-role {
  font-size: 11px;
  color: var(--dsw-text-3);
}

.menu-item {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  min-height: 32px;
  padding: 0 10px;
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

.menu-item.danger:hover {
  background: var(--dsw-red-soft);
  color: var(--dsw-red);
}

.status-row {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 8px 2px;
  font-size: 11px;
  color: var(--dsw-text-3);
}

.status-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--dsw-green, #3fb950);
}

.status-dot.off {
  background: var(--dsw-text-3);
}

/* ---------- 右侧内容区 ---------- */
.profile-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  background: var(--dsw-bg-base);
  overflow: hidden;
}

.profile-head {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 14px 20px;
  border-bottom: 1px solid var(--dsw-border);
}

.profile-head h1 {
  font-size: 15px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.back-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 5px 10px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-2);
  font-size: 13px;
  transition:
    background 0.13s,
    color 0.13s;
}

.back-btn:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.profile-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 20px;
  display: flex;
  flex-direction: column;
  gap: 16px;
  /* 内容区限宽：统计区太宽反而不好读 */
  width: 100%;
  margin: 0 auto;
}

.card {
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-lg);
  padding: 16px 18px;
}

.card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 14px;
}

.card-head h2 {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.card-note {
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

/* ---------- 账号信息 ---------- */
.account {
  display: flex;
  align-items: center;
  gap: 14px;
}

.avatar {
  flex-shrink: 0;
  width: 46px;
  height: 46px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
  font-size: 19px;
  font-weight: 600;
}

.account-text {
  min-width: 0;
}

.account-name {
  font-size: 14.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.account-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 5px;
  font-size: 12.5px;
  color: var(--dsw-text-3);
}

.account-username {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.badge {
  padding: 1px 8px;
  border-radius: var(--dsw-radius-pill);
  font-size: 11px;
  line-height: 17px;
}

.badge-accent {
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
}

.badge-muted {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-3);
}

/* ---------- 用量汇总 ---------- */
.hint {
  font-size: 12.5px;
  line-height: 1.7;
  color: var(--dsw-text-3);
}

.load-error {
  display: flex;
  align-items: center;
  gap: 12px;
  font-size: 12.5px;
  color: var(--dsw-red);
}

.retry {
  padding: 3px 10px;
  border-radius: var(--dsw-radius-sm);
  border: 1px solid var(--dsw-border);
  color: var(--dsw-text-2);
  font-size: 12px;
}

.retry:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.stats {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px;
}

.stat {
  padding: 10px 12px;
  border-radius: var(--dsw-radius-sm);
  background: var(--dsw-bg-base);
  border: 1px solid var(--dsw-border);
}

.stat-value {
  font-size: 16px;
  font-weight: 600;
  color: var(--dsw-text-1);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.stat-label {
  margin-top: 3px;
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

.split {
  margin-top: 12px;
  display: flex;
  flex-wrap: wrap;
  gap: 6px 22px;
}

.detail-row {
  display: flex;
  align-items: baseline;
  gap: 7px;
  font-size: 12.5px;
}

.detail-key {
  color: var(--dsw-text-3);
}

.detail-val {
  color: var(--dsw-text-1);
  font-variant-numeric: tabular-nums;
}

/* ---------- 趋势图 ---------- */
.sub-head {
  margin: 18px 0 10px;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--dsw-text-2);
}

.chart {
  display: flex;
  align-items: flex-end;
  gap: 5px;
  height: 96px;
  padding-bottom: 18px;
}

.bar-col {
  flex: 1;
  min-width: 0;
  height: 100%;
  display: flex;
  flex-direction: column;
  justify-content: flex-end;
  align-items: center;
  position: relative;
}

.bar {
  width: 100%;
  max-width: 26px;
  border-radius: 3px 3px 0 0;
  background: var(--dsw-accent-soft);
  /* 顶部描一条实色，柱子浅色时也能看清边界 */
  border-top: 2px solid var(--dsw-accent-hover);
  transition: height 0.2s ease;
}

.bar-day {
  position: absolute;
  bottom: 0;
  font-size: 10px;
  color: var(--dsw-text-3);
  white-space: nowrap;
}

/* ---------- 按模型 ---------- */
.model-list {
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.model-top {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 4px;
  font-size: 12.5px;
}

.model-name {
  color: var(--dsw-text-2);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.model-value {
  flex-shrink: 0;
  color: var(--dsw-text-1);
  font-variant-numeric: tabular-nums;
}

.model-track {
  height: 6px;
  border-radius: 3px;
  background: var(--dsw-bg-hover);
  overflow: hidden;
}

.model-fill {
  height: 100%;
  border-radius: 3px;
  background: var(--dsw-accent-hover);
}

/* ---------- 按会话 ---------- */
.session-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.session-row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 6px 8px;
  border-radius: var(--dsw-radius-sm);
  font-size: 12.5px;
}

.session-row:hover {
  background: var(--dsw-bg-hover);
}

.session-uuid {
  flex: 1;
  min-width: 0;
  color: var(--dsw-text-2);
  font-family: var(--dsw-font-mono, monospace);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.session-calls {
  flex-shrink: 0;
  color: var(--dsw-text-3);
}

.session-value {
  flex-shrink: 0;
  min-width: 68px;
  text-align: right;
  color: var(--dsw-text-1);
  font-variant-numeric: tabular-nums;
}

/* ---------- 操作 ---------- */
.actions {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.action {
  display: flex;
  align-items: center;
  gap: 9px;
  width: 100%;
  min-height: 38px;
  padding: 0 10px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-2);
  font-size: 13px;
  text-align: left;
  transition:
    background 0.13s,
    color 0.13s;
}

.action:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.action.danger:hover {
  background: var(--dsw-red-soft);
  color: var(--dsw-red);
}

.action-arrow {
  margin-left: auto;
  opacity: 0.6;
}

/* 窄屏：四列汇总挤不下，改成两列 */
@media (max-width: 560px) {
  .stats {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

/* ---------------- 修改口令弹层 ---------------- */
.pwd-mask {
  position: fixed;
  inset: 0;
  z-index: 2000;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(15, 20, 30, 0.45);
  padding: 16px;
}

.pwd-dialog {
  width: 100%;
  max-width: 380px;
  background: var(--surface, #fff);
  border-radius: 12px;
  padding: 18px 20px 16px;
  box-shadow: 0 18px 48px rgba(15, 20, 30, 0.28);
}

.pwd-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 10px;
}

.pwd-head h2 {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
}

.pwd-close {
  border: none;
  background: transparent;
  cursor: pointer;
  padding: 4px;
  border-radius: 6px;
  color: var(--text-muted, #667);
}

.pwd-close:hover {
  background: rgba(0, 0, 0, 0.06);
}

.pwd-tip {
  margin: 0 0 12px;
  font-size: 12px;
  color: var(--text-muted, #667);
  line-height: 1.6;
}

.pwd-tip.success {
  color: #1a7f37;
  font-size: 13px;
}

.pwd-field {
  display: block;
  margin-bottom: 10px;
}

.pwd-field span {
  display: block;
  font-size: 12px;
  color: var(--text-muted, #667);
  margin-bottom: 4px;
}

.pwd-field input {
  width: 100%;
  box-sizing: border-box;
  padding: 7px 9px;
  font: inherit;
  font-size: 13px;
  border: 1px solid var(--border, #d7dae0);
  border-radius: 6px;
  background: var(--input-bg, #fff);
}

.pwd-field input:focus {
  outline: none;
  border-color: var(--accent, #4f6ef7);
}

.pwd-error {
  margin: 4px 0 8px;
  font-size: 12px;
  color: #c0392b;
}

.pwd-note {
  margin: 0 0 12px;
  font-size: 11px;
  color: var(--text-muted, #889);
  line-height: 1.5;
}

.pwd-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.pwd-btn {
  padding: 7px 16px;
  font: inherit;
  font-size: 13px;
  border-radius: 6px;
  border: 1px solid var(--border, #d7dae0);
  background: #fff;
  cursor: pointer;
}

.pwd-btn.primary {
  background: var(--accent, #4f6ef7);
  border-color: var(--accent, #4f6ef7);
  color: #fff;
}

.pwd-btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}
</style>
