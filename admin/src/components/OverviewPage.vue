<script setup>
import { ref, onMounted, computed } from 'vue'
import { adminApi, formatNumber, formatCompact, formatTime } from '../api/index.js'

const loading = ref(true)
const error = ref('')
const counts = ref({})
const tokenSummary = ref({})
const trend = ref([])
const topUsers = ref([])

async function load() {
  loading.value = true
  error.value = ''
  try {
    const data = await adminApi.overview()
    counts.value = data.counts || {}
    tokenSummary.value = data.tokenSummary || {}
    trend.value = data.trend || []
    topUsers.value = data.topUsers || []
  } catch (e) {
    error.value = e.message || '加载失败'
  } finally {
    loading.value = false
  }
}

onMounted(load)

// 趋势柱高度：按最大值归一，全 0 时给一个最小高度避免「一根线都没有」
const maxTrend = computed(() => {
  const values = trend.value.map((d) => Number(d.totalTokens || 0))
  return values.length ? Math.max(...values, 1) : 1
})

function barHeight(item) {
  const v = Number(item.totalTokens || 0)
  return Math.max(Math.round((v / maxTrend.value) * 100), v > 0 ? 4 : 1) + '%'
}

/** 后端返回的日期可能是 ISO 串或 "yyyy-MM-dd"，统一只留月-日。 */
function shortDay(day) {
  const s = String(day || '')
  return s.length >= 10 ? s.slice(5, 10) : s
}

defineExpose({ load })
</script>

<template>
  <div>
    <div v-if="error" class="error-tip">{{ error }}</div>
    <div v-if="loading" class="loading-tip">加载中…</div>

    <template v-else>
      <!-- 数字卡片 -->
      <div class="stat-grid">
        <div class="stat-card">
          <div class="label">用户总数</div>
          <div class="value">{{ formatNumber(counts.totalUsers) }}</div>
          <div class="hint">
            启用 {{ formatNumber(counts.enabledUsers) }} · 管理员
            {{ formatNumber(counts.adminUsers) }}
          </div>
        </div>
        <div class="stat-card">
          <div class="label">会话总数</div>
          <div class="value">{{ formatNumber(counts.totalSessions) }}</div>
          <div class="hint">不含已删除</div>
        </div>
        <div class="stat-card">
          <div class="label">消息总数</div>
          <div class="value">{{ formatNumber(counts.totalMessages) }}</div>
          <div class="hint">全部会话累计</div>
        </div>
        <div class="stat-card">
          <div class="label">Token 总消耗</div>
          <div class="value">{{ formatCompact(counts.totalTokens) }}</div>
          <div class="hint">
            输入 {{ formatCompact(tokenSummary.totalPromptTokens) }} · 输出
            {{ formatCompact(tokenSummary.totalCompletionTokens) }}
          </div>
        </div>
        <div class="stat-card">
          <div class="label">模型调用次数</div>
          <div class="value">{{ formatNumber(counts.totalLlmCalls) }}</div>
          <div class="hint">一次调用一行记录</div>
        </div>
      </div>

      <!-- 趋势 -->
      <section class="panel">
        <div class="panel-head">
          <span class="panel-title">最近 14 天 Token 消耗</span>
          <span class="badge badge-muted">按天汇总</span>
        </div>
        <div class="panel-body">
          <div v-if="!trend.length" class="empty-tip">还没有消耗记录</div>
          <template v-else>
            <div class="trend-bars">
              <div
                v-for="item in trend"
                :key="item.day"
                class="trend-bar"
                :style="{ height: barHeight(item) }"
                :title="`${shortDay(item.day)}：${formatNumber(item.totalTokens)} tokens（${formatNumber(item.calls)} 次调用）`"
              ></div>
            </div>
            <div class="trend-axis">
              <span>{{ shortDay(trend[0]?.day) }}</span>
              <span>{{ shortDay(trend[trend.length - 1]?.day) }}</span>
            </div>
          </template>
        </div>
      </section>

      <!-- 消耗 Top -->
      <section class="panel">
        <div class="panel-head">
          <span class="panel-title">消耗最多的用户</span>
        </div>
        <div v-if="!topUsers.length" class="empty-tip">还没有消耗记录</div>
        <div v-else class="table-wrap">
          <table class="admin-table">
            <thead>
              <tr>
                <th>用户</th>
                <th class="num">输入</th>
                <th class="num">输出</th>
                <th class="num">合计</th>
                <th class="num">调用次数</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in topUsers" :key="row.userId + '-' + row.username">
                <td class="strong">{{ row.username }}</td>
                <td class="num">{{ formatCompact(row.promptTokens) }}</td>
                <td class="num">{{ formatCompact(row.completionTokens) }}</td>
                <td class="num strong">{{ formatCompact(row.totalTokens) }}</td>
                <td class="num">{{ formatNumber(row.calls) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </template>
  </div>
</template>
