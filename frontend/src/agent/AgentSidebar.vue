<script setup>
// Agent 对话页的左侧栏（从管理模式的 Sidebar.vue 裁剪而来）。
//
// 保留：Agent 切换、会话列表、新建对话、删除会话、主题切换、退出登录。
// 删除：工作区/文件夹树、项目群、回收站、设置、文件编辑器、后台入口、搜索框。
//
// 为什么删这些而不是隐藏：本页面面向「被授权使用某个受限 Agent 的人」，
// 他要做的事只有「选一个 Agent、开一个对话、接着聊」。多一个入口就多一处
// 需要理解的概念，也多一条可能绕过 Agent 边界的路径（Agent 会话的权限上限
// 是服务端按配置定的，界面不该给出任何绕过它的操作）。
import { computed } from 'vue'
import AppIcon from '../components/AppIcon.vue'

const props = defineProps({
  agents: { type: Array, default: () => [] },
  activeAgentId: { type: Number, default: null },
  sessions: { type: Array, default: () => [] },
  activeSessionId: { type: Number, default: null },
  user: { type: Object, default: null },
  theme: { type: String, default: 'dark' },
  // 已登录用户是否管理员：只用来决定要不要显示「管理后台」这一个跳转入口，
  // 不在这里给任何操作开后门（管理能力全在 /admin 那边）
  isAdmin: { type: Boolean, default: false },
  // 移动端抽屉开合由父组件持有，保证与遮罩互斥
  open: { type: Boolean, default: false },
})

defineEmits([
  'select-agent',
  'select-session',
  'new-session',
  'delete-session',
  'toggle-theme',
  'close-nav',
  'logout',
])

const displayName = computed(() => props.user?.displayName || props.user?.username || '未登录')

/** 会话标题：后端首条消息会自动命名，未命名时给个可读的占位。 */
function sessionTitle(s) {
  const t = String(s?.title || '').trim()
  return t || '新对话'
}

/**
 * 相对时间（越近的越值得看，直接按分钟/小时粗粒度显示）。
 *
 * <p>后端 date-format 是 "yyyy-MM-dd HH:mm:ss"，Safari 解析不了带空格的形式，
 * 因此统一把空格换成 T 再交给 Date（这是本项目既有的坑）。
 */
function relativeTime(s) {
  const raw = s?.updatedAt
  if (!raw) return ''
  const d = new Date(String(raw).replace(' ', 'T'))
  if (Number.isNaN(d.getTime())) return ''
  const mins = Math.floor((Date.now() - d.getTime()) / 60000)
  if (mins < 1) return '刚刚'
  if (mins < 60) return `${mins} 分钟前`
  const hours = Math.floor(mins / 60)
  if (hours < 24) return `${hours} 小时前`
  return `${Math.floor(hours / 24)} 天前`
}
</script>

<template>
  <aside class="agent-sidebar" :class="{ 'is-open': open }">
    <div class="agent-sidebar-head">
      <span class="agent-brand">Agent</span>
      <button class="agent-icon-btn" title="收起菜单" @click="$emit('close-nav')">
        <AppIcon name="chevron-left" :size="18" />
      </button>
    </div>

    <!-- Agent 切换：被授权的通常只有一两个，用列表而不是下拉，省一次点击 -->
    <div class="agent-section">
      <p class="agent-section-title">可用的 Agent</p>
      <p v-if="!agents.length" class="agent-section-empty">暂无可用 Agent</p>
      <button
        v-for="a in agents"
        :key="a.id"
        class="agent-item"
        :class="{ active: a.id === activeAgentId }"
        @click="$emit('select-agent', a.id)"
      >
        <span class="agent-item-avatar">{{ a.avatar || '🤖' }}</span>
        <span class="agent-item-text">
          <strong>{{ a.name }}</strong>
          <small v-if="a.description">{{ a.description }}</small>
        </span>
      </button>
    </div>

    <div class="agent-section agent-sessions">
      <div class="agent-section-head">
        <p class="agent-section-title">对话</p>
        <button
          class="agent-icon-btn small"
          title="新建对话"
          :disabled="!activeAgentId"
          @click="$emit('new-session')"
        >
          <AppIcon name="plus" :size="16" />
        </button>
      </div>
      <p v-if="!sessions.length" class="agent-section-empty">还没有对话</p>
      <div
        v-for="s in sessions"
        :key="s.id"
        class="agent-session"
        :class="{ active: s.id === activeSessionId }"
      >
        <button class="agent-session-main" @click="$emit('select-session', s.id)">
          <span class="agent-session-title">{{ sessionTitle(s) }}</span>
          <span class="agent-session-time">{{ relativeTime(s) }}</span>
        </button>
        <button
          class="agent-icon-btn small danger"
          title="删除这条对话"
          @click.stop="$emit('delete-session', s.id)"
        >
          <AppIcon name="trash" :size="14" />
        </button>
      </div>
    </div>

    <div class="agent-sidebar-foot">
      <div class="agent-user">
        <span class="agent-user-avatar">{{ (displayName || '?').slice(0, 1) }}</span>
        <span class="agent-user-name">{{ displayName }}</span>
      </div>
      <button
        class="agent-icon-btn"
        :title="theme === 'light' ? '切换到深色' : '切换到浅色'"
        @click="$emit('toggle-theme')"
      >
        <AppIcon :name="theme === 'dark' ? 'moon' : 'sun'" :size="16" />
      </button>
      <!-- 后台入口只对管理员显示：普通用户点进去只会看到 403 -->
      <a v-if="isAdmin" class="agent-icon-btn" href="/admin/" title="管理后台">
        <AppIcon name="settings" :size="16" />
      </a>
      <button class="agent-icon-btn" title="退出登录" @click="$emit('logout')">
        <AppIcon name="logout" :size="16" />
      </button>
    </div>
  </aside>
</template>

<style scoped>
/* 布局与配色全部沿用 styles/theme.css 的 CSS 变量，保证与老页面是同一个产品观感 */
.agent-sidebar {
  width: 260px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  background: var(--panel, #1b1e24);
  border-right: 1px solid var(--border, #2a2e35);
  overflow: hidden;
}

.agent-sidebar-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 14px;
  border-bottom: 1px solid var(--border, #2a2e35);
  flex-shrink: 0;
}

.agent-brand {
  font-weight: 600;
  font-size: 14px;
  letter-spacing: 0.3px;
}

.agent-section {
  padding: 10px 10px 4px;
  flex-shrink: 0;
}

.agent-sessions {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding-bottom: 10px;
}

.agent-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 4px;
}

.agent-section-title {
  margin: 0 0 6px;
  font-size: 11px;
  text-transform: uppercase;
  letter-spacing: 0.6px;
  color: var(--text-muted, #9aa4b2);
}

.agent-section-empty {
  margin: 4px;
  font-size: 12px;
  color: var(--text-muted, #9aa4b2);
}

/* Agent 卡片 */
.agent-item {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 7px 8px;
  margin-bottom: 2px;
  background: transparent;
  border: 1px solid transparent;
  border-radius: 8px;
  color: inherit;
  text-align: left;
  cursor: pointer;
}

.agent-item:hover {
  background: var(--hover, rgba(255, 255, 255, 0.05));
}

.agent-item.active {
  background: var(--active, rgba(99, 102, 241, 0.16));
  border-color: var(--accent, #6366f1);
}

.agent-item-avatar {
  font-size: 17px;
  line-height: 1;
  flex-shrink: 0;
}

.agent-item-text {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.agent-item-text strong {
  font-size: 13px;
  font-weight: 500;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.agent-item-text small {
  font-size: 11px;
  color: var(--text-muted, #9aa4b2);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 会话条目 */
.agent-session {
  display: flex;
  align-items: center;
  border-radius: 8px;
}

.agent-session:hover {
  background: var(--hover, rgba(255, 255, 255, 0.05));
}

.agent-session.active {
  background: var(--active, rgba(99, 102, 241, 0.16));
}

.agent-session-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 7px 8px;
  background: transparent;
  border: 0;
  color: inherit;
  text-align: left;
  cursor: pointer;
}

.agent-session-title {
  font-size: 12.5px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.agent-session-time {
  font-size: 10.5px;
  color: var(--text-muted, #9aa4b2);
}

/* 底部用户区 */
.agent-sidebar-foot {
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 10px 12px;
  border-top: 1px solid var(--border, #2a2e35);
  flex-shrink: 0;
}

.agent-user {
  display: flex;
  align-items: center;
  gap: 6px;
  flex: 1;
  min-width: 0;
}

.agent-user-avatar {
  width: 22px;
  height: 22px;
  border-radius: 50%;
  background: var(--accent, #6366f1);
  color: #fff;
  font-size: 11px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.agent-user-name {
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 通用小图标按钮 */
.agent-icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  flex-shrink: 0;
  background: transparent;
  border: 0;
  border-radius: 7px;
  color: var(--text-muted, #9aa4b2);
  cursor: pointer;
  text-decoration: none;
}

.agent-icon-btn:hover {
  background: var(--hover, rgba(255, 255, 255, 0.07));
  color: var(--text, #e6e6e6);
}

.agent-icon-btn.small {
  width: 22px;
  height: 22px;
}

.agent-icon-btn.danger:hover {
  color: var(--danger, #e5534b);
}

/* 窄屏：侧栏变成抽屉（与老页面同一套交互习惯） */
@media (max-width: 768px) {
  .agent-sidebar {
    position: fixed;
    top: 0;
    bottom: 0;
    left: 0;
    z-index: 40;
    transform: translateX(-100%);
    transition: transform 0.2s ease;
  }

  .agent-sidebar.is-open {
    transform: translateX(0);
  }
}
</style>
