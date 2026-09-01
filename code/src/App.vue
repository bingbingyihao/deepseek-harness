<script setup>
import { ref, nextTick, onMounted, watch } from 'vue'
import Sidebar from './components/Sidebar.vue'
import ChatHeader from './components/ChatHeader.vue'
import MessageItem from './components/MessageItem.vue'
import Composer from './components/Composer.vue'
import { messages } from './data/mock.js'

const listEl = ref(null)
const messageList = ref(messages)

function scrollToBottom(behavior = 'smooth') {
  nextTick(() => {
    const el = listEl.value
    if (el) el.scrollTop = el.scrollHeight
  })
}

watch(
  () => messageList.value.length,
  () => scrollToBottom(),
  { deep: true }
)

onMounted(() => scrollToBottom('auto'))
</script>

<template>
  <div class="app">
    <Sidebar @new-session="scrollToBottom" />
    <main class="main">
      <ChatHeader />
      <div ref="listEl" class="message-list">
        <div class="message-column">
          <MessageItem v-for="m in messageList" :key="m.id" :message="m" />
        </div>
      </div>
      <Composer />
    </main>
  </div>
</template>

<style scoped>
.app {
  display: flex;
  height: 100vh;
  overflow: hidden;
}

.main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  background: var(--dsw-bg-base);
}

.message-list {
  flex: 1;
  overflow-y: auto;
  overflow-x: hidden;
}

.message-column {
  max-width: 760px;
  margin: 0 auto;
  padding: 8px 24px 20px;
}
</style>
