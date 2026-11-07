<script>
// 项目群里的一条消息：用户 / 项目经理 / 某个角色 / 系统事件
//
// 展示形态按聊天软件的习惯组织：自己的发言靠右、气泡高亮；同事发言靠左、头像 + 名字 + 气泡；
// 系统事件居中显示为一行浅色提示。连续同一个人的消息会「合并成一组」（头像与名字只出现一次），
// 长群聊看起来才像对话，而不是一排重复的卡片。
export default {
  name: 'TeamMessageItem',
}
</script>

<script setup>
import { computed, ref } from 'vue'
import { renderMarkdown, copyText } from '../utils/markdown.js'
import AppIcon from './AppIcon.vue'

const props = defineProps({
  message: { type: Object, required: true },
  time: { type: String, default: '' },
  member: { type: Object, default: null },
  // 与前一条是同一个人且时间接近：合并展示（不重复头像/名字，气泡贴紧上一条）
  grouped: { type: Boolean, default: false },
})

// 长文档默认折叠：设计文档动辄几百行，全展开会把消息流变成一堵墙。
// 但用户随时能点开看全文，所以折叠只影响初始展示，不影响可访问性。
const expanded = ref(false)
const COLLAPSE_HEIGHT = 420

const isUser = computed(() => props.message.role === 'user')
const isSystem = computed(() => props.message.role === 'system')
const isManager = computed(() => props.message.role === 'manager')

const emoji = computed(() => {
  if (isManager.value) return '🧭'
  return props.member?.emoji || '🤖'
})

const senderName = computed(() => {
  if (isUser.value) return '你'
  if (isSystem.value) return '系统'
  return props.message.senderName || props.member?.displayName || '同事'
})

const html = computed(() => renderMarkdown(props.message.content || ''))

// 复制成功后的短暂反馈：与主对话页的消息操作保持同一套视觉（图标切成对勾）
const copied = ref(false)
let copyTimer = null

/** 复制这条消息的原始正文（原文而非渲染后的 HTML：代码块与换行都能原样带走）。 */
async function onCopy() {
  const ok = await copyText(props.message.content || '')
  if (!ok) return
  copied.value = true
  if (copyTimer) clearTimeout(copyTimer)
  copyTimer = setTimeout(() => (copied.value = false), 1500)
}

// 只有很长的消息才需要折叠（短消息折叠按钮反而干扰阅读）
const collapsible = computed(() => (props.message.content || '').length > 1400)

const artifacts = computed(() => {
  const list = props.message.meta?.artifacts
  return Array.isArray(list) ? list : []
})

const failed = computed(() => props.message.meta?.status === 'failed')

function formatSize(bytes) {
  if (!bytes || bytes <= 0) return ''
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB'
  return (bytes / (1024 * 1024)).toFixed(1) + ' MB'
}
</script>

<template>
  <!-- 系统事件：居中一行浅色提示，不占消息流的视觉重量 -->
  <div v-if="isSystem" class="msg-system">
    <span>{{ message.content }}</span>
  </div>

  <div
    v-else
    class="msg"
    :class="{
      'msg-user': isUser,
      'msg-manager': isManager,
      'msg-grouped': grouped && !isUser,
    }"
  >
    <!-- 头像列：分组消息留出等宽占位，保证气泡左缘对齐 -->
    <div v-if="!isUser" class="msg-avatar-col">
      <div v-if="!grouped" class="msg-avatar" :class="{ manager: isManager }">
        <span>{{ emoji }}</span>
      </div>
      <div v-else class="msg-avatar-holder"></div>
    </div>

    <div class="msg-body">
      <div v-if="!isUser && !grouped" class="msg-head">
        <span class="msg-name">{{ senderName }}</span>
        <span v-if="isManager" class="msg-tag">调度</span>
        <span v-if="failed" class="msg-tag failed">未完成</span>
        <span class="msg-time">{{ time }}</span>
      </div>

      <div class="msg-bubble" :class="{ collapsed: collapsible && !expanded }">
        <!-- eslint-disable-next-line vue/no-v-html -- renderMarkdown 内部已用 DOMPurify 清洗 -->
        <div class="md" v-html="html"></div>
        <div v-if="collapsible && !expanded" class="msg-fade"></div>
      </div>

      <!-- 用户自己的发言：给一个显式复制入口（拖选蓝底白字容易看不清选中范围） -->
      <div v-if="isUser" class="msg-actions">
        <button
          class="msg-action"
          :class="{ active: copied }"
          :title="copied ? '已复制' : '复制这条发言'"
          @click="onCopy"
        >
          <AppIcon :name="copied ? 'check' : 'copy'" :size="13" />
          <span>{{ copied ? '已复制' : '复制' }}</span>
        </button>
      </div>

      <button v-if="collapsible" class="msg-expand" @click="expanded = !expanded">
        <AppIcon :name="expanded ? 'chevron-up' : 'chevron-down'" :size="13" />
        {{ expanded ? '收起' : '展开全部' }}
      </button>

      <!-- 产物卡片：用户最关心「到底给了我什么」，所以直接贴在气泡下方 -->
      <div v-if="artifacts.length" class="msg-artifacts">
        <div v-for="artifact in artifacts" :key="artifact.id" class="artifact-chip">
          <AppIcon name="file-text" :size="13" />
          <span class="artifact-name">{{ artifact.name }}</span>
          <span v-if="artifact.size" class="artifact-size">{{ formatSize(artifact.size) }}</span>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
/* ---------- 系统事件 ---------- */
.msg-system {
  display: flex;
  justify-content: center;
  padding: 6px 0;
}

.msg-system span {
  padding: 4px 12px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-3);
  font-size: 11.5px;
  max-width: 82%;
  text-align: center;
  line-height: 1.6;
}

/* ---------- 通用消息行 ---------- */
.msg {
  display: flex;
  gap: 10px;
  padding: 6px 0;
  align-items: flex-start;
}

/* 同一个人的连续消息：气泡贴紧，形成一组 */
.msg-grouped {
  padding-top: 1px;
}

.msg-avatar-col {
  flex-shrink: 0;
  width: 30px;
}

.msg-avatar {
  width: 30px;
  height: 30px;
  display: flex;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  background: var(--dsw-bg-surface-2);
  font-size: 15px;
  margin-top: 2px;
}

.msg-avatar.manager {
  background: var(--dsw-accent-soft);
  box-shadow: 0 0 0 1px var(--dsw-border-accent);
}

.msg-avatar-holder {
  width: 30px;
  height: 1px;
}

.msg-body {
  flex: 1;
  min-width: 0;
  max-width: min(76%, 660px);
}

.msg-head {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 4px;
  padding-left: 2px;
}

.msg-name {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--dsw-text-2);
}

.msg-tag {
  padding: 0 5px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
  font-size: 10px;
  line-height: 15px;
}

.msg-tag.failed {
  background: var(--dsw-red-soft);
  color: var(--dsw-red);
}

.msg-time {
  font-size: 11px;
  color: var(--dsw-text-3);
}

/* 气泡本体：同事一侧用面板底色，靠左上角收窄一点形成"对话尖角" */
.msg-bubble {
  position: relative;
  padding: 9px 13px;
  border-radius: 4px 12px 12px 12px;
  background: var(--dsw-bg-surface);
  border: 1px solid var(--dsw-border);
  color: var(--dsw-text-1);
  overflow: hidden;
}

.msg-bubble.collapsed {
  max-height: 420px;
}

.msg-fade {
  position: absolute;
  inset: auto 0 0 0;
  height: 72px;
  background: linear-gradient(transparent, var(--dsw-bg-surface));
  pointer-events: none;
}

.msg-expand {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-top: 6px;
  padding: 3px 10px;
  border-radius: var(--dsw-radius-pill);
  border: 1px solid var(--dsw-border);
  color: var(--dsw-text-2);
  font-size: 11.5px;
  transition: all 0.14s;
}

.msg-expand:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

/* ---------- 用户自己的发言：靠右 + 强调色气泡 ---------- */
.msg-user {
  flex-direction: row-reverse;
}

/*
 * 用户气泡里的选中文本：浏览器默认选区是浅蓝半透明，叠在强调色蓝底上几乎看不见。
 * 用户在拖选自己说的话时完全不知道自己选中了什么，想复制就会反复拖。
 * 这里显式给一个「浅底 + 深字」的选区样式，与气泡底色形成反差。
 */
.msg-user .msg-bubble ::selection {
  background: rgba(255, 255, 255, 0.92);
  color: var(--dsw-accent-hover);
}

.msg-user .msg-bubble ::-moz-selection {
  background: rgba(255, 255, 255, 0.92);
  color: var(--dsw-accent-hover);
}

.msg-user .msg-body {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
}

.msg-user .msg-bubble {
  border-radius: 12px 4px 12px 12px;
  background: var(--dsw-accent);
  border-color: transparent;
  color: #fff;
}

/* 用户气泡里的 markdown（代码块、链接）也要在深色气泡上可读 */
.msg-user .msg-bubble :deep(.md),
.msg-user .msg-bubble :deep(.md p),
.msg-user .msg-bubble :deep(.md li) {
  color: #fff;
}

.msg-user .msg-bubble :deep(.md a) {
  color: #dfe6ff;
}

.msg-user .msg-bubble :deep(.md code) {
  background: rgba(255, 255, 255, 0.18);
  color: #fff;
}

.msg-user .msg-bubble :deep(.md pre) {
  background: rgba(0, 0, 0, 0.22);
}

.msg-user .msg-bubble :deep(.md pre code) {
  background: none;
}

/*
 * 用户发言的复制入口。默认低调（半透明），悬停才明显：
 * 它的作用是「想复制时有地方点」，而不是每句话下面挂一排按钮抢注意力。
 */
.msg-actions {
  display: flex;
  justify-content: flex-end;
  gap: 4px;
  margin-top: 2px;
  opacity: 0.55;
  transition: opacity 0.14s;
}

.msg:hover .msg-actions,
.msg-actions:focus-within {
  opacity: 1;
}

.msg-action {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 7px;
  border-radius: var(--dsw-radius-sm);
  font-size: 11.5px;
  color: var(--dsw-text-3);
  transition:
    background 0.13s,
    color 0.13s;
}

.msg-action:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.msg-action.active {
  color: var(--dsw-green);
}

/* ---------- 项目经理：气泡外面加一道强调色边，暗示"这是调度层的说法" ---------- */
.msg-manager .msg-bubble {
  border-color: var(--dsw-border-accent);
  background: var(--dsw-accent-softer);
}

.msg-manager .msg-fade {
  background: linear-gradient(transparent, var(--dsw-bg-base));
}

/* ---------- 产物 ---------- */
.msg-artifacts {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 8px;
}

.artifact-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 10px;
  border-radius: var(--dsw-radius-md);
  border: 1px solid var(--dsw-border);
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-2);
  font-size: 12px;
}

.artifact-name {
  font-family: var(--dsw-font-mono);
  font-size: 11.5px;
  color: var(--dsw-text-1);
}

.artifact-size {
  color: var(--dsw-text-3);
  font-size: 11px;
}

@media (max-width: 768px) {
  .msg {
    gap: 8px;
  }

  .msg-avatar-col,
  .msg-avatar,
  .msg-avatar-holder {
    width: 26px;
  }

  .msg-avatar {
    height: 26px;
    font-size: 13px;
  }

  .msg-body {
    max-width: calc(100% - 34px);
  }

  .msg-bubble {
    padding: 8px 11px;
  }
}
</style>
