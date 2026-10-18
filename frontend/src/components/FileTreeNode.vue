<script setup>
// 目录树节点（递归组件）：目录点击懒加载并展开/折叠，文件点击触发 open-file
import { computed } from 'vue'
import AppIcon from './AppIcon.vue'
import { isImagePath } from '../utils/file.js'

defineOptions({ name: 'FileTreeNode' })

const props = defineProps({
  node: { type: Object, required: true },
  depth: { type: Number, default: 0 },
  activePath: { type: String, default: '' },
  // 异步加载子节点（由父级注入）：成功时内部填充 node.children
  loadDir: { type: Function, required: true },
})

const emit = defineEmits(['open-file'])

// 文件图标：图片文件（png/jpg/...）用图片图标，其余文本文件沿用文件图标
const fileIcon = computed(() => {
  const n = props.node
  if (n.dir) return n.expanded ? 'folder-open' : 'folder'
  return isImagePath(n.name) ? 'image' : 'file-text'
})

async function toggle() {
  const n = props.node
  if (n.loading) return
  if (n.children) {
    n.expanded = !n.expanded
    return
  }
  n.loading = true
  n.error = ''
  try {
    await props.loadDir(n)
    n.expanded = true
  } catch (e) {
    n.error = e?.message || '加载失败'
  } finally {
    n.loading = false
  }
}

function onFileClick() {
  emit('open-file', props.node)
}
</script>

<template>
  <div class="ftn">
    <div
      class="ftn-row"
      :class="{ active: !node.dir && activePath === node.path }"
      :style="{ paddingLeft: depth * 14 + 8 + 'px' }"
      :title="node.path"
      @click="node.dir ? toggle() : onFileClick()"
    >
      <span class="ftn-chev">
        <AppIcon
          v-if="node.dir"
          :name="node.expanded ? 'chevron-down' : 'chevron-right'"
          :size="13"
        />
      </span>
      <AppIcon class="ftn-ico" :name="fileIcon" :size="14" />
      <span class="ftn-name">{{ node.name }}</span>
      <AppIcon v-if="node.loading" name="refresh" :size="11" class="ftn-spin" />
    </div>

    <div v-if="node.dir && node.expanded && node.children" class="ftn-children">
      <FileTreeNode
        v-for="c in node.children"
        :key="c.path"
        :node="c"
        :depth="depth + 1"
        :active-path="activePath"
        :load-dir="loadDir"
        @open-file="(n) => emit('open-file', n)"
      />
      <div v-if="node.error" class="ftn-tip ftn-error">{{ node.error }}</div>
      <div v-else-if="node.children.length === 0" class="ftn-tip">（空目录）</div>
    </div>
  </div>
</template>

<style scoped>
.ftn-row {
  display: flex;
  align-items: center;
  gap: 4px;
  height: 22px;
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

.ftn-row:hover {
  background: var(--dsw-overlay-strong);
  color: var(--dsw-text-1);
}

.ftn-row.active {
  color: var(--dsw-text-1);
  background: var(--dsw-overlay-strong);
  box-shadow: inset 2px 0 0 var(--dsw-accent);
}

.ftn-chev {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 13px;
  flex-shrink: 0;
  color: var(--dsw-text-3);
}

.ftn-ico {
  flex-shrink: 0;
}

.ftn-ico.dir {
  color: var(--dsw-amber);
}

.ftn-ico.file {
  color: var(--dsw-text-3);
}

.ftn-name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}

.ftn-spin {
  animation: ftn-rotate 0.9s linear infinite;
  color: var(--dsw-text-3);
}

.ftn-tip {
  padding: 4px 8px 4px 30px;
  font-size: 12px;
  color: var(--dsw-text-3);
}

.ftn-tip.ftn-error {
  color: var(--dsw-red);
}

@keyframes ftn-rotate {
  from {
    transform: rotate(0deg);
  }
  to {
    transform: rotate(360deg);
  }
}
/* ============================================================
   触屏适配（手机与触屏平板）
   ------------------------------------------------------------
   目录树条目默认 22px 高，触屏上极易点偏（点到相邻文件或误展开目录）。
   用 (hover: none) 判定：触屏平板同样受益，桌面鼠标不受影响。
   ============================================================ */
@media (hover: none) {
  .ftn-row {
    height: 34px;
    font-size: 13.5px;
  }
}
</style>
