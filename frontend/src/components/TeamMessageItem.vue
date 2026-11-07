<script>
// 项目群里的一条消息：用户 / 项目经理 / 某个角色 / 系统事件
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

  <div v-else class="msg" :class="{ 'msg-user': isUser, 'msg-manager': isManager }">
    <div class="msg-avatar" :class="{ manager: isManager }">
      <span v-if="isUser">B</span>
      <span v-else>{{ emoji }}</span>
    </div>

    <div class="msg-body">
      <div class="msg-head">
        <span class="msg-name">{{ senderName }}</span>
        <span v-if="isManager" class="msg-tag">调度</span>
        <span v-if="failed" class="msg-tag failed">未完成</span>
        <span class="msg-time">{{ time }}</span>
      </div>

      <div class="msg-content" :class="{ collapsed: collapsible && !expanded }">
        <!-- eslint-disable-next-line vue/no-v-html -- renderMarkdown 内部已用 DOMPurify 清洗 -->
        <div class="md" v-html="html"></div>
        <div v-if="collapsible && !expanded" class="msg-fade"></div>
      </div>

      <button v-if="collapsible" class="msg-expand" @click="expanded = !expanded">
        <AppIcon :name="expanded ? 'chevron-up' : 'chevron-down'" :size="13" />
        {{ expanded ? '收起' : '展开全部' }}
      </button>

      <!-- 产物卡片：用户最关心「到底给了我什么」，所以直接挂在消息下方 -->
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
.msg-system {
  display: flex;
  justify-content: center;
  padding: 8px 0;
}

.msg-system span {
  padding: 4px 12px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-3);
  font-size: 11.5px;
  max-width: 80%;
  text-align: center;
  line-height: 1.6;
}

.msg {
  display: flex;
  gap: 11px;
  padding: 10px 0;
}

.msg-avatar {
  flex-shrink: 0;
  width: 30px;
  height: 30px;
  display: flex;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  background: var(--dsw-bg-surface-2);
  font-size: 14px;
  font-weight: 600;
  color: var(--dsw-text-2);
  margin-top: 2px;
}

.msg-avatar.manager {
  background: var(--dsw-accent-soft);
  box-shadow: 0 0 0 1px var(--dsw-border-accent);
}

.msg-body {
  flex: 1;
  min-width: 0;
}

.msg-head {
  display: flex;
  align-items: center;
  gap: 7px;
  margin-bottom: 3px;
}

.msg-name {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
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
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

.msg-content {
  position: relative;
}

.msg-content.collapsed {
  max-height: 420px;
  overflow: hidden;
}

.msg-fade {
  position: absolute;
  inset: auto 0 0 0;
  height: 72px;
  background: linear-gradient(transparent, var(--dsw-bg-base));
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

.msg-artifacts {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 9px;
}

.artifact-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 10px;
  border-radius: var(--dsw-radius-md);
  border: 1px solid var(--dsw-border);
  background: var(--dsw-bg-surface);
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

/* 用户自己的发言：淡蓝底 + 略收窄，与 agent 输出在视觉上分开 */
.msg-user .msg-avatar {
  background: var(--dsw-accent);
  color: #fff;
}

.msg-user .msg-content {
  padding: 8px 12px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-accent-softer);
  border: 1px solid var(--dsw-border);
}

/* 项目经理的播报：左侧一道强调色竖线，暗示「这是调度层的说法」 */
.msg-manager .msg-content {
  padding-left: 11px;
  border-left: 2px solid var(--dsw-accent);
}

@media (max-width: 768px) {
  .msg {
    gap: 9px;
  }

  .msg-avatar {
    width: 26px;
    height: 26px;
    font-size: 13px;
  }
}
</style>
