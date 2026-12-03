<script setup>
import { ref, onMounted } from 'vue'
import AdminIcon from './AdminIcon.vue'
import { login } from '../api/index.js'

const emit = defineEmits(['success'])

const username = ref('')
const password = ref('')
const loading = ref(false)
const error = ref('')
const usernameInput = ref(null)

onMounted(() => usernameInput.value?.focus())

async function submit() {
  if (loading.value) return
  error.value = ''
  if (!username.value.trim() || !password.value) {
    error.value = '请输入用户名与口令'
    return
  }
  loading.value = true
  try {
    const data = await login(username.value.trim(), password.value)
    emit('success', data)
  } catch (e) {
    error.value = e.message || '登录失败'
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-page">
    <form class="login-card" @submit.prevent="submit">
      <div class="brand">
        <div class="brand-mark"><AdminIcon name="sparkles" :size="20" /></div>
        <div>
          <h1>管理后台</h1>
          <p>DeepSeek Harness</p>
        </div>
      </div>

      <label class="field">
        <span class="field-label">用户名</span>
        <input
          ref="usernameInput"
          v-model="username"
          type="text"
          autocomplete="username"
          placeholder="请输入管理员用户名"
          :disabled="loading"
        />
      </label>

      <label class="field">
        <span class="field-label">口令</span>
        <input
          v-model="password"
          type="password"
          autocomplete="current-password"
          placeholder="请输入口令"
          :disabled="loading"
        />
      </label>

      <p v-if="error" class="error-tip">{{ error }}</p>

      <button class="btn btn-primary submit" type="submit" :disabled="loading">
        {{ loading ? '登录中…' : '登录' }}
      </button>
    </form>
  </div>
</template>

<style scoped>
.login-page {
  display: flex;
  align-items: center;
  justify-content: center;
  height: 100%;
  padding: 24px;
  background: var(--dsw-bg-base);
}

.login-card {
  width: 100%;
  max-width: 360px;
  padding: 28px 24px 24px;
  border-radius: var(--dsw-radius-lg);
  border: 1px solid var(--dsw-border);
  background: var(--dsw-bg-surface);
  box-shadow: var(--dsw-shadow-pop);
}

.brand {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 22px;
}

.brand-mark {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 38px;
  height: 38px;
  flex-shrink: 0;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-accent-soft);
  color: var(--dsw-accent-hover);
}

.brand h1 {
  font-size: 16px;
  font-weight: 600;
  color: var(--dsw-text-1);
  line-height: 1.3;
}

.brand p {
  font-size: 12.5px;
  color: var(--dsw-text-3);
  margin-top: 2px;
}

.submit {
  width: 100%;
  height: 38px;
  margin-top: 4px;
  font-size: 14px;
}
</style>
