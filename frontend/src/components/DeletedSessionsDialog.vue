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
// 正在处理的会话 id：按行禁用按钮，避免同一行被连点两次
const busyId = ref(null)

async function load() {
  loading.value = true
  try {
    const res = await api.getDeletedSessions()
    items.value = res?.items || []
  } catch (e) {
    console.warn('getDeletedSessions failed:', e)
    showMessage(e.message || '读取最近删除失败', 'error')
    items.value = []
  } finally {
    loading.value = false
  }
}

// 每次打开都重新拉：其他标签页/窗口可能刚删了东西进来
watch(
  () => props.open,
  (open) => {
    if (open) load()
  }
)

async function onRestore(item) {
  if (!item?.id || busyId.value) return
  busyId.value = item.id
  try {
    await api.restoreSession(item.id)
    showMessage(`已恢复会话「${item.title || '新会话'}」`)
    items.value = items.value.filter((s) => s.id !== item.id)
    // 通知父组件刷新会话列表，恢复的会话要立刻出现在侧栏
    emit('restored')
  } catch (e) {
    console.warn('restoreSession failed:', e)
    showMessage(`恢复失败：${e.message}`, 'error')
  } finally {
    busyId.value = null
  }
}

async function onPurge(item) {
  if (!item?.id || busyId.value) return
  const ok = await confirmDialog({
    title: '彻底删除',
    message:
      `将永久删除会话「${item.title || '新会话'}」及其全部对话记录，无法恢复。\n\n` +
      '如果只是想让它从侧栏消失，用「恢复」旁边的删除就已经够了。确定彻底删除吗？',
    danger: true,
    confirmText: '彻底删除',
  })
  if (!ok) return
  busyId.value = item.id
  try {
    await api.purgeSession(item.id)
    showMessage('已彻底删除')
    items.value = items.value.filter((s) => s.id !== item.id)
  } catch (e) {
    console.warn('purgeSession failed:', e)
    showMessage(`彻底删除失败：${e.message}`, 'error')
  } finally {
    busyId.value = null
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
            <span class="deleted-sub">删掉的会话还能恢复，彻底删除后不可找回</span>
            <button class="deleted-close" title="关闭" @click="emit('close')">
              <AppIcon name="x" :size="15" />
            </button>
          </div>

          <div class="deleted-body">
            <div v-if="loading" class="deleted-hint">读取中…</div>
            <div v-else-if="!items.length" class="deleted-empty">
              <AppIcon name="trash" :size="22" />
              <p>最近删除是空的</p>
              <span>删除会话后会先出现在这里，可以随时恢复。</span>
            </div>
            <div v-else class="deleted-list">
              <div v-for="item in items" :key="item.id" class="deleted-item">
                <div class="deleted-item-main">
                  <span class="deleted-item-title">{{ item.title || '新会话' }}</span>
                  <span class="deleted-item-meta">
                    {{ item.time || '' }}
                    <template v-if="item.workspacePath"> · 有工作区</template>
                  </span>
                </div>
                <div class="deleted-item-actions">
                  <button
                    class="deleted-btn primary"
                    :disabled="busyId === item.id"
                    @click="onRestore(item)"
                  >
                    恢复
                  </button>
                  <button
                    class="deleted-btn danger"
                    :disabled="busyId === item.id"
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
