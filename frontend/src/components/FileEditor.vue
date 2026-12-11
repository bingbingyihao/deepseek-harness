<script setup>
// VSCode 风格文件编辑器页（路由 /editor?root=<绝对路径>）：
// 左侧目录树（懒加载）→ 点击文件打开标签 → Monaco 编辑 → Ctrl+S / 按钮保存
// 主题跟随全局深浅色（CSS 变量 + monaco dsw-* 主题）
import { ref, reactive, computed, watch, nextTick, onMounted, onBeforeUnmount } from 'vue'
import AppIcon from './AppIcon.vue'
import FileTreeNode from './FileTreeNode.vue'
import DirectoryPicker from './DirectoryPicker.vue'
import { api } from '../api/index.js'
import { monaco, editorThemeFor } from '../utils/monaco.js'
import { getTheme, setTheme } from '../utils/theme.js'
import { showMessage } from '../utils/message.js'
import { confirmDialog } from '../utils/modal.js'
import { isImagePath } from '../utils/file.js'
import { useIsMobile } from '../utils/device.js'

const props = defineProps({
  // 新标签页打开时从 URL query 带入的工作区根目录（绝对路径）；为空则先让用户选文件夹
  initialRoot: { type: String, default: '' },
})

// ---------- 目录树状态 ----------
const root = ref('')
const rootNode = ref(null)
const rootLoading = ref(false)
const rootError = ref('')
const pickerOpen = ref(false)
const showHidden = ref(false) // 是否显示隐藏/构建产物目录

// ---------- 窄屏（≤768px）：文件树改为抽屉 ----------
// 编辑器是「活动栏 42px + 文件树 240px + 主区」的三栏结构，手机上按固定宽度排下来
// 主区只剩不到 90px，Monaco 基本不可用。因此窄屏下把文件树收进抽屉，主区占满。
const isMobile = useIsMobile()
const treeOpen = ref(false)
/** 窄屏下选中文件后自动收起文件树，把整屏让给编辑区。 */
function openFileAndClose(node) {
  treeOpen.value = false
  openFile(node)
}

// 与 AI 工具一致：默认折叠这些高频大目录，避免误展开造成卡顿
const NOISE_DIRS = new Set([
  '.git',
  '.idea',
  '.svn',
  'node_modules',
  'target',
  'dist',
  'build',
  '.venv',
  'venv',
  '__pycache__',
])

function baseName(path) {
  const parts = String(path).split(/[\\/]/).filter(Boolean)
  return parts.length ? parts[parts.length - 1] : path
}

function toNode(e) {
  return reactive({
    name: e.name,
    path: e.path,
    dir: e.dir,
    size: e.size || 0,
    expanded: false,
    loading: false,
    error: '',
    children: null,
  })
}

function filterEntry(e) {
  if (!e.dir) return true
  if (NOISE_DIRS.has(e.name)) return showHidden.value
  if (e.name.startsWith('.')) return showHidden.value
  return true
}

/** 加载某个目录节点的直接子节点（FileTreeNode 懒加载调用）。 */
async function loadDir(node) {
  const { entries } = await api.getFileList(root.value, node.path)
  node.children = entries.filter(filterEntry).map(toNode)
}

function syncUrl(path) {
  const url = new URL(location.href)
  if (path) url.searchParams.set('root', path)
  else url.searchParams.delete('root')
  history.replaceState(null, '', url.toString())
}

async function loadRoot(path) {
  const version = ++rootVersion
  rootLoading.value = true
  rootError.value = ''
  try {
    const { entries } = await api.getFileList(path, '')
    if (version !== rootVersion) return // 读取期间目录又被切换，丢弃过期结果
    disposeAllModels()
    tabs.value = []
    activePath.value = ''
    root.value = path
    const node = toNode({ name: baseName(path), path, dir: true })
    node.children = entries.filter(filterEntry).map(toNode)
    node.expanded = true
    rootNode.value = node
    syncUrl(path)
  } catch (e) {
    if (version !== rootVersion) return
    rootError.value = e?.message || '无法打开该目录'
    rootNode.value = null
    root.value = ''
  } finally {
    if (version === rootVersion) rootLoading.value = false
  }
}

function refreshRoot() {
  if (root.value) loadRoot(root.value)
}

function collapseAll() {
  const walk = (node) => {
    if (!node.children) return
    for (const c of node.children) {
      c.expanded = false
      walk(c)
    }
  }
  if (rootNode.value) walk(rootNode.value)
}

function pickRoot(path) {
  pickerOpen.value = false
  loadRoot(path)
}

// ---------- 打开文件与标签 ----------
// tab.kind：text=Monaco 文本编辑；image=图片只读预览
const tabs = ref([]) // { path, name, language, content, dirty, kind? }
const activePath = ref('')
const activeTab = computed(() => tabs.value.find((t) => t.path === activePath.value) || null)
const isImageTab = computed(() => !!activeTab.value && activeTab.value.kind === 'image')

// 正在异步读取的文件路径（防止连点同一文件并发 readFile 导致重复标签 / monaco 重复建模型）
const openingFiles = new Set()
// 目录切换版本号：切换目录后丢弃此前在途的旧目录读取结果
let rootVersion = 0

/**
 * 图片预览用的短时效下载令牌。
 *
 * <p>为什么需要：{@code <img src>} 是浏览器直发请求，带不上 X-Auth-Token 请求头，
 * 只认请求头就会 401。令牌在「打开图片」时异步获取并缓存在这里，
 * computed 只负责拼 URL（computed 不能 await）。
 */
const imageToken = ref('')
/** 令牌获取的乐观有效期（后端给 60 秒，这里留出余量避免临界过期） */
const IMAGE_TOKEN_TTL_MS = 50000
let imageTokenAt = 0

/** 取一个仍在有效期内的图片预览令牌；过期或未取过则重新申请。 */
async function ensureImageToken() {
  if (imageToken.value && Date.now() - imageTokenAt < IMAGE_TOKEN_TTL_MS) return imageToken.value
  const { token } = await api.createDownloadToken()
  imageToken.value = token || ''
  imageTokenAt = Date.now()
  return imageToken.value
}

/** 图片标签预览地址：root/path 由后端限在工作区内，version 用于「重新加载」时绕过浏览器缓存。 */
const imageUrl = computed(() => {
  const tab = activeTab.value
  if (!tab || tab.kind !== 'image') return ''
  let url = api.filePreviewUrl(root.value, tab.path, imageToken.value)
  if (tab.version) url += `&t=${tab.version}`
  return url
})

async function openFile(node) {
  if (!root.value) return
  const exist = tabs.value.find((t) => t.path === node.path)
  if (exist) {
    activePath.value = node.path
    return
  }
  if (isImagePath(node.path)) {
    openImageTab(node)
    return
  }
  if (openingFiles.has(node.path)) return // 同文件读取中（连点），忽略本次
  openingFiles.add(node.path)
  const version = rootVersion
  try {
    const data = await api.readFile(root.value, node.path)
    if (version !== rootVersion) return // 读取期间目录被切换，丢弃旧目录结果
    tabs.value.push(
      reactive({
        kind: 'text',
        path: node.path,
        name: data.name || baseName(node.path),
        language: languageFor(node.path),
        content: data.content || '',
        dirty: false,
      })
    )
    activePath.value = node.path
  } catch (e) {
    showMessage(e?.message || '读取文件失败', 'error')
  } finally {
    openingFiles.delete(node.path)
  }
}

/** 打开图片预览标签：不做文本读取，仅记录路径供 <img> 只读展示。 */
async function openImageTab(node) {
  // 先把下载令牌准备好再插入标签：否则 computed 会拼出一个没有令牌的 URL，
  // <img> 立刻发起请求并拿到 401，用户看到「无法加载图片」再点重试才好。
  try {
    await ensureImageToken()
  } catch (e) {
    showMessage(e.message || '图片预览需要重新登录', 'error')
    return
  }
  tabs.value.push(
    reactive({
      kind: 'image',
      path: node.path,
      name: node.name || baseName(node.path),
      size: node.size || 0,
      language: '',
      content: '',
      dirty: false,
      version: 0, // 重新加载时 +1 绕过浏览器缓存
      imgError: false,
      imgInfo: null, // { w, h }：图片加载成功后的原始尺寸
    })
  )
  activePath.value = node.path
}

function onImageLoad(e) {
  const tab = activeTab.value
  if (!tab || tab.kind !== 'image') return
  tab.imgError = false
  tab.imgInfo = { w: e.target.naturalWidth || 0, h: e.target.naturalHeight || 0 }
}

function onImageError() {
  const tab = activeTab.value
  if (!tab || tab.kind !== 'image') return
  tab.imgError = true
  tab.imgInfo = null
}

async function reloadImageTab() {
  const tab = activeTab.value
  if (!tab || tab.kind !== 'image') return
  // 重新申请令牌：上一次的令牌可能已过期（用户可能很久之后才点「重试」），
  // 不刷新的话重试仍然是 401。
  try {
    await ensureImageToken()
  } catch (e) {
    showMessage(e.message || '图片预览需要重新登录', 'error')
    return
  }
  tab.version++
  tab.imgError = false
  tab.imgInfo = null
  flashStatus(`已刷新 ${tab.name}`)
}

function tabUri(tab) {
  return monaco.Uri.file(tab.path).toString()
}

function findTabByModel(model) {
  const uri = model.uri.toString()
  return tabs.value.find((t) => tabUri(t) === uri) || null
}

async function closeTab(tab) {
  if (tab.dirty) {
    const ok = await confirmDialog({
      title: '关闭文件',
      message: `「${tab.name}」有未保存的修改，关闭将丢失这些修改。`,
      danger: true,
      confirmText: '放弃修改并关闭',
    })
    if (!ok) return
  }
  disposeModel(tab.path)
  const idx = tabs.value.indexOf(tab)
  if (idx >= 0) tabs.value.splice(idx, 1)
  if (activePath.value === tab.path) {
    activePath.value = tabs.value[Math.min(Math.max(idx, 0), tabs.value.length - 1)]?.path || ''
  }
}

function reloadActive() {
  const tab = activeTab.value
  if (!tab) return
  if (tab.kind === 'image') {
    reloadImageTab()
    return
  }
  if (tab.dirty) {
    confirmDialog({
      title: '重新加载',
      message: `「${tab.name}」有未保存的修改，重新加载将丢失这些修改。`,
      danger: true,
      confirmText: '放弃修改并重新加载',
    }).then((ok) => {
      if (ok) doReload(tab)
    })
    return
  }
  doReload(tab)
}

async function doReload(tab) {
  try {
    const data = await api.readFile(root.value, tab.path)
    disposeModel(tab.path)
    tab.content = data.content || ''
    tab.dirty = false
    if (activePath.value === tab.path) setEditorModel(tab)
    showMessage(`已重新加载 ${tab.name}`)
  } catch (e) {
    showMessage(e?.message || '重新加载失败', 'error')
  }
}

// ---------- 保存 ----------
async function saveActive() {
  const tab = activeTab.value
  // 图片为只读预览（无文本模型，content 为空），兜底禁止 Ctrl+S 误覆盖原文件
  if (!tab || tab.kind === 'image' || !editor) return
  try {
    const model = editor.getModel()
    await api.saveFile(root.value, tab.path, model ? model.getValue() : tab.content)
    tab.dirty = false
    flashStatus(`已保存 ${tab.name}`)
  } catch (e) {
    showMessage(e?.message || '保存失败', 'error')
  }
}

const statusText = ref('')
let statusTimer = null
function flashStatus(text) {
  statusText.value = text
  clearTimeout(statusTimer)
  statusTimer = setTimeout(() => (statusText.value = ''), 2000)
}

// ---------- Monaco ----------
let editor = null
const models = new Map()
const editorEl = ref(null)
const cursor = reactive({ line: 1, col: 1 })

function disposeModel(path) {
  const m = models.get(path)
  if (m) {
    m.dispose()
    models.delete(path)
  }
}

function disposeAllModels() {
  for (const m of models.values()) m.dispose()
  models.clear()
}

function ensureModel(tab) {
  let m = models.get(tab.path)
  if (!m) {
    m = monaco.editor.createModel(tab.content || '', tab.language, monaco.Uri.file(tab.path))
    models.set(tab.path, m)
  }
  return m
}

function setEditorModel(tab) {
  const m = ensureModel(tab)
  editor.setModel(m)
}

const activeLanguage = computed(() =>
  activeTab.value ? activeTab.value.language || 'plaintext' : ''
)

function themeId() {
  return editorThemeFor(theme.value)
}

const theme = ref(getTheme())

function applyThemeToEditor() {
  monaco.editor.setTheme(themeId())
}

function toggleTheme() {
  theme.value = theme.value === 'dark' ? 'light' : 'dark'
  setTheme(theme.value)
  applyThemeToEditor()
}

function ensureEditor() {
  editor = monaco.editor.create(editorEl.value, {
    theme: themeId(),
    automaticLayout: true,
    // 窄屏：字号加大（触屏不易看清 13px），并关闭 minimap——
    // 手机上 minimap 会吃掉近半屏宽度，正文只剩很窄一列
    fontSize: isMobile.value ? 14 : 13,
    fontFamily: "'SF Mono', 'JetBrains Mono', 'Cascadia Code', Consolas, 'Courier New', monospace",
    minimap: { enabled: !isMobile.value },
    // 末尾行可继续上滚：关掉它，最后几行会贴死在视口最底部，改到它们时
    // 光标几乎贴着窗口下沿，下面的内容一概看不到，也很难判断自己在文件里到哪了。
    scrollBeyondLastLine: true,
    renderLineHighlight: 'all',
    smoothScrolling: true,
    cursorBlinking: 'smooth',
    // padding 与 scrollBeyondLastLine 是两件不同的事，缺一不可：
    //   · scrollBeyondLastLine 只是「允许」把内容滚到视口上方；
    //   · padding.bottom 则是给内容区本身垫高一段空白。
    // 只开前者时，末尾行最多停在视口顶部，紧跟着的就是编辑器底边；
    // 补上一段底部留白，最后几行才有一个可读的缓冲带（约 6 行高，
    // 按 13px 字号 / 1.4 行距估算 ≈ 110px），滚动到底时视线不必贴着屏幕下沿。
    padding: { top: 8, bottom: isMobile.value ? 72 : 112 },
    bracketPairColorization: { enabled: true },
    guides: { bracketPairs: true, indentation: true },
    stickyScroll: { enabled: false },
    roundedSelection: false,
    renderWhitespace: 'none',
    tabSize: 4,
    // 窄屏下长行折行显示，避免横向滚动找代码
    wordWrap: isMobile.value ? 'on' : 'off',
  })

  // 内容变化 → 对应标签标记未保存（创建模型 / 切换模型不触发本事件，不会误标）
  editor.onDidChangeModelContent(() => {
    const tab = findTabByModel(editor.getModel())
    if (tab) tab.dirty = true
  })
  editor.onDidChangeCursorPosition((e) => {
    cursor.line = e.position.lineNumber
    cursor.col = e.position.column
  })
  editor.addCommand(monaco.KeyMod.CtrlCmd | monaco.KeyCode.KeyS, () => saveActive())
  editor.addCommand(monaco.KeyMod.Shift | monaco.KeyMod.Alt | monaco.KeyCode.KeyF, () =>
    formatActive()
  )
}

function formatActive() {
  if (!editor) return
  editor
    .getAction('editor.action.formatDocument')
    .run()
    .catch(() => showMessage('当前语言暂不支持自动格式化', 'error'))
}

function onWindowKeydown(e) {
  if ((e.ctrlKey || e.metaKey) && !e.shiftKey && !e.altKey && e.key.toLowerCase() === 's') {
    e.preventDefault()
    saveActive()
  }
}

function onBeforeUnload(e) {
  if (tabs.value.some((t) => t.dirty)) {
    e.preventDefault()
    e.returnValue = ''
  }
}

// ---------- 语言识别（文件名 → monaco language id） ----------
const EXT_LANG = {
  js: 'javascript',
  mjs: 'javascript',
  cjs: 'javascript',
  jsx: 'javascript',
  ts: 'typescript',
  mts: 'typescript',
  cts: 'typescript',
  tsx: 'typescript',
  vue: 'html',
  svelte: 'html',
  html: 'html',
  htm: 'html',
  css: 'css',
  scss: 'scss',
  less: 'less',
  json: 'json',
  jsonc: 'json',
  java: 'java',
  py: 'python',
  md: 'markdown',
  markdown: 'markdown',
  xml: 'xml',
  svg: 'xml',
  yaml: 'yaml',
  yml: 'yaml',
  sh: 'shell',
  bash: 'shell',
  zsh: 'shell',
  sql: 'sql',
  go: 'go',
  c: 'c',
  h: 'c',
  cpp: 'cpp',
  cc: 'cpp',
  cxx: 'cpp',
  hpp: 'cpp',
  cs: 'csharp',
  php: 'php',
  rb: 'ruby',
  rs: 'rust',
  kt: 'kotlin',
  kts: 'kotlin',
  swift: 'swift',
  ini: 'ini',
  properties: 'ini',
  conf: 'ini',
  toml: 'ini',
}

function languageFor(filePath) {
  const name = String(filePath).split(/[\\/]/).pop() || ''
  if (name.toLowerCase() === 'dockerfile') return 'dockerfile'
  const ext = name.includes('.') ? name.slice(name.lastIndexOf('.') + 1).toLowerCase() : ''
  return EXT_LANG[ext] || 'plaintext'
}

// 监听激活文件切换：文本标签换模型并让编辑器重新布局；图片标签只读预览，不加载模型
watch(activePath, async (p) => {
  const tab = p ? tabs.value.find((t) => t.path === p) : null
  if (tab && tab.kind !== 'image') {
    setEditorModel(tab)
    await nextTick()
    editor?.layout()
  } else if (editor) {
    editor.setModel(null)
  }
})

// ---------- 生命周期 ----------
onMounted(async () => {
  theme.value = getTheme()
  ensureEditor()
  window.addEventListener('keydown', onWindowKeydown)
  window.addEventListener('beforeunload', onBeforeUnload)
  if (props.initialRoot) {
    await loadRoot(props.initialRoot)
  }
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onWindowKeydown)
  window.removeEventListener('beforeunload', onBeforeUnload)
  clearTimeout(statusTimer)
  disposeAllModels()
  editor?.dispose()
})

/** 活动栏鲸鱼按钮「回到对话」：编辑器页由 App 以新标签页打开，点击即关闭本页；
 * 直接访问的窗口无法被 window.close() 关闭，兜底跳回对话首页。 */
async function goChat() {
  if (tabs.value.some((t) => t.dirty)) {
    const ok = await confirmDialog({
      title: '返回对话',
      message: '存在未保存的文件，返回将丢失这些修改。',
      danger: true,
      confirmText: '放弃修改并返回',
    })
    if (!ok) return
  }
  window.close()
  setTimeout(() => {
    if (!window.closed) window.location.href = import.meta.env.BASE_URL || '/'
  }, 150)
}
</script>

<template>
  <div class="fe">
    <!-- 活动栏 -->
    <div class="fe-activity">
      <button class="fe-activity-btn" title="回到对话" @click="goChat">
        <AppIcon name="whale" :size="20" />
      </button>
      <div class="fe-activity-spacer"></div>
      <!-- 窄屏（≤768px）：文件树收进抽屉，这里给出开关；宽屏常驻侧栏，按钮隐藏 -->
      <button
        v-if="isMobile"
        class="fe-activity-btn active"
        :title="treeOpen ? '收起文件树' : '打开文件树'"
        @click="treeOpen = !treeOpen"
      >
        <AppIcon name="file-code" :size="18" />
      </button>
      <button v-else class="fe-activity-btn active" title="资源管理器">
        <AppIcon name="file-code" :size="18" />
      </button>
      <div class="fe-activity-spacer"></div>
      <button class="fe-activity-btn" title="切换主题" @click="toggleTheme">
        <AppIcon :name="theme === 'dark' ? 'moon' : 'sun'" :size="17" />
      </button>
    </div>

    <!-- 窄屏：文件树抽屉的遮罩（点击关闭）；宽屏不渲染，避免影响常驻侧栏 -->
    <div v-if="isMobile && treeOpen" class="fe-tree-scrim" @click="treeOpen = false"></div>

    <!-- 侧栏：目录树（窄屏下变为抽屉，宽度/定位见样式里的 .fe-side 媒体查询） -->
    <aside class="fe-side" :class="{ 'is-drawer': isMobile, 'is-open': treeOpen }">
      <div class="fe-side-head">
        <span class="fe-side-title" :title="root">
          <AppIcon v-if="root" name="folder-open" :size="13" class="fe-side-title-icon" />
          {{ root ? baseName(root) : '文件编辑器' }}
        </span>
        <div class="fe-side-actions">
          <!-- 窄屏抽屉：多一个显式关闭入口 -->
          <button v-if="isMobile" class="fe-side-btn" title="收起文件树" @click="treeOpen = false">
            <AppIcon name="x" :size="14" />
          </button>
          <button class="fe-side-btn" title="重新加载目录" @click="refreshRoot">
            <AppIcon name="refresh" :size="14" />
          </button>
          <button
            class="fe-side-btn"
            :title="showHidden ? '隐藏构建产物/隐藏目录' : '显示构建产物/隐藏目录'"
            @click="showHidden = !showHidden"
          >
            <AppIcon :name="showHidden ? 'eye' : 'eye-off'" :size="14" />
          </button>
          <button class="fe-side-btn" title="全部折叠" @click="collapseAll">
            <AppIcon name="chevrons-up" :size="14" />
          </button>
          <button class="fe-side-btn" title="选择文件夹…" @click="pickerOpen = true">
            <AppIcon name="folder" :size="14" />
          </button>
        </div>
      </div>

      <div class="fe-tree">
        <div v-if="rootLoading" class="fe-tree-tip">加载中…</div>
        <div v-else-if="rootError" class="fe-tree-tip fe-tree-error">
          {{ rootError }}
          <button class="fe-tree-retry" @click="pickerOpen = true">重新选择文件夹</button>
        </div>
        <template v-else-if="rootNode && rootNode.children">
          <FileTreeNode
            v-for="c in rootNode.children"
            :key="c.path"
            :node="c"
            :depth="0"
            :active-path="activePath"
            :load-dir="loadDir"
            @open-file="openFileAndClose"
          />
          <div v-if="rootNode.children.length === 0" class="fe-tree-tip">（空目录）</div>
        </template>
        <div v-else class="fe-tree-tip">未选择文件夹，点击右上角文件夹图标开始。</div>
      </div>
    </aside>
    <!-- 主区：标签页 + 编辑器 + 状态栏 -->
    <div class="fe-main">
      <div v-if="tabs.length" class="fe-tabs">
        <div
          v-for="t in tabs"
          :key="t.path"
          class="fe-tab"
          :class="{ active: t.path === activePath, dirty: t.dirty }"
          :title="t.path"
          @click="activePath = t.path"
          @auxclick.middle.prevent="closeTab(t)"
        >
          <!-- 文件名始终展示：未保存只额外加一个小圆点。
               此前把「名字」和「圆点」写成 v-if / v-else 的二选一，
               结果一改动文件名就整块消失、只剩一个孤零零的点，用户看不出是哪个文件没存。 -->
          <span class="fe-tab-name">{{ t.name }}</span>
          <span v-if="t.dirty" class="fe-tab-dot" title="未保存"></span>
          <button class="fe-tab-close" title="关闭" @click.stop="closeTab(t)">
            <AppIcon name="x" :size="12" />
          </button>
        </div>
        <div class="fe-tabs-right">
          <button
            class="fe-tab-action"
            title="保存（Ctrl+S）"
            :disabled="!activeTab || isImageTab || !activeTab.dirty"
            @click="saveActive"
          >
            <AppIcon name="save" :size="14" />
            保存
          </button>
          <button
            v-if="activeTab && !isImageTab"
            class="fe-tab-action"
            title="格式化文档（Alt+Shift+F）"
            @click="formatActive"
          >
            格式化
          </button>
          <button
            class="fe-tab-action"
            :title="isImageTab ? '重新加载当前图片' : '重新加载当前文件'"
            @click="reloadActive"
          >
            <AppIcon name="refresh" :size="14" />
          </button>
        </div>
      </div>

      <div class="fe-editor-wrap">
        <div ref="editorEl" class="fe-editor"></div>

        <!-- 图片只读预览：直接引用后端字节流接口，不进入 Monaco，杜绝误改 -->
        <div v-if="isImageTab" class="fe-image-view">
          <img
            v-show="!activeTab.imgError"
            class="fe-image-img"
            :src="imageUrl"
            alt=""
            draggable="false"
            @load="onImageLoad"
            @error="onImageError"
          />
          <div v-if="activeTab.imgError" class="fe-image-error">
            <div class="fe-image-error-icon">
              <AppIcon name="file-text" :size="26" />
            </div>
            <p class="fe-image-error-title">无法加载图片</p>
            <p class="fe-image-error-path">{{ activeTab.path }}</p>
            <button class="fe-image-error-btn" @click="reloadImageTab">重试</button>
          </div>
        </div>

        <div v-if="!activeTab" class="fe-empty">
          <div class="fe-empty-icon">
            <AppIcon name="file-code" :size="30" />
          </div>
          <p v-if="!root" class="fe-empty-title">选择文件夹后开始编辑</p>
          <p v-else class="fe-empty-title">在左侧目录中选择文件</p>
          <p class="fe-empty-desc">
            {{
              root
                ? '点击文件名即可打开（支持 Ctrl+S 保存、多标签页切换）；点击图片将以只读方式预览。'
                : '点击下方按钮选择工作区目录，随后左侧会展示目录树。'
            }}
          </p>
          <button v-if="!root" class="fe-empty-btn" @click="pickerOpen = true">选择文件夹…</button>
        </div>
      </div>

      <div class="fe-status">
        <span class="fe-status-left">{{
          statusText || (root ? baseName(root) : '未打开文件夹')
        }}</span>
        <span class="fe-status-right">
          <template v-if="isImageTab">
            <span v-if="activeTab.imgInfo"
              >{{ activeTab.imgInfo.w }} × {{ activeTab.imgInfo.h }} px</span
            >
            <span v-else>图片预览</span>
            <span>只读</span>
          </template>
          <template v-else>
            <span>UTF-8</span>
            <span v-if="activeLanguage">{{ activeLanguage.toUpperCase() }}</span>
            <span v-if="activeTab">Ln {{ cursor.line }}, Col {{ cursor.col }}</span>
          </template>
        </span>
      </div>
    </div>

    <DirectoryPicker v-model="pickerOpen" @select="pickRoot" />
  </div>
</template>

<style scoped>
.fe {
  display: flex;
  height: 100vh;
  overflow: hidden;
  background: var(--dsw-bg-base);
  color: var(--dsw-text-1);
  font-size: 13px;
}

/* ===== 活动栏 ===== */
.fe-activity {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  width: 42px;
  padding: 8px 0;
  background: var(--dsw-bg-sidebar);
  border-right: 1px solid var(--dsw-border);
  flex-shrink: 0;
}

.fe-activity-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 36px;
  height: 36px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  border-left: 2px solid transparent;
  transition:
    color 0.13s,
    background 0.13s;
}

.fe-activity-btn:hover {
  color: var(--dsw-text-1);
  background: var(--dsw-bg-hover);
}

.fe-activity-btn.active {
  color: var(--dsw-accent-hover);
  border-left-color: var(--dsw-accent);
}

.fe-activity-spacer {
  flex: 1;
  min-height: 4px;
}

/* ===== 侧栏 ===== */
.fe-side {
  display: flex;
  flex-direction: column;
  width: 240px;
  min-width: 180px;
  background: var(--dsw-bg-surface-2);
  border-right: 1px solid var(--dsw-border);
  flex-shrink: 0;
}

.fe-side-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 7px 8px 7px 12px;
  border-bottom: 1px solid var(--dsw-border);
}

.fe-side-title {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  font-size: 12px;
  font-weight: 600;
  color: var(--dsw-text-2);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.fe-side-title-icon {
  color: var(--dsw-amber);
  flex-shrink: 0;
}

.fe-side-actions {
  display: flex;
  align-items: center;
  gap: 1px;
  flex-shrink: 0;
}

.fe-side-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  border-radius: 4px;
  color: var(--dsw-text-3);
  transition:
    color 0.13s,
    background 0.13s;
}

.fe-side-btn:hover {
  color: var(--dsw-text-1);
  background: var(--dsw-bg-hover);
}

.fe-tree {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overflow-x: hidden;
  padding: 4px 0 8px;
}

.fe-tree-tip {
  padding: 14px 16px;
  font-size: 12px;
  line-height: 1.7;
  color: var(--dsw-text-3);
}

.fe-tree-tip.fe-tree-error {
  color: var(--dsw-red);
}

.fe-tree-retry {
  display: block;
  margin-top: 6px;
  padding: 4px 10px;
  border-radius: var(--dsw-radius-sm);
  border: 1px solid var(--dsw-border-strong);
  font-size: 12px;
  color: var(--dsw-text-2);
  transition: all 0.13s;
}

.fe-tree-retry:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

/* ===== 主区 ===== */
.fe-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  background: var(--dsw-bg-base);
}

.fe-tabs {
  display: flex;
  align-items: stretch;
  height: 34px;
  background: var(--dsw-bg-sidebar);
  border-bottom: 1px solid var(--dsw-border);
  overflow-x: auto;
  overflow-y: hidden;
  scrollbar-width: none;
}

.fe-tabs::-webkit-scrollbar {
  display: none;
}

.fe-tab {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 0 8px 0 12px;
  font-size: 12px;
  color: var(--dsw-text-3);
  border-top: 1px solid transparent;
  border-right: 1px solid var(--dsw-border);
  cursor: pointer;
  white-space: nowrap;
  user-select: none;
  transition: background 0.12s;
}

.fe-tab:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.fe-tab.active {
  color: var(--dsw-text-1);
  background: var(--dsw-bg-surface-2);
  border-top-color: var(--dsw-accent);
}

.fe-tab-name {
  flex-shrink: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 未保存标记：跟在文件名后面的小圆点，比数字/星号更轻，也不占额外宽度。
   用强调色而不是灰：它是「这里还有东西没落盘」的提醒，要一眼能看到。 */
.fe-tab-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--dsw-accent);
  flex-shrink: 0;
}

.fe-tab-close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  border-radius: 4px;
  color: var(--dsw-text-3);
  flex-shrink: 0;
  transition: all 0.12s;
}

.fe-tab-close:hover {
  background: var(--dsw-red-soft);
  color: var(--dsw-red);
}

.fe-tabs-right {
  display: flex;
  align-items: center;
  gap: 2px;
  margin-left: auto;
  padding: 0 8px;
  flex-shrink: 0;
}

.fe-tab-action {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 22px;
  padding: 0 7px;
  border-radius: 4px;
  font-size: 12px;
  color: var(--dsw-text-3);
  transition: all 0.13s;
}

.fe-tab-action:hover:not(:disabled) {
  color: var(--dsw-text-1);
  background: var(--dsw-bg-hover);
}

.fe-tab-action:disabled {
  opacity: 0.4;
  cursor: default;
}

.fe-editor-wrap {
  flex: 1;
  min-height: 0;
  position: relative;
}

.fe-editor {
  position: absolute;
  inset: 0;
}

.fe-empty {
  position: absolute;
  inset: 0;
  z-index: 2;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  background: var(--dsw-bg-base);
  text-align: center;
}

.fe-empty-icon {
  width: 64px;
  height: 64px;
  border-radius: 18px;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--dsw-accent-softer);
  color: var(--dsw-accent-hover);
  margin-bottom: 6px;
}

.fe-empty-title {
  font-size: 15px;
  font-weight: 600;
}

.fe-empty-desc {
  max-width: 380px;
  font-size: 12.5px;
  line-height: 1.7;
  color: var(--dsw-text-3);
  padding: 0 20px;
}

.fe-empty-btn {
  margin-top: 10px;
  padding: 8px 20px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-accent);
  color: #fff;
  font-size: 13.5px;
  transition: all 0.15s;
}

.fe-empty-btn:hover {
  background: var(--dsw-accent-hover);
}

/* ===== 图片只读预览 ===== */
.fe-image-view {
  position: absolute;
  inset: 0;
  z-index: 2;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 20px;
  overflow: auto;
  background: var(--dsw-bg-base);
}

.fe-image-img {
  max-width: 100%;
  max-height: 100%;
  object-fit: contain;
  border-radius: 4px;
  box-shadow: 0 4px 24px rgba(0, 0, 0, 0.14);
  user-select: none;
}

.fe-image-error {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  padding: 24px;
  text-align: center;
}

.fe-image-error-icon {
  width: 56px;
  height: 56px;
  border-radius: 16px;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-3);
  margin-bottom: 4px;
}

.fe-image-error-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.fe-image-error-path {
  max-width: 460px;
  font-size: 12px;
  color: var(--dsw-text-3);
  word-break: break-all;
}

.fe-image-error-btn {
  margin-top: 6px;
  padding: 6px 18px;
  border-radius: var(--dsw-radius-sm);
  background: var(--dsw-accent);
  color: #fff;
  font-size: 13px;
  transition: all 0.15s;
}

.fe-image-error-btn:hover {
  background: var(--dsw-accent-hover);
}

/* ===== 状态栏 ===== */
.fe-status {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  height: 22px;
  padding: 0 12px;
  font-size: 11.5px;
  color: var(--dsw-text-3);
  background: var(--dsw-bg-sidebar);
  border-top: 1px solid var(--dsw-border);
  user-select: none;
}

.fe-status-left {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.fe-status-right {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-shrink: 0;
}
/* ============================================================
   窄屏适配（断点与 src/utils/device.js 保持一致）
   ------------------------------------------------------------
   编辑器是「活动栏 + 文件树 + 主区」三栏：手机上若文件树仍按固定 240px 排，
   Monaco 主区只剩几十像素、完全不可用。因此 ≤768px 把文件树收进左侧抽屉，
   主区占满宽度；平板（769–1024px）只收窄文件树，仍保持三栏常驻。
   ============================================================ */
@media (max-width: 1024px) {
  .fe-side {
    width: 200px;
    min-width: 160px;
  }
}

@media (max-width: 768px) {
  /* 移动浏览器地址栏收放会改变可视高度：用 dvh 避免底栏/状态栏被裁 */
  .fe {
    height: 100vh;
  }

  @supports (height: 100dvh) {
    .fe {
      height: 100dvh;
    }
  }

  /* 活动栏收窄，把横向空间让给编辑区 */
  .fe-activity {
    width: 38px;
  }

  .fe-activity-btn {
    width: 34px;
    height: 34px;
  }

  /* 文件树 → 左侧抽屉：脱离文档流覆盖在主区之上，默认左移出屏 */
  .fe-side.is-drawer {
    position: fixed;
    top: 0;
    bottom: 0;
    left: 0;
    z-index: 60;
    width: min(84vw, 320px);
    min-width: 0;
    transform: translateX(-100%);
    transition: transform 0.24s cubic-bezier(0.32, 0.72, 0, 1);
    box-shadow: none;
    padding-left: env(safe-area-inset-left, 0px);
    padding-bottom: env(safe-area-inset-bottom, 0px);
  }

  .fe-side.is-drawer.is-open {
    transform: none;
    box-shadow: var(--dsw-shadow-pop);
  }

  .fe-tree-scrim {
    position: fixed;
    inset: 0;
    z-index: 55;
    background: rgba(0, 0, 0, 0.45);
    backdrop-filter: blur(2px);
  }

  /* 抽屉内的树条目放大到触控目标 */
  .fe-side-head {
    padding: 10px 8px 10px 12px;
    padding-top: calc(10px + env(safe-area-inset-top, 0px));
  }

  .fe-side-btn {
    width: 32px;
    height: 32px;
  }

  .fe-tree {
    -webkit-overflow-scrolling: touch;
    overscroll-behavior: contain;
  }

  /* 标签栏与标签：加高，方便手指点选/关闭 */
  .fe-tabs {
    height: 40px;
  }

  .fe-tab {
    padding: 0 10px 0 12px;
  }

  .fe-tab-close {
    width: 22px;
    height: 22px;
  }

  .fe-tabs-right {
    padding: 0 6px;
  }

  .fe-tab-action {
    height: 28px;
    padding: 0 8px;
  }

  /* 状态栏：去掉次要信息，避免窄屏挤成两行 */
  .fe-status {
    font-size: 11px;
  }

  /* 空状态/错误态文案留白收窄 */
  .fe-empty-desc {
    padding: 0 14px;
  }

  /* 尊重系统「减少动态效果」设置 */
  @media (prefers-reduced-motion: reduce) {
    .fe-side.is-drawer {
      transition: none;
    }
  }
}
</style>
