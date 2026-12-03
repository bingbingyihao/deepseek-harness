<script setup>
import { ref, onMounted, computed } from 'vue'
import { adminApi, formatTime, formatCompact } from '../api/index.js'
import { confirmDialog } from '../utils/modal.js'
import { showSuccess, showError } from '../utils/message.js'

const loading = ref(false)
const error = ref('')
const includeDeleted = ref(false)
const items = ref([])
const deleted = ref([])
const tab = ref('active') // active | deleted
const keyword = ref('')
// 升级前的无主会话数（user_id IS NULL）：它们对所有人不可见，
// 不提示的话管理员会以为「数据丢了」。见 schema.sql 的迁移语句。
const orphanCount = ref(0)

// 详情弹窗
const detailOpen = ref(false)
const detailLoading = ref(false)
const detail = ref(null)

async function load() {
  loading.value = true
  error.value = ''
  try {
    const data = await adminApi.listSessions(includeDeleted.value || tab.value === 'deleted')
    items.value = data.items || []
    deleted.value = data.deleted || []
    orphanCount.value = Number(data.orphanCount || 0)
  } catch (e) {
    error.value = e.message || '加载失败'
    showError(error.value)
  } finally {
    loading.value = false
  }
}

onMounted(async () => {
  // 默认就要能看到已删除列表，否则切到「已删除」标签时是空的
  includeDeleted.value = true
  await load()
})

/** 当前标签页要展示的行，并按关键字过滤。 */
const visibleRows = computed(() => {
  const source = tab.value === 'deleted' ? deleted.value : items.value
  const k = keyword.value.trim().toLowerCase()
  if (!k) return source
  return source.filter((s) =>
    String(s.title || '')
      .toLowerCase()
      .includes(k)
  )
})

/** 成功提示改用浮层 toast（原先塞在内容区顶部，滚动后看不见）。 */
function flash(msg) {
  showSuccess(msg)
}

async function openDetail(row) {
  detailOpen.value = true
  detailLoading.value = true
  detail.value = null
  try {
    detail.value = await adminApi.sessionDetail(row.id)
  } catch (e) {
    showError(e.message || '加载详情失败')
    detailOpen.value = false
  } finally {
    detailLoading.value = false
  }
}

async function remove(row) {
  const ok = await confirmDialog({
    title: '删除会话',
    message: `确定把「${row.title || '未命名会话'}」移入最近删除？可在「已删除」标签里恢复。`,
    confirmText: '删除',
    danger: true,
  })
  if (!ok) return
  try {
    await adminApi.deleteSession(row.id)
    flash('已移入最近删除')
    await load()
  } catch (e) {
    showError(e.message || '删除失败')
  }
}

async function restore(row) {
  try {
    await adminApi.restoreSession(row.id)
    flash('已恢复')
    await load()
  } catch (e) {
    showError(e.message || '恢复失败')
  }
}

async function purge(row) {
  const ok = await confirmDialog({
    title: '彻底删除',
    message: `确定彻底删除「${row.title || '未命名会话'}」？消息与文件记录将不可恢复。`,
    confirmText: '彻底删除',
    danger: true,
  })
  if (!ok) return
  try {
    await adminApi.purgeSession(row.id)
    flash('已彻底删除')
    await load()
  } catch (e) {
    showError(e.message || '删除失败')
  }
}

/** 详情里 token 记录的合计。 */
const detailTotals = computed(() => {
  const rows = detail.value?.tokenUsage || []
  return rows.reduce(
    (acc, r) => {
      acc.prompt += Number(r.promptTokens || 0)
      acc.completion += Number(r.completionTokens || 0)
      acc.total += Number(r.totalTokens || 0)
      return acc
    },
    { prompt: 0, completion: 0, total: 0 }
  )
})

defineExpose({ load })
</script>

<template>
  <div>
    <div class="panel">
      <div class="panel-head">
        <div class="toolbar">
          <button
            class="btn btn-sm"
            :class="{ 'btn-primary': tab === 'active' }"
            @click="tab = 'active'"
          >
            活跃会话（{{ items.length }}）
          </button>
          <button
            class="btn btn-sm"
            :class="{ 'btn-primary': tab === 'deleted' }"
            @click="tab = 'deleted'"
          >
            已删除（{{ deleted.length }}）
          </button>
        </div>
        <div class="toolbar">
          <input v-model="keyword" type="text" placeholder="按标题过滤" />
          <button class="btn btn-sm" :disabled="loading" @click="load">刷新</button>
        </div>
      </div>

      <div v-if="error" class="error-tip" style="margin: 14px 16px 0">{{ error }}</div>

      <!--
        有历史无主会话时明确提示。它们 user_id 为 NULL，user_id = ? 匹配不到，
        因此不会出现在上方任何列表里——不说一句，管理员只会看到「会话变少了」。
      -->
      <div
        v-if="orphanCount > 0"
        class="error-tip"
        style="
          margin: 14px 16px 0;
          background: var(--dsw-accent-soft);
          color: var(--dsw-accent-hover);
        "
      >
        还有 {{ orphanCount }} 条升级前的历史会话没有归属人，对所有人都不可见。
        如需归到某个账号，请执行 backend/doc/schema.sql 末尾的认领语句。
      </div>

      <div v-if="loading" class="loading-tip">加载中…</div>
      <div v-else-if="!visibleRows.length" class="empty-tip">
        {{ tab === 'deleted' ? '没有已删除的会话' : '还没有会话' }}
      </div>

      <div v-else class="table-wrap">
        <table class="admin-table">
          <thead>
            <tr>
              <th>标题</th>
              <th>工作区</th>
              <th>归属</th>
              <th>更新时间</th>
              <th>创建时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in visibleRows" :key="row.id">
              <td class="strong">{{ row.title || '（未命名）' }}</td>
              <td>{{ row.workspaceName || '—' }}</td>
              <!-- 会话现在按归属人隔离，后台看到的也只是自己的；这一列用来说清这件事 -->
              <td>{{ row.userId ? `#${row.userId}` : '（无主）' }}</td>
              <td>{{ formatTime(row.updatedAt) }}</td>
              <td>{{ formatTime(row.createdAt) }}</td>
              <td>
                <button class="btn btn-sm" @click="openDetail(row)">详情</button>
                <template v-if="tab === 'active'">
                  <button
                    class="btn btn-sm btn-danger"
                    style="margin-left: 6px"
                    @click="remove(row)"
                  >
                    删除
                  </button>
                </template>
                <template v-else>
                  <button class="btn btn-sm" style="margin-left: 6px" @click="restore(row)">
                    恢复
                  </button>
                  <button
                    class="btn btn-sm btn-danger"
                    style="margin-left: 6px"
                    @click="purge(row)"
                  >
                    彻底删除
                  </button>
                </template>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- 会话详情 -->
    <div v-if="detailOpen" class="modal-mask" @click.self="detailOpen = false">
      <div class="modal-card" style="max-width: 720px">
        <div class="modal-head">
          <span>会话详情</span>
          <button class="btn btn-sm" @click="detailOpen = false">关闭</button>
        </div>
        <div class="modal-body">
          <div v-if="detailLoading" class="loading-tip">加载中…</div>
          <template v-else-if="detail">
            <!--
              「已删除」提示：这条可能是从回收站点进来的。
              明确说明它的状态，否则管理员会以为自己看的是活跃会话。
            -->
            <div
              v-if="detail.session?.deleted"
              class="error-tip"
              style="margin: 0 0 14px; display: flex; align-items: center; gap: 8px"
            >
              <span>该会话已删除（在「最近删除」中），可关闭本窗口后点「恢复」找回。</span>
            </div>
            <div class="stat-grid" style="grid-template-columns: repeat(3, 1fr)">
              <div class="stat-card">
                <div class="label">输入 Token</div>
                <div class="value">{{ formatCompact(detailTotals.prompt) }}</div>
              </div>
              <div class="stat-card">
                <div class="label">输出 Token</div>
                <div class="value">{{ formatCompact(detailTotals.completion) }}</div>
              </div>
              <div class="stat-card">
                <div class="label">合计</div>
                <div class="value">{{ formatCompact(detailTotals.total) }}</div>
              </div>
            </div>

            <div class="field-label" style="margin: 16px 0 8px">
              消耗明细（最近 {{ detail.tokenUsage?.length || 0 }} 条）
            </div>
            <div v-if="!detail.tokenUsage?.length" class="empty-tip">该会话没有消耗记录</div>
            <div v-else class="table-wrap" style="max-height: 260px; overflow-y: auto">
              <table class="admin-table">
                <thead>
                  <tr>
                    <th>时间</th>
                    <th>模型</th>
                    <th class="num">输入</th>
                    <th class="num">输出</th>
                    <th>发起人</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="u in detail.tokenUsage" :key="u.id">
                    <td>{{ formatTime(u.createdAt) }}</td>
                    <td>{{ u.model || '—' }}</td>
                    <td class="num">{{ formatCompact(u.promptTokens) }}</td>
                    <td class="num">{{ formatCompact(u.completionTokens) }}</td>
                    <td>{{ u.username || '（未记录）' }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </template>
        </div>
      </div>
    </div>
  </div>
</template>
