<script>
// 群成员面板：显示组长 + 各帮手的职责与状态，并允许停用 / 移除
//
// 这里刻意不再有「权限」下拉：群里所有人共用同一个工作目录、一律全部允许。
// 留一个权限开关只会让用户以为「收紧某个人」有用，实际上文件是全群可见的。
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
  // 可选模型清单（来自全局提供商配置）：让用户能按活儿的轻重给不同成员配不同模型
  modelOptions: { type: Array, default: () => [] },
})

const emit = defineEmits(['toggle', 'remove', 'model'])

// 展开中的成员（点开才显示操作，避免一进页面就是一排按钮）
const expanded = ref('')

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
  if (member.status === 'working') return '正在忙'
  if (member.status === 'error') return '上次没做成'
  return member.enabled ? '待命' : '已停用'
}

function toggleExpand(roleKey) {
  expanded.value = expanded.value === roleKey ? '' : roleKey
}

function onToggle(member) {
  emit('toggle', member)
}

function onRemove(member) {
  emit('remove', member)
}

/** 换模型：空串表示回退到「跟随全局」。 */
function onModelChange(member, model) {
  emit('model', { member, model })
}
</script>

<template>
  <aside class="member-panel">
    <div class="panel-head">
      <span class="panel-title">组里的人</span>
      <span class="panel-count">{{ members.length }}</span>
    </div>

    <!-- 组长单独置顶：它是唯一做决策的人，视觉上要能一眼区分开 -->
    <div v-if="manager" class="member-item manager">
      <div class="member-avatar">
        <span>{{ manager.emoji || '🧭' }}</span>
        <i class="status-dot" :class="statusClass(manager)"></i>
      </div>
      <div class="member-main">
        <div class="member-name-row">
          <span class="member-name">{{ manager.displayName }}</span>
          <span class="member-badge">组长</span>
        </div>
        <div class="member-duty">{{ manager.duty }}</div>
      </div>
    </div>

    <div class="member-divider"></div>

    <!-- 帮手：由组长按任务点名，状态实时更新 -->
    <div v-if="!workers.length" class="panel-empty">
      还没有帮手。组长会在需要时自己点人，你也可以直接说「多找个人帮忙」。
    </div>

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

      <!-- 展开区：模型、启停与移除。默认收起，避免面板变成一排开关 -->
      <div v-if="expanded === member.roleKey" class="member-extra">
        <!-- 模型选择：便宜活交给小模型是这套分工最实际的用法（后端早已支持 roleKey+model） -->
        <div class="extra-row">
          <span class="extra-label">使用的模型</span>
          <select
            class="extra-select"
            :value="member.model || ''"
            @change="onModelChange(member, $event.target.value)"
          >
            <option value="">跟随全局</option>
            <option v-for="m in modelOptions" :key="m" :value="m">{{ m }}</option>
          </select>
        </div>
        <div class="extra-row">
          <span class="extra-label">参与干活</span>
          <button class="switch" :class="{ on: member.enabled }" @click="onToggle(member)"></button>
        </div>
        <button class="extra-remove" @click="onRemove(member)">
          <AppIcon name="trash" :size="13" />
          让他离开这个组
        </button>
        <p class="extra-tip">
          全组共用同一个工作目录，他产出的文件你随时能看到；停用只是不再派活给他。
        </p>
      </div>
    </div>

    <div class="panel-foot">
      <span v-if="running" class="foot-running">
        <i class="status-dot working"></i>
        {{ workingCount ? `${workingCount} 位正在忙` : '组长在安排' }}
      </span>
      <span v-else class="foot-idle">都在待命</span>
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

.panel-empty {
  padding: 10px 8px;
  font-size: 11.5px;
  line-height: 1.6;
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
  overflow: hidden;
  text-overflow: ellipsis;
}

.member-badge {
  padding: 0 5px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
  font-size: 10px;
  line-height: 15px;
  flex-shrink: 0;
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

/* 模型下拉：与面板整体风格一致，不引入原生 select 的粗边框 */
.extra-select {
  flex: 1;
  min-width: 0;
  max-width: 170px;
  padding: 3px 6px;
  border-radius: var(--dsw-radius-sm);
  border: 1px solid var(--dsw-border);
  background: var(--dsw-bg-surface);
  font-size: 11.5px;
  color: var(--dsw-text-1);
  outline: none;
  cursor: pointer;
}

.extra-select:focus {
  border-color: var(--dsw-border-accent);
}

.extra-remove {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  margin-top: 6px;
  padding: 4px 8px;
  border-radius: var(--dsw-radius-sm);
  font-size: 11.5px;
  color: var(--dsw-red);
  transition: background 0.13s;
}

.extra-remove:hover {
  background: var(--dsw-red-soft);
}

.extra-tip {
  margin-top: 6px;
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
