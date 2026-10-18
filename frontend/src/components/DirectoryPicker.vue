<script setup>
// 文件夹选择器：通过后端目录浏览接口逐层导航，选择真实绝对路径
// （浏览器本身无法获取本地文件夹绝对路径，故由后端列目录、前端选择后回填）
import { ref, computed, watch } from 'vue'
import AppIcon from './AppIcon.vue'
import { api } from '../api/index.js'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
})
const emit = defineEmits(['update:modelValue', 'select'])

const current = ref('') // 当前浏览的绝对路径；空串表示位于根视图（盘符列表）
const dirs = ref([])
const parent = ref(null) // null=无更上层；''=上一级是根视图；其他=上级绝对路径
const drives = ref([])
const loading = ref(false)
const error = ref('')

async function load(path) {
  loading.value = true
  error.value = ''
  try {
    const data = await api.browseWorkspaceDirs(path)
    current.value = data.path
    dirs.value = data.dirs
    parent.value = data.parent
    drives.value = data.drives || []
  } catch (e) {
    error.value = e.message
  } finally {
    loading.value = false
  }
}

function open(p) {
  load(p || '')
}

function enter(dir) {
  load(dir)
}

function goUp() {
  // 已位于根视图（parent === null）时按钮置灰，不会走到这里
  if (parent.value === null) return
  load(parent.value || '')
}

const pathLabel = computed(() => {
  if (current.value) return current.value
  return drives.value.length ? '根目录（请选择盘符进入）' : '（未选择目录）'
})

function selectCurrent() {
  if (!current.value) return
  emit('select', current.value)
}

function close() {
  emit('update:modelValue', false)
}

/** 取路径末尾目录名（用于展示 / 自动命名）。 */
function baseName(path) {
  const parts = path.split(/[\\/]/).filter(Boolean)
  return parts.length ? parts[parts.length - 1] : path
}

watch(
  () => props.modelValue,
  (v) => {
    if (v) open('')
  }
)
</script>

<template>
  <Teleport to="body">
    <Transition name="modal">
      <div v-if="modelValue" class="dp-mask" @click.self="close">
        <div class="dp-card">
          <div class="dp-header">
            <span class="dp-title">选择文件夹</span>
            <button class="dp-close" title="关闭" @click="close">
              <AppIcon name="x" :size="16" />
            </button>
          </div>

          <div class="dp-path" :title="current || '根目录'">
            <AppIcon name="folder" :size="14" class="dp-path-icon" />
            <span class="dp-path-text">{{ pathLabel }}</span>
          </div>

          <div class="dp-list">
            <div v-if="loading" class="dp-hint">加载中…</div>
            <div v-else-if="error" class="dp-hint dp-error">{{ error }}</div>

            <!-- 文件系统根（Windows 盘符） -->
            <template v-else-if="drives.length">
              <button v-for="d in drives" :key="d" class="dp-item" @click="enter(d)">
                <AppIcon name="folder" :size="15" class="dp-item-icon" />
                <span class="dp-item-name">{{ d }}</span>
              </button>
            </template>

            <template v-else>
              <button v-if="dirs.length === 0" class="dp-hint" disabled>（无子文件夹）</button>
              <button v-for="d in dirs" :key="d" class="dp-item" @click="enter(d)">
                <AppIcon name="folder" :size="15" class="dp-item-icon" />
                <span class="dp-item-name">{{ baseName(d) }}</span>
              </button>
            </template>
          </div>

          <div class="dp-actions">
            <button class="dp-btn" :disabled="parent === null" @click="goUp">上一级</button>
            <span class="dp-spacer"></span>
            <button class="dp-btn" @click="close">取消</button>
            <button class="dp-btn primary" :disabled="!current" @click="selectCurrent">
              选择此文件夹
            </button>
          </div>
        </div>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.dp-mask {
  position: fixed;
  inset: 0;
  z-index: 100;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(0, 0, 0, 0.45);
  backdrop-filter: blur(2px);
}

.dp-card {
  display: flex;
  flex-direction: column;
  width: 460px;
  max-width: calc(100vw - 40px);
  height: 420px;
  max-height: calc(100vh - 80px);
  border-radius: var(--dsw-radius-lg);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  box-shadow: var(--dsw-shadow-pop);
  overflow: hidden;
}

.dp-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  border-bottom: 1px solid var(--dsw-border);
}

.dp-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.dp-close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  transition: all 0.13s;
}

.dp-close:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.dp-path {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 10px 12px 6px;
  padding: 6px 10px;
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface);
  color: var(--dsw-text-2);
  font-family: var(--dsw-font-mono);
  font-size: 12px;
}

.dp-path-icon {
  color: var(--dsw-amber);
  flex-shrink: 0;
}

.dp-path-text {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.dp-list {
  flex: 1;
  overflow-y: auto;
  margin: 0 8px;
  padding: 4px;
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface);
}

.dp-item {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 7px 9px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-2);
  font-size: 13px;
  text-align: left;
  transition: all 0.13s;
}

.dp-item:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.dp-item-icon {
  color: var(--dsw-amber);
  flex-shrink: 0;
}

.dp-item-name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.dp-hint {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 100%;
  padding: 24px 0;
  font-size: 12.5px;
  color: var(--dsw-text-3);
}

.dp-hint.dp-error {
  color: var(--dsw-red);
}

.dp-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 14px;
  border-top: 1px solid var(--dsw-border);
}

.dp-spacer {
  flex: 1;
}

.dp-btn {
  padding: 6px 14px;
  border-radius: var(--dsw-radius-sm);
  font-size: 12.5px;
  color: var(--dsw-text-2);
  border: 1px solid var(--dsw-border-strong);
  background: transparent;
  transition: all 0.15s;
}

.dp-btn:hover:not(:disabled) {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.dp-btn.primary {
  background: var(--dsw-accent);
  border-color: transparent;
  color: #fff;
}

.dp-btn.primary:hover:not(:disabled) {
  background: var(--dsw-accent-hover);
}

.dp-btn:disabled {
  opacity: 0.4;
  cursor: default;
}

.modal-enter-active,
.modal-leave-active {
  transition: opacity 0.15s;
}

.modal-enter-active .dp-card,
.modal-leave-active .dp-card {
  transition: transform 0.15s;
}

.modal-enter-from,
.modal-leave-to {
  opacity: 0;
}

.modal-enter-from .dp-card,
.modal-leave-to .dp-card {
  transform: scale(0.96);
}
/* ============================================================
   窄屏适配（断点与 src/utils/device.js 保持一致）
   ------------------------------------------------------------
   目录选择器是手机上「选工作区」的必经步骤，必须能顺畅点选：
   弹窗贴底满宽、列表项加高到 44px 触控目标、底部按钮整行铺开。
   同时高度用 dvh：iOS 地址栏收放时不会把「选择此文件夹」按钮挤到屏外。
   ============================================================ */
@media (max-width: 768px) {
  .dp-mask {
    padding: 0;
    align-items: flex-end;
  }

  .dp-card {
    width: 100%;
    height: 88dvh;
    max-height: 88dvh;
    border-radius: 16px 16px 0 0;
    border-bottom: none;
    padding-bottom: env(safe-area-inset-bottom, 0px);
  }

  .dp-header {
    padding: 12px 14px;
  }

  .dp-close {
    width: 36px;
    height: 36px;
  }

  .dp-path {
    margin: 10px 12px 6px;
  }

  /* 列表项加高：手机上 7px 内边距的条目很容易误点 */
  .dp-item {
    min-height: 44px;
    padding: 10px 12px;
    font-size: 14px;
  }

  .dp-actions {
    gap: 6px;
    padding: 10px 12px;
  }

  .dp-btn {
    min-height: 42px;
    padding: 8px 14px;
  }

  .dp-actions .dp-btn.primary {
    flex: 1; /* 主操作占满剩余宽度，拇指好按 */
  }
}
</style>
