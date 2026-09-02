<script>
export default {
  name: 'ChatSidebar',
}
</script>

<script setup>
import { ref, computed, onMounted } from 'vue'
import AppIcon from './AppIcon.vue'
import { api } from '../api/index.js'

const props = defineProps({
  activeSessionId: { type: [String, Number], default: null },
  // 会话列表由父组件（App）统一管理并在刷新后下发，避免两侧数据不同步
  sessions: { type: Array, default: () => [] },
})
const emit = defineEmits(['select', 'new-session'])

const workspaces = ref([])
const activeWorkspace = ref(null)
const workspaceCollapsed = ref(false)
const sessionCollapsed = ref(false)
const keyword = ref('')

const filteredSessions = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  if (!kw) return props.sessions
  return props.sessions.filter((s) => s.title.toLowerCase().includes(kw))
})

async function load() {
  const wsRes = await api.getWorkspaces()
  workspaces.value = wsRes.items
  activeWorkspace.value = wsRes.items.find((w) => w.active)?.id ?? null
}

onMounted(load)
</script>

<template>
  <aside class="sidebar">
    <!-- 顶部：Logo + 新建会话 -->
    <div class="sidebar-header">
      <div class="brand">
        <span class="brand-logo"><AppIcon name="whale" :size="18" /></span>
        <span class="brand-name">DeepSeek Harness</span>
      </div>
      <button class="icon-btn new-session" title="新建会话" @click="emit('new-session')">
        <AppIcon name="plus" :size="18" />
      </button>
    </div>

    <!-- 搜索 -->
    <div class="sidebar-search">
      <AppIcon name="search" :size="14" />
      <input v-model="keyword" type="text" placeholder="搜索会话…" />
    </div>

    <!-- 导航 -->
    <nav class="sidebar-nav">
      <!-- 工作区 -->
      <div class="nav-group">
        <button class="nav-group-title" @click="workspaceCollapsed = !workspaceCollapsed">
          <AppIcon :name="workspaceCollapsed ? 'chevron-right' : 'chevron-down'" :size="14" />
          <span>工作区</span>
          <span class="nav-group-count">{{ workspaces.length }}</span>
        </button>
        <div v-show="!workspaceCollapsed" class="nav-items">
          <button
            v-for="ws in workspaces"
            :key="ws.id"
            class="nav-item"
            :class="{ active: ws.id === activeWorkspace }"
            @click="activeWorkspace = ws.id"
          >
            <span
              class="ws-dot"
              :style="{ background: ws.active ? 'var(--dsw-accent)' : 'var(--dsw-text-3)' }"
            ></span>
            <span class="nav-item-label">{{ ws.name }}</span>
            <AppIcon name="more-horizontal" :size="14" class="nav-item-more" />
          </button>
        </div>
      </div>

      <!-- 会话 -->
      <div class="nav-group">
        <button class="nav-group-title" @click="sessionCollapsed = !sessionCollapsed">
          <AppIcon :name="sessionCollapsed ? 'chevron-right' : 'chevron-down'" :size="14" />
          <span>会话</span>
          <span class="nav-group-count">{{ sessions.length }}</span>
        </button>
        <div v-show="!sessionCollapsed" class="nav-items">
          <button
            v-for="s in filteredSessions"
            :key="s.id"
            class="nav-item"
            :class="{ active: s.id === activeSessionId }"
            @click="emit('select', s.id)"
          >
            <AppIcon name="message" :size="15" class="nav-item-icon" />
            <span class="nav-item-label">{{ s.title || '新会话' }}</span>
            <span class="nav-item-time">{{ s.time }}</span>
          </button>
        </div>
      </div>
    </nav>

    <!-- 底部：连接状态 -->
    <div class="sidebar-footer">
      <span class="status-dot"></span>
      <span class="status-text">localhost · 已连接</span>
    </div>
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

/* 导航 */
.sidebar-nav {
  flex: 1;
  overflow-y: auto;
  padding: 0 8px;
}

.nav-group {
  margin-bottom: 6px;
}

.nav-group-title {
  display: flex;
  align-items: center;
  gap: 5px;
  width: 100%;
  padding: 7px 8px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  font-size: 12px;
  font-weight: 500;
  letter-spacing: 0.5px;
  text-transform: uppercase;
  transition: color 0.15s;
}

.nav-group-title:hover {
  color: var(--dsw-text-1);
}

.nav-group-count {
  margin-left: auto;
  font-size: 11px;
  color: var(--dsw-text-3);
  background: var(--dsw-overlay-strong);
  padding: 0 6px;
  border-radius: var(--dsw-radius-pill);
  line-height: 16px;
}

.nav-items {
  display: flex;
  flex-direction: column;
  gap: 1px;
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

.nav-item.active::before {
  content: '';
  position: absolute;
  left: -8px;
  top: 7px;
  bottom: 7px;
  width: 3px;
  border-radius: 3px;
  background: var(--dsw-accent);
}

.ws-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex-shrink: 0;
  background: var(--dsw-text-3);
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

.nav-item-more {
  opacity: 0;
  color: var(--dsw-text-3);
  transition: opacity 0.13s;
}

.nav-item:hover .nav-item-more {
  opacity: 1;
}

.nav-item-time {
  font-size: 11px;
  color: var(--dsw-text-3);
  flex-shrink: 0;
}

/* 底部状态 */
.sidebar-footer {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 16px;
  border-top: 1px solid var(--dsw-border);
  font-size: 12px;
  color: var(--dsw-text-3);
}

.status-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--dsw-green);
  box-shadow: 0 0 0 3px var(--dsw-green-soft);
}
</style>
