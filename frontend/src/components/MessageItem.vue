<script setup>
import { ref, computed } from 'vue'
import AppIcon from './AppIcon.vue'
import ToolCallCard from './ToolCallCard.vue'
import ThinkingChunk from './ThinkingChunk.vue'
import { renderMarkdown, copyText } from '../utils/markdown.js'

const props = defineProps({
  message: { type: Object, required: true },
})

const copied = ref(false)
const feedback = ref(null) // 'up' | 'down' | null

const isUser = computed(() => props.message.role === 'user')
const html = computed(() => renderMarkdown(props.message.content))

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
</script>

<template>
  <div class="message" :class="isUser ? 'message-user' : 'message-assistant'">
    <!-- ===== 用户消息 ===== -->
    <template v-if="isUser">
      <div class="user-bubble">
        <span class="user-avatar"><AppIcon name="user" :size="15" /></span>
        <div class="user-content">{{ message.content }}</div>
      </div>
      <div class="msg-meta">
        <span class="msg-role">你</span>
        <span class="msg-time">{{ message.time }}</span>
      </div>
    </template>

    <!-- ===== 助手消息 ===== -->
    <template v-else>
      <!-- 头部：模型标识 -->
      <div class="assistant-head">
        <span class="assistant-avatar"><AppIcon name="whale" :size="14" /></span>
        <span class="assistant-model">{{ message.model }}</span>
      </div>

      <!-- 时间线片段：思考 / 工具按发生顺序穿插 -->
      <div v-if="segments.length" class="assistant-timeline">
        <template v-for="(seg, i) in segments" :key="i">
          <ThinkingChunk
            v-if="seg.kind === 'think'"
            :lines="seg.lines"
            :auto-open="isAppendingThink(i)"
          />
          <ToolCallCard v-else-if="seg.kind === 'tool'" :tool="seg.tool" />
        </template>
      </div>

      <!-- 正文 -->
      <div class="assistant-body">
        <!-- eslint-disable-next-line vue/no-v-html -->
        <div class="md" @click="onContentClick" v-html="html"></div>
        <span v-if="message.streaming" class="stream-cursor">▍</span>
      </div>

      <!-- 已停止提示 -->
      <div v-if="message.stopped" class="stopped-note">
        <AppIcon name="stop" :size="12" />
        <span>已停止生成</span>
      </div>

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

      <!-- 操作行 -->
      <div class="message-actions">
        <button
          class="msg-action"
          :class="{ active: copied }"
          :title="copied ? '已复制' : '复制'"
          @click="onCopyMessage"
        >
          <AppIcon :name="copied ? 'check' : 'copy'" :size="14" />
        </button>
        <button class="msg-action" title="从此处分支">
          <AppIcon name="git-branch" :size="14" />
        </button>
        <span class="action-divider"></span>
        <button
          class="msg-action"
          :class="{ active: feedback === 'up' }"
          title="赞"
          @click="feedback = feedback === 'up' ? null : 'up'"
        >
          <AppIcon name="thumb-up" :size="14" />
        </button>
        <button
          class="msg-action"
          :class="{ active: feedback === 'down' }"
          title="踩"
          @click="feedback = feedback === 'down' ? null : 'down'"
        >
          <AppIcon name="thumb-down" :size="14" />
        </button>
        <button class="msg-action" title="重新生成">
          <AppIcon name="refresh" :size="14" />
        </button>
        <button class="msg-action" title="更多操作">
          <AppIcon name="more-horizontal" :size="14" />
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

.user-content {
  padding: 9px 14px;
  border-radius: var(--dsw-radius-lg);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border);
  font-size: 14px;
  line-height: 1.65;
  color: var(--dsw-text-1);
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

/* 正文 */
.assistant-body {
  padding-right: 4px;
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
</style>
