<script setup>
// Agent 对话页的左侧栏（刻意简化：没有工作区、没有项目群、没有设置、没有后台入口）。
//
// 为什么把这些都去掉：本页面面向「被授权使用某个受限 Agent 的人」，
// 他们要做的事只有「选一个 Agent、开一个对话、接着聊」。
// 多一个入口就多一处需要理解的概念，也多一个可能绕过 Agent 边界的路径。
import { computed } from 'vue'
import AppIcon from '../components/AppIcon.vue'

const props = defineProps({
  agents: { type: Array, default: () => [] },
  activeAgentId: { type: Number, default: null },
  sessions: { type: Array, default: () => [] },
  activeSessionId: { type: Number, default: null },
  user: { type: Object, default: null },
  theme: { type: String, default: 'dark' },
  // 是否管理员：只用来决定「要不要显示后台入口」。
  // 注意这里<b>不</b>给任何操作开后门——管理能力全在 /admin 那边。
  isAdmin: { type: Boolean, default: false },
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

defineExpose({})

const displayName = computed(() => props.user?.displayName || props.user?.username || '未登录')

/** 会话标题：后端首条消息会自动命名，未命名时给个可读的占位。 */
function sessionTitle(s) {
  const t = String(s?.title || '').trim()
  return t || '新对话'
}

/** 相对时间（越近的越值得看，直接按分钟/小时粗粒度显示）。 */
function relativeTime(s) {
  const raw = s?.updatedAt
  if (!raw) return ''
  // 后端 date-format 是 "yyyy-MM-dd HH:mm:ss"，Safari 解析不了带空格的形式，
  // 因此统一把空格换成 T 再交给 Date（这是本项目既有的坑，见 AgentApp 同款处理）。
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
  <aside class="agent-sidebar">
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
        <button class="agent-icon-btn small" title="新建对话" @click="$emit('new-session')">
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
      <button
        class="agent-icon-btn"
        :title="theme === 'light' ? '切换到深色' : '切换到浅色'"
        @click="$emit('toggle-theme')"
      >
        <AppIcon :name="theme === 'light' ? 'moon' : 'sun'" :size="18" />
      </button>
      <a v-if="isAdmin" class="agent-foot-link" href="/admin/" target="_blank" rel="noopener"
        >管理后台</a
      >
      <span class="agent-foot-user" :title="displayName">{{ displayName }}</span>
      <button class="agent-foot-logout" @click="$emit('logout')">退出</button>
    </div>

    <!-- 窄屏时点任意项都应自动收起侧栏：由父组件在 select 处理里统一 close -->
  </aside>
</template>

<style scoped>
.agent-sidebar {
  display: flex;
  flex-direction: column;
  width: 260px;
  flex: 0 0 260px;
  height: 100%;
  background: var(--panel, #1b1e24);
  border-right: 1px solid var(--border, #2a2f38);
  overflow: hidden;
}

.agent-sidebar-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 12px 8px;
}

.agent-brand {
  font-weight: 600;
  font-size: 15px;
  color: var(--text, #e6e8ec);
  letter-spacing: 0.3px;
}

.agent-section {
  padding: 6px 8px;
  min-height: 0;
}

.agent-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 4px;
}

.agent-section-title {
  margin: 4px 4px 6px;
  font-size: 12px;
  color: var(--text-muted, #8a919e);
  text-transform: uppercase;
  letter-spacing: 0.4px;
}

.agent-section-empty {
  margin: 4px 6px 8px;
  font-size: 12px;
  color: var(--text-muted, #8a919e);
}

/* 会话列表是可伸缩区域：Agent 列表固定在上方，会话多了只让这里滚动 */
.agent-sessions {
  flex: 1 1 auto;
  overflow-y: auto;
}

.agent-item {
  display: flex;
  gap: 8px;
  align-items: center;
  width: 100%;
  padding: 8px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  color: inherit;
  text-align: left;
  cursor: pointer;
}

.agent-item:hover {
  background: var(--hover, #242832);
}

.agent-item.active {
  background: var(--active, #2c3340);
  border-color: var(--border-strong, #3a4250);
}

.agent-item-avatar {
  font-size: 18px;
  line-height: 1;
}

.agent-item-text {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.agent-item-text strong {
  font-size: 13px;
  color: var(--text, #e6e8ec);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.agent-item-text small {
  font-size: 11px;
  color: var(--text-muted, #8a919e);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.agent-session {
  display: flex;
  align-items: center;
  gap: 4px;
  border-radius: 8px;
}

.agent-session:hover {
  background: var(--hover, #242832);
}

.agent-session.active {
  background: var(--active, #2c3340);
}

.agent-session-main {
  flex: 1 1 auto;
  min-width: 0;
  display: flex;
  flex-direction: column;
  padding: 7px 8px;
  background: transparent;
  border: 0;
  color: inherit;
  text-align: left;
  cursor: pointer;
}

.agent-session-title {
  font-size: 13px;
  color: var(--text, #e6e8ec);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.agent-session-time {
  font-size: 11px;
  color: var(--text-muted, #8a919e);
}

.agent-sidebar-foot {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 12px;
  border-top: 1px solid var(--border, #2a2f38);
  font-size: 12px;
  color: var(--text-muted, #8a919e);
}

.agent-foot-user {
  flex: 1 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.agent-foot-link {
  color: var(--accent, #6ea8fe);
  text-decoration: none;
}

.agent-foot-logout {
  padding: 3px 8px;
  border: 1px solid var(--border, #2a2f38);
  border-radius: 6px;
  background: transparent;
  color: inherit;
  font-size: 12px;
  cursor: pointer;
}

.agent-foot-logout:hover {
  background: var(--hover, #242832);
}

.agent-icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  color: var(--text-muted, #8a919e);
  cursor: pointer;
}

.agent-icon-btn:hover {
  background: var(--hover, #242832);
  color: var(--text, #e6e8ec);
}

.agent-icon-btn.small {
  width: 24px;
  height: 24px;
}

.agent-icon-btn.danger:hover {
  color: #ff6b6b;
}

/* 窄屏：侧栏变成抽屉，由父组件的 .nav-open 控制显隐 */
@media (max-width: 720px) {
  .agent-sidebar {
    position: fixed;
    z-index: 30;
    left: 0;
    top: 0;
    bottom: 0;
    width: 82vw;
    max-width: 300px;
    transform: translateX(-100%);
    transition: transform 0.2s ease;
  }

  :global(.nav-open) .agent-sidebar {
    transform: translateX(0);
  }
}
</style>
