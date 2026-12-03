<script setup>
// 个人中心
//
// 目前只放「账号信息」与「退出登录」两块，刻意保持精简：
// 后续要在这里加 token 消耗统计与相关功能，先把页面的骨架、
// 数据来源（currentUser）和布局定下来，避免之后推倒重写。
//
// 为什么做成整页而不是弹窗：这个页面后面会长出图表、明细列表，
// 弹窗装不下，也不方便深链接到某一屏。
import { computed } from 'vue'
import AppIcon from './AppIcon.vue'

const props = defineProps({
  // 当前登录用户（来自 /auth/me）。可能为 null——首次进入时还在加载。
  user: { type: Object, default: null },
  // 是否管理员：决定是否显示「管理后台」入口
  isAdmin: { type: Boolean, default: false },
})

const emit = defineEmits([
  // 关闭个人中心，回到对话界面
  'close',
  'logout',
  'open-admin',
])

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

      <!--
        Token 消耗占位。
        这里之后要放：本次/累计 token 用量、按模型或按天的趋势、明细列表。
        现在留一个明确的「待建设」说明，而不是假装功能已经存在。
      -->
      <section class="card">
        <div class="card-head">
          <h2>Token 消耗</h2>
          <span class="card-note">即将上线</span>
        </div>
        <p class="placeholder">
          这里将展示你的 token 用量统计（累计消耗、按模型分布、近期趋势）。
          目前还没有接上，先占个位置。
        </p>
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
  /* 内容区限宽：令牌统计将来会放图表，太宽反而不好读 */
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

/* ---------- 占位说明 ---------- */
.placeholder {
  font-size: 13px;
  line-height: 1.75;
  color: var(--dsw-text-3);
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
</style>
