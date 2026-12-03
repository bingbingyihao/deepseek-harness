<script setup>
// 个人中心（整页）
//
// 布局：这里不再与侧栏并排——打开时整页只显示本组件（见 App.vue 的 v-else-if），
// 返回即回到原来的会话。
//
// 数据：账号信息来自登录态（user prop），用量数据由本组件自行请求
// /api/v1/me/token-usage。刻意不在 App.vue 里请求后传下来：
// 个人中心是唯一消费者，把它自己的数据请求留在自己内部，
// 避免 App.vue 那个已经很大的组件再多一份「只在某页用得上」的状态。
import { computed, onMounted, ref } from 'vue'
import AppIcon from './AppIcon.vue'
import { api } from '../api'

const props = defineProps({
  // 当前登录用户（来自 /auth/me）。可能为 null——首次进入时还在加载。
  user: { type: Object, default: null },
  // 是否管理员：决定是否显示「管理后台」入口
  isAdmin: { type: Boolean, default: false },
})

const emit = defineEmits(['close', 'logout', 'open-admin'])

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

onMounted(loadUsage)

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
  <div class="profile-page">
    <header class="profile-head">
      <button class="back-btn" title="返回对话" @click="emit('close')">
        <AppIcon name="arrow-left" :size="18" />
        <span>返回</span>
      </button>
      <h1>个人中心</h1>
    </header>

    <div class="profile-body">
      <!-- 账号信息 -->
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

      <!-- Token 消耗 -->
      <section class="card">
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

      <!-- 操作 -->
      <section class="card">
        <div class="card-head">
          <h2>操作</h2>
        </div>
        <div class="actions">
          <button v-if="isAdmin" class="action" @click="emit('open-admin')">
            <AppIcon name="shield" :size="16" />
            <span>打开管理后台</span>
            <AppIcon name="arrowRight" :size="14" class="action-arrow" />
          </button>
          <button class="action danger" @click="emit('logout')">
            <AppIcon name="logout" :size="16" />
            <span>退出登录</span>
          </button>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.profile-page {
  height: 100%;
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
  max-width: 760px;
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
</style>
