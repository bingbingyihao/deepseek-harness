<script setup>
import { ref, onMounted } from 'vue'
import AppIcon from './AppIcon.vue'
import { login } from '../utils/auth.js'

const emit = defineEmits(['success'])

const username = ref('')
const password = ref('')
const loading = ref(false)
const error = ref('')
const usernameInput = ref(null)

/**
 * 管理后台地址：由当前页面 origin 推导，不写死端口。
 * 桌面端 WEB_PORT 可能回退到 48038 之类，写死会导致打不开。
 */
const adminUrl = new URL('/admin/', window.location.origin).href

onMounted(() => {
  // 自动聚焦账号输入框：登录页唯一要做的事就是输入
  usernameInput.value?.focus()
})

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
    // 后端对「账号不存在」与「口令错误」给的是同一句话，这里原样展示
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
        <div class="brand-mark">
          <AppIcon name="sparkles" />
        </div>
        <div class="brand-text">
          <h1>DeepSeek Harness</h1>
          <p>登录后开始对话</p>
        </div>
      </div>

      <label class="field">
        <span class="field-label">用户名</span>
        <input
          ref="usernameInput"
          v-model="username"
          type="text"
          autocomplete="username"
          placeholder="请输入用户名"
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

      <button class="submit-btn" type="submit" :disabled="loading">
        {{ loading ? '登录中…' : '登录' }}
      </button>

      <!--
        管理员入口。
        桌面版没有地址栏，不加这条的话管理员根本不知道后台在哪；
        放在登录页是因为「我是管理员，我要进后台」通常发生在登录之前。
      -->
      <div class="alt-entry">
        <span>管理员？</span>
        <a :href="adminUrl" target="_blank" rel="noopener">打开管理后台</a>
      </div>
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

.brand-mark :deep(svg) {
  width: 20px;
  height: 20px;
}

.brand-text h1 {
  font-size: 16px;
  font-weight: 600;
  color: var(--dsw-text-1);
  line-height: 1.3;
}

.brand-text p {
  font-size: 12.5px;
  color: var(--dsw-text-3);
  margin-top: 2px;
}

.field {
  display: block;
  margin-bottom: 14px;
}

.field-label {
  display: block;
  margin-bottom: 6px;
  font-size: 12.5px;
  color: var(--dsw-text-2);
}

.field input {
  width: 100%;
  height: 38px;
  padding: 0 12px;
  border-radius: var(--dsw-radius-md);
  border: 1px solid var(--dsw-border-strong);
  background: var(--dsw-bg-input);
  color: var(--dsw-text-1);
  font-size: 14px;
  outline: none;
  transition:
    border-color 0.15s,
    background 0.15s;
}

.field input::placeholder {
  color: var(--dsw-text-3);
}

.field input:focus {
  border-color: var(--dsw-border-accent);
}

.field input:disabled {
  opacity: 0.6;
}

.error-tip {
  margin: -4px 0 12px;
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--dsw-red);
}

.submit-btn {
  width: 100%;
  height: 38px;
  margin-top: 4px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-accent);
  color: #fff;
  font-size: 14px;
  font-weight: 500;
  transition: background 0.15s;
}

.submit-btn:hover:not(:disabled) {
  background: var(--dsw-accent-hover);
}

.submit-btn:disabled {
  opacity: 0.6;
  cursor: default;
}

/* 管理员入口：低调但可见——普通用户不该被它吸引注意，管理员找得到 */
.alt-entry {
  margin-top: 14px;
  text-align: center;
  font-size: 12.5px;
  color: var(--dsw-text-3);
}

.alt-entry a {
  margin-left: 4px;
  color: var(--dsw-accent-hover);
  text-decoration: none;
}

.alt-entry a:hover {
  text-decoration: underline;
}
</style>
