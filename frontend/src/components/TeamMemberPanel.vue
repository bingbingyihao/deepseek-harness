<script>
// 项目群左侧成员面板：显示 9 个角色的职责、状态，并允许启用/停用与调整权限
export default {
  name: 'TeamMemberPanel',
}
</script>

<script setup>
import { computed, ref } from 'vue'
import AppIcon from './AppIcon.vue'

const props = defineProps({
  members: { type: Array, default: () => [] },
  teamId: { type: [Number, String], default: null },
  running: { type: Boolean, default: false },
})

const emit = defineEmits(['toggle', 'change-permission'])

// 展开中的成员（点开才显示权限下拉，避免一进页面就是一排下拉框）
const expanded = ref('')

// 权限选项：与后端 Permissions 的四种取值一致
const PERMISSIONS = ['只读', '自动（Ask）', '全部允许', '禁止']

const manager = computed(() => props.members.find((m) => m.isManager))
const workers = computed(() => props.members.filter((m) => !m.isManager))

const workingCount = computed(() => props.members.filter((m) => m.status === 'working').length)

/** 状态点样式：干活中是强调色，失败是红色，空闲是灰色。 */
function statusClass(member) {
  if (member.status === 'working') return 'working'
  if (member.status === 'error') return 'error'
  return 'idle'
}

function statusLabel(member) {
  if (member.status === 'working') return '处理中'
  if (member.status === 'error') return '上次失败'
  return member.enabled ? '待命' : '已停用'
}

function toggleExpand(roleKey) {
  expanded.value = expanded.value === roleKey ? '' : roleKey
}

function onToggle(member) {
  emit('toggle', member)
}

function onPermission(member, event) {
  const value = event.target.value
  if (value === member.permission) return
  emit('change-permission', member, value)
}
</script>

<template>
  <aside class="member-panel">
    <div class="panel-head">
      <span class="panel-title">团队成员</span>
      <span class="panel-count">{{ members.length }}</span>
    </div>

    <!-- 项目经理单独置顶：它是唯一做决策的人，视觉上要能一眼区分开 -->
    <div v-if="manager" class="member-item manager">
      <div class="member-avatar">
        <span>{{ manager.emoji || '🧭' }}</span>
      </div>
      <div class="member-main">
        <div class="member-name-row">
          <span class="member-name">{{ manager.displayName }}</span>
          <span class="member-badge">调度</span>
        </div>
        <div class="member-duty">{{ manager.duty }}</div>
      </div>
    </div>

    <div class="member-divider"></div>

    <!-- 执行角色：按流水线顺序排列，状态实时更新 -->
    <div
      v-for="member in workers"
      :key="member.roleKey"
      class="member-item"
      :class="{ disabled: !member.enabled, expanded: expanded === member.roleKey }"
    >
      <button class="member-row" @click="toggleExpand(member.roleKey)">
        <div class="member-avatar">
          <span>{{ member.emoji }}</span>
          <i class="status-dot" :class="statusClass(member)"></i>
        </div>
        <div class="member-main">
          <div class="member-name-row">
            <span class="member-name">{{ member.displayName }}</span>
            <span class="member-state" :class="statusClass(member)">{{ statusLabel(member) }}</span>
          </div>
          <div class="member-duty">{{ member.duty }}</div>
        </div>
        <AppIcon
          :name="expanded === member.roleKey ? 'chevron-up' : 'chevron-down'"
          :size="13"
          class="member-chevron"
        />
      </button>

      <!-- 展开区：权限与启停。默认收起，避免面板变成一排开关 -->
      <div v-if="expanded === member.roleKey" class="member-extra">
        <div class="extra-row">
          <span class="extra-label">权限</span>
          <select
            class="extra-select"
            :value="member.permission"
            @change="onPermission(member, $event)"
          >
            <option v-for="p in PERMISSIONS" :key="p" :value="p">{{ p }}</option>
          </select>
        </div>
        <div class="extra-row">
          <span class="extra-label">参与调度</span>
          <button class="switch" :class="{ on: member.enabled }" @click="onToggle(member)"></button>
        </div>
        <p class="extra-tip">
          {{ member.canWrite ? '可写文件、执行命令（在自己的沙箱内）' : '只读，不会改动任何文件' }}
        </p>
      </div>
    </div>

    <div class="panel-foot">
      <span v-if="running" class="foot-running">
        <i class="status-dot working"></i>
        {{ workingCount ? `${workingCount} 位正在处理` : '正在调度' }}
      </span>
      <span v-else class="foot-idle">全部待命</span>
    </div>
  </aside>
</template>

<style scoped>
.member-panel {
  display: flex;
  flex-direction: column;
  padding: 12px 10px;
  gap: 2px;
}

.panel-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 6px 8px;
}

.panel-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--dsw-text-2);
}

.panel-count {
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

.member-item {
  border-radius: var(--dsw-radius-md);
  transition: background 0.14s;
}

.member-item.disabled {
  opacity: 0.5;
}

.member-item.manager {
  display: flex;
  gap: 9px;
  padding: 8px;
  background: var(--dsw-accent-softer);
  border: 1px solid var(--dsw-border);
}

.member-row {
  display: flex;
  align-items: center;
  gap: 9px;
  width: 100%;
  padding: 8px;
  border-radius: var(--dsw-radius-md);
  text-align: left;
  transition: background 0.14s;
}

.member-row:hover {
  background: var(--dsw-bg-hover);
}

.member-avatar {
  position: relative;
  flex-shrink: 0;
  width: 28px;
  height: 28px;
  display: flex;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  background: var(--dsw-bg-surface-2);
  font-size: 14px;
}

.status-dot {
  position: absolute;
  right: -1px;
  bottom: -1px;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  border: 1.5px solid var(--dsw-bg-sidebar);
  background: var(--dsw-text-3);
}

.status-dot.idle {
  background: var(--dsw-text-3);
}

.status-dot.working {
  background: var(--dsw-green);
  animation: pulse 1.4s infinite;
}

.status-dot.error {
  background: var(--dsw-red);
}

@keyframes pulse {
  0%,
  100% {
    opacity: 1;
  }
  50% {
    opacity: 0.35;
  }
}

.member-main {
  flex: 1;
  min-width: 0;
}

.member-name-row {
  display: flex;
  align-items: center;
  gap: 6px;
}

.member-name {
  font-size: 13px;
  font-weight: 500;
  color: var(--dsw-text-1);
  white-space: nowrap;
}

.member-badge {
  padding: 0 5px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
  font-size: 10px;
  line-height: 15px;
}

.member-state {
  font-size: 10.5px;
  color: var(--dsw-text-3);
  flex-shrink: 0;
}

.member-state.working {
  color: var(--dsw-green);
}

.member-state.error {
  color: var(--dsw-red);
}

.member-duty {
  margin-top: 1px;
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--dsw-text-3);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.member-chevron {
  flex-shrink: 0;
  color: var(--dsw-text-3);
}

.member-divider {
  height: 1px;
  margin: 8px 6px;
  background: var(--dsw-border);
}

.member-extra {
  margin: 2px 8px 8px;
  padding: 8px 10px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface);
  border: 1px solid var(--dsw-border);
}

.extra-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 3px 0;
}

.extra-label {
  font-size: 12px;
  color: var(--dsw-text-2);
}

.extra-select {
  flex: 1;
  max-width: 130px;
  padding: 3px 6px;
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-sm);
  background: var(--dsw-bg-input);
  color: var(--dsw-text-1);
  font-size: 12px;
  outline: none;
}

.extra-tip {
  margin-top: 4px;
  font-size: 11px;
  line-height: 1.5;
  color: var(--dsw-text-3);
}

.switch {
  position: relative;
  width: 34px;
  height: 19px;
  border-radius: 999px;
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  transition: all 0.16s;
  flex-shrink: 0;
}

.switch::after {
  content: '';
  position: absolute;
  top: 2px;
  left: 2px;
  width: 13px;
  height: 13px;
  border-radius: 50%;
  background: var(--dsw-text-3);
  transition: all 0.16s;
}

.switch.on {
  background: var(--dsw-accent);
  border-color: var(--dsw-accent);
}

.switch.on::after {
  left: 16px;
  background: #fff;
}

.panel-foot {
  margin-top: auto;
  padding: 10px 8px 2px;
  border-top: 1px solid var(--dsw-border);
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

.foot-running {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  color: var(--dsw-green);
}

.foot-running .status-dot {
  position: static;
  border: none;
}
</style>
