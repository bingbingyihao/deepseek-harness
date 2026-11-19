<script setup>
import { ref, computed } from 'vue'
import AppIcon from './AppIcon.vue'
import ToolCallCard from './ToolCallCard.vue'
import ThinkingChunk from './ThinkingChunk.vue'
import TurnChangesCard from './TurnChangesCard.vue'
import { copyText } from '../utils/markdown.js'
import { useLiveMarkdown, useLiveMarkdownList } from '../utils/liveMarkdown.js'

const props = defineProps({
  message: { type: Object, required: true },
  // 是否为同一条助手回复的后续过程行（连续 assistant 消息）：隐藏重复的消息头
  showHead: { type: Boolean, default: true },
  // 该消息是第几次用户提问（1 起；0 = 不是提问）：右侧提问导航用它做锚点序号，
  // 渲染成 data-msg-anchor-index 后，滚动时就能判断「当前读到第几问」
  anchorIndex: { type: Number, default: 0 },
  // 由右侧导航点击跳转过来时短暂描边一下，帮助在长列表里确认落点
  flash: { type: Boolean, default: false },
  // 本轮的版本快照概要（可选）：{ hash, shortHash, time, fileCount, additions, deletions }
  // 由父组件按 messageId 匹配后下发；为空表示这一轮没有文件变更（或版本管理未启用）
  turnCommit: { type: Object, default: null },
  // 惰性拉取该快照的变更文件清单（只在用户点开时调用）
  loadTurnFiles: { type: Function, default: null },
})

// 打开完整版本历史并定位到本轮快照（由 App 统一管理弹窗）
const emit = defineEmits(['open-version'])

const copied = ref(false)

// ---------- 赞 / 踩 ----------
//
// 为什么存 localStorage 而不是后端：这是一条「评价这条回复」，量小、只对自己有意义，
// 而为此加一张表 + 一个接口，收益远小于成本。此前这两个按钮只改内存里的 ref，
// 刷新页面就丢——用户点了半天以为留下了反馈，实际什么都没存。
//
// key 里带 message.id：后端落库消息有稳定 id；流式过程中的临时消息没有 id，
// 用 message.time+内容长度兜一个稳定 key，保证同一轮里点了不会因为重渲染而丢。
const FEEDBACK_PREFIX = 'dsw-feedback:'

function feedbackKey() {
  const m = props.message || {}
  const stable = m.id != null ? `id-${m.id}` : `tmp-${m.time || ''}-${(m.content || '').length}`
  return `${FEEDBACK_PREFIX}${stable}`
}

function loadFeedback() {
  try {
    const v = localStorage.getItem(feedbackKey())
    return v === 'up' || v === 'down' ? v : null
  } catch {
    return null
  }
}

const feedback = ref(loadFeedback())

/** 点同一边取消，点另一边切换；结果落本地，刷新后仍是这个状态。 */
function onFeedback(next) {
  const value = feedback.value === next ? null : next
  feedback.value = value
  try {
    if (value) localStorage.setItem(feedbackKey(), value)
    else localStorage.removeItem(feedbackKey())
  } catch {
    /* 存储不可用（隐私模式）时只保留本次会话内的状态 */
  }
}

const isUser = computed(() => props.message.role === 'user')

// ---------- 正文渲染（流式期间节流） ----------
// 不能写成 computed(() => renderMarkdown(content))：流式时每个 delta 都会让它重算，
// 而单次渲染代价随文本线性增长，累计是 O(n²)，长回复后半段会明显掉帧。
// 这里改为节流渲染：内容几乎实时（120ms），但渲染次数与文本长度无关。详见 utils/liveMarkdown.js。
const isStreaming = computed(() => !!props.message.streaming)
const html = useLiveMarkdown(
  () => props.message.content,
  () => isStreaming.value
)

// ---------- 上下文压缩点（role=summary）：展示为「上下文已压缩」卡片 ----------
const isSummary = computed(() => props.message.role === 'summary')
const summaryOpen = ref(false) // 默认收起，避免长摘要占满一屏
/** 卡片右侧元信息：压缩前/后占用 + 汇总条数 + 时间（缺项自动省略）。 */
const summaryMeta = computed(() => {
  const stats = props.message.stats || {}
  const parts = []
  if (typeof stats.beforeK === 'number' && typeof stats.afterK === 'number') {
    parts.push(`占用 ${stats.beforeK}k → ${stats.afterK}k`)
  }
  if (stats.messages) parts.push(`汇总 ${stats.messages} 条消息`)
  if (props.message.time) parts.push(props.message.time)
  return parts.join(' · ')
})

// 单轮思考行（新过程行：reasoning 仅存本轮的 summary+steps）
const reasoningDetailLines = computed(() => {
  const r = props.message.reasoning
  const steps = r && Array.isArray(r.steps) ? r.steps : []
  return steps.map((s) => s.detail).filter(Boolean)
})
const toolsList = computed(() => props.message.tools || [])
// 直播/续播中由 SSE round_start 归组的“过程行”：{ think[], text, tools[] }
const hasRows = computed(
  () =>
    Array.isArray(props.message.rows) &&
    props.message.rows.some(
      (r) => r.supplement || (r.think && r.think.length) || r.text || (r.tools && r.tools.length)
    )
)
const lastRowIndex = computed(() =>
  Array.isArray(props.message.rows) ? props.message.rows.length - 1 : -1
)
// 直播过程行正文：按轮次整体节流渲染。
// 这个过程行里的每一段都可能被追加，但一次 delta 只会动最后一段；
// 整组一起重算既简单，也保证「某段被替换/清空」时不会漏渲染。
const rowTexts = computed(() =>
  Array.isArray(props.message.rows) ? props.message.rows.map((r) => r.text || '') : []
)
const rowHtml = useLiveMarkdownList(readRowTexts, () => isStreaming.value)

/**
 * 读取过程行文本。
 *
 * <p>单独抽成函数而不是直接把 computed 传给 useLiveMarkdownList：
 * 这个 getter 会被 watch 追踪，读取 {@code props.message.rows[i].text} 才能形成依赖。
 */
function readRowTexts() {
  return rowTexts.value
}

/** 取第 i 段过程行正文的 HTML（越界时返回空串，避免渲染到别人的内容）。 */
function rowHtmlAt(i) {
  return rowHtml.value[i] || ''
}
const hasBlocks = computed(
  () =>
    props.message.reasoning &&
    Array.isArray(props.message.reasoning.blocks) &&
    props.message.reasoning.blocks.length > 0
)
const hasLiveTimeline = computed(
  () => Array.isArray(props.message.timeline) && props.message.timeline.length > 0
)

/**
 * 过程式轮次行：带工具调用的 assistant 过程行（stats 为空），
 * 渲染顺序为「本轮思考 → 本轮播报正文 → 本轮工具卡」。
 * 旧版聚合消息（stats 存在且携带全部工具卡）继续走下方的时间线/兜底渲染，保证历史消息不变。
 */
const roundRow = computed(
  () =>
    !hasLiveTimeline.value && !hasBlocks.value && toolsList.value.length > 0 && !props.message.stats
)

/**
 * 把一条助手消息渲染为“时间线片段”（思考 / 工具按发生顺序穿插，正文始终在最后）：
 * 1. 直播/续播中：使用事件驱动构建的 timeline；
 * 2. 落库消息：按 reasoning.blocks 引用的 steps 区间与工具索引还原；
 * 3. 旧数据兜底：整段思考 + 工具卡（保持兼容）。
 */
const segments = computed(() => {
  const m = props.message
  const tools = m.tools || []
  const out = []
  const pushThink = (lines) => {
    const ls = (lines || []).filter((l) => l && String(l).trim())
    if (ls.length) out.push({ kind: 'think', lines: ls })
  }

  // 1) 直播 / 续播
  if (Array.isArray(m.timeline) && m.timeline.length) {
    for (const s of m.timeline) {
      if (s.kind === 'think') pushThink(s.lines)
      else if (s.kind === 'tool') {
        const tool = tools.find((t) => String(t.id) === String(s.id))
        if (tool) out.push({ kind: 'tool', tool })
      }
    }
    return out
  }

  const r = m.reasoning
  const steps = (r && Array.isArray(r.steps) ? r.steps : []).map((s) => s.detail)

  // 2) 落库消息：按 blocks 时间线穿插
  if (r && Array.isArray(r.blocks) && r.blocks.length) {
    for (const b of r.blocks) {
      if (b.type === 'think') pushThink(steps.slice(b.from, b.to))
      else if (b.type === 'tool') {
        const tool = tools[b.i]
        if (tool) out.push({ kind: 'tool', tool })
      }
    }
    return out
  }

  // 3) 旧消息兜底：整段思考 + 工具卡
  pushThink(steps)
  tools.forEach((t) => out.push({ kind: 'tool', tool: t }))
  return out
})

// 生成期间，正在被追加的最后一个思考片段自动展开
function isAppendingThink(index) {
  const seg = segments.value[index]
  if (!seg || seg.kind !== 'think') return false
  if (!props.message.streaming) return false
  if (props.message.content) return false
  return index === segments.value.length - 1
}

// 代码块复制（事件委托）
async function onContentClick(e) {
  const btn = e.target.closest('[data-copy]')
  if (!btn) return
  const codeEl = btn.closest('pre')?.querySelector('code')
  if (!codeEl) return
  const ok = await copyText(codeEl.textContent)
  if (ok) {
    const original = btn.textContent
    btn.textContent = '已复制'
    setTimeout(() => {
      btn.textContent = original
    }, 1200)
  }
}

async function onCopyMessage() {
  const ok = await copyText(props.message.content)
  if (ok) {
    copied.value = true
    setTimeout(() => (copied.value = false), 1500)
  }
}

// 生成过程中插入的补充说明：它在流式行里，不在 message.content 上，单独记一份反馈状态
// 记录「哪一行的复制按钮刚被点过」。
// 存行的稳定 key 而不是数组下标：插入/删除行会让下标位移，
// 用下标会出现「刚复制的是这行，高亮却跑到下一行」。
const supplementCopied = ref('')
let supplementCopyTimer = null

async function onCopySupplement(rowKey, content) {
  const ok = await copyText(content || '')
  if (!ok) return
  supplementCopied.value = rowKey
  if (supplementCopyTimer) clearTimeout(supplementCopyTimer)
  // 复位成空串而不是 -1：supplementCopied 现在存的是行 key（字符串），
  // 与 -1 这类数字永远不相等，会让「已复制」高亮一直不消失。
  supplementCopyTimer = setTimeout(() => (supplementCopied.value = ''), 1500)
}
</script>

<template>
  <div
    class="message"
    :class="[
      isUser ? 'message-user' : 'message-assistant',
      {
        'message-grouped': !isUser && !showHead,
        'message-summary': isSummary,
        'message-flash': flash,
      },
    ]"
    :data-msg-anchor="anchorIndex ? message.id : null"
    :data-msg-anchor-index="anchorIndex || null"
  >
    <!-- ===== 上下文压缩摘要（role=summary）：模型上下文的新起点 ===== -->
    <template v-if="isSummary">
      <div class="summary-card">
        <button class="summary-head" @click="summaryOpen = !summaryOpen">
          <span class="summary-icon"><AppIcon name="box-package" :size="14" /></span>
          <span class="summary-title">上下文已压缩</span>
          <span class="summary-meta">{{ summaryMeta }}</span>
          <span class="summary-toggle" :title="summaryOpen ? '收起摘要' : '查看摘要'">
            <AppIcon :name="summaryOpen ? 'chevron-up' : 'chevron-down'" :size="14" />
          </span>
        </button>
        <div v-show="summaryOpen" class="summary-body">
          <p class="summary-hint">
            更早的对话已汇总为下面的摘要：后续对话只携带这份摘要与新消息（原始记录仍保留在上方，可回看）。
          </p>
          <!-- eslint-disable-next-line vue/no-v-html -->
          <div class="md" @click="onContentClick" v-html="html"></div>
        </div>
      </div>
    </template>

    <!-- ===== 用户消息 ===== -->
    <template v-else-if="isUser">
      <div class="user-bubble">
        <span class="user-avatar"><AppIcon name="user" :size="15" /></span>
        <div class="user-content">{{ message.content }}</div>
      </div>
      <div class="msg-meta">
        <span class="msg-role">你</span>
        <span class="msg-time">{{ message.time }}</span>
        <!-- 复制自己发过的话：长指令重新手打一遍代价太大 -->
        <button
          class="msg-action user-copy"
          :class="{ active: copied }"
          :title="copied ? '已复制' : '复制这条发言'"
          @click="onCopyMessage"
        >
          <AppIcon :name="copied ? 'check' : 'copy'" :size="13" />
        </button>
      </div>
    </template>

    <!-- ===== 助手消息 ===== -->
    <template v-else>
      <!-- 头部：模型标识（同一回复的连续过程行隐藏重复头部） -->
      <div v-if="showHead" class="assistant-head">
        <span class="assistant-avatar"><AppIcon name="whale" :size="14" /></span>
        <span class="assistant-model">{{ message.model }}</span>
      </div>

      <!-- ===== 直播/续播：按轮次过程行实时渲染（与落库后的过程式消息一致） ===== -->
      <template v-if="hasRows">
        <div v-for="(row, ri) in message.rows" :key="row.key || ri" class="live-round">
          <!-- 用户在生成过程中插入的补充说明：按插入位置就地展示，不落到列表末尾 -->
          <div v-if="row.supplement" class="live-supplement">
            <div class="user-bubble">
              <span class="user-avatar"><AppIcon name="user" :size="15" /></span>
              <div class="user-content">{{ row.supplement.content }}</div>
            </div>
            <div class="msg-meta">
              <span class="msg-role">你（补充）</span>
              <span class="msg-time">{{ row.supplement.time }}</span>
              <button
                class="msg-action user-copy"
                :class="{ active: supplementCopied === (row.key || ri) }"
                :title="supplementCopied === (row.key || ri) ? '已复制' : '复制这条补充'"
                @click="onCopySupplement(row.key || ri, row.supplement.content)"
              >
                <AppIcon
                  :name="supplementCopied === (row.key || ri) ? 'check' : 'copy'"
                  :size="13"
                />
              </button>
            </div>
          </div>
          <ThinkingChunk
            v-if="row.think && row.think.length"
            :lines="row.think"
            :auto-open="message.streaming && ri === lastRowIndex && !row.text"
          />
          <div v-if="row.text" class="assistant-body">
            <!-- eslint-disable-next-line vue/no-v-html -->
            <div class="md" @click="onContentClick" v-html="rowHtmlAt(ri)"></div>
            <span v-if="message.streaming && ri === lastRowIndex" class="stream-cursor">▍</span>
          </div>
          <div v-if="row.tools && row.tools.length" class="round-tools">
            <ToolCallCard
              v-for="(t, ti) in row.tools"
              :key="t.id || ti"
              :tool="t"
              :live="!!message.streaming"
            />
          </div>
        </div>
      </template>

      <!-- ===== 过程式轮次行：本轮思考 → 播报正文 → 本轮工具卡 ===== -->
      <template v-else-if="roundRow">
        <ThinkingChunk v-if="reasoningDetailLines.length" :lines="reasoningDetailLines" />
        <div v-if="message.content" class="assistant-body">
          <!-- eslint-disable-next-line vue/no-v-html -->
          <div class="md" @click="onContentClick" v-html="html"></div>
          <span v-if="message.streaming" class="stream-cursor">▍</span>
        </div>
        <div class="round-tools">
          <ToolCallCard
            v-for="(t, ti) in toolsList"
            :key="t.id || ti"
            :tool="t"
            :live="!!message.streaming"
          />
        </div>
      </template>

      <!-- ===== 旧格式/聚合时间线：思考与工具按时间线穿插，正文整体在最后 ===== -->
      <template v-else>
        <div v-if="segments.length" class="assistant-timeline">
          <template v-for="(seg, i) in segments" :key="i">
            <ThinkingChunk
              v-if="seg.kind === 'think'"
              :lines="seg.lines"
              :auto-open="isAppendingThink(i)"
            />
            <ToolCallCard
              v-else-if="seg.kind === 'tool'"
              :tool="seg.tool"
              :live="!!message.streaming"
            />
          </template>
        </div>

        <!-- 正文 -->
        <div class="assistant-body">
          <!-- eslint-disable-next-line vue/no-v-html -->
          <div class="md" @click="onContentClick" v-html="html"></div>
          <span v-if="message.streaming" class="stream-cursor">▍</span>
        </div>
      </template>

      <!--
        本轮文件变更提示（版本快照）：紧跟在回复正文下方、交付文件之前。

        位置刻意选在「这一轮回复的末尾」而不是会话顶部：用户看完这段回复，自然会想知道
        「它到底动了哪些文件」，提示就在手边；点「查看变更」可打开完整 diff。
        只在有快照（turnCommit）且确实有文件变更时渲染，普通问答不会多出任何东西。
      -->
      <TurnChangesCard
        v-if="turnCommit && Number(turnCommit.fileCount) > 0"
        :commit="turnCommit"
        :load-files="loadTurnFiles || (() => Promise.resolve([]))"
        @open="(payload) => emit('open-version', payload)"
      />

      <!-- 交付文件 -->
      <div v-if="message.deliverables?.length" class="deliverables">
        <div class="deliverables-head">
          <span class="deliverables-title">交付文件</span>
          <span class="deliverables-count">{{ message.deliverables.length }} 个文件</span>
        </div>
        <div v-for="(f, i) in message.deliverables" :key="i" class="deliverable-item">
          <span class="deliverable-icon">
            <AppIcon :name="f.type === 'modified' ? 'file-modified' : 'file-plus'" :size="14" />
          </span>
          <div class="deliverable-info">
            <span class="deliverable-path">{{ f.path }}</span>
            <span class="deliverable-note">{{ f.note }}</span>
          </div>
          <span class="deliverable-type" :class="f.type">{{
            f.type === 'modified' ? '已修改' : '新建'
          }}</span>
        </div>
      </div>
      <!-- 远程操作总结：由后端从审计表确定性生成（逐条命令 + 退出码 + 影响面 + 回滚提示），
           不是模型自述，可逐项核对 -->
      <div v-if="message.sshSummary" class="ssh-summary">
        <div class="ssh-summary-head">
          <AppIcon name="terminal" :size="13" />
          <span class="ssh-summary-title">远程操作总结</span>
          <span class="ssh-summary-note">由审计记录生成，非模型自述</span>
        </div>
        <pre class="ssh-summary-pre">{{ message.sshSummary }}</pre>
      </div>

      <!-- 操作行（过程轮次行精简，不重复展示）
           只保留真正有行为的按钮：复制、赞踩（本地持久化）。
           「从此处分支 / 重新生成 / 更多操作」此前是空壳（没有 @click），
           点了有视觉反馈却什么都不发生，比没有更伤信任——去掉，等真正实现后再加回来。 -->
      <div v-if="!roundRow" class="message-actions">
        <button
          class="msg-action"
          :class="{ active: copied }"
          :title="copied ? '已复制' : '复制'"
          @click="onCopyMessage"
        >
          <AppIcon :name="copied ? 'check' : 'copy'" :size="14" />
        </button>
        <span class="action-divider"></span>
        <button
          class="msg-action"
          :class="{ active: feedback === 'up' }"
          :title="feedback === 'up' ? '已标记有帮助（点击取消）' : '这条回复有帮助'"
          @click="onFeedback('up')"
        >
          <AppIcon name="thumb-up" :size="14" />
        </button>
        <button
          class="msg-action"
          :class="{ active: feedback === 'down' }"
          :title="feedback === 'down' ? '已标记没帮助（点击取消）' : '这条回复没帮助'"
          @click="onFeedback('down')"
        >
          <AppIcon name="thumb-down" :size="14" />
        </button>
      </div>

      <!-- 会话统计行 -->
      <div v-if="message.stats" class="stats-line">
        <span class="stats-item">轮次 {{ message.stats.turns }}</span>
        <span class="stats-dot">·</span>
        <span class="stats-item">步骤 {{ message.stats.steps }}</span>
        <span class="stats-dot">·</span>
        <span class="stats-item">LLM {{ message.stats.llmTime }}</span>
        <span class="stats-dot">·</span>
        <span class="stats-item">工具 {{ message.stats.toolTime }}</span>
        <span class="stats-dot">·</span>
        <span class="stats-item">首 token {{ message.stats.firstToken }}</span>
        <span class="stats-dot">·</span>
        <span class="stats-item">{{ message.stats.tokPerSec }} tok/s</span>
        <span class="stats-dot">·</span>
        <span class="stats-item">缓存命中 {{ message.stats.cacheHit }}</span>
        <span class="stats-dot">·</span>
        <span class="stats-item"
          >入 {{ message.stats.inputTokens }} / 出 {{ message.stats.outputTokens }}</span
        >
        <span class="stats-more"><AppIcon name="gauge" :size="13" /></span>
      </div>
    </template>
  </div>
</template>

<style scoped>
.message {
  padding: 18px 0;
  animation: msg-in 0.25s ease both;
  /* 长会话的渲染成本：让浏览器跳过「离屏消息」的布局与绘制。
   *
   * 元素仍在 DOM 里——会话内查找的 TreeWalker 与提问导航的 querySelector
   * 都能照常找到它，因此这两项依赖 DOM 的功能不受影响；只是不在视口内时
   * 不做 layout/paint，长会话首屏与滚动都明显更轻。
   *
   * contain-intrinsic-size 是「离屏时的估算高度」，用于撑出滚动条长度；
   * 滚到附近浏览器会自动渲染并按真实高度校正。取 220px 大致是一条带正文的
   * 助手回复的高度，估得准不准只影响滚动条的瞬时手感，不影响最终渲染。
   *
   * 为什么不用虚拟滚动：那要自己维护高度缓存、滚动锚定与「跳到未渲染消息」
   * 的补偿，而本项目有两个强依赖 DOM 存在的功能（会话内查找、提问导航），
   * 改动面与回归风险都远大于收益。 */
  content-visibility: auto;
  contain-intrinsic-size: auto 220px;
}

@keyframes msg-in {
  from {
    opacity: 0;
    transform: translateY(6px);
  }
  to {
    opacity: 1;
    transform: none;
  }
}

/* ===== 从右侧提问导航跳转过来的落点提示 =====
   用 outline/圆角背景做一次短暂闪烁：只闪一次，不改变布局（不参与动画的宽高）。
   写法上避开 border（会挤出 1~2px 位移，跳转后看起来没对准目标）。 */
.message-flash {
  border-radius: var(--dsw-radius-md);
  animation: msg-flash 1.2s ease-out 1;
}

@keyframes msg-flash {
  from {
    background: var(--dsw-accent-soft);
    box-shadow: 0 0 0 2px var(--dsw-border-accent);
  }
  to {
    background: transparent;
    box-shadow: 0 0 0 2px transparent;
  }
}

/* 尊重系统「减少动态效果」设置：闪烁退化为短暂静态高亮 */
@media (prefers-reduced-motion: reduce) {
  .message-flash {
    animation: none;
    background: var(--dsw-accent-softer);
    box-shadow: 0 0 0 2px var(--dsw-border-accent);
  }
}

/* ===== 上下文压缩摘要卡片（role=summary） ===== */
.message.message-summary {
  padding: 14px 0;
}

.summary-card {
  border: 1px solid var(--dsw-border);
  border-left: 3px solid var(--dsw-amber);
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface);
  overflow: hidden;
}

.summary-head {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 9px 12px;
  text-align: left;
  transition: background 0.13s;
}

.summary-head:hover {
  background: var(--dsw-bg-hover);
}

.summary-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  color: var(--dsw-amber);
  flex-shrink: 0;
}

.summary-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--dsw-text-1);
  flex-shrink: 0;
}

.summary-meta {
  flex: 1;
  min-width: 0;
  font-size: 11.5px;
  color: var(--dsw-text-3);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.summary-toggle {
  display: inline-flex;
  color: var(--dsw-text-3);
  flex-shrink: 0;
}

.summary-body {
  padding: 2px 14px 12px;
  border-top: 1px solid var(--dsw-border);
}

.summary-hint {
  margin: 10px 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--dsw-text-3);
}

/* ===== 用户消息 ===== */
.message-user {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
}

.user-bubble {
  display: flex;
  align-items: center;
  gap: 10px;
  max-width: 88%;
}

.user-avatar {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: 50%;
  background: linear-gradient(135deg, var(--dsw-accent), #7a6cff);
  color: #fff;
  flex-shrink: 0;
  margin-top: 2px;
}

/*
 * 生成过程中插入的补充说明：视觉上沿用用户气泡（它就是用户说的话），
 * 但整体靠右对齐并留出上间距，让它在助手的连续输出中间「断开」一下，
 * 用户一眼就能看出「这句是我中途补的」。
 */
.live-supplement {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  margin: 10px 0;
}

.live-supplement .user-bubble {
  /* 补充是插话，比正式提问矮一点、弱一点，避免抢主线 */
  opacity: 0.96;
}

/*
 * 用户发言的复制按钮：挂在「你 · 时间」这一行末尾，
 * 默认低调，鼠标移到消息上才明显——它是备用入口，不该抢正文的注意力。
 */
.user-copy {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  opacity: 0;
  transition:
    opacity 0.13s,
    background 0.13s,
    color 0.13s;
}

.message-user:hover .user-copy,
.live-supplement:hover .user-copy,
.user-copy:focus-visible,
.user-copy.active {
  opacity: 1;
}

.user-copy:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.user-copy.active {
  color: var(--dsw-green);
}

/* 触屏没有 hover：直接常显，否则用户根本没有入口 */
@media (hover: none) {
  .user-copy {
    opacity: 1;
  }
}

.user-content {
  padding: 9px 14px;
  border-radius: var(--dsw-radius-lg);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border);
  font-size: 14px;
  line-height: 1.65;
  color: var(--dsw-text-1);
  /* pre-wrap：保留用户输入里的换行与连续空格（普通 div 会把它们折叠成一个空格，
     用户写的多行提问会挤成一整段）；同时保留自动折行，长段落不会撑出横向滚动。 */
  white-space: pre-wrap;
  /* 不带连字符的超长串（URL、哈希、base64）强制断行，避免撑破气泡 */
  overflow-wrap: anywhere;
  word-break: break-word;
}

.msg-meta {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 5px;
  font-size: 12px;
  color: var(--dsw-text-3);
}

/* ===== 助手消息 ===== */
.assistant-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.assistant-avatar {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  border-radius: 7px;
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
  flex-shrink: 0;
}

.assistant-model {
  font-size: 13px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.assistant-reason-time {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  color: var(--dsw-text-3);
}

/* 时间线片段容器（思考块与工具卡都有各自内部样式与间距） */
.assistant-timeline {
  margin-bottom: 4px;
}

/* 过程式轮次行的工具卡容器：紧贴上方播报正文 */
.round-tools {
  display: flex;
  flex-direction: column;
  margin-top: 6px;
}

/* 直播中的逐轮过程行：行间用细虚线分隔，体现“一轮接一轮”的节奏 */
.live-round + .live-round {
  margin-top: 8px;
  padding-top: 6px;
  border-top: 1px dashed var(--dsw-border);
}

/* 同一条回复的连续过程行：压缩行距、隐藏消息头后保持连续感 */
.message-grouped,
.message-assistant {
  padding-top: 0;
  padding-bottom: 0;
}

/* 正文 */
.assistant-body {
  padding-right: 4px;
  margin-top: 12px;
}

.stream-cursor {
  display: inline-block;
  margin-left: 2px;
  color: var(--dsw-accent-hover);
  animation: cursor-blink 1s step-start infinite;
}

@keyframes cursor-blink {
  50% {
    opacity: 0;
  }
}

/* 已停止提示 */
.stopped-note {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  margin-top: 6px;
  padding: 3px 10px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-amber-soft);
  color: var(--dsw-amber);
  font-size: 12px;
}

/* 远程操作总结（后端从审计表生成，非模型自述） */
.ssh-summary {
  margin-top: 10px;
  border: 1px solid var(--dsw-border);
  border-radius: 8px;
  overflow: hidden;
}

.ssh-summary-head {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 7px 10px;
  background: var(--dsw-bg-base, rgba(127, 127, 127, 0.06));
  border-bottom: 1px solid var(--dsw-border);
  font-size: 12.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.ssh-summary-note {
  font-weight: 400;
  font-size: 11.5px;
  color: var(--dsw-text-3, var(--dsw-text-2));
}

.ssh-summary-pre {
  margin: 0;
  padding: 10px;
  max-height: 420px;
  overflow: auto;
  font-family: var(--dsw-font-mono, monospace);
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
  color: var(--dsw-text-1);
}
/* 交付文件 */
.deliverables {
  margin: 14px 0 6px;
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface);
  overflow: hidden;
}

.deliverables-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 14px;
  border-bottom: 1px solid var(--dsw-border);
  background: var(--dsw-overlay);
}

.deliverables-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.deliverables-count {
  font-size: 12px;
  color: var(--dsw-text-3);
}

.deliverable-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 14px;
  cursor: pointer;
  transition: background 0.13s;
}

.deliverable-item:hover {
  background: var(--dsw-bg-hover);
}

.deliverable-icon {
  display: inline-flex;
  color: var(--dsw-accent-hover);
  flex-shrink: 0;
}

.deliverable-info {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
}

.deliverable-path {
  font-family: var(--dsw-font-mono);
  font-size: 13px;
  color: var(--dsw-text-1);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.deliverable-note {
  font-size: 12px;
  color: var(--dsw-text-3);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.deliverable-type {
  font-size: 11px;
  padding: 2px 8px;
  border-radius: var(--dsw-radius-pill);
  flex-shrink: 0;
}

.deliverable-type.modified {
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
}

.deliverable-type.created {
  background: var(--dsw-green-soft);
  color: var(--dsw-green);
}

/* 操作行 */
.message-actions {
  display: flex;
  align-items: center;
  gap: 2px;
  margin-top: 12px;
  opacity: 0;
  transition: opacity 0.15s;
}

.message:hover .message-actions {
  opacity: 1;
}

.msg-action {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  transition: all 0.15s;
}

.msg-action:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.msg-action.active {
  color: var(--dsw-accent-hover);
}

.action-divider {
  width: 1px;
  height: 16px;
  background: var(--dsw-border);
  margin: 0 4px;
}

/* 统计行 */
.stats-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 10px;
  font-size: 12px;
  color: var(--dsw-text-3);
  user-select: none;
}

.stats-dot {
  color: var(--dsw-border-strong);
}

.stats-more {
  display: inline-flex;
  align-items: center;
  margin-left: 2px;
  color: var(--dsw-text-3);
  cursor: pointer;
  transition: color 0.15s;
}

.stats-more:hover {
  color: var(--dsw-text-1);
}
/* ============================================================
   触屏适配（手机 / 触屏平板）
   ------------------------------------------------------------
   消息操作行默认 opacity: 0、靠 .message:hover 显示。触屏没有 hover，
   在手机上这一整行（复制 / 赞踩 / 重新生成 / 更多）永远不可见、点不到。
   用 (hover: none) 判定而不是宽度断点：触屏平板（769–1024px）同样需要常显。
   注意必须写在本组件的 scoped 样式里：scoped 规则带 [data-v-*]，
   比 theme.css 里的全局同名规则优先级更高，放全局会被这里的 opacity: 0 压掉。
   ============================================================ */
@media (hover: none) {
  .message-actions {
    opacity: 1;
  }
}
</style>
