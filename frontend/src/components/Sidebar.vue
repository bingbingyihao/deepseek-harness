<script>
export default {
  name: 'ChatSidebar',
}
</script>

<script setup>
import { ref, reactive, computed, onMounted, onBeforeUnmount } from 'vue'
import AppIcon from './AppIcon.vue'
import { api } from '../api/index.js'
import { confirmDialog } from '../utils/modal.js'
import { showMessage } from '../utils/message.js'

const props = defineProps({
  activeSessionId: { type: [String, Number], default: null },
  // 会话/工作区列表由父组件（App）统一管理并在刷新后下发，避免两侧数据不同步
  sessions: { type: Array, default: () => [] },
  workspaces: { type: Array, default: () => [] },
})
const emit = defineEmits([
  'select',
  'new-session',
  'new-workspace-session',
  'export-workspace',
  'delete',
  'delete-many',
])

const keyword = ref('')
// 批量删除选择模式
const selectionMode = ref(false)
const selectedIds = ref([])
// 各工作区分组折叠状态（key = 工作区 id 或 'orphan'）
const collapsedKeys = reactive(new Set())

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
})
onBeforeUnmount(() => {
  if (healthTimer) {
    clearInterval(healthTimer)
    healthTimer = null
  }
})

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
  const out = []
  for (const w of props.workspaces) {
    const items = byWs.get(w.id) || []
    if (kw && !items.length) continue // 搜索时隐藏空分组
    out.push({ key: w.id, ws: w, items })
  }
  if (orphans.length) out.push({ key: 'orphan', ws: null, items: orphans })
  return out
})

const hasAnySession = computed(() => props.sessions.length > 0)

function isCollapsed(key) {
  return collapsedKeys.has(key)
}

function toggleGroup(key) {
  if (collapsedKeys.has(key)) collapsedKeys.delete(key)
  else collapsedKeys.add(key)
}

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

    <!-- 按工作区分组的会话 -->
    <nav class="sidebar-nav">
      <div v-if="!hasAnySession" class="sidebar-empty">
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
              <AppIcon name="folder" :size="14" class="ws-header-icon" />
              <span class="nav-group-label">{{ g.ws ? g.ws.name : '未关联工作区' }}</span>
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
            <!-- 导出该工作区为 ZIP：仅当工作区已绑定目录且非批量选择模式时可用 -->
            <button
              v-if="g.ws?.path && !selectionMode"
              type="button"
              class="nav-group-add"
              title="导出该工作区为 ZIP"
              @click.stop="emit('export-workspace', g.ws)"
            >
              <AppIcon name="download" :size="13" />
            </button>
          </div>

          <div v-show="!isCollapsed(g.key)" class="nav-items">
            <div v-if="g.ws?.path" class="ws-path" :title="g.ws.path">
              <span>{{ g.ws.path }}</span>
            </div>
            <div v-if="!g.items.length" class="ws-empty-hint">（该工作区暂无会话）</div>

            <button
              v-for="s in g.items"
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

    <!-- 底部：连接状态 -->
    <div class="sidebar-footer">
      <span class="status-dot" :class="{ off: !online }"></span>
      <span class="status-text">localhost{{ online ? ' · 已连接' : ' · 未连接' }}</span>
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
  margin-bottom: 2px;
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

.status-dot.off {
  background: var(--dsw-red);
  box-shadow: 0 0 0 3px var(--dsw-red-soft);
}
</style>
