<script>
export default {
  name: 'ChatComposer',
}
</script>

<script setup>
import { ref, computed, watch, onMounted, onBeforeUnmount, reactive, nextTick } from 'vue'
import AppIcon from './AppIcon.vue'
import BottomSheet from './BottomSheet.vue'
import { api } from '../api/index.js'
import { showMessage } from '../utils/message.js'
import { confirmDialog } from '../utils/modal.js'
const props = defineProps({
  sending: { type: Boolean, default: false },
  sessionId: { type: [String, Number], default: null },
  // 当前上下文缺少工作区时，聊天框切换为“选择文件夹”入口
  needsFolder: { type: Boolean, default: false },
  // 当前生效的文件夹路径（已绑定工作区的路径，或新会话已选未绑定的路径）
  folderPath: { type: String, default: '' },
  // 是否允许更换文件夹（仅“已选未绑定”状态）
  folderChangeable: { type: Boolean, default: false },
  // 是否正在压缩上下文（当前会话所属的压缩请求）：压缩按钮显示进度并禁用
  compressing: { type: Boolean, default: false },
  // 是否有其它会话正在压缩（全局同时只跑一个压缩任务）：本会话按钮置灰并说明原因
  compressBusy: { type: Boolean, default: false },
  // 压缩点之后是否还有新对话内容（没有时可压缩按钮置灰，避免白点一次）
  compressable: { type: Boolean, default: true },
  // 移动端（≤768px）：工具栏精简为「＋ / 输入框 / 发送」，其余入口收进底部抽屉；
  // 同时把回车默认行为改为换行（可在抽屉里开关）
  isMobile: { type: Boolean, default: false },
  // 移动端当前打开的底部抽屉（''/'actions'/'status'/'composer'）：由父组件持有，保证互斥
  sheet: { type: String, default: '' },
  // 是否为临时会话：临时会话的产物可弃，因此多一个「转正」入口（搬到项目文件夹并改绑）
  sessionTemp: { type: Boolean, default: false },
  // 只读（Agent 已停止服务 / 无权限）：输入、附件、上传、补充、压缩、handoff 全部禁用。
  //
  // 为什么做成一个 prop 而不是让调用方 v-if 掉整个输入框：只读态下仍然要展示
  // 上下文占用与占用提示（用户得能看懂「为什么这里打不了字」），整块消失会让人以为页面坏了。
  readOnly: { type: Boolean, default: false },
  // 缺工作区路径时的兜底准备：返回 true 表示已就绪，可以继续点选文件。
  //
  // Agent 页用它实现「先建一条会话」——Agent 会话的沙箱目录由服务端在开新对话时创建，
  // 页面上没有「选文件夹」这个概念（也不该有），因此不能走 pick-folder 那条路。
  ensureFolder: { type: Function, default: null },
  // 上下文占用的取数函数：(sessionId) => Promise<{used, total}>。
  //
  // 为什么允许注入：Agent 页的会话必须走 /agent-chat/** 前缀（那里会校验 Agent 是否仍可用），
  // 而默认实现走的是通用 /sessions/{id}/context。不注入的话，Agent 下架后
  // 占用条还在、发消息却 409，看起来像页面坏了。不传则沿用通用接口。
  fetchContext: { type: Function, default: null },
})
const emit = defineEmits([
  'send',
  'stop',
  'supplement',
  'pick-folder',
  'handoff',
  'compress',
  'promote',
  'update:sheet',
])

const input = ref('')
/** 输入框 DOM 引用：@ 引用需要读取光标位置与插入路径。 */
const textareaEl = ref(null)
const attachments = ref([])
// 未绑定会话（新会话草稿）或加载失败时的兜底上限（k tokens，与后端默认窗口口径一致）
const DEFAULT_CONTEXT_TOTAL = 1000
const context = ref({ used: 0, total: DEFAULT_CONTEXT_TOTAL })
// 上下文占用的归属会话与请求序号：切会话/新建会话时立即归零，且拒绝旧请求回写覆盖
let contextOwner = null
let contextSeq = 0

/** 清空上下文占用展示（新会话草稿没有任何历史消息）：上限沿用已知模型窗口。 */
function resetContext() {
  contextOwner = null
  context.value = {
    used: 0,
    total: context.value.total > 0 ? context.value.total : DEFAULT_CONTEXT_TOTAL,
  }
}

// ---------- 会话输入草稿：按会话维度持久化到 localStorage，切换/刷新会话时各自恢复 ----------
const DRAFT_PREFIX = 'dsw-composer-draft:'
// 空会话（新会话草稿，sessionId 为空）使用的固定槽位
const DRAFT_EMPTY_KEY = '__empty__'
function draftKeyOf(sessionId) {
  const key = sessionId == null || sessionId === '' ? DRAFT_EMPTY_KEY : String(sessionId)
  return `${DRAFT_PREFIX}${key}`
}
function loadDraft(sessionId) {
  try {
    return localStorage.getItem(draftKeyOf(sessionId)) || ''
  } catch {
    return ''
  }
}
function saveDraft(sessionId, text) {
  try {
    const key = draftKeyOf(sessionId)
    if (text) localStorage.setItem(key, text)
    else localStorage.removeItem(key)
  } catch {
    /* 存储不可用（隐私模式等）时忽略 */
  }
}

// 当前输入内容“归属”的会话：实时保存一律写到该槽，避免切会话瞬间把旧文本误存到新会话
let inputOwnerSid = null

// 上下文占用达到该比例（%）时提示「导入到新对话继续」，不再自动压缩历史
const CONTEXT_HANDOFF_PCT = 80
const handoffDismissedFor = ref(null)

// 上传文件/目录到工作区
const fileMenuOpen = ref(false)
const fileMenuEl = ref(null)
const fileInput = ref(null)
const dirInput = ref(null)
const fileBusy = ref(false)
let uidSeed = 0
function uid() {
  uidSeed += 1
  return `u-${Date.now()}-${uidSeed}`
}

const contextPct = computed(() => {
  if (!context.value.total) return 0
  return Math.min(100, Math.round((context.value.used / context.value.total) * 100))
})

/** 上下文接近上限：提示开新对话续聊，而不是压缩/丢弃历史。 */
const contextNearFull = computed(() => contextPct.value >= CONTEXT_HANDOFF_PCT)
const showHandoffTip = computed(
  () => contextNearFull.value && !!props.sessionId && handoffDismissedFor.value !== props.sessionId
)

// ---------- 生成中追加补充说明 ----------
/**
 * 是否可追加补充：正在生成、且有可发内容（正文或已上传成功的附件）。
 *
 * <p>只在生成中可用：空闲时「发消息」就是正常新对话，不该走补充这条路
 * （补充不新开一轮，语义完全不同）。
 *
 * <p>附件也算内容：用户常常是「补一个日志/截图」而不是打字，此前只认正文，
 * 于是传好附件却点不动补充按钮。
 */
const canSupplement = computed(
  () =>
    !props.readOnly &&
    props.sending &&
    (!!input.value.trim() || attachments.value.some((a) => a.status === 'done'))
)

// ---------- 手动压缩上下文：不等 80%，只要上下文里还有对话内容就能压缩 ----------
/** 是否可压缩：有会话、非只读、未在生成/压缩中（含其它会话在压缩），且当前上下文里有内容。 */
const canCompress = computed(
  () =>
    !!props.sessionId &&
    !props.readOnly &&
    !props.sending &&
    !props.compressing &&
    !props.compressBusy &&
    props.compressable &&
    context.value.used > 0
)

/** 压缩按钮提示：说明当前状态与压缩后的效果。 */
const compressTitle = computed(() => {
  if (props.readOnly) return '只读模式下不能压缩上下文'
  if (!props.sessionId) return '新会话还没有可压缩的对话内容'
  if (props.sending) return '生成中，完成或停止后才能压缩上下文'
  if (props.compressing) return '正在压缩上下文…'
  // 其它会话正在压缩：全局同时只跑一个压缩任务，避免误以为按钮失效
  if (props.compressBusy) return '另一个会话正在压缩上下文，完成后再试'
  if (!props.compressable) return '上次压缩之后还没有新对话，无需再次压缩'
  if (context.value.used <= 0) return '当前上下文为空，无需压缩'
  return `压缩上下文：把已有对话汇总成摘要，之后每轮的输入 token 更少（当前 ${context.value.used}k / ${context.value.total}k）`
})

function dismissHandoffTip() {
  handoffDismissedFor.value = props.sessionId
}

/** 文本非空，或有至少一个已上传成功的附件时可以发送；只读态一律不可发。 */
const canSend = computed(
  () =>
    !props.readOnly &&
    (input.value.trim().length > 0 || attachments.value.some((a) => a.status === 'done'))
)

/** 附件链接可能是相对地址（后端代理下载），统一转成绝对地址后交给模型。 */
function absUrl(u) {
  if (/^https?:\/\//i.test(u)) return u
  return new URL(u, window.location.origin).href
}

// 输入内容实时保存到“当前归属会话”草稿槽位（发送后 input 被清空，重进该会话时输入框保持为空）
watch(input, (value) => {
  if (inputOwnerSid !== undefined) saveDraft(inputOwnerSid, value)
})

async function loadContext(id) {
  const seq = ++contextSeq
  if (!id) {
    // 无会话（新会话草稿：刚点「新建会话」或刚为其选好工作空间）：不存在任何历史消息，占用须清零
    resetContext()
    return
  }
  // 切到另一个会话：先归零再拉取，避免闪现上一会话的占用；请求失败时也不会残留脏值
  if (contextOwner !== id) resetContext()
  contextOwner = id
  try {
    // 优先用调用方注入的取数函数：Agent 页的会话必须走 /agent-chat/** 前缀，
    // 那里会额外校验「你是不是还能用这个 Agent」。走通用 /sessions/{id}/context
    // 会得到「占用条还在、发消息却被 409」的错位观感。
    const data =
      typeof props.fetchContext === 'function'
        ? await props.fetchContext(id)
        : await api.getContext(id)
    if (seq !== contextSeq || contextOwner !== id) return // 已有更新的请求：丢弃过期响应，避免写串
    context.value = {
      used: Number(data?.used) || 0,
      total: Number(data?.total) > 0 ? Number(data.total) : DEFAULT_CONTEXT_TOTAL,
    }
  } catch (e) {
    // 拉取失败：保持已归零的占位，不把其它会话的占用残留到当前输入框
    console.warn('getContext failed:', e)
  }
}

watch(
  () => props.sessionId,
  (newId, oldId) => {
    // 会话切换/新建：先把上一会话的输入草稿落盘，再恢复目标会话草稿，清空不跨会话的附件预览
    if (newId !== oldId) {
      saveDraft(oldId, input.value)
      // 先更新“归属会话”再写入草稿，input 的实时保存 watcher 不会写错槽位
      inputOwnerSid = newId
      input.value = loadDraft(newId)
      attachments.value = []
    }
    loadContext(newId)
  },
  { immediate: true }
)

// ---------- 回车行为 ----------
// 桌面端沿用一直以来的习惯：Enter 发送、Shift+Enter 换行。
// 移动端默认改成「Enter 换行、点按钮发送」——触屏打字时误触回车就发出去很难受；
// 想要 Enter 发送的用户可以在输入区「＋」抽屉里打开开关（持久化到 localStorage）。
const ENTER_SEND_KEY = 'dsw-mobile-enter-send'

const mobileEnterSend = ref(false)
try {
  mobileEnterSend.value = localStorage.getItem(ENTER_SEND_KEY) === '1'
} catch {
  /* 隐私模式等场景下存储不可用：保持默认（Enter 换行） */
}

function setMobileEnterSend(on) {
  mobileEnterSend.value = !!on
  try {
    if (on) localStorage.setItem(ENTER_SEND_KEY, '1')
    else localStorage.removeItem(ENTER_SEND_KEY)
  } catch {
    /* 存储不可用时仅当前会话生效 */
  }
}

/** 当前是否启用「Enter 直接发送」：桌面端恒为 true，移动端由用户开关决定。 */
const enterSends = computed(() => !props.isMobile || mobileEnterSend.value)

// ============================================================
// @ 引用文件
// ------------------------------------------------------------
// 输入 @ 时在输入框上方浮出工作区文件列表，选中后把相对路径插入光标处。
//
// 为什么只做「插入路径」而不做「读取内容一并塞进消息」：
// 模型有 read_file 工具，给它路径它自己会读；把内容塞进 prompt 会立刻吃掉
// 大量 token（一个大文件就可能顶满上下文），而且内容一旦进历史就一直留在那里，
// 后续每轮都要重复付这份 token。路径引用既省 token，也让模型按需读取。
//
// 触发条件刻意收紧为「@ 出现在行首或空白之后」：邮箱、issue 编号里的 @
// 不该弹列表——否则正常打字就被打断，比没有这个功能还烦。
// ============================================================
const mentionOpen = ref(false)
const mentionItems = ref([])
const mentionActive = ref(0)
const mentionLoading = ref(false)
/** @ 字符在 input 中的位置：选中文件时据此替换掉「@ + 已输入的关键字」。 */
const mentionStart = ref(-1)
/** 当前目录（相对工作区根）：支持逐层进入子目录。 */
const mentionDir = ref('')
/** 相对根目录的路径栈，用于「返回上级」。 */
const mentionStack = ref([])
/** 最近一次请求的序号：丢弃过期响应，避免快速输入时旧结果覆盖新结果。 */
let mentionSeq = 0
const MENTION_LIMIT = 50

function closeMention() {
  mentionOpen.value = false
  mentionItems.value = []
  mentionActive.value = 0
  mentionStart.value = -1
  mentionDir.value = ''
  mentionStack.value = []
}

/** 取当前 @ 之前已经输入的关键字（用于过滤）。 */
function mentionKeyword() {
  if (mentionStart.value < 0) return ''
  const caret = textareaEl.value?.selectionStart ?? input.value.length
  return input.value.slice(mentionStart.value + 1, caret)
}

/**
 * 加载目录内容并按关键字过滤。
 *
 * @param dir 相对工作区根的子目录（'' 表示根）
 * @param keyword 过滤词（不区分大小写，匹配文件名）
 */
async function loadMentionDir(dir, keyword) {
  if (!props.folderPath) return
  const seq = ++mentionSeq
  mentionLoading.value = true
  try {
    const data = await api.getFileList(props.folderPath, dir)
    if (seq !== mentionSeq) return // 已有更新的请求，本次结果作废
    // 后端返回字段是 entries（不是 items）：见 FileService.list 的 result.put("entries", …)
    const entries = Array.isArray(data?.entries) ? data.entries : []
    const kw = (keyword || '').toLowerCase()
    const filtered = kw
      ? entries.filter((it) =>
          String(it.name || '')
            .toLowerCase()
            .includes(kw)
        )
      : entries
    // 只保留前 N 项：文件多时列表再长也没人翻，反而挡住输入框
    mentionItems.value = filtered.slice(0, MENTION_LIMIT)
    mentionActive.value = 0
    mentionDir.value = dir
  } catch (e) {
    if (seq !== mentionSeq) return
    // 读取失败不弹错误条：这是输入过程中的辅助功能，失败就当没有列表，
    // 用户仍可正常手打路径。控制台留痕便于排查。
    console.warn('[composer] 读取目录失败:', e?.message || e)
    mentionItems.value = []
  } finally {
    if (seq === mentionSeq) mentionLoading.value = false
  }
}

/** 输入变化时判断是否该弹/更新列表。 */
function syncMention() {
  if (!props.folderPath) return
  const caret = textareaEl.value?.selectionStart ?? input.value.length
  const before = input.value.slice(0, caret)
  const at = before.lastIndexOf('@')
  // 没有 @、或 @ 前不是行首/空白 → 关闭
  if (at < 0 || (at > 0 && !/\s/.test(before[at - 1]))) {
    if (mentionOpen.value) closeMention()
    return
  }
  // @ 与光标之间若出现空白，说明 @ 已经结束（比如「@foo bar」），不再弹
  const kw = before.slice(at + 1)
  if (/\s/.test(kw)) {
    if (mentionOpen.value) closeMention()
    return
  }
  const reopened = !mentionOpen.value || mentionStart.value !== at
  mentionStart.value = at
  mentionOpen.value = true
  // 首次打开（或换了一个 @）时从根开始；继续打字只做本地过滤，不重新请求
  if (reopened) {
    mentionStack.value = []
    loadMentionDir('', kw)
  } else {
    // 同一 @ 下继续输入：在已加载的当前目录里过滤
    loadMentionDir(mentionDir.value, kw)
  }
}

/** 选中某一项：目录则进入，文件则插入路径。 */
function pickMention(item) {
  if (!item) return
  if (item.dir) {
    const next = mentionDir.value ? `${mentionDir.value}/${item.name}` : item.name
    mentionStack.value.push(mentionDir.value)
    loadMentionDir(next, '')
    return
  }
  insertMentionPath(item.path)
}

/** 返回上级目录。 */
function mentionGoUp() {
  if (!mentionStack.value.length) return
  const parent = mentionStack.value.pop()
  loadMentionDir(parent, '')
}

/**
 * 把文件相对路径插入输入框，替换「@ + 已输入关键字」。
 *
 * <p>用相对路径而不是绝对路径：绝对路径在不同机器/容器里会失效，
 * 而模型的工作目录就是工作区根，相对路径对它是可解析的。
 */
function insertMentionPath(absPath) {
  const rel = relativePath(absPath)
  const caret = textareaEl.value?.selectionStart ?? input.value.length
  const head = input.value.slice(0, mentionStart.value)
  const tail = input.value.slice(caret)
  // 路径后补一个空格：让用户可以接着打字，也避免下一次输入被误判为同一个 @
  const inserted = `${rel} `
  input.value = `${head}${inserted}${tail}`
  closeMention()
  // 光标落到插入内容之后
  requestAnimationFrame(() => {
    const el = textareaEl.value
    if (!el) return
    const pos = head.length + inserted.length
    el.focus()
    el.setSelectionRange(pos, pos)
  })
}

/** 绝对路径 → 相对工作区根的路径（统一用 / 分隔）。 */
function relativePath(absPath) {
  const root = String(props.folderPath || '')
    .replace(/\\/g, '/')
    .replace(/\/+$/, '')
  const full = String(absPath || '').replace(/\\/g, '/')
  if (root && full.startsWith(root + '/')) return full.slice(root.length + 1)
  return full
}

/** @ 列表里的键盘导航（上下移动 / 回车选中 / Esc 关闭 / 退格回上级）。 */
function mentionKeydown(e) {
  if (!mentionOpen.value) return false
  if (e.key === 'ArrowDown') {
    e.preventDefault()
    mentionActive.value = (mentionActive.value + 1) % Math.max(mentionItems.value.length, 1)
    return true
  }
  if (e.key === 'ArrowUp') {
    e.preventDefault()
    const n = mentionItems.value.length
    mentionActive.value = (mentionActive.value - 1 + n) % Math.max(n, 1)
    return true
  }
  if (e.key === 'Enter') {
    // 有候选项时回车 = 选中，而不是发送消息
    if (mentionItems.value.length) {
      e.preventDefault()
      pickMention(mentionItems.value[mentionActive.value])
    }
    return true
  }
  if (e.key === 'Escape') {
    e.preventDefault()
    closeMention()
    return true
  }
  if (e.key === 'Backspace' && mentionStack.value.length) {
    // 关键字已删空时，退格回到上级目录（而不是删掉 @）
    if (!mentionKeyword()) {
      e.preventDefault()
      mentionGoUp()
      return true
    }
  }
  return false
}

function handleKeydown(e) {
  // 输入法组合态（选词/未提交）中的回车用于确认候选词，不触发发送
  if (e.isComposing || e.keyCode === 229) return
  // @ 列表打开时优先处理它的按键（上下/回车/Esc），避免误发送
  if (mentionKeydown(e)) return
  if (e.key !== 'Enter' || e.shiftKey) return
  if (!enterSends.value) return // 移动端默认：回车留给换行
  e.preventDefault()
  // 生成中回车 = 追加补充说明（用户此时最自然的动作就是「补一句」）
  if (props.sending) {
    supplement()
    return
  }
  send()
}

/** 输入变化：先同步 @ 列表，其余逻辑不变。 */
function onInputChange() {
  syncMention()
}

/**
 * 已上传成功的附件拼成给模型的引用行（文件名 + 链接），发送与补充共用。
 *
 * <p>只取 status='done'：上传中/失败的附件对模型没有任何意义，
 * 塞进正文只会让它去读一个不存在的地址。
 */
function attachmentLines() {
  const lines = []
  attachments.value.forEach((a) => {
    if (a.status === 'done') lines.push(`[附件] ${a.name}: ${modelUrl(a)}`)
  })
  return lines
}

function send() {
  if (props.needsFolder || props.readOnly || props.sending || !canSend.value) return
  const text = input.value.trim()
  const parts = []
  if (text) parts.push(text)
  // 已上传成功的附件：文件名 + 链接统一交给模型自行获取
  parts.push(...attachmentLines())
  if (!parts.length) return
  input.value = ''
  // 发送后清空本轮附件（上传中/失败的可继续处理）
  attachments.value = attachments.value.filter((a) => a.status !== 'done')
  emit('send', parts.join('\n'))
}

/**
 * 生成中追加补充说明：不中断本轮，agent 会在下一个轮次看到。
 *
 * <p><b>附件要一起带上</b>：补充场景里用户常常是「截个图 / 传个日志补一句」，
 * 此前只把正文发出去，附件留在输入框里——用户以为已经给出去了，agent 却完全看不到，
 * 于是反复追问「请提供日志」，而用户这边看起来附件明明已经传好。
 * 现在与正常发送走同一条拼接规则（正文 + `[附件] 名字: 链接`），
 * 并同样在补完之后清掉已发送的附件。
 *
 * <p>补完立即清空输入框——用户的心理预期是「这句话已经交给它了」，
 * 留在框里会让人以为没发出去、于是再点一次。
 */
function supplement() {
  if (!props.sending || props.readOnly) return
  const text = input.value.trim()
  const parts = []
  if (text) parts.push(text)
  parts.push(...attachmentLines())
  if (!parts.length) return
  input.value = ''
  // 与 send 一致：已交给 agent 的附件清掉，上传中/失败留着继续处理
  attachments.value = attachments.value.filter((a) => a.status !== 'done')
  emit('supplement', parts.join('\n'))
}

/** 生成中点击按钮 = 停止当前生成；空闲时点击 = 发送。 */
function onPrimaryAction() {
  if (props.sending) {
    emit('stop')
    return
  }
  send()
}

// ---------- 上传附件（上传到对象存储 OSS，发送时携带文件名+链接） ----------

// 上传前的大小上限：与后端 spring.servlet.multipart 的配置保持一致（单文件 200MB）。
// 为什么要在前端先拦：超限时后端会返回 413，但那是「整个文件已经传完」之后——
// 用户白白等了几分钟（大文件在慢网络上更久），最后只得到一句「内容太大」。
// 提前拦下来，能立刻告诉用户「这个文件不能传」，错误成本从几分钟降到零。
const MAX_ATTACHMENT_BYTES = 200 * 1024 * 1024

/**
/**
 * 附件准入判定：返回 null 表示可以传，否则返回给用户看的原因。
 *
 * <p>只拦「传上去也没用」的情况：空文件、超限文件。**不按扩展名做白名单**——
 * 用户可能确实需要把一个不常见后缀的日志或配置交给模型看，
 * 而类型风险已由后端在下载侧收敛（非图片一律强制下载，见 AttachmentController）。
 */
function rejectReason(file) {
  if (!file) return '不是有效的文件'
  if (!file.size) return '文件是空的'
  if (file.size > MAX_ATTACHMENT_BYTES) {
    return `文件 ${formatSize(file.size)} 超过单文件上限 ${formatSize(MAX_ATTACHMENT_BYTES)}`
  }
  return null
}
async function addAttachment(e) {
  const picked = Array.from(e.target.files || [])
  e.target.value = ''
  enqueueAttachments(picked)
}

/**
 * 把一批文件排进上传队列（文件选择器与拖拽共用同一条路径）。
 *
 * <p>为什么合并成一个函数：拖拽和点选最终要做的事完全一样（校验 → 建占位 → 上传），
 * 分成两份实现就会出现「拖进来的文件没做大小校验」这种不对称的坑。
 */
function enqueueAttachments(files) {
  const list = Array.from(files || [])
  if (!list.length) return
  // 一次只提示一条汇总信息：拖进 10 个文件时有 3 个超限，逐条弹 3 次只会把界面刷乱
  const rejected = []
  for (const file of list) {
    const reason = rejectReason(file)
    if (reason) {
      rejected.push(`${file.name}：${reason}`)
      continue
    }
    const item = reactive({
      id: uid(),
      name: file.name,
      size: file.size,
      status: 'uploading',
      url: '',
      error: '',
    })
    attachments.value.push(item)
    uploadOneAttachment(item, file)
  }
  if (rejected.length) {
    // 错误类型不自动消失：用户需要看清是哪个文件、为什么不行
    showMessage(`有 ${rejected.length} 个文件未上传 —— ${rejected.join('；')}`, 'error')
  }
}

// ---------- 拖拽上传：把文件拖进输入区即作为附件 ----------
//
// 为什么需要它：桌面端把截图/日志拖进对话框是最顺手的动作，
// 而此前的唯一入口是「点回形针 → 在系统文件对话框里翻目录找到它」——
// 用户往往手已经在拖了，看到没有反应就以为不支持。
//
// 实现要点：
// 1. 只有真正带着文件（dragover 事件里有 Files）才进入拖拽态：
//    拖选文本、拖动页面内元素也都会触发 dragenter/dragover，不加判定会满屏高亮；
// 2. dragenter/dragleave 会在子元素之间反复触发（每穿过一个子节点就一对），
//    因此用计数器而不是布尔量，否则鼠标一动高亮就闪；
// 3. 默认行为必须 preventDefault：不拦的话浏览器会直接打开被拖入的文件，
//    当前页面（连同未发送的草稿）就被替换掉了。
const dragDepth = ref(0)
const dragActive = computed(() => dragDepth.value > 0)

/** 本次拖拽里是否包含文件（而不是文本或页面内元素）。 */
function hasFiles(e) {
  const types = e?.dataTransfer?.types
  if (!types) return false
  // types 是类数组（DOMStringList 或数组），统一按 Array 处理
  return Array.from(types).includes('Files')
}

function onDragEnter(e) {
  if (!hasFiles(e)) return
  e.preventDefault()
  dragDepth.value += 1
}

function onDragOver(e) {
  if (!hasFiles(e)) return
  // 必须持续阻止默认行为，否则 drop 事件不会触发（浏览器认为这里不接受放置）
  e.preventDefault()
  if (e.dataTransfer) e.dataTransfer.dropEffect = 'copy'
}

function onDragLeave(e) {
  if (!hasFiles(e)) return
  e.preventDefault()
  // 计数器归零前都算「还在区域内」：子元素间的抖动不会让高亮闪断
  dragDepth.value = Math.max(0, dragDepth.value - 1)
}

function onDrop(e) {
  if (!hasFiles(e)) return
  e.preventDefault()
  dragDepth.value = 0
  const files = Array.from(e.dataTransfer?.files || [])
  if (!files.length) return
  // 走与「点回形针选文件」完全相同的准入与上传路径（见 enqueueAttachments）
  enqueueAttachments(files)
}

// ---------- 上传文件/目录到工作区（支持单/多文件、目录，覆盖需确认） ----------
function toggleFileMenu() {
  if (fileBusy.value) return
  fileMenuOpen.value = !fileMenuOpen.value
}

// ---------- 移动端：输入区抽屉 ----------
// 抽屉里的动作多为「先选文件再上传」：选完文件系统会弹原生选择器，此时抽屉必须先收起，
// 否则原生选择器返回后仍盖着遮罩，看起来像卡住。因此这里统一先用 closeSheetThen 收口。
const toolsOpen = computed({
  get: () => props.sheet === 'composer',
  set: (v) => emit('update:sheet', v ? 'composer' : ''),
})

/** 收起抽屉后再执行动作（打开原生选择器 / 触发确认框 / 打开文件夹选择器都适用）。 */
function closeSheetThen(fn) {
  emit('update:sheet', '')
  fn()
}

/**
 * 打开「上传到工作区」的系统文件选择器。
 *
 * <p>没有工作区路径时先问调用方能不能准备一个（Agent 页：先建会话拿到服务端沙箱目录），
 * 准备好之后才点开选择器。为什么必须先准备好：文件选择器是原生弹窗，
 * 选完文件才发现没有落点，用户白选一次且没有补救路径。
 */
async function pickFiles(dirMode) {
  fileMenuOpen.value = false
  if (fileBusy.value || props.readOnly) return
  if (!props.folderPath && typeof props.ensureFolder === 'function') {
    const ready = await props.ensureFolder()
    // 等一帧让父组件把新的 folderPath 传下来（props 异步更新）
    await nextTick()
    if (!ready) return
  }
  if (!props.folderPath) {
    showMessage('请先为会话选择文件夹作为工作区', 'error')
    emit('pick-folder')
    return
  }
  if (dirMode) dirInput.value?.click()
  else fileInput.value?.click()
}

async function uploadOneAttachment(item, file) {
  try {
    const res = await api.uploadAttachment(file)
    item.status = 'done'
    item.url = res.url
    item.publicUrl = res.publicUrl
    item.contentType = res.contentType
  } catch (err) {
    item.status = 'error'
    item.error = err.message
  }
}

function removeAttachment(id) {
  attachments.value = attachments.value.filter((a) => a.id !== id)
}

function isImageAttachment(a) {
  return !!a.contentType && a.contentType.startsWith('image/')
}

/**
 * 给模型的附件地址：优先使用公网直链（publicUrl，需 bucket 公开读），
 * 否则退回应用内绝对地址（仅本地可访问，适合本地模型/工具场景）。
 */
function modelUrl(a) {
  if (a.publicUrl && /^https?:\/\//i.test(a.publicUrl)) return a.publicUrl
  return absUrl(a.url || '')
}

async function onFilesPicked(e) {
  const dirMode = e.target === dirInput.value
  const picked = Array.from(e.target.files || [])
  e.target.value = ''
  if (!picked.length) return
  const paths = dirMode
    ? picked.map((f) => f.webkitRelativePath || f.name)
    : picked.map((f) => f.name)
  await doUploadFiles(picked, paths)
}

async function doUploadFiles(files, paths, overwrite = false) {
  fileBusy.value = true
  try {
    const res = await api.uploadFilesToWorkspace({
      root: props.folderPath,
      files,
      paths,
      overwrite,
    })
    showMessage(`已上传 ${res.count} 个文件到工作区`)
  } catch (err) {
    if (err.code === 409 || /已存在/.test(err.message)) {
      const hint = err.message.replace(/^.*[:：]\s*/, '')
      const ok = await confirmDialog({
        title: '同名文件/目录已存在',
        message: hint
          ? `已存在的路径：${hint}\n继续将覆盖这些文件，是否覆盖？`
          : '目标位置已有同名文件/目录，是否覆盖？',
        danger: true,
        confirmText: '覆盖',
      })
      if (ok) await doUploadFiles(files, paths, true)
    } else {
      showMessage(err.message || '上传失败', 'error')
    }
  } finally {
    fileBusy.value = false
  }
}

function onDocClick(e) {
  if (fileMenuEl.value && !fileMenuEl.value.contains(e.target)) {
    fileMenuOpen.value = false
  }
}

onMounted(() => document.addEventListener('click', onDocClick))
onBeforeUnmount(() => document.removeEventListener('click', onDocClick))

// 供父组件（App / AgentApp）在流式回复结束后刷新上下文占用
function refreshContext() {
  loadContext(props.sessionId)
}

/** 供父组件在「新建/切换会话后想直接开打」时聚焦输入框。 */
function focus() {
  textareaEl.value?.focus?.()
}

/** 删除会话后清理其保存在 localStorage 的输入草稿。 */
function discardDraft(sessionId) {
  saveDraft(sessionId, '')
}

defineExpose({ refreshContext, discardDraft, focus })

function formatSize(bytes) {
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB'
  return (bytes / 1024 / 1024).toFixed(1) + ' MB'
}
</script>

<template>
  <footer class="composer-wrap">
    <!-- 无工作区：聊天框切换为“选择文件夹”入口 -->
    <div v-if="needsFolder" class="composer folder-pick">
      <div class="folder-pick-icon">
        <AppIcon name="folder" :size="26" />
      </div>
      <div class="folder-pick-text">
        <span class="folder-pick-title">新会话需要一个文件夹作为工作区</span>
        <span class="folder-pick-desc">AI 的文件 / 命令工具将以该文件夹为根目录</span>
      </div>
      <button class="folder-pick-btn" @click="emit('pick-folder')">选择文件夹…</button>
    </div>

    <div
      v-else
      class="composer"
      :class="{ 'is-drag-over': dragActive, 'is-readonly': readOnly }"
      @dragenter="onDragEnter"
      @dragover="onDragOver"
      @dragleave="onDragLeave"
      @drop="onDrop"
    >
      <!-- 拖拽提示：只在真正拖着文件进来时出现，避免平时占位 -->
      <div v-if="dragActive" class="composer-drop-hint">
        <AppIcon name="paperclip" :size="16" />
        <span>松开即可添加为附件</span>
      </div>
      <!-- 隐藏的原生文件选择器：桌面与移动端共用。
           必须放在 isMobile 分支之外——桌面工具栏在移动端不渲染，
           若把它留在桌面分支里，手机上点「上传文件到工作区 / 上传整个目录」会静默无反应。 -->
      <input ref="fileInput" type="file" multiple hidden @change="onFilesPicked" />
      <input ref="dirInput" type="file" webkitdirectory multiple hidden @change="onFilesPicked" />
      <!-- 当前工作区路径（绑定后只读；已选未绑定可更换） -->
      <div v-if="folderPath" class="folder-chip">
        <AppIcon name="folder" :size="13" class="folder-chip-icon" />
        <!-- 临时会话标记：先让用户知道「这里的东西是可弃的」，再让他决定要不要转正 -->
        <span
          v-if="sessionTemp"
          class="folder-chip-temp"
          title="临时工作区：产物在临时目录中，删除会话时一并清理"
          >临时</span
        >
        <span class="folder-chip-path" :title="folderPath">{{ folderPath }}</span>
        <button
          v-if="sessionTemp"
          class="folder-chip-change"
          title="把这个临时会话的产物搬到项目文件夹，并继续作为项目会话使用"
          @click="emit('promote')"
        >
          转为项目
        </button>
        <button
          v-if="folderChangeable"
          class="folder-chip-change"
          title="更换文件夹"
          @click="emit('pick-folder')"
        >
          更换
        </button>
      </div>

      <!-- 附件预览（上传中 / 已完成 / 失败；图片展示缩略图，点击名称可查看） -->
      <div v-if="attachments.length" class="attachments">
        <div
          v-for="a in attachments"
          :key="a.id"
          class="attachment-chip"
          :class="`status-${a.status}`"
          :title="a.status === 'error' ? a.error : modelUrl(a)"
        >
          <img
            v-if="a.status === 'done' && isImageAttachment(a)"
            class="attach-thumb"
            :src="absUrl(a.url)"
            alt=""
          />
          <AppIcon v-else name="file-text" :size="14" />
          <a
            v-if="a.status === 'done'"
            class="attachment-name"
            :href="absUrl(a.url)"
            target="_blank"
            rel="noopener"
          >
            {{ a.name }}
          </a>
          <span v-else class="attachment-name">{{ a.name }}</span>
          <span class="attachment-size">{{ formatSize(a.size) }}</span>
          <span v-if="a.status === 'uploading'" class="uploading-dot" title="上传中…"></span>
          <span v-else-if="a.status === 'error'" class="attachment-error">失败</span>
          <button class="attachment-remove" @click="removeAttachment(a.id)">
            <AppIcon name="x" :size="12" />
          </button>
        </div>
      </div>

      <!-- 上下文接近上限：提示导入到新对话继续（不压缩、不丢弃原会话） -->
      <transition name="menu">
        <div v-if="showHandoffTip" class="context-handoff">
          <AppIcon name="sparkles" :size="15" class="context-handoff-icon" />
          <div class="context-handoff-main">
            <p class="context-handoff-title">
              上下文已用 <b>{{ contextPct }}%</b>（{{ context.used }}k / {{ context.total }}k）
            </p>
            <p class="context-handoff-desc">
              导入到新对话继续可只带走对话正文，之后每轮的输入 token 会明显更少；
              也可以直接用下方「压缩」把已有对话汇总成摘要。
            </p>
          </div>
          <button
            class="context-handoff-btn"
            :disabled="sending"
            :title="sending ? '生成中，请先停止' : '把对话正文导入新会话，原会话保持不变'"
            @click="emit('handoff')"
          >
            导入到新对话继续
          </button>
          <button class="context-handoff-close" title="本会话不再提示" @click="dismissHandoffTip">
            <AppIcon name="x" :size="13" />
          </button>
        </div>
      </transition>

      <!-- 输入区 -->
      <div class="composer-input">
        <textarea
          ref="textareaEl"
          v-model="input"
          rows="1"
          :placeholder="
            readOnly ? '只读模式：只能查看历史对话' : '输入指令，或使用 @ 引用工作区文件…'
          "
          :disabled="readOnly"
          @keydown="handleKeydown"
          @input="onInputChange"
          @click="syncMention"
          @blur="closeMention"
        ></textarea>

        <!--
          @ 引用文件列表：贴在输入框上方。
          mousedown.prevent 避免 textarea 先失焦导致列表在点击前就关闭。
        -->
        <div v-if="mentionOpen" class="mention-panel">
          <div class="mention-head">
            <button
              v-if="mentionStack.length"
              type="button"
              class="mention-up"
              title="返回上级目录"
              @mousedown.prevent="mentionGoUp"
            >
              <AppIcon name="arrow-left" :size="13" />
              <span>上级</span>
            </button>
            <span class="mention-dir">{{ mentionDir || '工作区根目录' }}</span>
          </div>
          <div v-if="mentionLoading" class="mention-empty">正在读取…</div>
          <div v-else-if="!mentionItems.length" class="mention-empty">没有匹配的文件</div>
          <div v-else class="mention-list">
            <button
              v-for="(item, i) in mentionItems"
              :key="item.path"
              type="button"
              class="mention-item"
              :class="{ active: i === mentionActive }"
              @mousedown.prevent="pickMention(item)"
              @mouseenter="mentionActive = i"
            >
              <AppIcon :name="item.dir ? 'folder' : 'fileText'" :size="14" class="mention-icon" />
              <span class="mention-name">{{ item.name }}</span>
              <span v-if="item.dir" class="mention-tag">目录</span>
            </button>
          </div>
        </div>
        <div class="composer-toolbar">
          <!-- 移动端工具栏：只留「＋ / 输入框（上方） / 发送」，其余入口进抽屉 -->
          <template v-if="isMobile">
            <button
              class="composer-icon-btn plus-btn"
              title="更多输入选项"
              @click="toolsOpen = true"
            >
              <AppIcon name="plus" :size="18" />
            </button>
            <span class="context-mini" :class="{ 'context-near-full': contextNearFull }">
              <span class="context-mini-track">
                <span class="context-mini-fill" :style="{ width: contextPct + '%' }"></span>
              </span>
              <span class="context-mini-pct">{{ contextPct }}%</span>
            </span>
            <!-- 生成中：把输入框里的内容作为补充说明交给 agent（不中断本轮） -->
            <button
              v-if="sending"
              class="supplement-btn"
              :class="{ disabled: !canSupplement }"
              :disabled="!canSupplement"
              title="追加补充说明：不中断本轮，agent 会在下一步看到"
              @click="supplement"
            >
              <AppIcon name="sparkles" :size="15" />
            </button>
            <button
              class="send-btn"
              :class="sending ? 'send-stop-active' : { disabled: !canSend }"
              :title="sending ? '停止生成' : '发送'"
              @click="onPrimaryAction"
            >
              <span v-if="sending" class="send-stop"><AppIcon name="stop" :size="14" /></span>
              <AppIcon v-else name="send" :size="15" />
            </button>
          </template>

          <!-- 桌面端工具栏：保持原样 -->
          <template v-else>
            <div class="composer-tools-left">
              <label
                class="composer-icon-btn"
                :class="{ 'btn-busy': readOnly }"
                :title="
                  readOnly
                    ? '只读模式下不能添加附件'
                    : '添加附件（上传到对象存储，随消息把文件名+链接发给模型）'
                "
              >
                <AppIcon name="paperclip" :size="16" />
                <input type="file" multiple hidden :disabled="readOnly" @change="addAttachment" />
              </label>
              <div ref="fileMenuEl" class="file-add-wrap">
                <button
                  class="composer-icon-btn"
                  :class="{ 'btn-busy': fileBusy || readOnly }"
                  :disabled="readOnly"
                  :title="readOnly ? '只读模式下不能上传文件' : '上传文件/目录到工作区'"
                  @click.stop="toggleFileMenu"
                >
                  <span v-if="fileBusy" class="mini-spinner"></span>
                  <AppIcon v-else name="file-plus" :size="16" />
                </button>
                <transition name="menu">
                  <div v-if="fileMenuOpen" class="file-menu">
                    <button class="file-menu-item" @click="pickFiles(false)">
                      上传文件（可多选）…
                    </button>
                    <button class="file-menu-item" @click="pickFiles(true)">上传整个目录…</button>
                  </div>
                </transition>
              </div>
            </div>

            <!-- 上下文占用条 -->
            <div
              class="context-bar"
              :class="{ 'context-near-full': contextNearFull }"
              :title="`上下文占用 ${context.used}k / ${context.total}k tokens（达 ${CONTEXT_HANDOFF_PCT}% 会提示导入到新对话继续；也可随时点右侧「压缩」把历史汇总为摘要）`"
            >
              <span class="context-label">上下文</span>
              <div class="context-track">
                <div class="context-fill" :style="{ width: contextPct + '%' }"></div>
              </div>
              <span class="context-pct">{{ contextPct }}%</span>
            </div>

            <!-- 手动压缩上下文：不限占用率，用户可随时把已有对话汇总为摘要、释放上下文 -->
            <button
              class="compress-btn"
              :class="{ busy: compressing }"
              :title="compressTitle"
              :disabled="!canCompress"
              @click="emit('compress')"
            >
              <span v-if="compressing" class="mini-spinner"></span>
              <AppIcon v-else name="box-package" :size="13" />
              <span class="compress-btn-text">{{ compressing ? '压缩中…' : '压缩' }}</span>
            </button>

            <!-- 生成中：把输入框里的内容作为补充说明交给 agent（不中断本轮） -->
            <button
              v-if="sending"
              class="supplement-btn"
              :class="{ disabled: !canSupplement }"
              :disabled="!canSupplement"
              title="追加补充说明：不中断本轮，agent 会在下一步看到"
              @click="supplement"
            >
              <AppIcon name="sparkles" :size="15" />
              <span class="supplement-btn-text">补充</span>
            </button>
            <button
              class="send-btn"
              :class="sending ? 'send-stop-active' : { disabled: !canSend }"
              :title="sending ? '停止生成' : '发送（Enter）'"
              @click="onPrimaryAction"
            >
              <span v-if="sending" class="send-stop"><AppIcon name="stop" :size="14" /></span>
              <AppIcon v-else name="send" :size="15" />
            </button>
          </template>
        </div>
      </div>

      <!-- 底部提示：移动端不展示（触屏没有键盘快捷键概念，且要省竖向空间） -->
      <div v-if="!isMobile" class="composer-footer">
        <span>DeepSeek Harness · 内容由 AI 生成，请注意甄别</span>
        <span class="composer-shortcuts">
          <kbd>Enter</kbd> 发送 · <kbd>Shift</kbd> + <kbd>Enter</kbd> 换行
        </span>
      </div>

      <!-- ===== 移动端「输入区工具」抽屉：附件 / 上传 / 语音 / 上下文 ===== -->
      <BottomSheet v-if="isMobile" v-model="toolsOpen" title="输入选项">
        <label class="sheet-item" :class="{ 'is-busy': readOnly }">
          <AppIcon name="paperclip" :size="17" />
          <span class="sheet-item-label">添加附件</span>
          <span class="sheet-item-note">上传到对象存储</span>
          <input type="file" multiple hidden :disabled="readOnly" @change="addAttachment" />
        </label>

        <button
          class="sheet-item"
          :class="{ 'is-busy': fileBusy || readOnly }"
          :disabled="fileBusy || readOnly"
          @click="closeSheetThen(() => pickFiles(false))"
        >
          <span v-if="fileBusy" class="mini-spinner"></span>
          <AppIcon v-else name="file-plus" :size="17" />
          <span class="sheet-item-label">上传文件到工作区</span>
          <span class="sheet-item-note">可多选</span>
        </button>

        <button
          class="sheet-item"
          :disabled="fileBusy || readOnly"
          @click="closeSheetThen(() => pickFiles(true))"
        >
          <AppIcon name="folder-open" :size="17" />
          <span class="sheet-item-label">上传整个目录</span>
        </button>
        <!-- 上下文占用与压缩：触屏看不到占用条的 tooltip，因此把口径说明直接写在这里 -->
        <div class="sheet-section">
          <div class="sheet-section-head">
            <span class="sheet-section-title">上下文占用</span>
            <span class="sheet-section-value" :class="{ warn: contextNearFull }">
              {{ context.used }}k / {{ context.total }}k · {{ contextPct }}%
            </span>
          </div>
          <div class="sheet-track">
            <div
              class="sheet-fill"
              :class="{ warn: contextNearFull }"
              :style="{ width: contextPct + '%' }"
            ></div>
          </div>
          <p class="sheet-tip">
            达 {{ CONTEXT_HANDOFF_PCT }}% 会提示「导入到新对话继续」；压缩会把已有对话汇总成摘要，
            之后每轮输入 token 更少（原记录保留）。
          </p>
        </div>

        <button
          class="sheet-item"
          :disabled="!canCompress"
          :title="compressTitle"
          @click="emit('compress')"
        >
          <span v-if="compressing" class="mini-spinner"></span>
          <AppIcon v-else name="box-package" :size="17" />
          <span class="sheet-item-label">{{ compressing ? '压缩中…' : '压缩上下文' }}</span>
          <span class="sheet-item-note">汇总为摘要</span>
        </button>

        <button
          class="sheet-item"
          :disabled="sending || readOnly"
          @click="closeSheetThen(() => emit('handoff'))"
        >
          <AppIcon name="sparkles" :size="17" />
          <span class="sheet-item-label">导入到新对话继续</span>
          <span class="sheet-item-note">只带对话正文</span>
        </button>

        <button
          v-if="folderChangeable"
          class="sheet-item"
          @click="closeSheetThen(() => emit('pick-folder'))"
        >
          <AppIcon name="folder" :size="17" />
          <span class="sheet-item-label">更换工作区文件夹</span>
        </button>

        <!-- Enter 键行为开关：移动端默认换行，习惯直接发送的用户可打开 -->
        <button class="sheet-item" @click="setMobileEnterSend(!mobileEnterSend)">
          <AppIcon name="corner-down-left" :size="17" />
          <span class="sheet-item-label">Enter 直接发送</span>
          <span class="sheet-switch" :class="{ on: mobileEnterSend }"></span>
        </button>
        <p class="sheet-tip sheet-tip-tail">
          关闭时 Enter 用于换行，靠右侧按钮发送（推荐）；开启后按 Enter 立即发送。
        </p>
      </BottomSheet>
    </div>
  </footer>
</template>

<style scoped>
.composer-wrap {
  padding: 10px 20px 14px;
  position: relative;
}

/* 拖拽悬停：用虚线描边 + 淡底提示「这里可以放」，比只改颜色更明确。
   不用 transform/scale：输入区在布局里占位固定，缩放会带动整页重排。 */
.composer.is-drag-over {
  border-color: var(--dsw-border-accent);
  background: var(--dsw-accent-softer);
}

/* 只读态（Agent 已停止服务 / 无权限）：给输入区一个明确但克制的视觉差异，
   让人一眼看出「这里打不了字」而不是以为输入框坏了。
   只降透明度而不隐藏：占用条与「导入到新对话继续」提示仍要能看到 */
.composer.is-readonly {
  opacity: 0.7;
}

.composer-drop-hint {
  position: absolute;
  inset: 0;
  z-index: 2;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  border-radius: inherit;
  background: var(--dsw-accent-softer);
  /* 遮罩不吃鼠标事件：否则 dragleave/drop 会落在它身上，计数器就乱了 */
  pointer-events: none;
  font-size: 13px;
  color: var(--dsw-accent-hover);
}
.composer {
  max-width: 760px;
  margin: 0 auto;
  /* 拖拽提示遮罩用 absolute inset:0 覆盖整个输入区，因此这里必须是定位上下文；
     否则它会去覆盖整个 .composer-wrap（连输入区上方的留白一起遮住）。 */
  position: relative;
  border: 1px solid var(--dsw-border-strong);
  border-radius: var(--dsw-radius-xl);
  background: var(--dsw-bg-input);
  box-shadow: var(--dsw-shadow-composer);
  transition:
    border-color 0.2s,
    box-shadow 0.2s;
}

.composer:focus-within {
  border-color: var(--dsw-border-accent);
  box-shadow:
    0 0 0 3px var(--dsw-accent-softer),
    var(--dsw-shadow-composer);
}

/* 选择文件夹模式（新会话无工作区时替代输入框） */
.composer.folder-pick {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 16px 20px;
  cursor: pointer;
}

.composer.folder-pick:hover {
  border-color: var(--dsw-border-accent);
}

.folder-pick-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 46px;
  height: 46px;
  border-radius: 12px;
  background: var(--dsw-accent-softer);
  color: var(--dsw-accent-hover);
  flex-shrink: 0;
}

.folder-pick-text {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.folder-pick-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.folder-pick-desc {
  font-size: 12px;
  color: var(--dsw-text-3);
}

.folder-pick-btn {
  padding: 7px 16px;
  border-radius: 9px;
  background: var(--dsw-accent);
  color: #fff;
  font-size: 13px;
  flex-shrink: 0;
  transition: all 0.15s;
}

.folder-pick-btn:hover {
  background: var(--dsw-accent-hover);
}

/* 当前工作区路径条 */
.folder-chip {
  display: flex;
  align-items: center;
  gap: 7px;
  padding: 9px 16px 0;
  font-size: 12px;
  color: var(--dsw-text-3);
}

.folder-chip-icon {
  color: var(--dsw-amber);
  flex-shrink: 0;
}

.folder-chip-path {
  flex: 1;
  min-width: 0;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  font-family: var(--dsw-font-mono);
}

.folder-chip-change {
  padding: 2px 8px;
  border-radius: 5px;
  border: 1px solid var(--dsw-border);
  color: var(--dsw-text-2);
  font-size: 11.5px;
  flex-shrink: 0;
  transition: all 0.13s;
}

.folder-chip-change:hover {
  border-color: var(--dsw-border-accent);
  color: var(--dsw-accent-hover);
}

/* 附件 */
.attachments {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  padding: 12px 16px 0;
}

.attachment-chip {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 5px 8px 5px 10px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border);
  color: var(--dsw-text-2);
  font-size: 12.5px;
}

.attachment-chip > svg {
  color: var(--dsw-accent-hover);
}

.attachment-name {
  max-width: 180px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  color: var(--dsw-text-1);
  text-decoration: none;
  cursor: default;
}
a.attachment-name {
  cursor: pointer;
}
a.attachment-name:hover {
  color: var(--dsw-accent-hover);
  text-decoration: underline;
}

/* 图片附件缩略图 */
.attach-thumb {
  width: 38px;
  height: 38px;
  object-fit: cover;
  border-radius: 6px;
  border: 1px solid var(--dsw-border);
  flex-shrink: 0;
}

.attachment-size {
  color: var(--dsw-text-3);
  font-size: 11.5px;
}

.attachment-remove {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  border-radius: 4px;
  color: var(--dsw-text-3);
  transition: all 0.15s;
}

.attachment-remove:hover {
  background: var(--dsw-red-soft);
  color: var(--dsw-red);
}

/* 输入 */
.composer-input {
  padding: 12px 14px 8px;
  /* @ 列表以此为定位锚点（贴在输入框上方） */
  position: relative;
}

/* ===== @ 引用文件列表 ===== */
.mention-panel {
  position: absolute;
  left: 10px;
  right: 10px;
  bottom: calc(100% - 4px);
  z-index: 30;
  max-height: 260px;
  display: flex;
  flex-direction: column;
  border-radius: 10px;
  background: var(--dsw-bg-surface-2);
  /* 与浮层一致：靠阴影分层而不是描边 */
  box-shadow:
    var(--dsw-shadow-pop),
    0 0 0 1px color-mix(in srgb, var(--dsw-border) 60%, transparent);
  overflow: hidden;
}

.mention-head {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
  border-bottom: 1px solid var(--dsw-border);
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

.mention-up {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 2px 6px;
  border-radius: 5px;
  color: var(--dsw-text-2);
  font-size: 11.5px;
}

.mention-up:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.mention-dir {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  /* 目录用等宽体：路径里的斜杠与层级更易辨认 */
  font-family: var(--dsw-font-mono);
}

.mention-list {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 4px;
}

.mention-item {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 5px 8px;
  border-radius: 6px;
  color: var(--dsw-text-2);
  font-size: 13px;
  text-align: left;
}

/* 键盘上下键与鼠标悬停共用同一个高亮态：两者不该有两种视觉 */
.mention-item.active {
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
}

.mention-icon {
  flex-shrink: 0;
  opacity: 0.75;
}

.mention-name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--dsw-font-mono);
  font-size: 12.5px;
}

.mention-tag {
  flex-shrink: 0;
  font-size: 10.5px;
  color: var(--dsw-text-3);
}

.mention-empty {
  padding: 10px 12px;
  font-size: 12.5px;
  color: var(--dsw-text-3);
}

.composer-input textarea {
  width: 100%;
  border: none;
  outline: none;
  resize: none;
  background: transparent;
  font-size: 14.5px;
  line-height: 1.6;
  color: var(--dsw-text-1);
  min-height: 26px;
  max-height: 100px;
  overflow-y: auto;
}

/* 内容自适应高度（纯 CSS，Electron/Chromium 原生支持，无需 JS 测量）：
   textarea 高度由内容自然排版决定，中文输入法组合期间不会出现行高闪跳；
   内容超过 max-height 上限后转为内部滚动。 */
@supports (field-sizing: content) {
  .composer-input textarea {
    field-sizing: content;
    height: auto;
  }
}

.composer-input textarea::placeholder {
  color: var(--dsw-text-3);
}

.composer-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 8px;
}

.composer-tools-left {
  display: flex;
  align-items: center;
  gap: 2px;
}

.composer-icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  border-radius: var(--dsw-radius-md);
  color: var(--dsw-text-3);
  cursor: pointer;
  transition: all 0.15s;
}

.composer-icon-btn:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

/* 上下文条 */
.context-bar {
  flex: 1;
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  padding: 0 4px;
}

.context-label {
  font-size: 12px;
  color: var(--dsw-text-3);
  white-space: nowrap;
}

.context-track {
  flex: 1;
  height: 5px;
  border-radius: 3px;
  background: var(--dsw-bg-surface-2);
  overflow: hidden;
  min-width: 40px;
}

.context-fill {
  height: 100%;
  border-radius: 3px;
  background: linear-gradient(90deg, var(--dsw-accent), var(--dsw-accent-hover));
  transition: width 0.3s ease;
}

.context-pct {
  font-size: 12px;
  color: var(--dsw-text-3);
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

/* 上下文接近上限：占用条转为警示色 */
.context-near-full .context-fill {
  background: linear-gradient(90deg, var(--dsw-amber), var(--dsw-red));
}

.context-near-full .context-pct {
  color: var(--dsw-amber);
}

/* 「导入到新对话继续」提示条：与上方内容留出间距，标题 + 说明两行排布 */
.context-handoff {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  margin: 12px 14px 2px;
  padding: 10px 12px;
  border: 1px solid rgba(240, 178, 63, 0.26);
  border-radius: var(--dsw-radius-lg);
  background: var(--dsw-amber-soft);
  color: var(--dsw-amber);
  font-size: 12px;
  line-height: 1.55;
}

.context-handoff-icon {
  flex-shrink: 0;
  margin-top: 1px;
}

.context-handoff-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.context-handoff-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--dsw-amber);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.context-handoff-title b {
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}

.context-handoff-desc {
  color: var(--dsw-text-2);
}

.context-handoff-btn {
  flex-shrink: 0;
  align-self: center;
  padding: 5px 12px;
  border: 1px solid var(--dsw-border-accent);
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
  font-size: 12px;
  white-space: nowrap;
  transition: all 0.15s;
}

.context-handoff-btn:hover:not(:disabled) {
  background: var(--dsw-accent);
  color: #fff;
}

.context-handoff-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.context-handoff-close {
  flex-shrink: 0;
  align-self: center;
  display: inline-flex;
  padding: 2px;
  color: var(--dsw-text-3);
}

.context-handoff-close:hover {
  color: var(--dsw-text-1);
}

/* 手动压缩上下文按钮（工具条右侧、发送按钮之前） */
.compress-btn {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 26px;
  padding: 0 10px;
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-surface);
  color: var(--dsw-text-2);
  font-size: 12px;
  white-space: nowrap;
  transition:
    background 0.15s,
    border-color 0.15s,
    color 0.15s;
}

.compress-btn:hover:not(:disabled) {
  background: var(--dsw-bg-hover);
  border-color: var(--dsw-border-accent);
  color: var(--dsw-accent-hover);
}

.compress-btn:disabled {
  opacity: 0.45;
  cursor: default;
}

.compress-btn.busy {
  color: var(--dsw-accent-hover);
  border-color: var(--dsw-border-accent);
}

.compress-btn-text {
  line-height: 1;
}

/* 发送按钮 */
.send-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 34px;
  height: 34px;
  border-radius: 10px;
  background: var(--dsw-accent);
  color: #fff;
  transition: all 0.15s;
  flex-shrink: 0;
}

.send-btn:hover {
  background: var(--dsw-accent-hover);
  box-shadow: 0 2px 12px rgba(77, 107, 254, 0.4);
}

.send-btn.disabled {
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-3);
  box-shadow: none;
  cursor: default;
}

/* ============================================================
   生成中的「补充」按钮
   ------------------------------------------------------------
   放在停止按钮左侧：两者语义相反（补充=继续做，停止=别做了），
   并排展示让用户一眼看清当前有这两个选择，而不是只有「停」。
   ============================================================ */
.supplement-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  height: 34px;
  padding: 0 10px;
  border-radius: 10px;
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-accent-hover);
  border: 1px solid var(--dsw-border-strong);
  font-size: 12.5px;
  transition: all 0.15s;
  flex-shrink: 0;
}

.supplement-btn:hover:not(.disabled) {
  background: var(--dsw-accent-soft);
  border-color: var(--dsw-accent);
}

/* 输入框为空时置灰：补充「空内容」没有意义，置灰比点了报错更直接 */
.supplement-btn.disabled {
  color: var(--dsw-text-3);
  cursor: default;
  opacity: 0.6;
}

/* 生成中：按钮变为醒目的“停止”态，可点击中断 */
.send-btn.send-stop-active {
  background: var(--dsw-red);
  box-shadow: none;
}

.send-btn.send-stop-active:hover {
  background: #e05555;
  box-shadow: 0 2px 12px rgba(242, 97, 97, 0.4);
}

.send-stop {
  display: inline-flex;
}

/* 底部提示 */
.composer-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 16px 10px;
  font-size: 11.5px;
  color: var(--dsw-text-3);
  border-top: 1px solid var(--dsw-border);
}

.composer-shortcuts {
  display: inline-flex;
  align-items: center;
  gap: 3px;
}

kbd {
  font-family: inherit;
  font-size: 10.5px;
  padding: 1px 5px;
  border-radius: 4px;
  border: 1px solid var(--dsw-border-strong);
  border-bottom-width: 2px;
  background: var(--dsw-bg-surface);
  color: var(--dsw-text-2);
}

/* 附件状态 */
.attachment-chip.status-error {
  border-color: var(--dsw-red);
}
.attachment-chip.status-error > svg {
  color: var(--dsw-red);
}
.attachment-error {
  color: var(--dsw-red);
  font-size: 10.5px;
}
.uploading-dot {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  border: 2px solid var(--dsw-accent-softer);
  border-top-color: var(--dsw-accent);
  animation: upload-spin 0.8s linear infinite;
}
@keyframes upload-spin {
  to {
    transform: rotate(360deg);
  }
}

/* 上传文件/目录（工作区） */
.file-add-wrap {
  position: relative;
  display: inline-flex;
}
.file-add-wrap .btn-busy {
  cursor: default;
  opacity: 0.8;
}
.file-menu {
  position: absolute;
  left: 0;
  bottom: calc(100% + 6px);
  z-index: 40;
  min-width: 200px;
  padding: 5px;
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  border-radius: var(--dsw-radius-md);
  box-shadow: var(--dsw-shadow-pop);
}
.file-menu-item {
  display: block;
  width: 100%;
  padding: 7px 10px;
  border-radius: 6px;
  font-size: 13px;
  color: var(--dsw-text-2);
  text-align: left;
  white-space: nowrap;
  transition:
    background 0.13s,
    color 0.13s;
}
.file-menu-item:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}
.mini-spinner {
  width: 13px;
  height: 13px;
  border-radius: 50%;
  border: 2px solid var(--dsw-accent-softer);
  border-top-color: var(--dsw-accent);
  animation: upload-spin 0.8s linear infinite;
}
.menu-enter-active,
.menu-leave-active {
  transition:
    opacity 0.12s,
    transform 0.12s;
}
.menu-enter-from,
.menu-leave-to {
  opacity: 0;
  transform: translateY(4px);
}

/* ===== 移动端：精简工具栏 ===== */
/* 「＋」打开输入区抽屉 */
.plus-btn {
  width: 34px;
  height: 34px;
  color: var(--dsw-text-2);
}

.plus-btn:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

/* 移动端工具栏里只保留一条迷你占用指示：完整口径说明在抽屉里 */
.context-mini {
  flex: 1;
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  padding: 0 2px;
}

.context-mini-track {
  flex: 1;
  height: 5px;
  border-radius: 3px;
  background: var(--dsw-bg-surface-2);
  overflow: hidden;
  min-width: 30px;
}

.context-mini-fill {
  display: block;
  height: 100%;
  border-radius: 3px;
  background: linear-gradient(90deg, var(--dsw-accent), var(--dsw-accent-hover));
  transition: width 0.3s ease;
}

.context-mini-pct {
  font-size: 11.5px;
  color: var(--dsw-text-3);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.context-mini.context-near-full .context-mini-fill {
  background: linear-gradient(90deg, var(--dsw-amber), var(--dsw-red));
}

.context-mini.context-near-full .context-mini-pct {
  color: var(--dsw-amber);
}

/* ===== 窄屏适配（断点与 src/utils/device.js 保持一致） ===== */
@media (max-width: 1024px) {
  .composer-wrap {
    padding: 10px 16px 12px;
  }
}

@media (max-width: 768px) {
  .composer-wrap {
    /* 安全区：让输入区不被 Home 指示条压住 */
    padding: 8px 10px 10px;
    padding-bottom: calc(10px + env(safe-area-inset-bottom, 0px));
  }

  .composer {
    border-radius: 18px;
  }

  .composer-input {
    padding: 10px 12px 8px;
  }

  .composer-input textarea {
    /* ≥16px 时 iOS 聚焦不会自动放大页面 */
    font-size: 16px;
  }

  .composer-toolbar {
    margin-top: 6px;
    gap: 8px;
  }

  .send-btn {
    width: 38px;
    height: 38px;
    border-radius: 12px;
  }

  /* 附件：窄屏下允许换行并压缩名称宽度，避免撑破一行 */
  .attachment-name {
    max-width: 120px;
  }

  .attachments {
    padding: 10px 12px 0;
  }

  /* 接近上限的提示条：窄屏改纵向排列，按钮独占一行 */
  .context-handoff {
    flex-wrap: wrap;
    margin: 10px 12px 2px;
  }

  .context-handoff-btn {
    width: 100%;
    margin-top: 4px;
  }

  .folder-pick {
    flex-wrap: wrap;
    padding: 14px 16px;
  }

  .folder-pick-btn {
    width: 100%;
  }
}
</style>
