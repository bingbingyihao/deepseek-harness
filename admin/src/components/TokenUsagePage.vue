<script setup>
import { ref, onMounted, computed } from 'vue'
import { adminApi, formatNumber, formatCompact, formatTime } from '../api/index.js'

const loading = ref(false)
const error = ref('')
const summary = ref({})
const rows = ref([])
const total = ref(0)
const page = ref(1)
const size = 20
const byModel = ref([])

async function load() {
  loading.value = true
  error.value = ''
  try {
    const [s, list, models] = await Promise.all([
      adminApi.tokenSummary(),
      adminApi.tokenUsage(null, null, page.value, size),
      adminApi.tokenByModel(),
    ])
    summary.value = s || {}
    rows.value = list.items || []
    total.value = list.total || 0
    byModel.value = models || []
  } catch (e) {
    error.value = e.message || '加载失败'
  } finally {
    loading.value = false
  }
}

onMounted(load)

function changePage(delta) {
  const next = page.value + delta
  if (next < 1) return
  if (next > 1 && (next - 1) * size >= total.value) return
  page.value = next
  load()
}

/** 模型分布的占比（用于宽度条）。 */
const modelMax = computed(() => {
  const vals = byModel.value.map((m) => Number(m.totalTokens || 0))
  return vals.length ? Math.max(...vals, 1) : 1
})

defineExpose({ load })
</script>

<template>
  <div>
    <div v-if="error" class="error-tip">{{ error }}</div>

    <div class="stat-grid">
      <div class="stat-card">
        <div class="label">Token 总消耗</div>
        <div class="value">{{ formatCompact(summary.totalTokens) }}</div>
        <div class="hint">{{ formatNumber(summary.totalTokens) }}</div>
      </div>
      <div class="stat-card">
        <div class="label">输入 Token</div>
        <div class="value">{{ formatCompact(summary.totalPromptTokens) }}</div>
      </div>
      <div class="stat-card">
        <div class="label">输出 Token</div>
        <div class="value">{{ formatCompact(summary.totalCompletionTokens) }}</div>
      </div>
      <div class="stat-card">
        <div class="label">缓存命中 Token</div>
        <div class="value">{{ formatCompact(summary.totalCacheHitTokens) }}</div>
        <div class="hint">命中部分通常计费更低</div>
      </div>
      <div class="stat-card">
        <div class="label">调用次数</div>
        <div class="value">{{ formatNumber(summary.totalCalls) }}</div>
      </div>
    </div>

    <!-- 模型分布 -->
    <section class="panel">
      <div class="panel-head"><span class="panel-title">按模型分布</span></div>
      <div v-if="!byModel.length" class="empty-tip">还没有消耗记录</div>
      <div v-else class="panel-body">
        <div v-for="m in byModel" :key="m.model" style="margin-bottom: 12px">
          <div style="display: flex; justify-content: space-between; margin-bottom: 5px">
            <span style="font-size: 13px; color: var(--dsw-text-1)">{{ m.model }}</span>
            <span style="font-size: 12.5px; color: var(--dsw-text-3)">
              {{ formatCompact(m.totalTokens) }} · {{ formatNumber(m.calls) }} 次
            </span>
          </div>
          <div style="height: 6px; border-radius: 3px; background: var(--dsw-overlay-strong)">
            <div
              style="height: 100%; border-radius: 3px; background: var(--dsw-accent)"
              :style="{ width: Math.round((Number(m.totalTokens || 0) / modelMax) * 100) + '%' }"
            ></div>
          </div>
        </div>
      </div>
    </section>

    <!-- 明细 -->
    <section class="panel">
      <div class="panel-head">
        <span class="panel-title">消耗明细（共 {{ total }} 条）</span>
        <button class="btn btn-sm" :disabled="loading" @click="load">刷新</button>
      </div>

      <div v-if="loading" class="loading-tip">加载中…</div>
      <div v-else-if="!rows.length" class="empty-tip">
        还没有消耗记录（发起一轮对话后就会出现）
      </div>

      <div v-else class="table-wrap">
        <table class="admin-table">
          <thead>
            <tr>
              <th>时间</th>
              <th>发起人</th>
              <th>模型</th>
              <th class="num">输入</th>
              <th class="num">输出</th>
              <th class="num">合计</th>
              <th class="num">缓存命中</th>
              <th class="num">耗时</th>
              <th>会话</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="u in rows" :key="u.id">
              <td>{{ formatTime(u.createdAt) }}</td>
              <td>{{ u.username || '（未记录）' }}</td>
              <td>{{ u.model || '—' }}</td>
              <td class="num">{{ formatNumber(u.promptTokens) }}</td>
              <td class="num">{{ formatNumber(u.completionTokens) }}</td>
              <td class="num strong">{{ formatNumber(u.totalTokens) }}</td>
              <td class="num">{{ formatNumber(u.cacheHitTokens) }}</td>
              <td class="num">{{ u.durationMs ? (u.durationMs / 1000).toFixed(1) + 's' : '—' }}</td>
              <td>{{ u.sessionId ?? '—' }}</td>
            </tr>
          </tbody>
        </table>
      </div>

      <div v-if="!loading && total > size" class="pager">
        <span>第 {{ page }} 页 / 共 {{ Math.ceil(total / size) }} 页</span>
        <button class="btn btn-sm" :disabled="page <= 1" @click="changePage(-1)">上一页</button>
        <button class="btn btn-sm" :disabled="page * size >= total" @click="changePage(1)">
          下一页
        </button>
      </div>
    </section>
  </div>
</template>