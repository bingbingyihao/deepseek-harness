<script setup>
// 版本历史里的「变更文件树」节点（递归组件）。
//
// 与文件编辑器的 FileTreeNode 保持同一套视觉语言（行高、缩进步长、图标、悬停底色），
// 但数据来源不同：编辑器是「按需懒加载」，这里是「一次拿到完整变更清单后本地建树」。
// 因此不需要 loading / 异步加载，只需展开/折叠与选中态。
import { computed } from 'vue'
import AppIcon from './AppIcon.vue'

defineOptions({ name: 'ChangeFileTreeNode' })

const props = defineProps({
  node: { type: Object, required: true },
  depth: { type: Number, default: 0 },
  // 当前选中的文件路径
  activePath: { type: String, default: '' },
  // 已展开的目录路径集合（由父组件统一持有：方便「全部展开/折叠」一键控制）
  expanded: { type: Object, required: true },
})

const emit = defineEmits(['select-file', 'toggle-dir'])

/** 文件状态字母 → 文案与配色类名（与弹窗其它位置保持一致）。 */
function statusLabel(code) {
  if (code === 'A') return '新增'
  if (code === 'D') return '删除'
  if (code === 'R') return '重命名'
  if (code === 'C') return '复制'
  return '修改'
}

function statusClass(code) {
  if (code === 'A') return 'is-add'
  if (code === 'D') return 'is-del'
  return 'is-mod'
}

const isOpen = computed(() => props.expanded.has(props.node.path))

/** 目录图标：展开/折叠两态，与编辑器一致。 */
const icon = computed(() => {
  if (props.node.dir) return isOpen.value ? 'folder-open' : 'folder'
  return 'file-text'
})

function onClick() {
  if (props.node.dir) emit('toggle-dir', props.node.path)
  else emit('select-file', props.node.path)
}
</script>

<template>
  <div class="cftn">
    <div
      class="cftn-row"
      :class="{ 'is-dir': node.dir, active: !node.dir && activePath === node.path }"
      :style="{ paddingLeft: depth * 14 + 6 + 'px' }"
      :title="node.path"
      @click="onClick"
    >
      <span class="cftn-chev">
        <AppIcon v-if="node.dir" :name="isOpen ? 'chevron-down' : 'chevron-right'" :size="12" />
      </span>

      <AppIcon class="cftn-ico" :name="icon" :size="13" />

      <span class="cftn-name">{{ node.name }}</span>

      <!-- 目录：显示其下文件数与增删汇总，折叠时也能看出规模 -->
      <span v-if="node.dir" class="cftn-meta">
        <em class="cftn-count">{{ node.fileCount }}</em>
        <em v-if="node.additions" class="is-add">+{{ node.additions }}</em>
        <em v-if="node.deletions" class="is-del">-{{ node.deletions }}</em>
      </span>

      <!-- 文件：状态标签 + 增删行数 -->
      <template v-else>
        <span class="cftn-status" :class="statusClass(node.status)">
          {{ statusLabel(node.status) }}
        </span>
        <span class="cftn-meta">
          <em v-if="node.additions" class="is-add">+{{ node.additions }}</em>
          <em v-if="node.deletions" class="is-del">-{{ node.deletions }}</em>
        </span>
      </template>
    </div>

    <div v-if="node.dir && isOpen" class="cftn-children">
      <ChangeFileTreeNode
        v-for="child in node.children"
        :key="child.path"
        :node="child"
        :depth="depth + 1"
        :active-path="activePath"
        :expanded="expanded"
        @select-file="(p) => emit('select-file', p)"
        @toggle-dir="(p) => emit('toggle-dir', p)"
      />
    </div>
  </div>
</template>

<style scoped>
.cftn-row {
  display: flex;
  align-items: center;
  gap: 4px;
  height: 24px;
  padding-right: 8px;
  font-size: 12.5px;
  color: var(--dsw-text-2);
  cursor: pointer;
  white-space: nowrap;
  user-select: none;
  transition:
    background 0.12s,
    color 0.12s;
}

.cftn-row:hover {
  background: var(--dsw-overlay-strong);
  color: var(--dsw-text-1);
}

/* 选中文件：左侧强调条 + 略微提亮，和编辑器文件树的选中态一致 */
.cftn-row.active {
  color: var(--dsw-text-1);
  background: var(--dsw-accent-soft);
  box-shadow: inset 2px 0 0 var(--dsw-accent);
}

.cftn-chev {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 12px;
  flex-shrink: 0;
  color: var(--dsw-text-3);
}

.cftn-ico {
  flex-shrink: 0;
}

/* 目录图标用琥珀色，与编辑器文件树保持一致 */
.cftn-row.is-dir .cftn-ico {
  color: var(--dsw-amber);
}

.cftn-name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}

.cftn-row.is-dir .cftn-name {
  color: var(--dsw-text-1);
  font-weight: 500;
}

.cftn-status {
  flex-shrink: 0;
  padding: 0 4px;
  border-radius: 4px;
  font-size: 10px;
  line-height: 15px;
}

.cftn-status.is-add {
  color: var(--dsw-green);
  background: var(--dsw-green-soft);
}

.cftn-status.is-del {
  color: var(--dsw-red);
  background: var(--dsw-red-soft);
}

.cftn-status.is-mod {
  color: var(--dsw-amber);
  background: var(--dsw-amber-soft);
}

.cftn-meta {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
  font-size: 10.5px;
  font-style: normal;
  color: var(--dsw-text-3);
}

.cftn-meta em {
  font-style: normal;
}

.cftn-count {
  color: var(--dsw-text-3);
}

.cftn-meta .is-add {
  color: var(--dsw-green);
}

.cftn-meta .is-del {
  color: var(--dsw-red);
}

/* 触屏：行高放大到 34px，避免点偏到相邻文件（与编辑器文件树同一策略） */
@media (hover: none) {
  .cftn-row {
    height: 34px;
    font-size: 13.5px;
  }
}
</style>
