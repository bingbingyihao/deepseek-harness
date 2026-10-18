<script setup>
// 会话统计对话框：把当前会话内各轮回复已落库的 stats（MessageStats）汇总成一份概览。
//
// 设计取舍：统计口径完全来自后端已落库的每轮 stats（SSE `stats` 事件 → chat_message.stats），
// 前端只做「相加 / 加权平均」，不重新估算 token，因此这里的数字与消息末尾统计行一致；
// 缓存命中率在模型未上报时为 '—'，汇总时跳过未知值而非按 0 计入（避免误导）。
import { ref, computed, watch } from 'vue'
import AppIcon from './AppIcon.vue'
import { api } from '../api/index.js'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  // 当前会话 id（为空表示空会话草稿，无统计可看）
  sessionId: { type: [String, Number], default: null },
  // 会话标题（展示在弹窗头部）
  title: { type: String, default: '' },
  // 当前会话的消息列表（由 App 下发，保证与界面展示的是同一份数据）
  messages: { type: Array, default: () => [] },
})

const emit = defineEmits(['update:modelValue'])

function close() {
  emit('update:modelValue', false)
}

// ---------- 数值解析：后端 stats 里耗时/token 均为「展示用字符串」，汇总前先转成数值 ----------
/** '38.6s' → 38.6；无法解析返回 null。 */
function parseSeconds(text) {
  if (typeof text === 'number') return text
  const m = /^(-?\d+(?:\.\d+)?)\s*s$/.exec(String(text || '').trim())
  return m ? Number(m[1]) : null
}

/** '4.2k' → 4200；'420' → 420；无法解析返回 null。 */
function parseTokens(text) {
  if (typeof text === 'number') return text
  const m = /^(-?\d+(?:\.\d+)?)\s*k?$/i.exec(String(text || '').trim())
  if (!m) return null
  const n = Number(m[1])
  return /k$/i.test(String(text).trim()) ? Math.round(n * 1000) : n
}

/** '62%' → 62；'—' / 缺失 → null（口径未知，不按 0 计入）。 */
function parsePercent(text) {
  const m = /^(-?\d+(?:\.\d+)?)\s*%$/.exec(String(text || '').trim())
  return m ? Number(m[1]) : null
}

function formatSeconds(sec) {
  if (sec == null) return '—'
  if (sec < 60) return `${sec.toFixed(1)}s`
  const min = Math.floor(sec / 60)
  return `${min}m ${(sec - min * 60).toFixed(1)}s`
}

function formatTokens(tokens) {
  if (tokens == null) return '—'
  if (tokens < 1000) return String(Math.round(tokens))
  return `${(tokens / 1000).toFixed(1)}k`
}

// ---------- 数据来源 ----------
/** 带「回合统计」的助手消息（role=summary 的压缩卡片 stats 结构不同，按字段排除）。 */
const rounds = computed(() =>
  props.messages.filter((m) => m && m.stats && m.stats.turns != null && m.stats.llmTime != null)
)

const userCount = computed(() => props.messages.filter((m) => m?.role === 'user').length)
const summaryCount = computed(() => props.messages.filter((m) => m?.role === 'summary').length)
const toolCount = computed(() =>
  props.messages.reduce((sum, m) => sum + (Array.isArray(m?.tools) ? m.tools.length : 0), 0)
)
const deliverableCount = computed(() =>
  props.messages.reduce(
    (sum, m) => sum + (Array.isArray(m?.deliverables) ? m.deliverables.length : 0),
    0
  )
)

/** 逐项汇总：可加项求和，速率/命中率取加权或平均值，未知项保持 null 显示 '—'。 */
const summary = computed(() => {
  const list = rounds.value
  let turns = 0
  let steps = 0
  let llmSeconds = 0
  let toolSeconds = 0
  let firstTokenSum = 0
  let firstTokenCount = 0
  let cacheSum = 0
  let cacheCount = 0
  let inputTokens = 0
  let outputTokens = 0
  let tokPerSecSum = 0
  let tokPerSecCount = 0

  for (const m of list) {
    const s = m.stats
    turns += Number(s.turns) || 0
    steps += Number(s.steps) || 0
    llmSeconds += parseSeconds(s.llmTime) ?? 0
    toolSeconds += parseSeconds(s.toolTime) ?? 0
    const ft = parseSeconds(s.firstToken)
    if (ft != null) {
      firstTokenSum += ft
      firstTokenCount += 1
    }
    const cache = parsePercent(s.cacheHit)
    if (cache != null) {
      cacheSum += cache
      cacheCount += 1
    }
    const inTok = parseTokens(s.inputTokens)
    const outTok = parseTokens(s.outputTokens)
    if (inTok != null) inputTokens += inTok
    if (outTok != null) outputTokens += outTok
    const speed = Number(s.tokPerSec)
    if (Number.isFinite(speed) && speed > 0) {
      tokPerSecSum += speed
      tokPerSecCount += 1
    }
  }

  const hasRound = list.length > 0
  return {
    rounds: list.length,
    turns,
    steps,
    llmTime: hasRound ? formatSeconds(llmSeconds) : '—',
    llmSeconds,
    toolTime: hasRound ? formatSeconds(toolSeconds) : '—',
    firstToken: firstTokenCount ? formatSeconds(firstTokenSum / firstTokenCount) : '—',
    // 输出速度：优先用「总输出 tokens / 总耗时」加权，缺 token 数据时退回各轮均值
    tokPerSec:
      inputTokens + outputTokens > 0 && llmSeconds > 0
        ? (outputTokens / llmSeconds).toFixed(1)
        : tokPerSecCount
          ? (tokPerSecSum / tokPerSecCount).toFixed(1)
          : '—',
    cacheHit: cacheCount ? `${Math.round(cacheSum / cacheCount)}%` : '—',
    cacheKnown: cacheCount > 0,
    inputTokens: hasRound ? formatTokens(inputTokens) : '—',
    outputTokens: hasRound ? formatTokens(outputTokens) : '—',
    totalTokens: hasRound ? formatTokens(inputTokens + outputTokens) : '—',
  }
})

// ---------- 当前会话上下文占用（与输入框下方占用条同源） ----------
const context = ref(null)
const contextLoading = ref(false)
const contextError = ref('')
let contextSeq = 0

async function loadContext(id) {
  const seq = ++contextSeq
  if (!id) {
    context.value = null
    return
  }
  contextLoading.value = true
  contextError.value = ''
  try {
    const data = await api.getContext(id)
    if (seq !== contextSeq) return
    const total = Number(data?.total) > 0 ? Number(data.total) : 0
    context.value = { used: Number(data?.used) || 0, total }
  } catch (e) {
    if (seq !== contextSeq) return
    context.value = null
    contextError.value = e?.message || '读取上下文占用失败'
  } finally {
    if (seq === contextSeq) contextLoading.value = false
  }
}

const contextPct = computed(() => {
  const c = context.value
  if (!c || !c.total) return 0
  return Math.min(100, Math.round((c.used / c.total) * 100))
})

const hasStats = computed(() => rounds.value.length > 0)

// 每次打开都重新拉一次上下文占用；关闭时不必清空（下次打开会覆盖）
watch(
  () => props.modelValue,
  (open) => {
    if (open) loadContext(props.sessionId)
  }
)
// 统计弹窗打开期间切换会话：跟随刷新，避免展示上一个会话的占用
watch(
  () => props.sessionId,
  (id) => {
    if (props.modelValue) loadContext(id)
  }
)
</script>

<template>
  <Teleport to="body">
    <Transition name="modal">
      <div v-if="modelValue" class="st-mask" @click.self="close">
        <div class="st-card">
          <div class="st-header">
            <span class="st-title">
              <AppIcon name="gauge" :size="15" />
              会话统计
            </span>
            <button class="st-close" title="关闭" @click="close">
              <AppIcon name="x" :size="16" />
            </button>
          </div>

          <div class="st-body">
            <div class="st-session" :title="title">
              <AppIcon name="message" :size="13" class="st-session-icon" />
              <span class="st-session-text">{{ title || '新会话' }}</span>
            </div>

            <!-- 无任何落库统计（新会话 / 尚未得到回复）：给出明确说明 -->
            <div v-if="!hasStats" class="st-empty">
              <AppIcon name="gauge" :size="22" class="st-empty-icon" />
              <p class="st-empty-title">暂无统计数据</p>
              <p class="st-empty-desc">
                统计来自每一轮回复结束时的落库数据（轮次 / 耗时 / token / 缓存命中）。
                该会话还没有已完成的回复。
              </p>
            </div>

            <template v-else>
              <div class="st-section">
                <div class="st-section-title">规模</div>
                <div class="st-grid">
                  <div class="st-item">
                    <span class="st-label">对话轮次</span>
                    <span class="st-value">{{ summary.turns }}</span>
                  </div>
                  <div class="st-item">
                    <span class="st-label">思考步骤</span>
                    <span class="st-value">{{ summary.steps }}</span>
                  </div>
                  <div class="st-item">
                    <span class="st-label">用户提问</span>
                    <span class="st-value">{{ userCount }}</span>
                  </div>
                  <div class="st-item">
                    <span class="st-label">助手回复</span>
                    <span class="st-value">{{ summary.rounds }}</span>
                  </div>
                  <div class="st-item">
                    <span class="st-label">工具调用</span>
                    <span class="st-value">{{ toolCount }}</span>
                  </div>
                  <div class="st-item">
                    <span class="st-label">上下文压缩</span>
                    <span class="st-value">{{ summaryCount }}</span>
                  </div>
                  <div v-if="deliverableCount" class="st-item">
                    <span class="st-label">交付文件</span>
                    <span class="st-value">{{ deliverableCount }}</span>
                  </div>
                </div>
              </div>

              <div class="st-section">
                <div class="st-section-title">耗时与速率</div>
                <div class="st-grid">
                  <div class="st-item">
                    <span class="st-label">LLM 总耗时</span>
                    <span class="st-value">{{ summary.llmTime }}</span>
                  </div>
                  <div class="st-item">
                    <span class="st-label">工具总耗时</span>
                    <span class="st-value">{{ summary.toolTime }}</span>
                  </div>
                  <div class="st-item">
                    <span class="st-label">平均首 token</span>
                    <span class="st-value">{{ summary.firstToken }}</span>
                  </div>
                  <div class="st-item">
                    <span class="st-label">输出速度</span>
                    <span class="st-value">
                      {{ summary.tokPerSec }}
                      <span v-if="summary.tokPerSec !== '—'" class="st-unit">tok/s</span>
                    </span>
                  </div>
                  <div class="st-item">
                    <span class="st-label">缓存命中</span>
                    <span
                      class="st-value"
                      :title="summary.cacheKnown ? '' : '模型未上报缓存字段，口径未知'"
                    >
                      {{ summary.cacheHit }}
                    </span>
                  </div>
                </div>
              </div>

              <div class="st-section">
                <div class="st-section-title">Token</div>
                <div class="st-grid">
                  <div class="st-item">
                    <span class="st-label">输入</span>
                    <span class="st-value">{{ summary.inputTokens }}</span>
                  </div>
                  <div class="st-item">
                    <span class="st-label">输出</span>
                    <span class="st-value">{{ summary.outputTokens }}</span>
                  </div>
                  <div class="st-item">
                    <span class="st-label">合计</span>
                    <span class="st-value">{{ summary.totalTokens }}</span>
                  </div>
                </div>
              </div>
            </template>

            <!-- 当前上下文占用：与输入框下方占用条同源，放在最后作为「现状」 -->
            <div class="st-section">
              <div class="st-section-title">当前上下文占用</div>
              <div class="st-context">
                <template v-if="contextLoading">读取中…</template>
                <span v-else-if="contextError" class="st-error">{{ contextError }}</span>
                <template v-else-if="context">
                  <div class="st-context-row">
                    <span class="st-context-num">
                      <b>{{ context.used }}k</b> / {{ context.total }}k tokens
                    </span>
                    <span class="st-context-pct">{{ contextPct }}%</span>
                  </div>
                  <div class="st-context-track">
                    <div class="st-context-fill" :style="{ width: contextPct + '%' }"></div>
                  </div>
                </template>
                <template v-else>—</template>
              </div>
            </div>

            <p class="st-note">
              统计口径与每条回复末尾的统计行一致，均来自后端落库数据（已被压缩的更早对话不计入上下文占用）。
            </p>
          </div>

          <div class="st-actions">
            <button class="st-btn" @click="close">关闭</button>
          </div>
        </div>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.st-mask {
  position: fixed;
  inset: 0;
  z-index: 100;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(0, 0, 0, 0.45);
  backdrop-filter: blur(2px);
}

.st-card {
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

.st-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  border-bottom: 1px solid var(--dsw-border);
}

.st-title {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 14px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.st-close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  transition: all 0.13s;
}

.st-close:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.st-body {
  padding: 12px 16px 4px;
  overflow-y: auto;
}

.st-session {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 10px;
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface);
  color: var(--dsw-text-2);
  font-size: 12.5px;
}

.st-session-icon {
  color: var(--dsw-accent-hover);
  flex-shrink: 0;
}

.st-session-text {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 空状态 */
.st-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  padding: 28px 12px 20px;
  text-align: center;
}

.st-empty-icon {
  color: var(--dsw-text-3);
  opacity: 0.6;
}

.st-empty-title {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.st-empty-desc {
  max-width: 320px;
  font-size: 12px;
  line-height: 1.7;
  color: var(--dsw-text-3);
}

.st-section {
  margin-top: 14px;
}

.st-section-title {
  font-size: 12px;
  color: var(--dsw-text-3);
  margin-bottom: 6px;
}

.st-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 6px;
}

.st-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 7px 10px;
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface);
}

.st-label {
  font-size: 12px;
  color: var(--dsw-text-3);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.st-value {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
  flex-shrink: 0;
}

.st-unit {
  font-size: 11px;
  font-weight: 400;
  color: var(--dsw-text-3);
}

.st-context {
  padding: 8px 10px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface);
  border: 1px solid var(--dsw-border);
  font-size: 12px;
  color: var(--dsw-text-2);
}

.st-context-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 6px;
}

.st-context-num b {
  color: var(--dsw-text-1);
  font-variant-numeric: tabular-nums;
}

.st-context-pct {
  color: var(--dsw-text-3);
  font-variant-numeric: tabular-nums;
}

.st-context-track {
  height: 5px;
  border-radius: 3px;
  background: var(--dsw-bg-surface-2);
  overflow: hidden;
}

.st-context-fill {
  height: 100%;
  border-radius: 3px;
  background: linear-gradient(90deg, var(--dsw-accent), var(--dsw-accent-hover));
  transition: width 0.3s ease;
}

.st-error {
  color: var(--dsw-red);
}

.st-note {
  margin: 14px 0 4px;
  font-size: 11.5px;
  line-height: 1.6;
  color: var(--dsw-text-3);
}

.st-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  padding: 12px 16px;
  border-top: 1px solid var(--dsw-border);
}

.st-btn {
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

.st-btn:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.modal-enter-active,
.modal-leave-active {
  transition: opacity 0.15s;
}

.modal-enter-active .st-card,
.modal-leave-active .st-card {
  transition: transform 0.15s;
}

.modal-enter-from,
.modal-leave-to {
  opacity: 0;
}

.modal-enter-from .st-card,
.modal-leave-to .st-card {
  transform: scale(0.96);
}
/* ============================================================
   窄屏适配：会话统计弹窗
   ------------------------------------------------------------
   统计是 2 列指标网格，手机上列宽不足会把数值挤成换行/截断；
   这里压成单列并贴底满宽，同时用 dvh 防止地址栏收放遮挡关闭按钮。
   ============================================================ */
@media (max-width: 768px) {
  .st-mask {
    padding: 0;
  }

  .st-card {
    width: 100%;
    max-height: 88dvh;
    border-radius: 16px 16px 0 0;
    border-bottom: none;
    padding-bottom: env(safe-area-inset-bottom, 0px);
  }

  .st-header {
    padding: 12px 14px;
  }

  .st-close {
    width: 36px;
    height: 36px;
  }

  .st-body {
    padding: 12px 14px 4px;
  }

  /* 指标网格：两列 → 单列，避免「标签 + 数值」在窄列里互相挤压 */
  .st-grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .st-actions {
    padding: 12px 14px;
    padding-bottom: calc(12px + env(safe-area-inset-bottom, 0px));
  }

  .st-btn {
    min-height: 42px;
    padding: 8px 18px;
  }
}
</style>
