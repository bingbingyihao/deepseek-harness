<script setup>
import { ref, onMounted, onBeforeUnmount } from 'vue'
import AppIcon from './AppIcon.vue'

const view = ref('chat') // chat | trajectory
const title = ref('优化构建速度')

const pills = ref({
  model: {
    label: 'deepseek-v4.1',
    icon: 'sparkles',
    options: ['deepseek-v4.1', 'deepseek-r1', 'deepseek-v3.2'],
  },
  preset: { label: '标准', icon: 'box-package', options: ['标准', 'PTC', '极简', '创造'] },
  permission: {
    label: '自动（Ask）',
    icon: 'shield',
    options: ['自动（Ask）', '只读', '全部允许', '禁止'],
  },
  thinking: { label: '深度思考', icon: 'brain', options: ['快速', '标准', '深度思考'] },
})

const openMenu = ref(null)

function toggleMenu(key) {
  openMenu.value = openMenu.value === key ? null : key
}

function choose(key, value) {
  pills.value[key].label = value
  openMenu.value = null
}

function closeMenus() {
  openMenu.value = null
}

// Escape 关闭下拉菜单
onMounted(() => {
  window.addEventListener('keydown', onKeydown)
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeydown)
})

function onKeydown(e) {
  if (e.key === 'Escape') closeMenus()
}
</script>

<template>
  <header class="chat-header">
    <!-- 第一行：标题 + 视图切换 + 右侧操作 -->
    <div class="header-top">
      <div class="header-title-wrap">
        <h1 class="header-title">{{ title }}</h1>
        <button class="icon-btn" title="重命名会话"><AppIcon name="more-horizontal" /></button>
      </div>

      <div class="header-actions">
        <div class="view-tabs">
          <button class="view-tab" :class="{ active: view === 'chat' }" @click="view = 'chat'">
            对话
          </button>
          <button
            class="view-tab"
            :class="{ active: view === 'trajectory' }"
            @click="view = 'trajectory'"
          >
            轨迹
          </button>
        </div>
        <button class="icon-btn" title="会话统计"><AppIcon name="gauge" /></button>
        <button class="icon-btn" title="设置"><AppIcon name="settings" /></button>
      </div>
    </div>

    <!-- 第二行：状态区（模型 / 预设 / 权限 / 推理等级） -->
    <div class="header-pills">
      <div class="pill-group" @click.stop>
        <!-- 模型 -->
        <button class="pill" @click.stop="toggleMenu('model')">
          <AppIcon name="sparkles" />
          <span>{{ pills.model.label }}</span>
          <AppIcon name="chevron-down" :size="12" />
        </button>
        <!-- 预设 -->
        <button class="pill" @click.stop="toggleMenu('preset')">
          <AppIcon name="box-package" />
          <span>{{ pills.preset.label }}</span>
          <AppIcon name="chevron-down" :size="12" />
        </button>
        <!-- 权限 -->
        <button class="pill" @click.stop="toggleMenu('permission')">
          <AppIcon name="shield" />
          <span>{{ pills.permission.label }}</span>
          <AppIcon name="chevron-down" :size="12" />
        </button>
        <!-- 推理等级 -->
        <button class="pill" @click.stop="toggleMenu('thinking')">
          <AppIcon name="brain" />
          <span>{{ pills.thinking.label }}</span>
          <AppIcon name="chevron-down" :size="12" />
        </button>
      </div>

      <span class="header-hint">@ 引用文件 · / 技能</span>
    </div>

    <!-- 下拉菜单 -->
    <div v-if="openMenu" class="menu-backdrop" @click="closeMenus"></div>
    <transition name="menu">
      <div v-if="openMenu" class="pill-menu">
        <button
          v-for="opt in pills[openMenu].options"
          :key="opt"
          class="pill-menu-item"
          :class="{ selected: pills[openMenu].label === opt }"
          @click="choose(openMenu, opt)"
        >
          <span>{{ opt }}</span>
          <AppIcon v-if="pills[openMenu].label === opt" name="check" :size="14" />
        </button>
      </div>
    </transition>
  </header>
</template>

<style scoped>
.chat-header {
  position: relative;
  padding: 12px 20px 10px;
  border-bottom: 1px solid var(--dsw-border);
  background: rgba(14, 15, 17, 0.85);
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

.view-tabs {
  display: flex;
  align-items: center;
  gap: 2px;
  padding: 2px;
  background: var(--dsw-bg-surface);
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-md);
  margin-right: 6px;
}

.view-tab {
  padding: 4px 12px;
  border-radius: 6px;
  font-size: 12.5px;
  color: var(--dsw-text-2);
  transition: all 0.15s;
}

.view-tab:hover {
  color: var(--dsw-text-1);
}

.view-tab.active {
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-1);
  box-shadow: inset 0 0 0 1px var(--dsw-border);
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

.header-hint {
  font-size: 12px;
  color: var(--dsw-text-3);
  white-space: nowrap;
}

.menu-backdrop {
  position: fixed;
  inset: 0;
  z-index: 29;
}

.pill-menu {
  position: absolute;
  top: 92px;
  left: 20px;
  z-index: 30;
  min-width: 190px;
  padding: 5px;
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  border-radius: var(--dsw-radius-md);
  box-shadow: 0 12px 32px rgba(0, 0, 0, 0.45);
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
