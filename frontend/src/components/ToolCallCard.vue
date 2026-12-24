<script setup>
import { ref, computed, inject, onBeforeUnmount, watch } from 'vue'
import AppIcon from './AppIcon.vue'
import ImageViewer from './ImageViewer.vue'
import { renderMarkdown, copyText } from '../utils/markdown.js'

const props = defineProps({
  tool: { type: Object, required: true },
  // 该卡片所属回合是否仍在进行中（直播态）。落库后的历史卡片为 false。
  live: { type: Boolean, default: false },
})

// App.vue provide 的审批回调（仅在 Ask 权限的进行中回合存在）
const onDecide = inject('onToolDecide', null)
// App.vue provide 的「AI 解释命令」回调（查看完整命令弹窗使用）
const onExplain = inject('onExplainCommand', null)
// App.vue provide 的「回填手动执行输出」回调（status=manual 的远程卡片使用）
const onManualOutput = inject('onManualOutput', null)
// App.vue provide 的「解析待识别图片」回调（图片识别卡片点击查看原图）
const onResolveToolImage = inject('onResolveToolImage', null)

const expanded = ref(false)
const alwaysAllow = ref(false) // 「本次任务都允许」勾选状态（仅 ask 卡片可见）
const deciding = ref(false)

/**
 * 「改动预览」是否展开。
 *
 * <p><b>为什么默认收起</b>：写文件的预览动辄几十行，历史消息里每条写操作都铺开一块代码，
 * 会把整段对话淹没——用户想看的是「它改了什么结论」，而不是被三张 diff 顶到屏幕外。
 * 需要细节时再点开，这与上方工具卡本身的折叠逻辑一致（点一次看细节）。
 *
 * <p><b>为什么 Ask 待批准时默认展开</b>：此时用户必须看清「要改什么」才能决定批准与否，
 * 把它折起来等于让人蒙着眼点允许。这也是唯一「有充分理由自动展开」的场景——
 * 它需要用户操作，而历史消息只是阅读。
 */
const previewOpen = ref(props.tool?.status === 'ask')
/** 切换预览展开态。 */
function togglePreview() {
  previewOpen.value = !previewOpen.value
}

/**
 * 预览文本的行数（收起时也显示，让用户知道这次改动有多大）。
 *
 * <p>用 split 计数而不是渲染后测量：文本本来就在手上，一次分割的成本远低于布局读取；
 * 空文本按 0 处理，避免出现「1 行」这种对空内容的误导。
 */
const previewLines = computed(() => {
  const text = String(props.tool?.preview || '')
  if (!text) return 0
  return text.split(/\r?\n/).length
})

// ---------- 远程操作（ssh_*） ----------
// 是否为远程工具调用：后端在 ask 事件里带 remote=true，历史卡片按工具名兜底判断
const REMOTE_TOOLS = ['ssh_exec', 'ssh_read', 'ssh_write', 'ssh_upload']
const isRemote = computed(
  () => props.tool.remote === true || REMOTE_TOOLS.includes(props.tool.name)
)
// 风险等级（后端用确定性规则算出，不依赖模型；缺省按只读处理）
const riskLevel = computed(() => props.tool.riskLevel || 'read')
const riskLabel = computed(() => props.tool.riskLabel || '只读')
// 后端随 ask 事件下发的当前策略：让审批卡能解释「为什么这条还在问我」，
// 并指出去哪里改成统一允许（否则用户只会觉得「怎么又要点一次」）。
const remotePolicy = computed(() => props.tool.remotePolicy || '逐条确认')
// 「我来执行」后展开的输出回填框
const manualOpen = ref(false)
const manualText = ref('')
const manualSubmitted = ref(false)
// 该远程卡片是否待用户手动执行。
// 关键：必须叠加「本轮仍在直播」这个条件。status=manual 会随卡片一起落库并永久保留，
// 若只判断状态，本轮结束（以及刷新页面）后卡片仍会挂着「待你执行」和回填框，
// 而那时 agent 早已走完，回填也不再有任何意义。
const isManual = computed(() => props.tool.status === 'manual' && props.live)

// ---------- 图片识别：查看待识别的图片 ----------
//
// 后端随工具卡下发一份「图片引用」清单（images: [{kind, ref, name}]），只存引用不存
// base64——一张 10MB 的图 base64 后约 13MB，塞进消息表会把列容量撑爆。
// 点击时才按引用去取图（见 App.vue 的 onResolveToolImage）。
const imageRefs = computed(() => {
  const list = props.tool?.images
  return Array.isArray(list) ? list : []
})
// 是否是可查看的图片识别卡片（历史旧数据可能没有 images 字段）
const hasImages = computed(() => imageRefs.value.length > 0)
const imageOpen = ref(false)
// 每张图的加载态：{ url, note, loading, error }
const imageStates = ref([])
let revokedUrls = []
// 上一次加载时用的「引用指纹」：引用变了就重新取图。
//
// 为什么需要它：同一张卡会先后收到 running 与 done 两个事件（按 id 合并），
// 两次都可能带 images；而 running 时后端解析地址可能失败（例如刚配好存储前），
// done 时才带上 url。若只按「长度没变」判断就会永远沿用第一次的结果。
let imageSig = ''

/** 释放已创建的 object URL（附件图用）。 */
function releaseImages() {
  revokedUrls.forEach((u) => {
    try {
      u()
    } catch {
      /* 释放失败不影响展示 */
    }
  })
  revokedUrls = []
}

/** 点开图片弹窗：逐个按引用取图。 */
async function openImages() {
  imageOpen.value = true
  // 引用没变就别重新取（同一个卡片反复点开体验好）
  const sig = JSON.stringify(imageRefs.value)
  if (imageStates.value.length > 0 && sig === imageSig) return
  imageSig = sig
  // 引用变了：先把上一批 blob 地址释放掉，避免泄漏。
  // 同时收掉放大层 —— 它引用的正是即将被释放的那批 object URL，
  // 留着会显示成一张打不开的破图。
  closeZoom()
  releaseImages()
  const list = imageRefs.value
  imageStates.value = list.map(() => ({ url: '', note: '', loading: true, error: '' }))
  for (let i = 0; i < list.length; i++) {
    const item = list[i]
    if (!onResolveToolImage) {
      imageStates.value[i] = {
        url: '',
        note: '',
        loading: false,
        error: '当前页面不支持图片预览',
      }
      continue
    }
    try {
      const res = await onResolveToolImage(item)
      if (res?.revoke) revokedUrls.push(res.revoke)
      imageStates.value[i] = {
        url: res?.url || '',
        note: res?.note || '',
        loading: false,
        error: '',
      }
    } catch (e) {
      imageStates.value[i] = {
        url: '',
        note: '',
        loading: false,
        error: e?.message || '图片加载失败',
      }
    }
  }
}

/**
 * 放大预览：把缩略图铺满屏幕看大图。
 *
 * <p>为什么不用「在新标签页打开」：那会跳出当前页面、丢掉刚看到的识别结果与上下文，
 * 而用户想看大图的动机通常只是「这行字到底写的什么」——就地放大就够了。
 */
const zoomUrl = ref('')
const zoomName = ref('')

function openZoom(url, name) {
  if (!url) return
  zoomUrl.value = url
  zoomName.value = name || ''
}

function closeZoom() {
  zoomUrl.value = ''
  zoomName.value = ''
}

function closeImages() {
  imageOpen.value = false
  // 关掉外层弹窗时，放大层也一起收掉（否则会留在屏幕上、没有任何东西可点）
  zoomUrl.value = ''
}

/**
 * Esc 关闭图片列表弹窗。
 *
 * <p>查看器（ImageViewer）自己处理它那一层的 Esc：它的优先级更高（后挂的监听），
 * 所以按一次 Esc 先关大图、再按一次才关列表 —— 与人「按一次退一层」的直觉一致。
 *
 * <p>这里只在列表弹窗开着时挂监听：一段长对话里可能有几十张工具卡，
 * 让每张都常驻一个 document 监听是白费。
 */
function onImagesKeydown(e) {
  // 查看器开着时不插手：让它自己消费这次 Esc
  if (e.key !== 'Escape' || zoomUrl.value) return
  if (imageOpen.value) closeImages()
}

watch(imageOpen, (on) => {
  if (on) document.addEventListener('keydown', onImagesKeydown)
  else document.removeEventListener('keydown', onImagesKeydown)
})

onBeforeUnmount(() => {
  document.removeEventListener('keydown', onImagesKeydown)
  releaseImages()
})

// 弹窗已经开着时，引用从 running 更新到 done（后端此时才解析出可访问地址）：
// 必须重新取一次，否则用户盯着看的那张图会一直停在「没有可回取的地址」。
watch(
  () => JSON.stringify(imageRefs.value),
  () => {
    if (imageOpen.value) openImages()
  }
)

// ---------- 完整命令弹窗（查看完整命令 + AI 解释该命令） ----------
const cmdOpen = ref(false)
const cmdCopied = ref(false)
const explaining = ref(false)
const explanation = ref('')
const explainError = ref('')
const explainCopied = ref(false)
// 是否为「有完整命令可看」的卡片：run_command 与远程命令类工具都提供入口
// （历史旧数据可能没有 command 字段，则不展示入口）
const isCommand = computed(
  () =>
    (props.tool.name === 'run_command' || REMOTE_TOOLS.includes(props.tool.name)) &&
    !!props.tool.command
)
const explanationHtml = computed(() => (explanation.value ? renderMarkdown(explanation.value) : ''))

function openCommand() {
  cmdOpen.value = true
  cmdCopied.value = false
  explaining.value = false
  explanation.value = ''
  explainError.value = ''
  explainCopied.value = false
}

function closeCommand() {
  cmdOpen.value = false
}

async function onCopyCommand() {
  const ok = await copyText(props.tool.command || '')
  if (ok) {
    cmdCopied.value = true
    setTimeout(() => (cmdCopied.value = false), 1200)
  }
}

/** 请求 AI 解释该命令：经 App.vue 基于当前会话调用后端模型，返回解释文本。 */
async function onExplainCmd() {
  if (explaining.value || !onExplain) return
  explaining.value = true
  explainError.value = ''
  explanation.value = ''
  try {
    const text = await onExplain(props.tool.command)
    explanation.value = text || ''
  } catch (e) {
    explainError.value = e?.message || 'AI 解释失败，请稍后重试'
  } finally {
    explaining.value = false
  }
}

async function onCopyExplanation() {
  const ok = await copyText(explanation.value)
  if (ok) {
    explainCopied.value = true
    setTimeout(() => (explainCopied.value = false), 1200)
  }
}

const toolMeta = {
  read_file: { icon: 'file-search', color: 'var(--dsw-purple)' },
  list_files: { icon: 'folder', color: 'var(--dsw-amber)' },
  search_files: { icon: 'file-search', color: 'var(--dsw-purple)' },
  glob_files: { icon: 'file-search', color: 'var(--dsw-purple)' },
  file_info: { icon: 'file-search', color: 'var(--dsw-amber)' },
  edit_file: { icon: 'file-modified', color: 'var(--dsw-accent)' },
  write_file: { icon: 'file-modified', color: 'var(--dsw-green)' },
  edit_lines: { icon: 'file-modified', color: 'var(--dsw-accent)' },
  apply_patch: { icon: 'file-modified', color: 'var(--dsw-accent)' },
  move_path: { icon: 'file-modified', color: 'var(--dsw-amber)' },
  delete_path: { icon: 'x', color: 'var(--dsw-red)' },
  create_directory: { icon: 'folder', color: 'var(--dsw-green)' },
  run_command: { icon: 'terminal', color: 'var(--dsw-green)' },
  git_status: { icon: 'database', color: 'var(--dsw-purple)' },
  git_diff: { icon: 'file-modified', color: 'var(--dsw-purple)' },
  git_log: { icon: 'database', color: 'var(--dsw-purple)' },
  todo_write: { icon: 'check', color: 'var(--dsw-amber)' },
  security_scan: { icon: 'shield', color: 'var(--dsw-red)' },
  git_commit_check: { icon: 'git-branch', color: 'var(--dsw-purple)' },
  unit_test: { icon: 'check-square', color: 'var(--dsw-green)' },
  functional_test: { icon: 'play', color: 'var(--dsw-green)' },
  builtin_workflow: { icon: 'sliders-h', color: 'var(--dsw-text-2)' },
  session_info: { icon: 'database', color: 'var(--dsw-amber)' },
  recognize_image: { icon: 'image', color: 'var(--dsw-purple)' },
  process_status: { icon: 'terminal', color: 'var(--dsw-green)' },
  process_stop: { icon: 'terminal', color: 'var(--dsw-red)' },
  default: { icon: 'wrench', color: 'var(--dsw-text-2)' },
}

const meta = computed(() => toolMeta[props.tool.name] || toolMeta.default)

/**
 * 处理一次 Ask 审批（决策回调在 App.vue，失败时已弹提示）。
 *
 * @param action 'allow' 让 agent 执行 / 'manual' 用户自己执行 / 'deny' 拒绝
 */
function decide(action) {
  if (deciding.value || !onDecide || props.tool.askId == null) return
  deciding.value = true
  Promise.resolve(
    onDecide({
      askId: props.tool.askId,
      action,
      // 远程工具永不置位「本次任务都允许」（后端也会忽略该字段），这里统一传参即可
      alwaysAllow: isRemote.value ? false : alwaysAllow.value,
      manualOutput: action === 'manual' ? manualText.value : '',
    })
  ).finally(() => {
    deciding.value = false
  })
}

/**
 * 回填手动执行的终端输出。
 *
 * <p>信息获取类命令（cat/df/journalctl）如果没有输出，agent 就无法继续分析；
 * 变更类命令没有输出也没关系，agent 会用只读命令自行验证状态。
 */
function submitManualOutput() {
  if (!onManualOutput || props.tool.askId == null || !manualText.value.trim()) return
  Promise.resolve(onManualOutput({ askId: props.tool.askId, manualOutput: manualText.value })).then(
    () => {
      manualSubmitted.value = true
    }
  )
}
</script>

<template>
  <div class="tool-card" :class="'st-' + (tool.status || 'done')">
    <button class="tool-card-main" @click="expanded = !expanded">
      <span class="tool-icon" :style="{ color: meta.color, background: 'transparent' }">
        <AppIcon :name="meta.icon" :size="14" />
      </span>
      <span class="tool-title">{{ tool.title }}</span>
      <span v-if="tool.status === 'running'" class="tool-status running">
        <span class="spinner"></span>执行中…
      </span>
      <span v-else-if="tool.status === 'ask'" class="tool-status ask">
        <AppIcon name="clock" :size="12" />
        等待批准…
      </span>
      <span v-else-if="tool.status === 'manual' && live" class="tool-status manual">
        <AppIcon name="clock" :size="12" />
        待你执行
      </span>
      <span v-else-if="tool.status === 'manual'" class="tool-status done">
        <AppIcon name="check" :size="12" />
        由你执行
      </span>
      <span v-else-if="tool.status === 'denied'" class="tool-status denied">
        <AppIcon name="x" :size="12" />
        已拒绝
      </span>
      <span v-else class="tool-status done">
        <AppIcon name="check" :size="12" />
        {{ tool.duration || '完成' }}
      </span>
      <AppIcon :name="expanded ? 'chevron-up' : 'chevron-down'" :size="14" class="tool-chevron" />
    </button>

    <!-- 远程操作：目标服务器 + 风险等级（确定性规则算出，不依赖模型） -->
    <div v-if="isRemote && tool.command" class="tool-remote-bar">
      <span class="risk-badge" :class="'risk-' + riskLevel">
        {{ riskLabel }}
      </span>
      <span v-if="live" class="remote-hint">远程命令·每条需人工确认</span>
    </div>

    <!-- 完整命令入口（Ask / 允许模式均可见，可在批准前先查看） -->
    <div v-if="isCommand" class="tool-cmd-bar">
      <button class="tool-cmd-btn" title="查看该命令的完整文本" @click="openCommand">
        <AppIcon name="eye" :size="13" />
        查看完整命令
      </button>
    </div>

    <!-- 图片识别：查看本次待识别的原图（后端只存引用，点击才取图） -->
    <div v-if="hasImages" class="tool-cmd-bar">
      <button
        class="tool-cmd-btn"
        :title="`查看本次待识别的 ${imageRefs.length} 张图片`"
        @click="openImages"
      >
        <AppIcon name="eye" :size="13" />
        查看待识别图片（{{ imageRefs.length }}）
      </button>
    </div>

    <!-- 写类工具的改动预览：Ask 阶段默认展开（要看清才能批准），其余情况默认收起（点开再看） -->
    <div v-if="tool.preview" class="tool-preview" @click.stop>
      <button
        class="tool-preview-head"
        type="button"
        :title="previewOpen ? '收起改动预览' : '展开改动预览'"
        :aria-expanded="previewOpen"
        @click="togglePreview"
      >
        <AppIcon name="file-modified" :size="12" />
        <span class="tool-preview-label">改动预览</span>
        <!-- 行数放在头部：收起状态下也能知道这次改了多少，否则折起来就完全看不出规模 -->
        <span class="tool-preview-lines">{{ previewLines }} 行</span>
        <AppIcon
          :name="previewOpen ? 'chevron-up' : 'chevron-down'"
          :size="13"
          class="tool-preview-chevron"
        />
      </button>
      <!-- 用 v-if 而不是 v-show：默认收起时连 DOM 都不建。
           一段对话里可能有几十条写操作，每条预览都留着 DOM 是无谓的开销；
           展开是用户主动点击（有交互预算），重新构建纯文本节点的成本可以忽略。 -->
      <pre v-if="previewOpen" class="tool-preview-pre">{{ tool.preview }}</pre>
    </div>

    <!-- Ask 权限：等待人工批准的操作区 -->
    <div
      v-if="tool.status === 'ask' && onDecide && tool.askId != null"
      class="tool-ask-actions"
      :class="{ 'is-remote': isRemote }"
      @click.stop
    >
      <!-- 本地工具保留「本次任务都允许」；远程操作永不提供该选项（后端也会忽略） -->
      <label v-if="!isRemote" class="ask-always">
        <input v-model="alwaysAllow" type="checkbox" :disabled="deciding" />
        本次任务都允许
      </label>
      <p v-else class="ask-remote-tip">
        <template v-if="remotePolicy === '只读自动'">
          当前策略「只读自动」：只读命令已自动放行，变更与高危仍需你确认。
        </template>
        <template v-else>
          当前策略「逐条确认」：远程命令逐条询问，不提供「本次任务都允许」。
        </template>
        可在「设置 - 服务器 - 命令执行策略」调整。
        <template v-if="riskLevel === 'dangerous' || riskLevel === 'blocked'">
          该命令风险较高，建议选「我来执行」自行核对后运行。
        </template>
      </p>

      <!-- 「我来执行」的输出回填框（可选） -->
      <div v-if="isRemote && manualOpen" class="ask-manual-box">
        <textarea
          v-model="manualText"
          class="ask-manual-input"
          rows="8"
          placeholder="跑完后可把终端输出粘在这里（可选）。信息获取类命令建议粘贴，agent 才能继续分析；变更类命令不粘也行，agent 会自行验证状态。"
        ></textarea>
      </div>

      <div class="ask-btns">
        <button class="btn-mini danger" :disabled="deciding" @click="decide('deny')">拒绝</button>
        <template v-if="isRemote">
          <button
            class="btn-mini"
            :class="riskLevel === 'dangerous' || riskLevel === 'blocked' ? 'primary' : ''"
            :disabled="deciding"
            @click="manualOpen ? decide('manual') : (manualOpen = true)"
          >
            {{ manualOpen ? '确认已自行执行' : '我来执行' }}
          </button>
          <button
            class="btn-mini"
            :class="riskLevel === 'dangerous' || riskLevel === 'blocked' ? '' : 'primary'"
            :disabled="deciding"
            @click="decide('allow')"
          >
            {{ deciding ? '处理中…' : '允许执行' }}
          </button>
        </template>
        <button v-else class="btn-mini primary" :disabled="deciding" @click="decide('allow')">
          {{ deciding ? '处理中…' : '允许执行' }}
        </button>
      </div>
    </div>

    <!-- 已选择「我来执行」：提示用户去跑，并可回填输出 -->
    <div v-if="isManual" class="tool-manual-actions" @click.stop>
      <p class="ask-remote-tip">
        这条命令等你自行执行。agent 不会执行它，也不会假设它已成功——会用只读命令核实状态。
      </p>
      <template v-if="!manualSubmitted">
        <textarea
          v-model="manualText"
          class="ask-manual-input"
          rows="3"
          placeholder="跑完后可把终端输出粘在这里（可选），agent 会据此继续分析。"
        ></textarea>
        <div class="ask-btns">
          <button
            class="btn-mini primary"
            :disabled="!manualText.trim()"
            title="提交终端输出，供 agent 继续排查"
            @click="submitManualOutput"
          >
            回填输出
          </button>
        </div>
      </template>
      <p v-else class="ask-remote-tip">
        <AppIcon name="check" :size="12" />
        输出已提交，agent 会继续分析。
      </p>
    </div>

    <div v-show="expanded" class="tool-detail">
      <pre class="tool-detail-pre">{{ tool.detail }}</pre>
    </div>
  </div>
  <!-- 完整命令弹窗：查看完整命令 + AI 解释该命令 -->
  <Teleport to="body">
    <Transition name="cmd-fade">
      <div v-if="cmdOpen" class="cmd-mask" @click.self="closeCommand">
        <div class="cmd-card">
          <div class="cmd-head">
            <span class="cmd-title">
              <AppIcon name="terminal" :size="15" />
              完整命令
            </span>
            <button class="cmd-close" title="关闭" @click="closeCommand">
              <AppIcon name="x" :size="15" />
            </button>
          </div>

          <div class="cmd-scroll">
            <pre class="cmd-pre">{{ tool.command }}</pre>
          </div>

          <div class="cmd-foot">
            <button class="cmd-btn ghost" @click="onCopyCommand">
              <AppIcon :name="cmdCopied ? 'check' : 'copy'" :size="13" />
              {{ cmdCopied ? '已复制' : '复制命令' }}
            </button>
            <button class="cmd-btn primary" :disabled="explaining" @click="onExplainCmd">
              <AppIcon name="sparkles" :size="13" />
              {{ explaining ? 'AI 解释中…' : 'AI 解释该命令' }}
            </button>
          </div>

          <!-- AI 解释区 -->
          <div v-if="explaining || explanation || explainError" class="cmd-explain">
            <div v-if="explaining" class="cmd-explain-loading">
              <span class="spinner"></span>
              AI 正在分析这条命令…
            </div>
            <div v-else-if="explainError" class="cmd-explain-error">
              <AppIcon name="x" :size="13" />
              {{ explainError }}
            </div>
            <template v-else>
              <div class="cmd-explain-head">
                <span class="cmd-explain-label">
                  <AppIcon name="sparkles" :size="12" />
                  AI 解释
                </span>
                <button class="cmd-btn tiny ghost" @click="onCopyExplanation">
                  <AppIcon :name="explainCopied ? 'check' : 'copy'" :size="12" />
                  {{ explainCopied ? '已复制' : '复制' }}
                </button>
              </div>
              <!-- eslint-disable-next-line vue/no-v-html -->
              <div class="md cmd-explain-md" v-html="explanationHtml"></div>
            </template>
          </div>
        </div>
      </div>
    </Transition>
  </Teleport>
  <!-- 待识别图片预览弹窗：按需取图（后端只存引用，不存 base64） -->
  <Teleport to="body">
    <Transition name="cmd-fade">
      <div v-if="imageOpen" class="cmd-mask" @click.self="closeImages">
        <div class="cmd-card img-card">
          <div class="cmd-head">
            <span class="cmd-title">
              <AppIcon name="image" :size="15" />
              待识别的图片（{{ imageRefs.length }}）
            </span>
            <button class="cmd-close" title="关闭" @click="closeImages">
              <AppIcon name="x" :size="15" />
            </button>
          </div>

          <div class="cmd-scroll img-scroll">
            <div v-for="(item, i) in imageRefs" :key="i" class="img-item">
              <div class="img-item-head">
                <span class="img-item-name">{{ item.name || `图片 ${i + 1}` }}</span>
              </div>
              <div v-if="imageStates[i]?.loading" class="img-loading">
                <span class="spinner"></span>
                正在加载图片…
              </div>
              <div v-else-if="imageStates[i]?.error" class="img-error">
                <AppIcon name="x" :size="13" />
                {{ imageStates[i].error }}
              </div>
              <p v-else-if="imageStates[i]?.note" class="img-note">
                {{ imageStates[i].note }}
              </p>
              <!-- 缩略图本身就是放大入口：点一下看大图（不用再跳新标签页） -->
              <button
                v-else-if="imageStates[i]?.url"
                class="img-thumb-btn"
                type="button"
                title="点击放大查看"
                @click="openZoom(imageStates[i].url, item.name || `图片 ${i + 1}`)"
              >
                <img
                  class="img-preview"
                  :src="imageStates[i].url"
                  :alt="item.name || `待识别图片 ${i + 1}`"
                />
              </button>
            </div>
            <p v-if="!imageRefs.length" class="img-note">这次调用没有需要展示的图片。</p>
          </div>

          <div class="cmd-foot">
            <button class="cmd-btn ghost" @click="closeImages">关闭</button>
          </div>
        </div>
      </div>
    </Transition>
  </Teleport>
  <!-- 放大预览：点缩略图后在这里看大图（缩放/旋转/拖动由 ImageViewer 负责） -->
  <ImageViewer :url="zoomUrl" :name="zoomName" @close="closeZoom" />
</template>

<style scoped>
.tool-card {
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface);
  overflow: hidden;
  margin: 4px 0;
}

.tool-card.st-denied {
  border-color: rgba(242, 97, 97, 0.45);
}

.tool-card.st-ask {
  border-color: rgba(240, 178, 63, 0.6);
}

.tool-card-main {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 8px 12px;
  text-align: left;
  transition: background 0.13s;
}

.tool-card-main:hover {
  background: var(--dsw-bg-hover);
}

.tool-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.tool-title {
  flex: 1;
  min-width: 0;
  font-size: 13px;
  color: var(--dsw-text-1);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.tool-status {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  flex-shrink: 0;
}

.tool-status.done {
  color: var(--dsw-text-3);
}

.tool-status.running {
  color: var(--dsw-accent-hover);
}

.tool-status.ask {
  color: var(--dsw-amber);
}

.tool-status.denied {
  color: var(--dsw-red);
}

.spinner {
  width: 11px;
  height: 11px;
  border-radius: 50%;
  border: 2px solid var(--dsw-accent-softer);
  border-top-color: var(--dsw-accent);
  animation: spin 0.8s linear infinite;
}

@keyframes spin {
  to {
    transform: rotate(360deg);
  }
}

.tool-chevron {
  color: var(--dsw-text-3);
  flex-shrink: 0;
}

.tool-detail {
  border-top: 1px solid var(--dsw-border);
  background: var(--dsw-bg-code);
}

.tool-detail-pre {
  margin: 0;
  padding: 10px 14px;
  font-family: var(--dsw-font-mono);
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--dsw-text-2);
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 320px;
  overflow-y: auto;
}

/* 写类工具的改动预览（Ask 批准前 + 历史卡片）
   收起/展开由 .tool-preview-head 那个按钮控制，这里只管容器外观 */
.tool-preview {
  border-top: 1px dashed rgba(240, 178, 63, 0.5);
  background: var(--dsw-bg-code);
  padding: 6px 12px 8px;
}

/* 头部本身就是折叠开关：整行都可点，而不是只有那个小箭头 */
.tool-preview-head {
  display: flex;
  align-items: center;
  gap: 5px;
  width: 100%;
  padding: 2px 0;
  border: none;
  background: none;
  font-family: inherit;
  font-size: 12px;
  font-weight: 600;
  color: var(--dsw-amber);
  cursor: pointer;
  text-align: left;
  transition: color 0.13s;
}

.tool-preview-head:hover {
  color: var(--dsw-text-1);
}

.tool-preview-label {
  flex-shrink: 0;
}

/* 行数：低对比度的次要信息，收起时也可见 */
.tool-preview-lines {
  flex: 1;
  min-width: 0;
  font-weight: 400;
  font-size: 11px;
  color: var(--dsw-text-3);
  font-variant-numeric: tabular-nums;
}

.tool-preview-chevron {
  flex-shrink: 0;
  color: var(--dsw-text-3);
}

.tool-preview-head:hover .tool-preview-chevron {
  color: var(--dsw-text-1);
}

.tool-preview-pre {
  margin: 0;
  /* 与上方折叠头部留一点距离：否则预览正文会紧贴「改动预览 12 行」那一行 */
  padding-top: 6px;
  font-family: var(--dsw-font-mono);
  font-size: 12px;
  line-height: 1.55;
  color: var(--dsw-text-2);
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 260px;
  overflow-y: auto;
}

/* Ask 审批操作区（本地工具）：左侧「本次任务都允许」+ 右侧按钮，一行铺开 */
.tool-ask-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 12px;
  border-top: 1px dashed rgba(240, 178, 63, 0.5);
  background: rgba(240, 178, 63, 0.05);
  font-size: 12.5px;
  color: var(--dsw-text-2);
}

/* 远程审批区：与本地工具彻底分开，改为纵向堆叠。
   远程没有「本次任务都允许」，却多出风险提示与输出回填框；
   若继续沿用父级的 row + space-between，这些块会横向互相挤压、
   回填框也会被压成窄条。改为 block 后每个块各自独占一行，
   两边互不影响：本地工具样式保持改造前的样子。 */
.tool-ask-actions.is-remote {
  display: block;
}

/* 远程：说明文字不再需要 flex: 1 去抢剩余空间，独占一行即可 */
.tool-ask-actions.is-remote .ask-remote-tip {
  flex: none;
}

/* 远程：按钮组靠左，与上方的说明、回填框左对齐 */
.tool-ask-actions.is-remote .ask-btns {
  display: flex;
  flex-wrap: wrap;
  justify-content: right;
}

.ask-always {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  cursor: pointer;
  user-select: none;
}

.ask-btns {
  display: inline-flex;
  gap: 8px;
}

/* 远程操作：目标与风险提示条 */
.tool-remote-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  border-top: 1px dashed var(--dsw-border);
  font-size: 12px;
  color: var(--dsw-text-2);
}

.risk-badge {
  display: inline-flex;
  align-items: center;
  padding: 1px 7px;
  border-radius: 10px;
  font-size: 11.5px;
  font-weight: 600;
  border: 1px solid transparent;
}

.risk-badge.risk-read {
  color: var(--dsw-green, #2ea043);
  background: rgba(46, 160, 67, 0.12);
  border-color: rgba(46, 160, 67, 0.35);
}

.risk-badge.risk-change {
  color: #b8860b;
  background: rgba(240, 178, 63, 0.14);
  border-color: rgba(240, 178, 63, 0.45);
}

.risk-badge.risk-dangerous,
.risk-badge.risk-blocked {
  color: var(--dsw-red);
  background: rgba(220, 60, 60, 0.12);
  border-color: rgba(220, 60, 60, 0.4);
}

.remote-hint {
  color: var(--dsw-text-3, var(--dsw-text-2));
}

/* 远程审批：不提供「都允许」，用一段说明替代勾选框 */
.ask-remote-tip {
  flex: 1;
  margin: 0 0 10px;
  line-height: 1.5;
  color: var(--dsw-text-2);
}

/* 「我来执行」的输出回填框：必须独占一行。
   父级已改为 block，但仍显式声明 width + flex-basis：
   这样即使将来被放回 flex 容器里，它也不会被挤成窄条。 */
.ask-manual-box {
  width: 100%;
  flex: 0 0 100%;
  margin-bottom: 10px;
}

/* 「我来执行」之后的待办区（父级是 .tool-card，非 flex）。
   这里的 flex 是给自己的子元素（说明 / 输入框 / 按钮）排版的，
   与 Ask 审批区无关，两块互不影响。 */
.tool-manual-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  width: 100%;
  padding: 8px 12px;
  border-top: 1px dashed rgba(240, 178, 63, 0.5);
  background: rgba(240, 178, 63, 0.05);
  font-size: 12.5px;
  color: var(--dsw-text-2);
}

/* 该区里的说明与输入框独占一行，按钮组紧随其后 */
.tool-manual-actions .ask-remote-tip,
.tool-manual-actions .ask-manual-input {
  flex: 0 0 100%;
}

.ask-manual-input {
  width: 100%;
  box-sizing: border-box;
  resize: none;
  padding: 6px 8px;
  border: 1px solid var(--dsw-border);
  border-radius: 6px;
  background: var(--dsw-bg-base, transparent);
  color: var(--dsw-text-1);
  font-family: var(--dsw-font-mono, monospace);
  font-size: 12px;
  line-height: 1.5;
  outline: none;
  transition:
    border-color 0.2s,
    box-shadow 0.2s;
}

.ask-manual-input:focus-within {
  border-color: var(--dsw-border-accent);
  box-shadow:
    0 0 0 3px var(--dsw-accent-softer),
    var(--dsw-shadow-composer);
}

.btn-mini {
  border: 1px solid var(--dsw-border);
  border-radius: 6px;
  padding: 4px 12px;
  font-size: 12.5px;
  color: var(--dsw-text-1);
  background: var(--dsw-bg-surface);
  cursor: pointer;
  transition: background 0.13s;
}

.btn-mini:hover {
  background: var(--dsw-bg-hover);
}

.btn-mini:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.btn-mini.primary {
  color: #fff;
  background: var(--dsw-accent);
  border-color: transparent;
}

.btn-mini.primary:hover {
  background: var(--dsw-accent-hover);
}

.btn-mini.danger {
  color: var(--dsw-red);
  border-color: rgba(242, 97, 97, 0.5);
}
/* ===== run_command：查看完整命令入口 ===== */
.tool-cmd-bar {
  display: flex;
  align-items: center;
  padding: 5px 12px 8px;
  border-top: 1px dashed var(--dsw-border);
}

.tool-cmd-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  color: var(--dsw-accent-hover);
  padding: 3px 8px;
  border-radius: var(--dsw-radius-sm);
  transition: background 0.13s;
}

.tool-cmd-btn:hover {
  background: var(--dsw-accent-soft);
}

/* ===== 完整命令弹窗 ===== */
.cmd-mask {
  position: fixed;
  inset: 0;
  z-index: 300;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background: rgba(0, 0, 0, 0.5);
  backdrop-filter: blur(3px);
}

.cmd-card {
  width: 640px;
  max-width: 100%;
  max-height: calc(100vh - 48px);
  display: flex;
  flex-direction: column;
  border-radius: var(--dsw-radius-lg);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  box-shadow: var(--dsw-shadow-pop);
  overflow: hidden;
}

.cmd-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 12px 16px;
  border-bottom: 1px solid var(--dsw-border);
  flex-shrink: 0;
}

.cmd-title {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.cmd-title svg {
  color: var(--dsw-green);
}

.cmd-close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  transition:
    background 0.15s,
    color 0.15s;
}

.cmd-close:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.cmd-scroll {
  padding: 12px 16px;
  background: var(--dsw-bg-code);
  border-bottom: 1px solid var(--dsw-border);
  max-height: 220px;
  overflow: auto;
  flex-shrink: 0;
}

.cmd-pre {
  margin: 0;
  font-family: var(--dsw-font-mono);
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--dsw-text-1);
  white-space: pre-wrap;
  word-break: break-all;
}

.cmd-foot {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  padding: 10px 16px;
  flex-shrink: 0;
}

.cmd-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  border: 1px solid transparent;
  border-radius: var(--dsw-radius-sm);
  font-size: 12.5px;
  padding: 6px 14px;
  color: var(--dsw-text-2);
  transition: all 0.15s;
}

.cmd-btn.primary {
  color: #fff;
  background: var(--dsw-accent);
}

.cmd-btn.primary:hover {
  background: var(--dsw-accent-hover);
}

.cmd-btn.ghost {
  background: transparent;
  border-color: var(--dsw-border-strong);
}

.cmd-btn.ghost:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.cmd-btn.tiny {
  padding: 3px 9px;
  font-size: 12px;
}

.cmd-btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

/* AI 解释区 */
.cmd-explain {
  border-top: 1px solid var(--dsw-border);
  background: var(--dsw-overlay);
  padding: 12px 16px 14px;
  overflow: auto;
  flex: 1;
}

.cmd-explain-loading {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  color: var(--dsw-text-2);
}

.cmd-explain-error {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: var(--dsw-red);
}

.cmd-explain-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 6px;
}

.cmd-explain-label {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  font-weight: 600;
  color: var(--dsw-accent-hover);
}

.cmd-explain-md {
  font-size: 13.5px;
}

/* 弹窗过渡 */
.cmd-fade-enter-active,
.cmd-fade-leave-active {
  transition: opacity 0.15s;
}

.cmd-fade-enter-active .cmd-card,
.cmd-fade-leave-active .cmd-card {
  transition: transform 0.15s;
}

.cmd-fade-enter-from,
.cmd-fade-leave-to {
  opacity: 0;
}

.cmd-fade-enter-from .cmd-card,
.cmd-fade-leave-to .cmd-card {
  transform: scale(0.96);
}

/* ===== 待识别图片预览弹窗 ===== */
/* 宽度 560px：480px 时缩略图两侧白边太空，760px 又像个大空白框；
   这个宽度刚好放下常见比例（16:9 / 4:3）的截图而不显得空荡。 */
.img-card {
  width: 360px;
}

/* 弹窗正文沿用了 .cmd-scroll（命令正文用的底色与内距），
   这里把内距收窄：图片贴边更紧凑，留出来的空间都给图本身。 */
.img-scroll {
  max-height: 60vh;
  overflow-y: auto;
  padding: 8px 12px;
  background: var(--dsw-bg-surface);
}

.img-item {
  padding: 8px 0;
  border-bottom: 1px dashed var(--dsw-border);
  display: flex;
  flex-direction: column;
  align-items: center;
}

.img-item:last-child {
  border-bottom: none;
}

.img-item-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 6px;
}

.img-item-name {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* 缩略图本身就是放大入口：整块可点，hover 时给一点「可点」的暗示 */
.img-thumb-btn {
  display: block;
  padding: 0;
  border: none;
  background: none;
  cursor: zoom-in;
  border-radius: var(--dsw-radius-sm);
  transition: opacity 0.13s;
}

.img-thumb-btn:hover .img-preview {
  border-color: var(--dsw-border-accent);
}

.img-loading {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--dsw-text-2);
  padding: 6px 0;
}

.img-error {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12.5px;
  color: var(--dsw-red);
  padding: 6px 0;
}

.img-note {
  margin: 0;
  padding: 6px 0;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--dsw-text-3);
}

.img-preview {
  display: block;
  max-width: 100%;
  max-height: 44vh;
  border-radius: var(--dsw-radius-sm);
  border: 1px solid var(--dsw-border);
  background: var(--dsw-bg-code);
}

/* ============================================================
   窄屏适配：工具卡与「完整命令」弹窗
   ------------------------------------------------------------
   工具卡是手机上操作最密集的区域：
   · Ask 审批区（「本次任务都允许」+ 允许/拒绝）在窄屏会挤成一行溢出，
     且批准按钮是危险操作前的最后一步，必须够大好点；
   · 命令正文/输出是长文本，需允许横向滚动而不是撑破卡片。
   ============================================================ */
@media (max-width: 768px) {
  /* 卡片主行：加高到触控目标，避免点到相邻卡片 */
  .tool-card-main {
    min-height: 48px;
    padding: 10px 12px;
  }

  /* Ask 审批区（本地工具）：勾选与按钮各占一行 */
  .tool-ask-actions {
    flex-direction: column;
    align-items: stretch;
    gap: 8px;
    padding: 10px 12px;
  }

  /* 远程审批区已经是 block，这里只补间距（不改 flex-direction，避免与上面的改造打架） */
  .tool-ask-actions.is-remote {
    padding: 10px 12px;
  }

  .ask-always {
    min-height: 32px;
  }

  .ask-btns {
    gap: 8px;
  }

  .ask-btns .btn-mini {
    flex: 1;
    min-height: 42px;
    font-size: 13.5px;
  }

  /* 「查看完整命令」入口：加高点击区域 */
  .tool-cmd-bar {
    padding: 6px 12px 10px;
  }

  .tool-cmd-btn {
    min-height: 36px;
    padding: 6px 10px;
  }

  /* 详情/预览：长行不撑破卡片，改为横向滚动 */
  .tool-detail-pre,
  .tool-preview-pre {
    font-size: 12px;
    max-height: 240px;
  }

  /* 完整命令弹窗：贴底满宽，按钮整行铺开 */
  .cmd-mask {
    padding: 0;
    align-items: flex-end;
  }

  .cmd-card {
    width: 100%;
    max-height: 88dvh;
    border-radius: 16px 16px 0 0;
    border-bottom: none;
    padding-bottom: env(safe-area-inset-bottom, 0px);
  }

  .cmd-head {
    padding: 12px 14px;
  }

  .cmd-close {
    width: 36px;
    height: 36px;
  }

  .cmd-scroll {
    padding: 12px 14px;
    max-height: 30dvh;
  }

  /* 图片预览弹窗：贴底 + 缩略图高度收紧，避免遮住整屏。
     必须写在 .cmd-scroll 之后 —— 两者优先级相同、靠后者生效，
     而 .img-scroll 与 .cmd-scroll 是同一个元素上的两个类。 */
  .img-scroll {
    max-height: 50dvh;
    padding: 8px 10px;
  }

  .img-preview {
    max-height: 34dvh;
  }

  .cmd-foot {
    flex-wrap: wrap;
    padding: 10px 14px;
  }

  .cmd-btn {
    min-height: 42px;
  }

  .cmd-foot .cmd-btn {
    flex: 1;
  }

  .cmd-explain {
    padding: 12px 14px 14px;
  }
}
</style>
