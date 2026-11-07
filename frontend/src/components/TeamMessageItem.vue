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
import { renderMarkdown } from '../utils/markdown.js'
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
