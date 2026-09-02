<script>
export default {
  name: 'ChatSidebar',
}
</script>

<script setup>
import { ref, computed, onMounted } from 'vue'
import AppIcon from './AppIcon.vue'
import { api } from '../api/index.js'
import { confirmDialog } from '../utils/modal.js'

const props = defineProps({
  activeSessionId: { type: [String, Number], default: null },
  // 会话列表由父组件（App）统一管理并在刷新后下发，避免两侧数据不同步
  sessions: { type: Array, default: () => [] },
})
const emit = defineEmits(['select', 'new-session', 'delete', 'delete-many'])

const workspaces = ref([])
const activeWorkspace = ref(null)
const workspaceCollapsed = ref(false)
const sessionCollapsed = ref(false)
const keyword = ref('')

// 批量删除选择模式
const selectionMode = ref(false)
const selectedIds = ref([])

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

function toggleSelectionMode() {
  selectionMode.value = !selectionMode.value
  selectedIds.value = []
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

async function onSingleDelete(s) {
  const name = s.title || '新会话'
  const ok = await confirmDialog({
    title: '删除会话',
    message: `删除会话「${name}」？删除后不可恢复。`,
    danger: true,
    confirmText: '删除',
  })
  if (ok) emit('delete', s.id)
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
  }
}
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
      </div>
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
            :class="{ active: !selectionMode && s.id === activeSessionId }"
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
            <span v-if="!selectionMode" class="nav-item-time">{{ s.time }}</span>
            <span
              v-if="!selectionMode"
              class="nav-item-delete"
              title="删除会话"
              @click.stop="onSingleDelete(s)"
            >
              <AppIcon name="trash" :size="13" />
            </span>
          </button>
        </div>
      </div>
    </nav>

    <!-- 批量删除操作栏 -->
    <div v-if="selectionMode" class="batch-bar">
      <span class="batch-count">已选 {{ selectedIds.length }} 项</span>
      <button class="batch-btn danger" :disabled="!selectedIds.length" @click="onDeleteSelected">
        删除
      </button>
      <button class="batch-btn" @click="toggleSelectionMode">取消</button>
    </div>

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
