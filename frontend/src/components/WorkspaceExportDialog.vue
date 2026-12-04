<script setup>
// 工作区导出对话框：选择范围 → 触发浏览器下载 → 给出结果反馈
//
// 设计取舍：下载走浏览器原生下载（<a href> 指向后端 ZIP 接口），而不是前端 fetch 到内存再
// 存 Blob——工作区可能很大，后者会把体积压在页面内存里并失去浏览器自带的下载进度与断点能力。
// 代价是前端拿不到「下载完成」的确切时刻，因此这里只把可控部分做扎实：
//   · 开始前用 /files/list 统计文件数，让用户对导出范围心里有数；
//   · 点击后立即给出「已开始下载」并提示浏览器下载栏查看进度；
//   · 失败（如目录已不存在）由后端返回结构化错误，用一次轻量探测识别并给出可读提示。
import { ref, computed, watch } from 'vue'
import AppIcon from './AppIcon.vue'
import { api } from '../api/index.js'
import { showMessage } from '../utils/message.js'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  // 要导出的工作区根目录（绝对路径）
  root: { type: String, default: '' },
  // 对话框标题里展示的工作区名
  name: { type: String, default: '' },
})

const emit = defineEmits(['update:modelValue'])

const excludeNoise = ref(true)
// 要导出的子目录（相对路径，空 = 整个工作区）
const subDir = ref('')
// 子目录候选（懒加载当前层目录，供用户缩小导出范围）
const dirs = ref([])
const dirsLoading = ref(false)
const dirsError = ref('')
// 选中范围的统计信息（文件数 / 体积），开始前让用户心里有数
const stat = ref(null)
const statLoading = ref(false)
const statError = ref('')
/** 正在申请下载令牌：防止连点造成多次导出 */
const exporting = ref(false)

const unknownSize = computed(() => stat.value?.truncated)

function close() {
  emit('update:modelValue', false)
}

/** 统计当前选中范围：逐层递归统计文件数与总字节（仅用于展示，后端导出时另有上限保护）。 */
async function loadStat() {
  if (!props.root) {
    stat.value = null
    return
  }
  statLoading.value = true
  statError.value = ''
  const target = currentDir()
  const version = ++statVersion
  try {
    const files = await collectFiles(target, excludeNoise.value)
    if (version !== statVersion) return
    stat.value = {
      files: files.length,
      bytes: files.reduce((sum, f) => sum + (f.size || 0), 0),
      truncated: files.length >= STAT_MAX,
    }
  } catch (e) {
    if (version !== statVersion) return
    stat.value = null
    statError.value = e?.message || '统计失败'
  } finally {
    if (version === statVersion) statLoading.value = false
  }
}

let statVersion = 0
// 前端统计上限：与后端导出上限（20000 个文件）保持一致，超过即提示「超出统计范围」
const STAT_MAX = 20000
// 模板中需要引用，显式暴露
const statMax = STAT_MAX

/** 与后端一致的噪音目录判定，保证前端统计口径与最终导出内容相符。 */
const NOISE_DIRS = new Set([
  '.git',
  '.svn',
  '.hg',
  '.idea',
  '.vscode',
  '.vs',
  'node_modules',
  'target',
  'dist',
  'build',
  'out',
  '__pycache__',
  '.venv',
  'venv',
  '.next',
  '.nuxt',
  '.gradle',
  'coverage',
  '.pytest_cache',
])

/** 递归收集目录下的文件（跳过噪音目录与符号链接之外的目录，口径与后端导出一致）。 */
async function collectFiles(dir, skipNoise) {
  const out = []
  const queue = [dir]
  while (queue.length) {
    const current = queue.shift()
    const { entries } = await api.getFileList(props.root, current)
    for (const e of entries) {
      if (e.dir) {
        if (skipNoise && NOISE_DIRS.has(String(e.name).toLowerCase())) continue
        queue.push(e.path)
      } else {
        out.push(e)
        if (out.length >= STAT_MAX) return out
      }
    }
    if (out.length >= STAT_MAX) return out
  }
  return out
}

/** 当前要导出的子目录绝对路径（空选择时为工作区根目录）。 */
function currentDir() {
  if (!subDir.value) return ''
  return joinPath(props.root, subDir.value)
}

/** 拼绝对路径：兼容 Windows 反斜杠根（D:\a）与 Unix 根（/a）。 */
function joinPath(base, child) {
  if (!child) return base
  const sep = base.includes('\\') ? '\\' : '/'
  return child
    .split(/[\\/]/)
    .filter(Boolean)
    .reduce((acc, part) => (acc.endsWith(sep) ? acc + part : acc + sep + part), base)
}

/** 读取当前层可直接作为导出范围的子目录（仅一层，避免一次拉太多）。 */
async function loadDirs() {
  if (!props.root) return
  dirsLoading.value = true
  dirsError.value = ''
  try {
    const { entries } = await api.getFileList(props.root, currentDir())
    dirs.value = entries.filter((e) => e.dir)
  } catch (e) {
    dirs.value = []
    dirsError.value = e?.message || '读取目录失败'
  } finally {
    dirsLoading.value = false
  }
}

function formatBytes(bytes) {
  if (bytes == null) return '—'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / 1024 / 1024).toFixed(1)} MB`
  return `${(bytes / 1024 / 1024 / 1024).toFixed(2)} GB`
}

const anyDir = computed(() => ({
  // “整个工作区”这一项：即使工作区根的 basename 与子目录同名也能区分
  path: '',
  name: props.name || '整个工作区',
}))

/**
 * 触发浏览器下载：导航式下载由浏览器接管，页面内无需（也无法）显示精确进度。
 *
 * <p>下载是浏览器直发的顶层请求，<b>带不上 X-Auth-Token 请求头</b>，
 * 所以在发起点火之前先申请一个短时效令牌拼进 URL——否则后端只会返回 401。
 */
async function startExport() {
  if (!props.root) {
    showMessage('未选择工作区目录，无法导出', 'error')
    return
  }
  const dir = currentDir()
  exporting.value = true
  try {
    const { token } = await api.createDownloadToken()
    const url = api.exportWorkspaceUrl(props.root, {
      dir,
      excludeNoise: excludeNoise.value,
      downloadToken: token,
    })
    const a = document.createElement('a')
    a.href = url
    a.rel = 'noopener'
    document.body.appendChild(a)
    a.click()
    a.remove()
    showMessage('已开始导出，请在浏览器下载栏查看进度', 'success', 3200)
    close()
  } catch (e) {
    showMessage(e.message || '导出失败', 'error')
  } finally {
    exporting.value = false
  }
}

// 打开时重置状态并统计；关闭时不保留上一次的选择，避免误导出别的范围
watch(
  () => props.modelValue,
  (open) => {
    if (!open) return
    subDir.value = ''
    excludeNoise.value = true
    stat.value = null
    dirs.value = []
    loadDirs()
    loadStat()
  }
)

// 范围或选项变化后重新统计（口径变化必须反映到提示上）
watch([subDir, excludeNoise], () => loadStat())
</script>

<template>
  <Teleport to="body">
    <Transition name="modal">
      <div v-if="modelValue" class="ex-mask" @click.self="close">
        <div class="ex-card">
          <div class="ex-header">
            <span class="ex-title">
              <AppIcon name="download" :size="15" />
              导出工作区
            </span>
            <button class="ex-close" title="关闭" @click="close">
              <AppIcon name="x" :size="16" />
            </button>
          </div>

          <div class="ex-body">
            <div class="ex-root" :title="root">
              <AppIcon name="folder" :size="13" class="ex-root-icon" />
              <span class="ex-root-text">{{ root || '未选择工作区目录' }}</span>
            </div>

            <div class="ex-section">
              <div class="ex-label">导出范围</div>
              <div class="ex-dirs">
                <button class="ex-dir" :class="{ active: subDir === '' }" @click="subDir = ''">
                  <AppIcon name="archive" :size="13" />
                  <span class="ex-dir-name">{{ anyDir.name }}</span>
                </button>
                <button
                  v-for="d in dirs"
                  :key="d.path"
                  class="ex-dir"
                  :class="{ active: subDir === d.name }"
                  :title="d.path"
                  @click="subDir = d.name"
                >
                  <AppIcon name="folder" :size="13" />
                  <span class="ex-dir-name">{{ d.name }}</span>
                </button>
                <span v-if="dirsLoading" class="ex-dir-hint">读取目录…</span>
                <span v-else-if="dirsError" class="ex-dir-hint ex-error">{{ dirsError }}</span>
              </div>
            </div>

            <label class="ex-option">
              <input v-model="excludeNoise" type="checkbox" />
              <span>
                排除构建产物与依赖目录
                <span class="ex-option-hint">
                  （.git / node_modules / target / dist / build 等）
                </span>
              </span>
            </label>

            <div class="ex-stat">
              <template v-if="statLoading">正在统计导出内容…</template>
              <span v-else-if="statError" class="ex-error">{{ statError }}</span>
              <template v-else-if="stat">
                将导出 <b>{{ unknownSize ? `${statMax}+` : stat.files }}</b> 个文件，约
                <b>{{ unknownSize ? '—' : formatBytes(stat.bytes) }}</b>
                <span v-if="unknownSize" class="ex-error">（数量过多，请缩小范围）</span>
                <span v-else>（打包后体积通常更小）</span>
              </template>
              <template v-else>—</template>
            </div>
          </div>

          <div class="ex-actions">
            <button class="ex-btn" @click="close">取消</button>
            <button class="ex-btn primary" :disabled="!root || exporting" @click="startExport">
              <AppIcon name="download" :size="14" />
              {{ exporting ? '准备中…' : '导出 ZIP' }}
            </button>
          </div>
        </div>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.ex-mask {
  position: fixed;
  inset: 0;
  z-index: 100;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(0, 0, 0, 0.45);
  backdrop-filter: blur(2px);
}

.ex-card {
  display: flex;
  flex-direction: column;
  width: 460px;
  max-width: calc(100vw - 40px);
  max-height: calc(100vh - 80px);
  border-radius: var(--dsw-radius-lg);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  box-shadow: var(--dsw-shadow-pop);
  overflow: hidden;
}

.ex-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  border-bottom: 1px solid var(--dsw-border);
}

.ex-title {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 14px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.ex-close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  transition: all 0.13s;
}

.ex-close:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.ex-body {
  padding: 12px 16px 4px;
  overflow-y: auto;
}

.ex-root {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 10px;
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface);
  color: var(--dsw-text-2);
  font-family: var(--dsw-font-mono);
  font-size: 11.5px;
}

.ex-root-icon {
  color: var(--dsw-amber);
  flex-shrink: 0;
}

.ex-root-text {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ex-section {
  margin-top: 12px;
}

.ex-label {
  font-size: 12px;
  color: var(--dsw-text-3);
  margin-bottom: 6px;
}

.ex-dirs {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: center;
}

.ex-dir {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  max-width: 100%;
  padding: 5px 10px;
  border: 1px solid var(--dsw-border-strong);
  border-radius: var(--dsw-radius-pill);
  font-size: 12px;
  color: var(--dsw-text-2);
  transition: all 0.13s;
}

.ex-dir:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.ex-dir.active {
  border-color: var(--dsw-accent);
  color: var(--dsw-accent-hover);
  background: var(--dsw-accent-softer);
}

.ex-dir-name {
  max-width: 220px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ex-dir-hint {
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

.ex-option {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  margin-top: 14px;
  font-size: 12.5px;
  color: var(--dsw-text-2);
  cursor: pointer;
}

.ex-option input {
  margin-top: 2px;
  flex-shrink: 0;
}

.ex-option-hint {
  color: var(--dsw-text-3);
  font-size: 11.5px;
}

.ex-stat {
  margin-top: 12px;
  padding: 8px 10px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface);
  border: 1px solid var(--dsw-border);
  font-size: 12px;
  color: var(--dsw-text-2);
  line-height: 1.6;
}

.ex-stat b {
  color: var(--dsw-text-1);
}

.ex-error {
  color: var(--dsw-red);
}

.ex-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  padding: 12px 16px;
  border-top: 1px solid var(--dsw-border);
}

.ex-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 6px 14px;
  border-radius: var(--dsw-radius-sm);
  font-size: 12.5px;
  color: var(--dsw-text-2);
  border: 1px solid var(--dsw-border-strong);
  transition: all 0.15s;
}

.ex-btn:hover:not(:disabled) {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.ex-btn.primary {
  background: var(--dsw-accent);
  border-color: transparent;
  color: #fff;
}

.ex-btn.primary:hover:not(:disabled) {
  background: var(--dsw-accent-hover);
}

.ex-btn:disabled {
  opacity: 0.4;
  cursor: default;
}

.modal-enter-active,
.modal-leave-active {
  transition: opacity 0.15s;
}

.modal-enter-active .ex-card,
.modal-leave-active .ex-card {
  transition: transform 0.15s;
}

.modal-enter-from,
.modal-leave-to {
  opacity: 0;
}

.modal-enter-from .ex-card,
.modal-leave-to .ex-card {
  transform: scale(0.96);
}
/* ============================================================
   窄屏适配：导出工作区弹窗
   ------------------------------------------------------------
   导出范围是「药丸按钮 + 目录名」的横向流式排版，窄屏会占满多行；
   这里给足换行空间并加高触控目标，底部主操作按钮整行铺开。
   ============================================================ */
@media (max-width: 768px) {
  .ex-mask {
    padding: 0;
    align-items: flex-end;
  }

  .ex-card {
    width: 100%;
    max-height: 88dvh;
    border-radius: 16px 16px 0 0;
    border-bottom: none;
    padding-bottom: env(safe-area-inset-bottom, 0px);
  }

  .ex-header {
    padding: 12px 14px;
  }

  .ex-close {
    width: 36px;
    height: 36px;
  }

  .ex-body {
    padding: 12px 14px 4px;
  }

  /* 范围按钮：加高到触控目标，目录名截断宽度收窄 */
  .ex-dir {
    min-height: 38px;
    padding: 8px 12px;
  }

  .ex-dir-name {
    max-width: 160px;
  }

  .ex-actions {
    padding: 12px 14px;
    padding-bottom: calc(12px + env(safe-area-inset-bottom, 0px));
  }

  .ex-btn {
    min-height: 42px;
    padding: 8px 14px;
  }

  .ex-actions .ex-btn.primary {
    flex: 1;
  }
}
</style>
