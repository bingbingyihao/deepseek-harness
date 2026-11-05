<script setup>
// 聊天区域内的「本轮文件变更」提示条。
//
// 设计目标（对齐 Trae / Cursor 这类工具的做法）：
//   · 不让用户「想起来去点顶栏历史按钮」——改动就发生在这一轮回复里，提示也该长在这里；
//   · 只显示一眼能看懂的信息：几个文件、几增几删、哪几个文件；
//   · 点击后打开完整的版本历史弹窗，并直接定位到这一轮的快照、这个文件。
//
// 为什么是「折叠条 + 点开看详情」而不是直接内嵌完整 diff：
//   diff 组件（v-code-diff）体积与计算量都不小，一屏里出现多个会把长会话拖垮；
//   折叠条本身已给出足够信息，真正要读代码时再展开。
import { computed, ref } from 'vue'
import AppIcon from './AppIcon.vue'

const props = defineProps({
  // 快照概要：{ hash, shortHash, subject, time, fileCount, additions, deletions, baseline }
  commit: { type: Object, required: true },
  // 惰性拉取该快照的文件清单（由父组件提供，弹窗打开前不请求）
  loadFiles: { type: Function, required: true },
})

// open：请求打开完整的版本历史弹窗（带上 hash 以便定位到这一轮）
const emit = defineEmits(['open'])

const expanded = ref(false)
const files = ref([])
const loading = ref(false)
const error = ref('')

/** 变更规模的一句话总结：文件数 + 增删行数（行数未知时只说文件数）。 */
const summary = computed(() => {
  const c = props.commit || {}
  const count = Number(c.fileCount) || 0
  const add = Number(c.additions) || 0
  const del = Number(c.deletions) || 0
  const parts = [`${count} 个文件`]
  if (add) parts.push(`+${add}`)
  if (del) parts.push(`-${del}`)
  return parts.join(' ')
})

/**
 * 本轮是否有文件被跳过（超大文件 / 变更过多时的降级裁剪）。
 *
 * <p>必须明确提示：否则用户会以为「本轮真的只改了这么多」，而实际差异被略过了。
 */
const skipped = computed(() => Number(props.commit?.skipped) || 0)

/** 跳过原因的提示文案（区分超大与过多两种情况太细，这里统一提示并指向版本历史）。 */
const skippedHint = computed(() =>
  skipped.value
    ? `另有 ${skipped.value} 个文件未记录（内容过大或本轮改动过多，已按源码优先裁剪）`
    : ''
)

/** 文件状态字母 → 展示用文案与配色类名（与版本历史弹窗保持一致）。 */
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

/** 取末两段路径做紧凑显示（完整路径放在 title 里，悬停可见）。 */
function shortPath(path) {
  const parts = String(path || '').split('/')
  return parts.length <= 2 ? path : `…/${parts.slice(-2).join('/')}`
}

/**
 * 展开/收起文件清单。
 *
 * <p>首次展开时才拉文件清单：多数用户只看一眼「改了几个文件」，
 * 没必要为每条历史回复都发一次请求。
 */
async function toggle() {
  if (expanded.value) {
    expanded.value = false
    return
  }
  expanded.value = true
  if (files.value.length || loading.value) return
  loading.value = true
  error.value = ''
  try {
    const list = await props.loadFiles()
    files.value = Array.isArray(list) ? list : []
  } catch (e) {
    error.value = e?.message || '读取变更文件失败'
  } finally {
    loading.value = false
  }
}

/** 打开完整版本历史（父组件负责定位到本轮快照）。 */
function openHistory(path = '') {
  emit('open', { hash: props.commit?.hash || '', path })
}
</script>

<template>
  <div class="vc-turn">
    <div class="vc-turn-head">
      <button
        class="vc-turn-toggle"
        :title="expanded ? '收起变更文件' : '展开变更文件'"
        @click="toggle"
      >
        <AppIcon :name="expanded ? 'chevron-down' : 'chevron-right'" :size="13" />
        <AppIcon name="git-branch" :size="13" class="vc-turn-icon" />
        <span class="vc-turn-summary">本轮改动 {{ summary }}</span>
      </button>
      <button class="vc-turn-open" title="在版本历史中查看完整对比" @click="openHistory()">
        查看变更
        <AppIcon name="arrow-right" :size="12" />
      </button>
    </div>

    <!-- 降级提示：本轮有一部分文件没进快照，必须在收起状态下也可见 -->
    <p v-if="skippedHint" class="vc-turn-warn">
      <AppIcon name="shield" :size="12" />
      <span>{{ skippedHint }}</span>
    </p>

    <div v-if="expanded" class="vc-turn-files">
      <div v-if="loading" class="vc-turn-hint">读取变更文件…</div>
      <div v-else-if="error" class="vc-turn-hint is-error">{{ error }}</div>
      <div v-else-if="!files.length" class="vc-turn-hint">这个快照没有文件变更。</div>
      <template v-else>
        <button
          v-for="f in files"
          :key="f.path"
          class="vc-turn-file"
          :title="`${f.path}（点击在版本历史中查看对比）`"
          @click="openHistory(f.path)"
        >
          <span class="vc-turn-status" :class="statusClass(f.status)">{{
            statusLabel(f.status)
          }}</span>
          <span class="vc-turn-path">{{ shortPath(f.path) }}</span>
          <span class="vc-turn-stat">
            <em v-if="f.additions" class="is-add">+{{ f.additions }}</em>
            <em v-if="f.deletions" class="is-del">-{{ f.deletions }}</em>
          </span>
        </button>
      </template>
    </div>
  </div>
</template>

<style scoped>
/* 提示条整体像一条「附注」，而不是又一张重卡片：左侧竖线 + 低对比背景 */
.vc-turn {
  margin-top: 10px;
  border: 1px solid var(--dsw-border);
  border-left: 2px solid var(--dsw-accent);
  border-radius: var(--dsw-radius-sm);
  background: var(--dsw-accent-softer);
  overflow: hidden;
}

.vc-turn-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
}

.vc-turn-toggle {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex: 1;
  min-width: 0;
  font-size: 12.5px;
  color: var(--dsw-text-2);
  text-align: left;
  transition: color 0.13s;
}

.vc-turn-toggle:hover {
  color: var(--dsw-text-1);
}

.vc-turn-icon {
  color: var(--dsw-accent-hover);
  flex-shrink: 0;
}

.vc-turn-summary {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.vc-turn-open {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  flex-shrink: 0;
  padding: 2px 7px;
  border-radius: var(--dsw-radius-pill);
  font-size: 11.5px;
  color: var(--dsw-accent-hover);
  transition: background 0.13s;
}

.vc-turn-open:hover {
  background: var(--dsw-accent-soft);
}

/* 降级警告：琥珀色，弱化但不至于看不见 */
.vc-turn-warn {
  display: flex;
  align-items: flex-start;
  gap: 5px;
  margin: 0;
  padding: 0 10px 6px;
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--dsw-amber);
}

.vc-turn-files {
  display: flex;
  flex-direction: column;
  gap: 1px;
  padding: 2px 10px 8px 30px;
  max-height: 220px;
  overflow-y: auto;
}

.vc-turn-file {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 3px 6px;
  border-radius: var(--dsw-radius-sm);
  font-size: 12px;
  color: var(--dsw-text-2);
  text-align: left;
  transition:
    background 0.13s,
    color 0.13s;
}

.vc-turn-file:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.vc-turn-status {
  flex-shrink: 0;
  padding: 0 4px;
  border-radius: 4px;
  font-size: 10.5px;
}

.vc-turn-status.is-add {
  color: var(--dsw-green);
  background: var(--dsw-green-soft);
}

.vc-turn-status.is-del {
  color: var(--dsw-red);
  background: var(--dsw-red-soft);
}

.vc-turn-status.is-mod {
  color: var(--dsw-amber);
  background: var(--dsw-amber-soft);
}

.vc-turn-path {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--dsw-font-mono);
  font-size: 11.5px;
}

.vc-turn-stat {
  display: inline-flex;
  gap: 5px;
  flex-shrink: 0;
  font-size: 11px;
  font-style: normal;
}

.vc-turn-stat .is-add {
  color: var(--dsw-green);
  font-style: normal;
}

.vc-turn-stat .is-del {
  color: var(--dsw-red);
  font-style: normal;
}

.vc-turn-hint {
  padding: 2px 6px;
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

.vc-turn-hint.is-error {
  color: var(--dsw-red);
}

/* 移动端：触控目标放大，文件路径少占地方 */
@media (max-width: 768px) {
  .vc-turn-head {
    padding: 9px 10px;
  }

  .vc-turn-toggle,
  .vc-turn-open {
    min-height: 30px;
  }

  .vc-turn-files {
    padding: 2px 10px 10px 16px;
  }

  .vc-turn-file {
    min-height: 34px;
  }
}
</style>
