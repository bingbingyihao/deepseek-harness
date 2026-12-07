<script setup>
// 最近删除（回收站）：列出被软删除的会话，可恢复或彻底删除。
//
// 为什么要有它：删除会话原本是物理删除，误删之后对话文字就永久没了
// （文件还能从版本快照找回，两者代价严重不对等）。现在删除只写 deleted_at，
// 这个弹窗就是那条「退路」的入口——没有入口的软删除等于没有软删除。
import { ref, watch, onMounted, onBeforeUnmount } from 'vue'
import AppIcon from './AppIcon.vue'
import { api } from '../api/index.js'
import { showMessage } from '../utils/message.js'
import { confirmDialog } from '../utils/modal.js'

const props = defineProps({
  open: { type: Boolean, default: false },
})
const emit = defineEmits(['close', 'restored'])

const items = ref([])
const loading = ref(false)
// 正在处理的条目（`${kind}_${id}`）：按行禁用按钮，避免同一行被连点两次。
// 必须带 kind——群和会话的 id 各自独立自增，撞号是正常情况。
const busyKey = ref(null)

/**
 * 读取回收站：会话 + 项目群，合并成一个列表。
 *
 * <p>为什么群也要在这里：一个群有 9~10 个角色会话，删群时若把角色会话逐条放进来，
 * 用户看到的是十几条「组长 / 帮手1 / 帮手2……」，既认不出属于哪个群，
 * 单独恢复也只会得到指向已清理目录的空壳。群的正确粒度是「一条记录」，
 * 恢复时连同成员、消息、任务、产物整组回来。
 *
 * <p>两个请求并行：它们是独立资源，串行只会让弹窗白等一个 RTT。
 * 任一失败都不该让整个列表空掉——用 allSettled 分别兜底。
 */
async function load() {
  loading.value = true
  try {
    const [sessions, teams] = await Promise.allSettled([
      api.getDeletedSessions(),
      api.getDeletedTeams(),
    ])
    const sessionItems = sessions.status === 'fulfilled' ? sessions.value?.items || [] : []
    const teamItems = teams.status === 'fulfilled' ? teams.value?.items || [] : []
    if (sessions.status === 'rejected') {
      console.warn('getDeletedSessions failed:', sessions.reason)
    }
    if (teams.status === 'rejected') {
      console.warn('getDeletedTeams failed:', teams.reason)
    }
    // 统一按删除时间倒序：用户最关心「我刚删的那个」，两类混排才是真实的操作顺序
    items.value = [
      ...teamItems.map((t) => ({ ...t, kind: 'team' })),
      ...sessionItems.map((s) => ({ ...s, kind: 'session' })),
    ].sort((a, b) => deletedTime(b) - deletedTime(a))
    // 拉「哪些会话转出了 Agent」：让用户在列表里就看见「彻底删除会连它一起删」。
    // 与列表并行发起（不 await）：这个标记是增强信息，不该拖慢回收站的打开速度。
    loadLinkedAgents()
  } catch (e) {
    console.warn('load deleted failed:', e)
    showMessage(e.message || '读取最近删除失败', 'error')
    items.value = []
  } finally {
    loading.value = false
  }
}

/** 删除时间戳（群用 deletedAt，会话用 updatedAt 兜底），用于混排排序。 */
function deletedTime(item) {
  const raw = item?.deletedAt || item?.updatedAt
  if (!raw) return 0
  const t = Date.parse(raw)
  return Number.isNaN(t) ? 0 : t
}

/** 该条目是不是项目群。 */
function isTeam(item) {
  return item?.kind === 'team'
}

/** 列表标题上展示的类型标签。 */
function kindLabel(item) {
  return isTeam(item) ? '项目群' : '会话'
}

/** 条目的展示标题。 */
function titleOf(item) {
  if (isTeam(item)) return item.title || '未命名项目群'
  return item.title || '新会话'
}

/** 恢复提示里用的名称。 */
function nameOf(item) {
  return isTeam(item) ? `项目群「${titleOf(item)}」` : `会话「${titleOf(item)}」`
}

// 每次打开都重新拉：其他标签页/窗口可能刚删了东西进来
watch(
  () => props.open,
  (open) => {
    if (open) load()
  }
)

async function onRestore(item) {
  if (!item?.id || busyKey.value) return
  // 群与会话的 id 各自独立自增，可能撞号，因此 busyKey 带上 kind
  const key = `${item.kind}_${item.id}`
  busyKey.value = key
  try {
    if (isTeam(item)) {
      await api.restoreTeam(item.id)
    } else {
      await api.restoreSession(item.id)
    }
    showMessage(`已恢复${nameOf(item)}`)
    items.value = items.value.filter((s) => !(s.id === item.id && s.kind === item.kind))
    // 通知父组件刷新列表，恢复的东西要立刻出现在侧栏
    emit('restored')
  } catch (e) {
    console.warn('restore failed:', e)
    showMessage(`恢复失败：${e.message}`, 'error')
  } finally {
    busyKey.value = null
  }
}

/**
 * 会话 id → 该会话转出的 Agent 名称列表。
 *
 * <p>用途：回收站列表里标出「彻底删除会连带删掉 Agent」，让用户在点之前就看见。
 * 一次性批量查询而不是逐条查：列表里可能几十条，N+1 会让打开回收站明显变慢。
 */
const linkedAgents = ref({})

/** 取某个条目的关联 Agent 名称（群没有这个概念，恒为空）。 */
function linkedAgentsOf(item) {
  if (!item?.id || isTeam(item)) return []
  return linkedAgents.value[item.id] || []
}

/** 悬停提示：列出会跟着被删掉的 Agent 名字。 */
function linkedTip(item) {
  const names = linkedAgentsOf(item)
  if (!names.length) return ''
  return `彻底删除这个会话会同时删除：${names.map((n) => `「${n}」`).join('、')}`
}

/**
 * 拉当前列表里各会话的关联 Agent。
 *
 * <p>失败不影响列表本身：只是少了那个提示标记，用户点彻底删除时仍会在确认框里看到。
 */
async function loadLinkedAgents() {
  const ids = (items.value || []).filter((s) => !isTeam(s) && s.id).map((s) => s.id)
  if (!ids.length) {
    linkedAgents.value = {}
    return
  }
  try {
    const res = await api.deletedSessionsLinkedAgents(ids)
    linkedAgents.value = res?.map || {}
  } catch (e) {
    console.warn('加载关联 Agent 失败:', e)
    linkedAgents.value = {}
  }
}

async function onPurge(item) {
  if (!item?.id || busyKey.value) return

  // 普通会话：先查「它转出了哪些 Agent」。彻底删除会连带删掉这些 Agent，
  // 所以必须在这里、在真正不可恢复的那一刻说清楚。
  //
  // 为什么不在「删除到回收站」那一步提示：那一步是可恢复的，
  // 而 Agent 删了回不来；在那时删 Agent 会让「恢复会话」得到残缺状态。
  // 变量名刻意不叫 linkedAgents：那是模块级的 ref（列表标记用），同名会让这里静默拿到 ref 而不是数组
  let purgeLinkedAgents = []
  if (!isTeam(item)) {
    try {
      const impact = await api.sessionDeleteImpact(item.id)
      purgeLinkedAgents = impact?.agents || []
    } catch (e) {
      // 查不到影响面不该阻止删除：退化成「不提示」，但服务端仍会联动
      console.warn('sessionDeleteImpact failed:', e)
    }
  }

  // 群的彻底删除会连工作目录一起递归删掉，措辞必须把这一点说清楚
  let detail = isTeam(item)
    ? `将永久删除这个项目群的全部记录：成员、聊天记录、任务、产物，以及它在磁盘上的工作目录。\n\n`
    : `将永久删除会话「${titleOf(item)}」及其全部对话记录，无法恢复。\n\n`

  if (purgeLinkedAgents.length) {
    const names = purgeLinkedAgents.map((n) => `「${n}」`).join('、')
    detail +=
      `这个会话已经转成了 Agent：${names}。\n` +
      '彻底删除会话会同时删除该 Agent、它名下的所有对话，以及它的知识库目录。\n\n'
  }

  const ok = await confirmDialog({
    title: purgeLinkedAgents.length ? '彻底删除（含 Agent）' : '彻底删除',
    message: `${detail}此操作不可恢复。确定彻底删除吗？`,
    danger: true,
    confirmText: '彻底删除',
  })
  if (!ok) return

  const key = `${item.kind}_${item.id}`
  busyKey.value = key
  try {
    let removedAgents = []
    if (isTeam(item)) {
      await api.purgeTeam(item.id)
    } else {
      const res = await api.purgeSession(item.id)
      removedAgents = res?.removedAgents || []
    }
    // 说明「连带删了什么」：否则用户发现 Agent 列表少了东西却不知道为什么
    if (removedAgents.length) {
      showMessage(
        `已彻底删除，并一并删除了 Agent ${removedAgents.map((n) => `「${n}」`).join('、')}`
      )
    } else {
      showMessage('已彻底删除')
    }
    items.value = items.value.filter((s) => !(s.id === item.id && s.kind === item.kind))
    emit('restored')
  } catch (e) {
    console.warn('purge failed:', e)
    showMessage(`彻底删除失败：${e.message}`, 'error')
  } finally {
    busyKey.value = null
  }
}

function onKeydown(e) {
  if (e.key === 'Escape' && props.open) {
    e.stopPropagation()
    emit('close')
  }
}

onMounted(() => window.addEventListener('keydown', onKeydown))
onBeforeUnmount(() => window.removeEventListener('keydown', onKeydown))
</script>

<template>
  <Teleport to="body">
    <Transition name="deleted-fade">
      <div v-if="open" class="deleted-mask" @click.self="emit('close')">
        <div class="deleted-card" role="dialog" aria-modal="true" aria-label="最近删除">
          <div class="deleted-head">
            <span class="deleted-icon"><AppIcon name="trash" :size="16" /></span>
            <span class="deleted-title">最近删除</span>
            <span class="deleted-sub">删掉的会话与项目群还能恢复，彻底删除后不可找回</span>
            <button class="deleted-close" title="关闭" @click="emit('close')">
              <AppIcon name="x" :size="15" />
            </button>
          </div>

          <div class="deleted-body">
            <div v-if="loading" class="deleted-hint">读取中…</div>
            <div v-else-if="!items.length" class="deleted-empty">
              <AppIcon name="trash" :size="22" />
              <p>最近删除是空的</p>
              <span>删除会话或项目群后会先出现在这里，可以随时恢复。</span>
            </div>
            <div v-else class="deleted-list">
              <div v-for="item in items" :key="`${item.kind}_${item.id}`" class="deleted-item">
                <div class="deleted-item-main">
                  <span class="deleted-item-title">
                    <!-- 类型标签：群与会话混在一屏，不标类型用户分不清这一条删的是什么 -->
                    <span class="deleted-item-kind" :class="`kind-${item.kind}`">{{
                      kindLabel(item)
                    }}</span>
                    {{ titleOf(item) }}
                  </span>
                  <span class="deleted-item-meta">
                    {{ item.time || '' }}
                    <template v-if="isTeam(item)"> · 含成员、消息、任务与产物</template>
                    <template v-else-if="item.workspacePath"> · 有工作区</template>
                    <!-- 提前告知「彻底删除会连带删掉 Agent」，而不是等点了才在确认框里看到。
                         这里只做提示，真正的拦住与文案在 onPurge 的确认框里。 -->
                    <template v-if="linkedAgentsOf(item).length">
                      ·
                      <span class="deleted-item-linked" :title="linkedTip(item)">
                        含 Agent {{ linkedAgentsOf(item).length }} 个
                      </span>
                    </template>
                  </span>
                </div>
                <div class="deleted-item-actions">
                  <button
                    class="deleted-btn primary"
                    :disabled="busyKey === `${item.kind}_${item.id}`"
                    @click="onRestore(item)"
                  >
                    恢复
                  </button>
                  <button
                    class="deleted-btn danger"
                    :disabled="busyKey === `${item.kind}_${item.id}`"
                    @click="onPurge(item)"
                  >
                    彻底删除
                  </button>
                </div>
              </div>
            </div>
          </div>
        </div>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.deleted-mask {
  position: fixed;
  inset: 0;
  z-index: 1200;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background: rgba(0, 0, 0, 0.42);
  backdrop-filter: blur(2px);
}

.deleted-card {
  width: 100%;
  max-width: 560px;
  max-height: min(72vh, 640px);
  display: flex;
  flex-direction: column;
  border-radius: var(--dsw-radius-lg);
  border: 1px solid var(--dsw-border);
  background: var(--dsw-bg-surface);
  box-shadow: 0 18px 48px rgba(0, 0, 0, 0.24);
  overflow: hidden;
}

.deleted-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 13px 14px;
  border-bottom: 1px solid var(--dsw-border);
}

.deleted-icon {
  display: inline-flex;
  color: var(--dsw-text-3);
}

.deleted-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--dsw-text-1);
  flex-shrink: 0;
}

.deleted-sub {
  flex: 1;
  min-width: 0;
  font-size: 12px;
  color: var(--dsw-text-3);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.deleted-close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  flex-shrink: 0;
}

.deleted-close:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.deleted-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
}

.deleted-hint {
  padding: 32px 0;
  text-align: center;
  font-size: 13px;
  color: var(--dsw-text-3);
}

.deleted-empty {
  padding: 44px 24px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  color: var(--dsw-text-3);
  text-align: center;
}

.deleted-empty p {
  margin: 4px 0 0;
  font-size: 13.5px;
  color: var(--dsw-text-2);
}

.deleted-empty span {
  font-size: 12px;
}

.deleted-list {
  padding: 6px;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.deleted-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 10px;
  border-radius: var(--dsw-radius-md);
}

.deleted-item:hover {
  background: var(--dsw-bg-hover);
}

.deleted-item-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.deleted-item-kind {
  display: inline-block;
  margin-right: 6px;
  padding: 1px 5px;
  border-radius: 4px;
  font-size: 10px;
  font-weight: 500;
  vertical-align: 1px;
}

/* 项目群与普通会话在视觉上就能分开：群是一个「整体」，删错了代价更大 */
.deleted-item-kind.kind-team {
  background: color-mix(in srgb, var(--dsw-accent) 16%, transparent);
  color: var(--dsw-accent-hover);
}

.deleted-item-kind.kind-session {
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-3);
}

.deleted-item-title {
  font-size: 13.5px;
  color: var(--dsw-text-1);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.deleted-item-meta {
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

/* 「含 Agent N 个」标记：提示彻底删除会连带删掉 Agent。
   用轻量的圆角底而不是醒目告警色——它不是错误，只是一条需要知道的后果。 */
.deleted-item-linked {
  padding: 0 5px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-amber-soft, rgba(240, 178, 63, 0.13));
  color: var(--dsw-amber, #d99a2b);
  font-size: 11px;
  line-height: 16px;
  cursor: help;
}

.deleted-item-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.deleted-btn {
  height: 28px;
  padding: 0 11px;
  border-radius: var(--dsw-radius-sm);
  font-size: 12.5px;
  border: 1px solid var(--dsw-border);
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-2);
  transition: all 0.13s;
}

.deleted-btn:hover:not(:disabled) {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.deleted-btn.primary {
  color: var(--dsw-accent-hover);
  border-color: var(--dsw-border-accent);
}

.deleted-btn.danger {
  color: var(--dsw-red, #e5484d);
}

.deleted-btn.danger:hover:not(:disabled) {
  background: var(--dsw-red-soft, rgba(229, 72, 77, 0.12));
  border-color: var(--dsw-red, #e5484d);
}

.deleted-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.deleted-fade-enter-active,
.deleted-fade-leave-active {
  transition: opacity 0.16s ease;
}

.deleted-fade-enter-from,
.deleted-fade-leave-to {
  opacity: 0;
}

@media (max-width: 560px) {
  .deleted-mask {
    padding: 12px;
    align-items: flex-end;
  }

  .deleted-card {
    max-height: 80vh;
  }

  .deleted-sub {
    display: none;
  }
}
</style>
