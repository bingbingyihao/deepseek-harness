<script setup>
import { ref, watch, onMounted, onBeforeUnmount } from 'vue'
import AppIcon from './AppIcon.vue'
import { api } from '../api/index.js'
import { getTheme, setTheme } from '../utils/theme.js'

const props = defineProps({
  title: { type: String, default: '' },
  // 当前会话 id（无会话草稿时为 null）：权限修改将落到该会话
  sessionId: { type: Number, default: null },
  // 会话级权限覆盖（无覆盖为 null → 跟随全局配置）
  sessionPermission: { type: String, default: null },
  // 当前会话绑定的工作区目录（为空表示尚未选择文件夹，此时禁用导出入口）
  workspacePath: { type: String, default: '' },
})

const pills = ref(null)
const pillGroupEl = ref(null)
const openMenu = ref(null)
const theme = ref(getTheme())

// 触发的事件：open-editor（右上角打开文件编辑器新标签页）、open-settings（打开设置弹窗）、
// export-workspace（导出当前工作区为 ZIP）、clear-messages（清空当前会话记录）
const emit = defineEmits([
  'open-editor',
  'open-settings',
  'export-workspace',
  'clear-messages',
  'permission-changed',
])

// 下拉菜单可选项的 key 顺序（每个 pill 拥有独立下拉框）
const menuKeys = ['model', 'preset', 'permission', 'thinking']

// 全局配置中的权限值缓存（无会话级覆盖时生效）
const globalPermission = ref('')

function permissionLabel() {
  return props.sessionPermission || globalPermission.value || ''
}

function syncPermissionPill() {
  if (!pills.value) return
  pills.value.permission.label = permissionLabel()
}

async function loadConfig() {
  const cfg = await api.getConfig()
  globalPermission.value = cfg.permission || ''
  pills.value = {
    model: { label: cfg.model, icon: 'sparkles', options: cfg.options.models },
    preset: { label: cfg.preset, icon: 'box-package', options: cfg.options.presets },
    permission: {
      label: permissionLabel(),
      icon: 'shield',
      options: cfg.options.permissions,
    },
    thinking: { label: cfg.thinking, icon: 'brain', options: cfg.options.thinking },
  }
}

// 会话切换/覆盖变化后同步权限 pill 的展示
watch(
  () => props.sessionPermission,
  () => syncPermissionPill()
)

function toggleMenu(key) {
  openMenu.value = openMenu.value === key ? null : key
}

async function choose(key, value) {
  const prev = pills.value[key].label
  pills.value[key].label = value
  openMenu.value = null
  try {
    if (key === 'permission' && props.sessionId) {
      // 有活跃会话：权限落到该会话（可覆盖全局）；无会话时仍写入全局默认
      await api.setSessionPermission(props.sessionId, value)
      emit('permission-changed')
    } else {
      await api.updateConfig({ [key]: value })
      if (key === 'permission') globalPermission.value = value
    }
  } catch (e) {
    // 配置更新失败时回滚为失败前的展示值
    pills.value[key].label = prev
    console.warn('updateConfig failed:', e)
  }
}

function toggleTheme() {
  theme.value = theme.value === 'dark' ? 'light' : 'dark'
  setTheme(theme.value)
}

function closeMenus() {
  openMenu.value = null
}

// 点击下拉框外部区域时关闭菜单
function onDocClick(e) {
  if (!openMenu.value) return
  if (pillGroupEl.value?.contains(e.target)) return
  closeMenus()
}

// Escape 关闭下拉菜单
onMounted(() => {
  loadConfig()
  document.addEventListener('click', onDocClick)
  window.addEventListener('keydown', onKeydown)
})

onBeforeUnmount(() => {
  document.removeEventListener('click', onDocClick)
  window.removeEventListener('keydown', onKeydown)
})

function onKeydown(e) {
  if (e.key === 'Escape') closeMenus()
}
</script>

<template>
  <header class="chat-header">
    <!-- 第一行：标题 + 右侧操作 -->
    <div class="header-top">
      <div class="header-title-wrap">
        <h1 class="header-title">{{ title }}</h1>
        <button class="icon-btn" title="重命名会话"><AppIcon name="more-horizontal" /></button>
      </div>

      <div class="header-actions">
        <button class="icon-btn" title="文件编辑器（新标签页）" @click="emit('open-editor')">
          <AppIcon name="file-code" />
        </button>
        <button
          class="icon-btn"
          :disabled="!workspacePath"
          :title="workspacePath ? '导出工作区为 ZIP' : '选择文件夹后即可导出工作区'"
          @click="emit('export-workspace')"
        >
          <AppIcon name="download" />
        </button>
        <button
          class="icon-btn"
          :title="theme === 'dark' ? '切换到浅色主题' : '切换到深色主题'"
          @click="toggleTheme"
        >
          <AppIcon :name="theme === 'dark' ? 'moon' : 'sun'" />
        </button>
        <button class="icon-btn" title="会话统计"><AppIcon name="gauge" /></button>
        <button
          v-if="sessionId"
          class="icon-btn"
          title="清空会话记录（保留会话与工作区）"
          @click="emit('clear-messages')"
        >
          <AppIcon name="trash" />
        </button>
        <button class="icon-btn" title="设置" @click="emit('open-settings')">
          <AppIcon name="settings" />
        </button>
      </div>
    </div>

    <!-- 第二行：状态区（模型 / 预设 / 权限 / 推理等级），每个下拉框锚定在自己的 pill 下 -->
    <div v-if="pills" class="header-pills">
      <div ref="pillGroupEl" class="pill-group">
        <div v-for="key in menuKeys" :key="key" class="pill-wrap">
          <button class="pill" @click="toggleMenu(key)">
            <AppIcon :name="pills[key].icon" />
            <span>{{ pills[key].label }}</span>
            <AppIcon name="chevron-down" :size="12" />
          </button>
          <transition name="menu">
            <div v-if="openMenu === key" class="pill-menu">
              <button
                v-for="opt in pills[key].options"
                :key="opt"
                class="pill-menu-item"
                :class="{ selected: pills[key].label === opt }"
                @click="choose(key, opt)"
              >
                <span>{{ opt }}</span>
                <AppIcon v-if="pills[key].label === opt" name="check" :size="14" />
              </button>
            </div>
          </transition>
        </div>
      </div>

      <span class="header-hint">@ 引用文件 · / 技能</span>
    </div>
  </header>
</template>

<style scoped>
.chat-header {
  position: relative;
  padding: 12px 20px 10px;
  border-bottom: 1px solid var(--dsw-border);
  background: var(--dsw-bg-header);
  backdrop-filter: blur(10px);
  z-index: 20;
}

.header-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 10px;
}

.header-title-wrap {
  display: flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
}

.header-title {
  font-size: 15px;
  font-weight: 600;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  max-width: 420px;
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

/* 禁用态（如未绑定工作区时的导出入口）：仅降透明度，按钮不位移 */
.header-actions .icon-btn:disabled {
  opacity: 0.35;
  cursor: default;
}

.header-pills {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.pill-group {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

/* 每个 pill 作为其下拉框的定位锚点 */
.pill-wrap {
  position: relative;
}

.header-hint {
  font-size: 12px;
  color: var(--dsw-text-3);
  white-space: nowrap;
}

.pill-menu {
  position: absolute;
  top: calc(100% + 6px);
  left: 0;
  z-index: 30;
  min-width: 190px;
  padding: 5px;
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  border-radius: var(--dsw-radius-md);
  box-shadow: var(--dsw-shadow-pop);
}

.pill-menu-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  width: 100%;
  padding: 7px 10px;
  border-radius: 6px;
  font-size: 13px;
  color: var(--dsw-text-2);
  text-align: left;
  transition:
    background 0.13s,
    color 0.13s;
}

.pill-menu-item:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.pill-menu-item.selected {
  color: var(--dsw-accent-hover);
}

.menu-enter-active,
.menu-leave-active {
  transition:
    opacity 0.12s,
    transform 0.12s;
}

.menu-enter-from,
.menu-leave-to {
  opacity: 0;
  transform: translateY(-4px);
}
</style>
