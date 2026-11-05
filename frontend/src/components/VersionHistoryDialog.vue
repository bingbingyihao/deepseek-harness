<script setup>
// 对话版本历史对话框：按「对话前后的文件变化」查看每一轮自动快照。
//
// 设计取舍：
//   · 快照由后端在每轮对话结束时自动提交（本地独立 git 仓库，不污染工作区），
//     因此这里全部是只读操作，不提供「回滚 / 提交 / 改文件」入口；
//   · 文件差异用 v-code-diff 的 CodeDiff 组件展示**整份文件的前后内容**：
//     它自带 GitHub 风格明暗双主题、改动统计、上一处/下一处跳转与未改动段的折叠，
//     比通用编辑器更贴合「看一次提交改了什么」这个场景，体积也远小于 Monaco；
//   · CodeDiff 用异步组件懒加载：只有真正打开这个弹窗时才会下载它的代码。
import { ref, computed, watch, onBeforeUnmount, defineAsyncComponent } from 'vue'
import AppIcon from './AppIcon.vue'
import ChangeFileTreeNode from './ChangeFileTreeNode.vue'
import { api } from '../api/index.js'
import { getTheme } from '../utils/theme.js'
import { showMessage } from '../utils/message.js'
import { confirmDialog } from '../utils/modal.js'
import {
  buildFileTree,
  defaultExpandedPaths,
  allDirPaths,
  ancestorDirsOf,
} from '../utils/fileTree.js'

// v-code-diff 自带 46KB 样式（明/暗两套主题 + GitHub 配色），延迟到打开弹窗时才加载，
// 不影响对话首屏；它内部已自动注入样式，无需再额外 import CSS。
const CodeDiff = defineAsyncComponent(() => import('v-code-diff').then((m) => m.CodeDiff))

/**
 * v-code-diff 内置的 highlight.js 只注册了这 9 种语言。
 *
 * <p>必须做这层白名单：它的 `hljs.highlight(code, { language })` 在语言未注册时是**抛异常**的
 * （实测 "Unknown language: go"），而本弹窗要展示任意后缀的文件。未知后缀一律退回 plaintext。
 */
const SUPPORTED_LANGS = new Set([
  'xml',
  'javascript',
  'json',
  'yaml',
  'plaintext',
  'python',
  'java',
  'bash',
  'sql',
])

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  // 要查看的工作区根目录（绝对路径）；为空表示当前会话还没绑定文件夹
  workspacePath: { type: String, default: '' },
  // 工作区名称（展示在头部）
  name: { type: String, default: '' },
  // 当前会话 id：用于给快照列表标注「本会话」并支持只看当前会话
  sessionId: { type: Number, default: null },
  // 打开时要定位的目标：{ hash, path }（由聊天区域的「本轮改动」提示带入）
  focus: { type: Object, default: null },
})

const emit = defineEmits(['update:modelValue', 'close'])

function close() {
  emit('update:modelValue', false)
  // 通知父组件清理定位目标：否则下次从顶栏打开会仍然停在上一次定位的旧快照
  emit('close')
}

// ---------- 状态 ----------
const loading = ref(false)
const statusError = ref('')
const status = ref(null) // { enabled, gitInstalled, installed, commitCount, latest, dirtyFiles }
const commits = ref([])
const activeHash = ref('')
const files = ref([])
const filesLoading = ref(false)
const filesError = ref('')
const activePath = ref('')
const diff = ref(null) // { path, status, before, after, binary, truncated }
const diffLoading = ref(false)
const diffError = ref('')

// 展示选项：并排 / 单列；是否折叠未改动的行（v-code-diff 用 context 控制展开行数）
const sideBySide = ref(true)
const collapseUnchanged = ref(true)

// ---------- 对比基线：支持「在任意两个版本之间对比」 ----------
//
// 为什么需要：用户看历史时常常不止想知道「这一轮改了什么」，还想知道
// 「从上次那个版本到现在一共改了什么」「我手工改的和最近一次快照差在哪」。
// 这里用一个选择器表达三种口径：
//   · parent（默认）：与该快照的父提交比 = 这一轮改了什么；
//   · worktree：与磁盘上的当前工作区比 = 快照之后又改了什么；
//   · custom：与选定的另一条历史快照比 = 这两次之间改了什么。
const baseMode = ref('parent')
// custom 模式下选中的基线快照哈希
const customBase = ref('')

/** 真正传给后端的 base 参数（parent 模式传空，由后端取父提交）。 */
const baseParam = computed(() => {
  if (baseMode.value === 'worktree') return 'worktree'
  if (baseMode.value === 'custom') return customBase.value || ''
  return ''
})

/** 可作为基线的候选快照（排除当前正在看的那一条，自己跟自己比没有意义）。 */
const baseCandidates = computed(() => commits.value.filter((c) => c.hash !== activeHash.value))

/** 当前对比口径的一句话描述（展示在 diff 工具栏，避免看错对象）。 */
const baseLabel = computed(() => {
  if (baseMode.value === 'worktree') return '与当前工作区对比'
  if (baseMode.value === 'custom') {
    const hit = commits.value.find((c) => c.hash === customBase.value)
    return hit ? `对比 ${hit.shortHash}（${String(hit.time || '').slice(5, 16)}）` : '对比指定版本'
  }
  return '与本轮改动前对比'
})

/** 头部一句话说明当前状态（无快照时用于替代空白列表）。 */
const emptyHint = computed(() => {
  const s = status.value
  if (!s) return ''
  if (!s.enabled) return '版本管理已在配置中关闭（harness.version-control.enabled=false）。'
  if (!s.gitInstalled) {
    return '未检测到 git。请先安装 git（Windows：https://git-scm.com/download/win，macOS：brew install git，Linux：apt install git），装好后重启服务即可。'
  }
  if (!s.installed) return '该工作区还没有快照。完成一轮会改动文件的对话后，这里会自动出现记录。'
  return ''
})

/** 当前快照的日期分组标题（同一天的快照归到一组，便于快速定位）。 */
const groupedCommits = computed(() => {
  const groups = []
  for (const c of commits.value) {
    const day = String(c.time || '').slice(0, 10)
    let group = groups[groups.length - 1]
    if (!group || group.day !== day) {
      group = { day, items: [] }
      groups.push(group)
    }
    group.items.push(c)
  }
  return groups
})

const activeCommit = computed(() => commits.value.find((c) => c.hash === activeHash.value) || null)

/**
 * 这条快照是否由当前会话产生。
 *
 * <p>同一工作区可能被多个会话共用（各自的历史混在一个仓库里），
 * 标出「本会话」能让人一眼分清哪些是自己这轮对话改的。
 */
function isCurrentSessionCommit(commit) {
  if (!props.sessionId || !commit || commit.baseline) return false
  return String(commit.sessionId || '') === String(props.sessionId)
}

/** 文件状态字母 → 展示用文案与配色类名。 */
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

/** 只取末两段路径作为紧凑显示（完整路径放 title）。 */
function shortPath(path) {
  const parts = String(path || '').split('/')
  return parts.length <= 2 ? path : `…/${parts.slice(-2).join('/')}`
}

/**
 * 后缀 → CodeDiff 的 language。
 *
 * <p>只映射到 {@link SUPPORTED_LANGS} 里确实注册过的语言：
 * 未注册的语言会让 highlight.js 抛 "Unknown language" 异常、整个弹窗白屏。
 * 因此 go / rust / cpp / css / markdown 这类没有内置的语言一律退回 plaintext
 * （不损失可读性，只是没有语法着色）。
 */
function langOf(path) {
  const ext = String(path || '')
    .split('.')
    .pop()
    .toLowerCase()
  const map = {
    js: 'javascript',
    jsx: 'javascript',
    mjs: 'javascript',
    cjs: 'javascript',
    json: 'json',
    java: 'java',
    py: 'python',
    sh: 'bash',
    bash: 'bash',
    zsh: 'bash',
    yml: 'yaml',
    yaml: 'yaml',
    xml: 'xml',
    html: 'xml',
    htm: 'xml',
    vue: 'xml',
    sql: 'sql',
  }
  const lang = map[ext] || 'plaintext'
  return SUPPORTED_LANGS.has(lang) ? lang : 'plaintext'
}

/** CodeDiff 的 context：折叠时每处改动上下保留的行数（越大越不折叠）。 */
const diffContext = computed(() => (collapseUnchanged.value ? 3 : 999999))

/** 当前主题对应的 CodeDiff 主题名（它只接受 light / dark 两个值）。 */
const diffTheme = computed(() => (getTheme() === 'light' ? 'light' : 'dark'))

// ---------- 数据加载 ----------
let loadSeq = 0

/**
 * 打开时加载状态 + 快照列表，并选中要展示的那条快照。
 *
 * <p>选中顺序：① focus.hash（用户从聊天区域的「本轮改动」点进来，要定位到那一轮）；
 * ② 最新一条「对话快照」（用户最常看的是刚发生的这一轮）；③ 第一条。
 * 定位目标不存在时（如该快照已被清理）自动退回最新一条，不报错。
 */
async function loadAll() {
  const seq = ++loadSeq
  statusError.value = ''
  filesError.value = ''
  diffError.value = ''
  commits.value = []
  files.value = []
  diff.value = null
  activeHash.value = ''
  activePath.value = ''
  baseMode.value = 'parent'
  customBase.value = ''

  if (!props.workspacePath) {
    status.value = null
    return
  }
  loading.value = true
  let firstHash = ''
  let preferPath = ''
  try {
    const st = await api.getVersionStatus(props.workspacePath)
    if (seq !== loadSeq) return
    status.value = st
    if (st?.installed) {
      const data = await api.getVersionCommits(props.workspacePath, 0)
      if (seq !== loadSeq) return
      commits.value = data?.commits || []
      if (commits.value.length) {
        // 定位目标优先；找不到就退回「最新一条对话快照」
        const focus = props.focus
        const focused = focus?.hash ? commits.value.find((c) => c.hash === focus.hash) : null
        const firstTurn = commits.value.find((c) => !c.baseline)
        firstHash = (focused || firstTurn || commits.value[0]).hash
        preferPath = focused ? String(focus?.path || '') : ''
      }
    }
  } catch (e) {
    if (seq !== loadSeq) return
    statusError.value = e?.message || '读取版本历史失败'
  } finally {
    if (seq === loadSeq) loading.value = false
  }
  // 整体 loading 已结束（两栏结构随之挂载），再选中快照并拉取文件的 diff
  if (firstHash && seq === loadSeq) {
    await selectCommit(firstHash, preferPath)
  }
}

/**
 * 选中一条快照：拉取变更文件清单，并默认打开第一个文件的 diff。
 *
 * @param hash 快照哈希
 * @param preferPath 优先打开的文件（由聊天区域的变更提示点进来时指定）
 * @param resetBase 是否把对比口径复位为「与本轮改动前对比」（切换快照时复位，
 *                  同一条快照里换基线时不能复位，否则用户刚选的基线立刻被打回去）
 */
async function selectCommit(hash, preferPath = '', resetBase = true) {
  activeHash.value = hash
  activePath.value = ''
  files.value = []
  diff.value = null
  filesError.value = ''
  diffError.value = ''
  if (resetBase) {
    baseMode.value = 'parent'
    customBase.value = ''
  }
  if (!hash || !props.workspacePath) return
  const seq = ++fileSeq
  filesLoading.value = true
  try {
    const detail = await api.getVersionCommit(props.workspacePath, hash, baseParam.value)
    if (seq !== fileSeq) return
    files.value = detail?.files || []
    rebuildTree()
    filesLoading.value = false
    // 指定的文件若不在本次变更清单里（例如换了基线之后），退回第一个文件
    const wanted = preferPath && files.value.some((f) => f.path === preferPath) ? preferPath : ''
    if (seq === fileSeq && files.value.length) {
      await selectFile(wanted || files.value[0].path)
    }
  } catch (e) {
    if (seq !== fileSeq) return
    filesError.value = e?.message || '读取变更文件失败'
  } finally {
    if (seq === fileSeq) filesLoading.value = false
  }
}

let fileSeq = 0

// ---------- 仓库体积与空间清理 ----------
//
// 为什么需要：排除规则只对「之后新加入」的文件生效。若某个依赖/构建目录在规则收紧前
// 就已入库，它作为历史对象会一直占着磁盘（实测：即使把文件删掉再提交，对象库也不会变小）。
// 只有 gc 能真正回收，因此这里给出体积并提供一个显式的清理入口，而不是偷偷自动清。

/** 正在清理（防止连点重复执行 gc）。 */
const gcBusy = ref(false)

/** 把字节数格式化成易读的 MB/KB。 */
function formatBytes(bytes) {
  const n = Number(bytes) || 0
  if (n <= 0) return '0 B'
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(0)} KB`
  if (n < 1024 * 1024 * 1024) return `${(n / 1024 / 1024).toFixed(1)} MB`
  return `${(n / 1024 / 1024 / 1024).toFixed(2)} GB`
}

/**
 * 清理版本仓库空间。
 *
 * <p>清理的只是「不再被任何快照引用」的旧对象，不会删掉快照本身、不碰工作区，
 * 也不影响用户项目自己的 git 仓库。之所以要用户确认：清理后那些被回收的中间对象
 * 无法再通过 reflog 找回（这是 git gc 的固有行为）。
 */
async function onGc() {
  if (gcBusy.value || !props.workspacePath) return
  const ok = await confirmDialog({
    title: '清理版本仓库空间',
    message:
      '将回收不再被任何快照引用的旧对象（如曾经入库、现已排除的依赖目录）。\n\n' +
      '· 不会删除任何快照，也不改动你的工作区；\n' +
      '· 被回收的中间对象无法再找回（git gc 的固有行为）。\n\n' +
      `当前占用约 ${formatBytes(status.value?.repoBytes)}，是否继续？`,
    confirmText: '开始清理',
  })
  if (!ok) return
  gcBusy.value = true
  try {
    const res = await api.gcVersion(props.workspacePath)
    const freed = Number(res?.freedBytes) || 0
    // 清理后重新拉状态，让体积显示立即更新
    await loadAll()
    showMessage(
      freed > 0
        ? `已释放 ${formatBytes(freed)}，当前占用 ${formatBytes(res?.afterBytes)}`
        : '没有可回收的空间（快照仍引用着这些对象）'
    )
  } catch (e) {
    showMessage(`清理失败：${e?.message || '未知错误'}`, 'error')
  } finally {
    gcBusy.value = false
  }
}

// ---------- 变更文件树 ----------
//
// 平铺列表在「改了多个目录」时很难读：一长串路径既看不出模块归属，也会把
// 真正的重点（哪个目录改得最多）淹没掉。这里改成树形，并支持逐个/全部展开折叠。

/** 由 files 构建出的树（切换快照或对比基线时重建）。 */
const tree = ref([])
/** 树的统计信息：文件数、目录数（用于顶部的「N 个文件 · M 个目录」）。 */
const treeStats = ref({ fileCount: 0, dirCount: 0, additions: 0, deletions: 0 })
/** 当前展开的目录路径集合（Set；用 ref 包住，替换整个 Set 以触发更新）。 */
const expandedDirs = ref(new Set())

// 重新建树：files 变化后调用
function rebuildTree() {
  const built = buildFileTree(files.value)
  tree.value = built.tree
  treeStats.value = {
    fileCount: built.fileCount,
    dirCount: built.dirCount,
    additions: built.additions,
    deletions: built.deletions,
  }
  expandedDirs.value = defaultExpandedPaths(built.tree)
}

/** 是否已全部展开（用于把按钮文案在「全部展开/全部折叠」之间切换）。 */
const allExpanded = computed(() => {
  const all = allDirPaths(tree.value)
  return all.length > 0 && all.every((p) => expandedDirs.value.has(p))
})

/**
 * 展开/折叠某个目录。
 *
 * <p>替换整个 Set 而不是 mutate：Vue 对 Set 的变更不保证触发更新，
 * 换成新实例最稳（目录数量不多，重建成本可忽略）。
 */
function toggleDir(path) {
  const next = new Set(expandedDirs.value)
  if (next.has(path)) next.delete(path)
  else next.add(path)
  expandedDirs.value = next
}

/** 全部展开 / 全部折叠。 */
function toggleAllDirs() {
  expandedDirs.value = allExpanded.value ? new Set() : new Set(allDirPaths(tree.value))
}

/**
 * 打开某个文件时，自动展开它所在的沿途目录。
 *
 * <p>为什么需要：默认展开策略在文件很多时只展开第一层，
 * 若选中的文件藏在深层目录里，diff 区已经切过去了、树里却看不到高亮的那一行。
 */
function revealFile(path) {
  const dirs = ancestorDirsOf(tree.value, path)
  if (!dirs.length) return
  const next = new Set(expandedDirs.value)
  let changed = false
  for (const d of dirs) {
    if (!next.has(d)) {
      next.add(d)
      changed = true
    }
  }
  if (changed) expandedDirs.value = next
}

/** 选中一个文件：拉取前后全文，交给 CodeDiff 渲染。 */
async function selectFile(path) {
  activePath.value = path
  revealFile(path)
  const seq = ++diffSeq
  diffLoading.value = true
  diffError.value = ''
  try {
    const data = await api.getVersionFileDiff(
      props.workspacePath,
      activeHash.value,
      path,
      baseParam.value
    )
    if (seq !== diffSeq) return
    diff.value = data
  } catch (e) {
    if (seq !== diffSeq) return
    diffError.value = e?.message || '读取文件内容失败'
  } finally {
    if (seq === diffSeq) diffLoading.value = false
  }
}

let diffSeq = 0

/**
 * 切换对比口径后重新拉取：文件清单与当前文件内容都要跟着变。
 *
 * <p>保留当前正在看的文件（若它在新口径下仍有变更），否则退回第一个——
 * 用户选了新基线，通常是想「用同一个文件看两种对比」，而不是被弹回列表顶部。
 */
async function applyBaseChange() {
  if (!activeHash.value) return
  const keep = activePath.value
  await selectCommit(activeHash.value, keep, false)
}

// 基线选择变化（custom 模式下还没选到具体快照时不触发，避免用空基线白跑一次）
watch([baseMode, customBase], () => {
  if (!props.modelValue) return
  if (baseMode.value === 'custom' && !customBase.value) return
  applyBaseChange()
})

// 打开时加载；关闭时取消在途请求并清掉上一次的内容（不必清 status，下次打开会覆盖）
watch(
  () => props.modelValue,
  (open) => {
    if (open) {
      loadAll()
    } else {
      loadSeq++
      fileSeq++
      diffSeq++
      diff.value = null
    }
  },
  // immediate：组件挂载时 modelValue 已经是 true 的情况（父组件先置位再渲染）也要加载，
  // 否则弹窗会停在初始空态，看起来像是「没有任何快照」。
  { immediate: true }
)

// 弹窗打开期间切换会话/工作区：跟随重新加载，避免展示上一个工作区的历史
watch(
  () => props.workspacePath,
  () => {
    if (props.modelValue) loadAll()
  }
)
</script>

<template>
  <Teleport to="body">
    <Transition name="modal">
      <div v-if="modelValue" class="vc-mask" @click.self="close">
        <div class="vc-card">
          <div class="vc-header">
            <span class="vc-title">
              <AppIcon name="git-branch" :size="15" />
              版本历史
              <span v-if="status?.commitCount" class="vc-count"
                >{{ status.commitCount }} 个快照</span
              >
            </span>
            <div class="vc-header-actions">
              <!-- 仓库占用：排除规则只管新文件，历史遗留对象要靠 gc 回收，所以把体积摆出来 -->
              <span
                v-if="status?.repoBytes"
                class="vc-size"
                title="版本仓库当前占用（含历史遗留对象）。若明显偏大，可点右侧清理按钮回收。"
              >
                {{ formatBytes(status.repoBytes) }}
              </span>
              <button
                v-if="status?.repoBytes"
                class="vc-icon-btn"
                :disabled="gcBusy"
                title="清理历史遗留对象，回收磁盘空间（不会删除快照，也不改动工作区）"
                @click="onGc"
              >
                <AppIcon
                  :name="gcBusy ? 'refresh' : 'trash'"
                  :size="15"
                  :class="{ 'vc-spin': gcBusy }"
                />
              </button>
              <button class="vc-icon-btn" title="刷新" @click="loadAll">
                <AppIcon name="refresh" :size="15" />
              </button>
              <button class="vc-icon-btn" title="关闭" @click="close">
                <AppIcon name="x" :size="16" />
              </button>
            </div>
          </div>

          <div class="vc-root" :title="workspacePath">
            <AppIcon name="folder" :size="13" class="vc-root-icon" />
            <span class="vc-root-text">{{
              workspacePath || '当前会话还没有绑定工作区文件夹'
            }}</span>
            <span v-if="status?.dirtyFiles" class="vc-dirty" title="工作区里还有尚未进入快照的改动">
              {{ status.dirtyFiles }} 个未快照改动
            </span>
          </div>

          <!-- 加载 / 出错 / 没有快照：给出明确原因，而不是空白列表 -->
          <div v-if="loading" class="vc-empty">读取版本历史…</div>
          <div v-else-if="statusError" class="vc-empty vc-error">{{ statusError }}</div>
          <div v-else-if="!workspacePath" class="vc-empty">
            当前会话还没有绑定工作区文件夹，无法查看版本历史。
          </div>
          <div v-else-if="emptyHint" class="vc-empty">
            <AppIcon name="git-branch" :size="22" class="vc-empty-icon" />
            <p>{{ emptyHint }}</p>
          </div>

          <div v-else class="vc-body">
            <!-- 左：快照列表（按天分组） -->
            <div class="vc-commits">
              <template v-for="group in groupedCommits" :key="group.day">
                <div class="vc-day">{{ group.day }}</div>
                <button
                  v-for="c in group.items"
                  :key="c.hash"
                  class="vc-commit"
                  :class="{
                    active: c.hash === activeHash,
                    'is-current': isCurrentSessionCommit(c),
                  }"
                  :title="c.message"
                  @click="selectCommit(c.hash)"
                >
                  <span class="vc-commit-subject">{{ c.subject }}</span>
                  <span class="vc-commit-meta">
                    <span class="vc-hash">{{ c.shortHash }}</span>
                    <span>{{ String(c.time).slice(11, 16) }}</span>
                    <span v-if="c.fileCount" class="vc-filecount">{{ c.fileCount }} 文件</span>
                    <span v-if="c.baseline" class="vc-badge">基线</span>
                    <span v-else-if="isCurrentSessionCommit(c)" class="vc-badge is-current"
                      >本会话</span
                    >
                  </span>
                </button>
              </template>
            </div>

            <!--
              中栏：变更文件树。
              桌面端与左侧快照列表、右侧 diff 并排（与文件编辑器一致的三栏阅读习惯）；
              移动端会被 CSS 折成上下堆叠，见底部媒体查询。
            -->
            <div class="vc-tree-pane">
              <!-- 树头部：规模摘要 + 全部展开/折叠（filesLoading 时也保留，避免布局跳动） -->
              <div class="vc-tree-bar">
                <span v-if="files.length" class="vc-tree-summary">
                  {{ treeStats.fileCount }} 个文件 · {{ treeStats.dirCount }} 个目录
                </span>
                <span v-else class="vc-tree-summary">变更文件</span>
                <button
                  v-if="files.length"
                  class="vc-tree-btn"
                  :title="allExpanded ? '全部折叠' : '全部展开'"
                  @click="toggleAllDirs"
                >
                  <AppIcon :name="allExpanded ? 'chevrons-up' : 'chevron-down'" :size="12" />
                  {{ allExpanded ? '全部折叠' : '全部展开' }}
                </button>
              </div>

              <div v-if="filesLoading" class="vc-empty">读取变更文件…</div>
              <div v-else-if="filesError" class="vc-empty vc-error">{{ filesError }}</div>
              <div v-else-if="!files.length" class="vc-empty">
                {{
                  baseMode === 'worktree'
                    ? '当前工作区与该快照没有差异。'
                    : baseMode === 'custom'
                      ? '这两个版本之间没有文件差异。'
                      : '这个快照没有文件变更。'
                }}
              </div>
              <!-- 树形目录结构：跨多个目录的改动平铺成一长串路径时看不出归属，
                   树形后能直接看出「改了哪个模块」，折叠时也能看到该目录的规模 -->
              <div v-else class="vc-tree">
                <ChangeFileTreeNode
                  v-for="node in tree"
                  :key="node.path"
                  :node="node"
                  :depth="0"
                  :active-path="activePath"
                  :expanded="expandedDirs"
                  @select-file="selectFile"
                  @toggle-dir="toggleDir"
                />
              </div>
            </div>

            <div class="vc-detail">
              <!-- 对比口径：决定「和谁比」，是「看历史」与「在指定版本上再调整」的关键开关 -->
              <div class="vc-base-bar">
                <span class="vc-base-label">对比</span>
                <div class="vc-base-modes">
                  <button
                    class="vc-base-btn"
                    :class="{ active: baseMode === 'parent' }"
                    title="与这一轮改动之前对比：看这一轮到底改了什么"
                    @click="baseMode = 'parent'"
                  >
                    上一版本
                  </button>
                  <button
                    class="vc-base-btn"
                    :class="{ active: baseMode === 'custom' }"
                    :disabled="!baseCandidates.length"
                    :title="
                      baseCandidates.length
                        ? '与任意一条历史快照对比：看这两个版本之间总共改了什么'
                        : '还没有其它快照可作为对比基线'
                    "
                    @click="baseMode = 'custom'"
                  >
                    指定版本
                  </button>
                  <button
                    class="vc-base-btn"
                    :class="{ active: baseMode === 'worktree' }"
                    title="与磁盘上的当前内容对比：看这些快照之后工作区又被改了什么（含手工改动）"
                    @click="baseMode = 'worktree'"
                  >
                    当前工作区
                  </button>
                </div>
                <!-- 指定版本：从历史快照里选一条作为基线 -->
                <select v-if="baseMode === 'custom'" v-model="customBase" class="vc-base-select">
                  <option value="">选择对比版本…</option>
                  <option v-for="c in baseCandidates" :key="c.hash" :value="c.hash">
                    {{ c.shortHash }} · {{ String(c.time).slice(5, 16) }} · {{ c.subject }}
                  </option>
                </select>
                <span class="vc-base-hint">{{ baseLabel }}</span>
              </div>

              <div class="vc-diff-toolbar">
                <span class="vc-diff-path" :title="activePath">{{ activePath }}</span>
                <span class="vc-diff-base">{{ baseLabel }}</span>
                <label class="vc-toggle">
                  <input v-model="sideBySide" type="checkbox" />
                  并排
                </label>
                <label class="vc-toggle">
                  <input v-model="collapseUnchanged" type="checkbox" />
                  折叠未改动
                </label>
              </div>

              <div class="vc-diff-wrap">
                <div v-if="diffLoading" class="vc-empty">读取文件内容…</div>
                <div v-else-if="diffError" class="vc-empty vc-error">{{ diffError }}</div>
                <div v-else-if="diff && diff.binary" class="vc-empty">
                  该文件是二进制内容，无法做文本对比。
                </div>
                <template v-else-if="diff">
                  <p v-if="diff.truncated" class="vc-truncated">
                    文件内容较长，仅展示前 {{ diff.limit }} 个字符。
                  </p>
                  <!--
                    v-code-diff 的 CodeDiff：整份文件前后对比。
                    传 language 前已做白名单校验（见 langOf），未知后缀退回 plaintext——
                    它内置的 highlight.js 对未注册语言是直接抛异常的。
                    key 里带 baseParam：换对比基线后必须重建组件，否则它内部缓存的
                    行对齐结果不会跟着变（表现为「切了基线但画面没动」）。
                  -->
                  <div class="vc-diff-host">
                    <CodeDiff
                      :key="`${activeHash}:${baseParam}:${diff.path}:${sideBySide}:${collapseUnchanged}`"
                      :old-string="diff.before || ''"
                      :new-string="diff.after || ''"
                      :language="langOf(diff.path)"
                      :filename="`改动前 · ${shortPath(diff.path)}`"
                      :new-filename="`改动后 · ${shortPath(diff.path)}`"
                      :output-format="sideBySide ? 'side-by-side' : 'line-by-line'"
                      :context="diffContext"
                      :theme="diffTheme"
                    />
                  </div>
                </template>
              </div>
            </div>
          </div>

          <div class="vc-footer">
            <span class="vc-note">
              快照由后端在每轮对话结束后自动提交，仓库位于数据目录（不会在工作区里生成 .git）。
            </span>
            <button class="vc-btn" @click="close">关闭</button>
          </div>
        </div>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.vc-mask {
  position: fixed;
  inset: 0;
  z-index: 100;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(0, 0, 0, 0.45);
  backdrop-filter: blur(2px);
}

.vc-card {
  display: flex;
  flex-direction: column;
  /* 加宽：diff 是弹窗的主体内容，并排视图下每侧都需要足够宽度才看得清改动。
     上限跟着视口走（窄屏仍留 24px 边距），避免小屏上溢出屏幕。 */
  width: min(1560px, calc(100vw - 48px));
  height: min(900px, calc(100vh - 64px));
  border-radius: var(--dsw-radius-lg);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  box-shadow: var(--dsw-shadow-pop);
  overflow: hidden;
}

.vc-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  border-bottom: 1px solid var(--dsw-border);
}

.vc-title {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 14px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.vc-count {
  font-size: 11.5px;
  font-weight: 400;
  color: var(--dsw-text-3);
}

.vc-header-actions {
  display: flex;
  align-items: center;
  gap: 4px;
}

.vc-icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  transition: all 0.13s;
}

.vc-icon-btn:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

/* 仓库占用：低调的等宽小字，不抢视觉重点 */
.vc-size {
  margin-right: 2px;
  padding: 0 6px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-3);
  font-family: var(--dsw-font-mono);
  font-size: 11px;
  white-space: nowrap;
}

.vc-spin {
  animation: vc-rotate 0.9s linear infinite;
}

@keyframes vc-rotate {
  from {
    transform: rotate(0deg);
  }
  to {
    transform: rotate(360deg);
  }
}

.vc-root {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 10px 16px 0;
  padding: 6px 10px;
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface);
  color: var(--dsw-text-2);
  font-family: var(--dsw-font-mono);
  font-size: 11.5px;
}

.vc-root-icon {
  color: var(--dsw-amber);
  flex-shrink: 0;
}

.vc-root-text {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.vc-dirty {
  flex-shrink: 0;
  color: var(--dsw-amber);
  font-family: var(--dsw-font);
}

.vc-body {
  flex: 1;
  min-height: 0;
  display: grid;
  /*
   * 三栏：快照列表 | 变更文件树 | diff。
   *
   * 为什么把文件树也放到左侧（而不是压在 diff 上方）：文件树是「导航」，diff 是「内容」，
   * 导航长期占一列、内容独占剩余宽度，才符合编辑器里「左树右编辑器」的阅读习惯；
   * 上下堆叠时树会挤掉 diff 的纵向空间，宽屏下尤其浪费。
   * 两列都给 minmax(0, …) 是必须的：否则长路径会把栏撑开、把 diff 挤没。
   */
  grid-template-columns: 260px 240px minmax(0, 1fr);
  gap: 1px;
  margin-top: 10px;
  background: var(--dsw-border);
}

.vc-commits {
  overflow-y: auto;
  background: var(--dsw-bg-surface-2);
  padding: 4px 6px 10px;
}

.vc-day {
  padding: 8px 8px 4px;
  font-size: 11px;
  color: var(--dsw-text-3);
  letter-spacing: 0.02em;
}

.vc-commit {
  display: flex;
  flex-direction: column;
  gap: 3px;
  width: 100%;
  padding: 7px 9px;
  border-radius: var(--dsw-radius-sm);
  text-align: left;
  transition: background 0.13s;
}

.vc-commit:hover {
  background: var(--dsw-bg-hover);
}

.vc-commit.active {
  background: var(--dsw-accent-soft);
}

.vc-commit-subject {
  font-size: 12.5px;
  color: var(--dsw-text-1);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.vc-commit.active .vc-commit-subject {
  color: var(--dsw-accent-hover);
  font-weight: 600;
}

.vc-commit-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 11px;
  color: var(--dsw-text-3);
}

.vc-hash {
  font-family: var(--dsw-font-mono);
}

.vc-badge {
  padding: 0 5px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-3);
}

/* 「本会话」标记：同一工作区被多个会话共用时，区分出自己这一轮的快照 */
.vc-badge.is-current {
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
}

.vc-filecount {
  color: var(--dsw-text-3);
}

/* 本会话的快照在列表里带一点强调色，便于在长历史里快速找到 */
.vc-commit.is-current .vc-commit-subject {
  color: var(--dsw-text-1);
}

/* ===== 对比口径选择器：上一版本 / 指定版本 / 当前工作区 ===== */
.vc-base-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 8px 12px;
  border-bottom: 1px solid var(--dsw-border);
  background: var(--dsw-bg-surface-2);
}

.vc-base-label {
  font-size: 11.5px;
  color: var(--dsw-text-3);
  flex-shrink: 0;
}

.vc-base-modes {
  display: inline-flex;
  gap: 2px;
  padding: 2px;
  border-radius: var(--dsw-radius-sm);
  background: var(--dsw-bg-base);
}

.vc-base-btn {
  padding: 3px 9px;
  border-radius: 4px;
  font-size: 11.5px;
  color: var(--dsw-text-2);
  white-space: nowrap;
  transition:
    background 0.13s,
    color 0.13s;
}

.vc-base-btn:hover:not(:disabled) {
  color: var(--dsw-text-1);
}

.vc-base-btn.active {
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
}

.vc-base-btn:disabled {
  opacity: 0.4;
  cursor: default;
}

/* 指定版本下拉：宽度跟着可用空间走，但至少能看清一条快照标题 */
.vc-base-select {
  flex: 1;
  min-width: 200px;
  max-width: 420px;
  padding: 4px 8px;
  border: 1px solid var(--dsw-border-strong);
  border-radius: var(--dsw-radius-sm);
  background: var(--dsw-bg-surface);
  color: var(--dsw-text-1);
  font-size: 11.5px;
  outline: none;
}

.vc-base-hint {
  margin-left: auto;
  font-size: 11px;
  color: var(--dsw-text-3);
  white-space: nowrap;
}

.vc-diff-base {
  flex-shrink: 0;
  padding: 0 6px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-accent-softer);
  color: var(--dsw-accent-hover);
  font-size: 11px;
  white-space: nowrap;
}

.vc-detail {
  display: flex;
  flex-direction: column;
  min-height: 0;
  background: var(--dsw-bg-surface);
}

/* ===== 变更文件树 ===== */
.vc-tree-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-shrink: 0;
  padding: 6px 10px;
  border-bottom: 1px solid var(--dsw-border);
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

/* 窄栏里摘要可能放不下（「12 个文件 · 3 个目录」），允许省略而不是撑开整栏 */
.vc-tree-summary {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.vc-tree-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
  padding: 2px 6px;
  border-radius: var(--dsw-radius-pill);
  font-size: 11.5px;
  color: var(--dsw-text-2);
  transition:
    background 0.13s,
    color 0.13s;
}

.vc-tree-btn:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

/* 文件树所在的中间栏：撑满整列高度并自滚动（不再限制高度，纵向空间由整列提供） */
.vc-tree-pane {
  display: flex;
  flex-direction: column;
  min-height: 0;
  min-width: 0;
  background: var(--dsw-bg-surface);
}

/* 树本体：占满本栏剩余高度，内部滚动 */
.vc-tree {
  flex: 1;
  min-height: 0;
  padding: 4px 0 6px;
  overflow: auto;
}

.vc-diff-toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 7px 12px;
  border-bottom: 1px solid var(--dsw-border);
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

.vc-diff-path {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--dsw-font-mono);
  color: var(--dsw-text-2);
}

.vc-toggle {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  cursor: pointer;
  white-space: nowrap;
}

.vc-diff-wrap {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.vc-diff-host {
  flex: 1;
  min-height: 0;
  /* CodeDiff 自己内部就是 overflow-y:auto 的滚动容器，这里只负责把它撑满剩余高度 */
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

/* 让 v-code-diff 的根节点填满可用高度并自行滚动（它默认带上下 16px 外边距与圆角，
   在弹窗里会顶出多余的空白，这里抹平）。必须用 :deep()：该类名属于子组件内部。 */
.vc-diff-host :deep(.code-diff-view) {
  flex: 1;
  min-height: 0;
  margin: 0;
  border: none;
  border-radius: 0;
  /* 避免它默认的 overflow-y:auto 与 flex 高度算出双滚动条 */
  max-height: none;
}

/* 并排视图下每侧都要够宽：路径/行号列不参与换行，代码本身按需横向滚动 */
.vc-diff-host :deep(.code-diff-view .diff-table) {
  width: 100%;
  table-layout: fixed;
}

.vc-diff-host :deep(.code-diff-view .diff-table .blob-code .blob-code-inner) {
  font-size: 12.5px;
  line-height: 20px;
}

.vc-diff-host :deep(.code-diff-view .file-header) {
  position: sticky;
  top: 0;
  z-index: 2;
}

.vc-truncated {
  margin: 0;
  padding: 6px 12px;
  font-size: 11.5px;
  color: var(--dsw-amber);
  background: var(--dsw-amber-soft);
}

.vc-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  padding: 36px 20px;
  text-align: center;
  font-size: 12.5px;
  line-height: 1.7;
  color: var(--dsw-text-3);
}

.vc-empty-icon {
  opacity: 0.55;
}

.vc-error {
  color: var(--dsw-red);
}

.vc-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 16px;
  border-top: 1px solid var(--dsw-border);
}

.vc-note {
  font-size: 11.5px;
  color: var(--dsw-text-3);
  line-height: 1.5;
}

.vc-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 6px 14px;
  border-radius: var(--dsw-radius-sm);
  font-size: 12.5px;
  color: var(--dsw-text-2);
  border: 1px solid var(--dsw-border-strong);
  transition: all 0.15s;
  flex-shrink: 0;
}

.vc-btn:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.modal-enter-active,
.modal-leave-active {
  transition: opacity 0.15s;
}

.modal-enter-active .vc-card,
.modal-leave-active .vc-card {
  transition: transform 0.15s;
}

.modal-enter-from,
.modal-leave-to {
  opacity: 0;
}

.modal-enter-from .vc-card,
.modal-leave-to .vc-card {
  transform: scale(0.97);
}
/* ============================================================
   响应式布局：版本历史弹窗
   ------------------------------------------------------------
   桌面（>1280）三栏：快照列表 | 变更文件树 | diff；
   逐级收窄（1280 / 1024），到手机（≤768）折成上下堆叠：
   快照横向条 → 文件树 → diff 独占剩余高度。
   ============================================================ */
/*
 * 中等宽度（≈ 笔记本 1280 及以下）：三栏仍然成立，但要收窄两侧，
 * 否则 diff 的可读宽度会被挤到 400px 以下（并排对比时每侧只剩一半）。
 */
@media (max-width: 1280px) {
  .vc-body {
    grid-template-columns: 220px 200px minmax(0, 1fr);
  }

  /* 快照条目在窄栏里隐藏哈希，保留标题与时间（信息密度更高） */
  .vc-commit-meta .vc-hash {
    display: none;
  }
}

/* 小宽度（≈ 平板竖屏）：文件树收得更窄，优先保 diff */
@media (max-width: 1024px) {
  .vc-body {
    grid-template-columns: 200px 180px minmax(0, 1fr);
  }

  .vc-tree-summary {
    /* 空间不足时只留文件数，「M 个目录」被省略号截掉即可 */
    font-size: 11px;
  }
}

@media (max-width: 768px) {
  .vc-mask {
    padding: 0;
    align-items: flex-end;
  }

  .vc-card {
    width: 100%;
    height: 92dvh;
    max-width: none;
    border-radius: 16px 16px 0 0;
    border-bottom: none;
    padding-bottom: env(safe-area-inset-bottom, 0px);
  }

  .vc-header {
    padding: 12px 14px;
  }

  .vc-icon-btn {
    width: 36px;
    height: 36px;
  }

  .vc-root {
    margin: 8px 12px 0;
  }

  /*
   * 移动端：三栏折成上下堆叠 —— 快照横向条 → 文件树 → diff。
   *
   * 窄屏上并排三栏每栏都只剩几十像素，diff 会完全没法读；
   * 堆叠后 diff 独占剩余纵向空间，是手机上唯一可用的形态。
   */
  .vc-body {
    grid-template-columns: minmax(0, 1fr);
    /* 快照条与文件树按内容高度，剩余全给 diff */
    grid-template-rows: auto auto minmax(0, 1fr);
    margin-top: 8px;
  }

  /* 快照列表改为横向滚动条：纵向空间留给 diff */
  .vc-commits {
    display: flex;
    gap: 6px;
    overflow-x: auto;
    overflow-y: hidden;
    padding: 8px 10px;
  }

  .vc-day {
    display: none;
  }

  .vc-commit {
    flex: 0 0 auto;
    max-width: 220px;
    background: var(--dsw-bg-surface);
    border: 1px solid var(--dsw-border-strong);
  }

  /* 文件树：手机上限制高度，避免文件多时把 diff 挤出屏幕 */
  .vc-tree-pane {
    max-height: 40dvh;
    border-bottom: 1px solid var(--dsw-border);
  }

  .vc-tree {
    /* 堆叠模式下由父级的 max-height 限制，这里恢复成内容高度 */
    max-height: none;
  }

  /* 触屏上「全部展开/折叠」是常用操作，给足点击区域 */
  .vc-tree-btn {
    min-height: 30px;
    padding: 2px 10px;
  }

  .vc-footer {
    padding: 10px 12px;
  }

  .vc-note {
    display: none;
  }

  .vc-btn {
    min-height: 42px;
    flex: 1;
    justify-content: center;
  }
}
</style>
