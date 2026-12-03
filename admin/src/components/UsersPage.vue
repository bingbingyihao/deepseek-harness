<script setup>
import { ref, onMounted } from 'vue'
import AdminIcon from './AdminIcon.vue'
import { adminApi, formatTime } from '../api/index.js'
import { confirmDialog } from '../utils/modal.js'
import { showSuccess, showError } from '../utils/message.js'

const keyword = ref('')
const page = ref(1)
const size = 20
const total = ref(0)
const items = ref([])
const loading = ref(false)
const error = ref('')

// ---------- 编辑/新建弹窗 ----------
const editorOpen = ref(false)
const editing = ref(null) // null=新建；否则为被编辑的行
const form = ref({ username: '', password: '', displayName: '', role: 'user', remark: '' })
const saving = ref(false)
const formError = ref('')

// ---------- 重置口令弹窗 ----------
const resetOpen = ref(false)
const resetTarget = ref(null)
const resetPassword = ref('')
const resetting = ref(false)
const resetError = ref('')

async function load() {
  loading.value = true
  error.value = ''
  try {
    const data = await adminApi.listUsers(keyword.value.trim(), page.value, size)
    items.value = data.items || []
    total.value = data.total || 0
  } catch (e) {
    // 加载失败同时给 toast 与页内提示：toast 保证「操作有个明确回声」，
    // 页内 error 区保留是因为列表空了以后需要一条常驻说明（否则看着像「没有数据」）
    error.value = e.message || '加载失败'
    showError(error.value)
  } finally {
    loading.value = false
  }
}

onMounted(load)

function search() {
  page.value = 1
  load()
}

function changePage(delta) {
  const next = page.value + delta
  if (next < 1) return
  if (next > 1 && (next - 1) * size >= total.value) return
  page.value = next
  load()
}

/** 成功提示改用浮层 toast（原先塞在内容区顶部，滚动后看不见、还会撑动页面）。 */
function flash(msg) {
  showSuccess(msg)
}

function openCreate() {
  editing.value = null
  form.value = { username: '', password: '', displayName: '', role: 'user', remark: '' }
  formError.value = ''
  editorOpen.value = true
}

function openEdit(row) {
  editing.value = row
  // 编辑态不填口令：口令有独立的「重置」入口，避免误改
  form.value = {
    username: row.username,
    password: '',
    displayName: row.displayName || '',
    role: row.role || 'user',
    remark: row.remark || '',
  }
  formError.value = ''
  editorOpen.value = true
}

async function save() {
  if (saving.value) return
  formError.value = ''
  saving.value = true
  try {
    if (editing.value) {
      await adminApi.updateUser(editing.value.id, {
        displayName: form.value.displayName,
        role: form.value.role,
        remark: form.value.remark,
      })
      flash('已保存修改')
    } else {
      await adminApi.createUser({
        username: form.value.username,
        password: form.value.password,
        displayName: form.value.displayName,
        role: form.value.role,
        remark: form.value.remark,
      })
      flash('用户已创建')
    }
    editorOpen.value = false
    await load()
  } catch (e) {
    formError.value = e.message || '保存失败'
  } finally {
    saving.value = false
  }
}

async function toggleStatus(row) {
  const nextStatus = row.status === 1 ? 0 : 1
  const action = nextStatus === 1 ? '启用' : '停用'
  const ok = await confirmDialog({
    title: `${action}账号`,
    message:
      nextStatus === 1
        ? `确定启用「${row.username}」？该账号将可以重新登录。`
        : `确定停用「${row.username}」？停用后该账号无法登录（已登录的会话也会被拒绝）。`,
    confirmText: action,
    danger: nextStatus === 0,
  })
  if (!ok) return
  try {
    await adminApi.updateUser(row.id, { status: nextStatus })
    flash(`已${action}`)
await load()
  } catch (e) {
    showError(e.message || '操作失败')
  }
}

function openReset(row) {
  resetTarget.value = row
  resetPassword.value = ''
  resetError.value = ''
  resetOpen.value = true
}

async function doReset() {
  if (resetting.value) return
  resetError.value = ''
  if (!resetPassword.value || resetPassword.value.length < 6) {
    resetError.value = '口令至少 6 位'
    return
  }
  resetting.value = true
  try {
    await adminApi.resetPassword(resetTarget.value.id, resetPassword.value)
    resetOpen.value = false
    flash(`已重置「${resetTarget.value.username}」的口令`)
  } catch (e) {
    resetError.value = e.message || '重置失败'
  } finally {
    resetting.value = false
  }
}

async function remove(row) {
  const ok = await confirmDialog({
    title: '删除用户',
    message: `确定删除「${row.username}」？此操作不可恢复。`,
    confirmText: '删除',
    danger: true,
  })
  if (!ok) return
  try {
    await adminApi.deleteUser(row.id)
    flash('已删除')
await load()
  } catch (e) {
    showError(e.message || '删除失败')
  }
}

defineExpose({ load })
</script>

<template>
  <div>
    <div class="panel">
      <div class="panel-head">
        <span class="panel-title">用户列表（共 {{ total }} 个）</span>
        <div class="toolbar">
          <input
            v-model="keyword"
            type="text"
            placeholder="搜索用户名 / 显示名"
            @keyup.enter="search"
          />
          <button class="btn btn-sm" @click="search">
            <AdminIcon name="search" :size="14" />搜索
          </button>
          <button class="btn btn-sm btn-primary" @click="openCreate">
            <AdminIcon name="plus" :size="14" />新建用户
          </button>
        </div>
      </div>

<div v-if="error" class="error-tip" style="margin: 14px 16px 0">{{ error }}</div>

      <div v-if="loading" class="loading-tip">加载中…</div>
      <div v-else-if="!items.length" class="empty-tip">没有匹配的用户</div>

      <div v-else class="table-wrap">
        <table class="admin-table">
          <thead>
            <tr>
              <th>用户名</th>
              <th>显示名</th>
              <th>角色</th>
              <th>状态</th>
              <th>最近登录</th>
              <th>备注</th>
              <th>创建时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in items" :key="row.id">
              <td class="strong">{{ row.username }}</td>
              <td>{{ row.displayName }}</td>
              <td>
                <span class="badge" :class="row.role === 'admin' ? 'badge-accent' : 'badge-muted'">
                  {{ row.role === 'admin' ? '管理员' : '普通用户' }}
                </span>
              </td>
              <td>
                <span class="badge" :class="row.status === 1 ? 'badge-green' : 'badge-red'">
                  {{ row.status === 1 ? '启用' : '停用' }}
                </span>
              </td>
              <td>{{ formatTime(row.lastLoginAt) }}</td>
              <td>{{ row.remark || '—' }}</td>
              <td>{{ formatTime(row.createdAt) }}</td>
              <td>
                <button class="btn btn-sm" @click="openEdit(row)">编辑</button>
                <button class="btn btn-sm" style="margin-left: 6px" @click="openReset(row)">
                  重置口令
                </button>
                <button
                  class="btn btn-sm"
                  style="margin-left: 6px"
                  @click="toggleStatus(row)"
                >
                  {{ row.status === 1 ? '停用' : '启用' }}
                </button>
                <button
                  class="btn btn-sm btn-danger"
                  style="margin-left: 6px"
                  @click="remove(row)"
                >
                  删除
                </button>
              </td>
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
    </div>

    <!-- 新建 / 编辑 -->
    <div v-if="editorOpen" class="modal-mask" @click.self="editorOpen = false">
      <div class="modal-card">
        <div class="modal-head">
          <span>{{ editing ? '编辑用户' : '新建用户' }}</span>
          <button class="btn btn-sm" @click="editorOpen = false">
            <AdminIcon name="close" :size="14" />
          </button>
        </div>
        <div class="modal-body">
          <label class="field">
            <span class="field-label">用户名</span>
            <input
              v-model="form.username"
              type="text"
              :disabled="!!editing"
              placeholder="字母、数字、下划线、点、@ 或短横线"
            />
            <span v-if="editing" class="field-label" style="margin-top: 6px">
              用户名创建后不可修改
            </span>
          </label>

          <label v-if="!editing" class="field">
            <span class="field-label">初始口令</span>
            <input v-model="form.password" type="password" placeholder="至少 6 位" />
          </label>

          <label class="field">
            <span class="field-label">显示名</span>
            <input v-model="form.displayName" type="text" placeholder="可选，留空则显示用户名" />
          </label>

          <label class="field">
            <span class="field-label">角色</span>
            <select v-model="form.role">
              <option value="user">普通用户（只能使用用户端）</option>
              <option value="admin">管理员（可进入后台）</option>
            </select>
          </label>

          <label class="field">
            <span class="field-label">备注</span>
            <textarea v-model="form.remark" rows="2" placeholder="可选，如用途说明"></textarea>
          </label>

          <p v-if="formError" class="error-tip" style="margin-bottom: 0">{{ formError }}</p>
        </div>
        <div class="modal-foot">
          <button class="btn" @click="editorOpen = false">取消</button>
          <button class="btn btn-primary" :disabled="saving" @click="save">
            {{ saving ? '保存中…' : '保存' }}
          </button>
        </div>
      </div>
    </div>

    <!-- 重置口令 -->
    <div v-if="resetOpen" class="modal-mask" @click.self="resetOpen = false">
      <div class="modal-card">
        <div class="modal-head">
          <span>重置口令 · {{ resetTarget?.username }}</span>
          <button class="btn btn-sm" @click="resetOpen = false">
            <AdminIcon name="close" :size="14" />
          </button>
        </div>
        <div class="modal-body">
          <label class="field">
            <span class="field-label">新口令</span>
            <input v-model="resetPassword" type="password" placeholder="至少 6 位" />
          </label>
          <p class="field-label" style="margin-bottom: 0">
            重置后请把新口令告知用户，并建议其登录后自行修改。
          </p>
          <p v-if="resetError" class="error-tip" style="margin: 12px 0 0">{{ resetError }}</p>
        </div>
        <div class="modal-foot">
          <button class="btn" @click="resetOpen = false">取消</button>
          <button class="btn btn-primary" :disabled="resetting" @click="doReset">
            {{ resetting ? '提交中…' : '确认重置' }}
          </button>
        </div>
      </div>
    </div>
  </div>
</template>