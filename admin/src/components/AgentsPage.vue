<script setup>
// Agent 管理页（后台）。
//
// 定位：这里是「审核 + 授权」的工作台，不是唯一的创建入口。
// 普通用户可以在用户端把自己的会话转成 Agent（草稿态，只有自己能用），
// 而**发布（跨用户授权）必须由管理员在这里做**——否则任何登录用户都能造一个
// 「全部允许 + 全套技能」的 Agent 授权给自己，等于绕过整个权限体系。
//
// 因此本页的核心动作只有两个：
//   1. 编辑 Agent 的能力边界（权限上限 / 允许的技能 / 允许的工具 / 默认模型）
//   2. 发布并选择「给哪些用户用」
import { computed, ref, onMounted } from 'vue'
import AdminIcon from './AdminIcon.vue'
import { adminApi, formatTime } from '../api/index.js'
import { confirmDialog } from '../utils/modal.js'
import { showSuccess, showError } from '../utils/message.js'

const scope = ref('all') // all=全部（含他人创建），mine=我创建的
const items = ref([])
const loading = ref(false)
const error = ref('')

// ---------- 编辑弹窗 ----------
const editorOpen = ref(false)
const editing = ref(null) // null=新建；否则为被编辑的 Agent
const form = ref(emptyForm())
const saving = ref(false)
const formError = ref('')
const skills = ref([]) // 可挑选的技能（我的 + 平台内置）

// ---------- 发布弹窗 ----------
const publishOpen = ref(false)
const publishTarget = ref(null)
const grantableUsers = ref([])
const selectedUserIds = ref([])
const userKeyword = ref('')
const replaceMode = ref(true)
const publishing = ref(false)
const publishError = ref('')

/** 表单初值。新建时权限给最保守的「只读」，绝不默认「全部允许」。 */
function emptyForm() {
  return {
    name: '',
    avatar: '🤖',
    description: '',
    systemPrompt: '',
    permission: '只读',
    skillIds: [],
    toolNames: [],
    toolsRestricted: false,
    defaultModel: '',
    clearTools: false,
  }
}

/**
 * 状态徽标。
 *
 * <p>三态的分界线是「被授权用户能不能对话」，所以 draft 与 archived 在视觉上
 * 用不同颜色（一个是还没发，一个是发过又收回），而不是都标灰。
 */
const STATUS_META = {
  draft: { label: '草稿', cls: 'badge-muted' },
  published: { label: '已发布', cls: 'badge-green' },
  archived: { label: '已下架', cls: 'badge-red' },
}

function statusMeta(s) {
  return STATUS_META[s] || { label: s || '—', cls: 'badge-muted' }
}

/** 权限下拉的合法值（与后端 Permissions 一致）。 */
const PERMISSIONS = ['只读', '自动（Ask）', '全部允许', '禁止']

/**
 * 「限制工具」时编辑用的多行文本 ↔ form.toolNames 的双向绑定。
 *
 * <p>为什么要中转一层：工具名是 List，而用户输入的自然形态是「一行一个」。
 * 直接在模板里写 `form.toolNames.join('\n')` 会在每次输入时重排数组，
 * 光标位置会跳；单独一个 getter/setter 更稳，也把「空行/空格」的处理收在一处。
 */
const toolNamesText = computed({
  get: () => (form.value.toolNames || []).join('\n'),
  set: (raw) => {
    form.value.toolNames = String(raw || '')
      .split('\n')
      .map((s) => s.trim())
      .filter(Boolean)
  },
})

/** 发布弹窗里按关键字过滤用户（账号多时靠这个找人，而不是翻长列表）。 */
const filteredUsers = computed(() => {
  const q = userKeyword.value.trim().toLowerCase()
  if (!q) return grantableUsers.value
  return grantableUsers.value.filter((u) => {
    const name = String(u.username || '').toLowerCase()
    const display = String(u.displayName || '').toLowerCase()
    return name.includes(q) || display.includes(q)
  })
})

async function load() {
  loading.value = true
  error.value = ''
  try {
    const data = await adminApi.listAgents(scope.value)
    items.value = data.items || []
  } catch (e) {
    error.value = e.message || '加载失败'
    showError(error.value)
  } finally {
    loading.value = false
  }
}

onMounted(load)

function switchScope(next) {
  if (scope.value === next) return
  scope.value = next
  load()
}

/** 技能清单只需拉一次：它属于当前管理员自己，不随 Agent 变化。 */
async function loadSkills() {
  if (skills.value.length) return
  try {
    // 管理员自己也是用户，/my-agents/skills 会返回「他创建的 + 平台内置」
    const res = await fetch('/api/v1/my-agents/skills', {
      headers: { 'X-Auth-Token': localStorage.getItem('dsh.admin.token') || '' },
    })
    const body = await res.json().catch(() => null)
    skills.value = body?.data?.items || []
  } catch {
    // 技能是增强项：拉不到就只让编辑器显示「暂无可选技能」，不阻塞编辑
    skills.value = []
  }
}

function openCreate() {
  editing.value = null
  form.value = emptyForm()
  formError.value = ''
  editorOpen.value = true
  loadSkills()
}

async function openEdit(row) {
  formError.value = ''
  editorOpen.value = true
  loadSkills()
  try {
    const data = await adminApi.agentDetail(row.id)
    const a = data.agent || {}
    editing.value = a
    form.value = {
      name: a.name || '',
      avatar: a.avatar || '🤖',
      description: a.description || '',
      systemPrompt: a.systemPrompt || '',
      permission: a.permission || '只读',
      skillIds: a.skillIds || [],
      toolNames: a.toolNames || [],
      toolsRestricted: !!a.toolsRestricted,
      defaultModel: a.defaultModel || '',
      clearTools: false,
    }
  } catch (e) {
    formError.value = e.message || '读取详情失败'
  }
}

/** 组装提交体：只在必要时下发 clearTools，避免「想清空工具限制」被当成「不改」。 */
function buildPayload() {
  const payload = {
    name: form.value.name.trim(),
    avatar: form.value.avatar,
    description: form.value.description,
    systemPrompt: form.value.systemPrompt,
    permission: form.value.permission,
    skillIds: form.value.skillIds,
    defaultModel: form.value.defaultModel,
  }
  if (form.value.toolsRestricted) {
    payload.toolNames = form.value.toolNames
  } else {
    // 不限制工具：toolNames 传 null（不改），并显式要求解除限制
    payload.clearTools = true
  }
  return payload
}

async function save() {
  if (saving.value) return
  if (!form.value.name.trim()) {
    formError.value = '请填写 Agent 名称'
    return
  }
  saving.value = true
  formError.value = ''
  try {
    const payload = buildPayload()
    if (editing.value) {
      await adminApi.updateAgent(editing.value.id, payload)
      showSuccess('已保存')
    } else {
      await adminApi.createAgent(payload)
      showSuccess('已创建（草稿态）')
    }
    editorOpen.value = false
    await load()
  } catch (e) {
    formError.value = e.message || '保存失败'
  } finally {
    saving.value = false
  }
}

// ---------- 发布 / 下架 ----------

async function openPublish(row) {
  publishTarget.value = row
  publishOpen.value = true
  publishError.value = ''
  userKeyword.value = ''
  // 默认「覆盖」：发布页展示的是「最终名单」，草稿阶段常要重填
  replaceMode.value = true
  selectedUserIds.value = []
  if (!grantableUsers.value.length) {
    try {
      const res = await adminApi.grantableUsers()
      grantableUsers.value = res.items || []
    } catch (e) {
      publishError.value = e.message || '读取用户清单失败'
    }
  }
  // 回填现有授权名单，让「覆盖」不至于误把已有的人清掉
  try {
    const detail = await adminApi.agentDetail(row.id)
    selectedUserIds.value = detail.grantedUserIds || []
  } catch {
    /* 回填失败就按空名单开始，用户可自己重新勾 */
  }
}

function toggleUser(id) {
  const idx = selectedUserIds.value.indexOf(id)
  if (idx >= 0) selectedUserIds.value.splice(idx, 1)
  else selectedUserIds.value.push(id)
}

async function doPublish() {
  if (publishing.value || !publishTarget.value) return
  if (!selectedUserIds.value.length && replaceMode.value) {
    publishError.value = '覆盖模式下至少选一个用户，否则等于收回全部授权'
    return
  }
  publishing.value = true
  publishError.value = ''
  try {
    await adminApi.publishAgent(publishTarget.value.id, {
      userIds: selectedUserIds.value,
      replace: replaceMode.value,
    })
    showSuccess('已发布')
    publishOpen.value = false
    await load()
  } catch (e) {
    publishError.value = e.message || '发布失败'
  } finally {
    publishing.value = false
  }
}

async function archive(row) {
  const ok = await confirmDialog(
    '下架 Agent',
    `下架「${row.name}」后，被授权用户将无法再开新对话；已有会话转为只读，历史仍可查看。`,
    { confirmText: '确认下架' }
  )
  if (!ok) return
  try {
    await adminApi.archiveAgent(row.id)
    showSuccess('已下架')
    await load()
  } catch (e) {
    showError(e.message || '下架失败')
  }
}

async function unpublish(row) {
  try {
    await adminApi.unpublishAgent(row.id)
    showSuccess('已退回草稿')
    await load()
  } catch (e) {
    showError(e.message || '操作失败')
  }
}

async function remove(row) {
  const ok = await confirmDialog(
    '删除 Agent',
    `删除「${row.name}」将同时清除它的授权名单。使用者已有的对话记录会保留，但无法再打开。只想停止服务请用「下架」。`,
    { confirmText: '确认删除', danger: true }
  )
  if (!ok) return
  try {
    await adminApi.deleteAgent(row.id)
    showSuccess('已删除')
    await load()
  } catch (e) {
    showError(e.message || '删除失败')
  }
}
</script>
<template>
  <div class="agents-page">
    <div class="panel">
      <!-- 用 admin 既有的 panel/panel-head/panel-title 结构。
         上一版这里写的是 page/page-head/h3/sub —— 那套 class 在 admin.css 里
         根本不存在，所以标题是浏览器默认的 h3 样式、说明文字也没有任何排版，
         整块看起来像样式没加载。既有页面（UsersPage/SessionsPage）都用 panel，
         跟着用就不会突兀。 -->
      <div class="panel-head">
        <span class="panel-title">Agent 列表</span>
        <div class="toolbar">
          <div class="seg">
            <button
              class="seg-item"
              :class="{ 'is-active': scope === 'all' }"
              @click="switchScope('all')"
            >
              全部
            </button>
            <button
              class="seg-item"
              :class="{ 'is-active': scope === 'mine' }"
              @click="switchScope('mine')"
            >
              我创建的
            </button>
          </div>
          <button class="btn btn-sm btn-primary" @click="openCreate">
            <AdminIcon name="plus" :size="14" />新建 Agent
          </button>
        </div>
      </div>

      <!-- 说明文字从标题区移到面板内的提示条：
         它是一条「这个页面的使用规则」，不是页面标题的副标题。
         放在标题下面会把 panel-head 撑高，还和右侧工具栏抢视觉重心。 -->
      <p class="hint-line">
        用户可在用户端把自己的会话转成 Agent（草稿态，仅自己可用）；在这里发布才会授权给他人。
      </p>

      <div v-if="error" class="error-tip" style="margin: 14px 16px 0">{{ error }}</div>

      <div v-if="loading" class="loading-tip">加载中…</div>
      <div v-else-if="!items.length" class="empty-tip">还没有 Agent</div>

      <div v-else class="table-wrap">
        <table class="admin-table">
          <thead>
            <tr>
              <th>Agent</th>
              <th>状态</th>
              <th>能力上限</th>
              <th>技能</th>
              <th>授权人数</th>
              <th>创建人</th>
              <th>更新时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in items" :key="row.id">
              <td>
                <div class="agent-cell">
                  <span class="agent-avatar">{{ row.avatar || '🤖' }}</span>
                  <div class="agent-cell-text">
                    <span class="strong">{{ row.name }}</span>
                    <small v-if="row.description">{{ row.description }}</small>
                  </div>
                </div>
              </td>
              <td>
                <span class="badge" :class="statusMeta(row.status).cls">
                  {{ statusMeta(row.status).label }}
                </span>
              </td>
              <td>{{ row.permission || '—' }}</td>
              <td>
                <span v-if="!row.skillIds || !row.skillIds.length" class="badge badge-muted">
                  无
                </span>
                <span v-else>{{ row.skillIds.length }} 个</span>
              </td>
              <td>{{ row.grantCount ?? 0 }}</td>
              <td>{{ row.userId ? '用户 #' + row.userId : '系统内置' }}</td>
              <td>{{ formatTime(row.updatedAt) }}</td>
              <td>
                <button class="btn btn-sm" @click="openEdit(row)">编辑</button>
                <button
                  class="btn btn-sm btn-primary"
                  style="margin-left: 6px"
                  @click="openPublish(row)"
                >
                  发布授权
                </button>
                <button
                  v-if="row.status === 'published'"
                  class="btn btn-sm"
                  style="margin-left: 6px"
                  @click="archive(row)"
                >
                  下架
                </button>
                <button
                  v-else-if="row.status === 'archived'"
                  class="btn btn-sm"
                  style="margin-left: 6px"
                  @click="unpublish(row)"
                >
                  退回草稿
                </button>
                <button class="btn btn-sm btn-danger" style="margin-left: 6px" @click="remove(row)">
                  删除
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- 新建 / 编辑 -->
    <div v-if="editorOpen" class="modal-mask" @click.self="editorOpen = false">
      <div class="modal-card modal-wide">
        <div class="modal-head">
          <span>{{ editing ? '编辑 Agent' : '新建 Agent' }}</span>
          <button class="btn btn-sm btn-close" @click="editorOpen = false">
            <AdminIcon name="close" :size="14" />
          </button>
        </div>
        <div class="modal-body">
          <div class="field-row">
            <label class="field field-avatar">
              <span class="field-label">头像</span>
              <input v-model="form.avatar" type="text" maxlength="4" placeholder="🤖" />
            </label>
            <label class="field">
              <span class="field-label">名称</span>
              <input v-model="form.name" type="text" placeholder="对话页顶部展示的名字" />
            </label>
          </div>

          <label class="field">
            <span class="field-label">简介</span>
            <input v-model="form.description" type="text" placeholder="这个 Agent 是干什么的" />
          </label>

          <label class="field">
            <span class="field-label">角色提示</span>
            <textarea
              v-model="form.systemPrompt"
              rows="4"
              placeholder="作为 system 消息注入，位置在能力清单之后、技能之前"
            ></textarea>
          </label>

          <div class="field-row">
            <label class="field">
              <span class="field-label">能力上限</span>
              <select v-model="form.permission">
                <option v-for="p in PERMISSIONS" :key="p" :value="p">{{ p }}</option>
              </select>
              <span class="field-label" style="margin-top: 6px">
                运行时还会与使用者自身权限取更严的那个，绝不会抬高
              </span>
            </label>
            <label class="field">
              <span class="field-label">默认模型</span>
              <input
                v-model="form.defaultModel"
                type="text"
                placeholder="留空则跟随使用者当前提供商"
              />
            </label>
          </div>

          <div class="field">
            <span class="field-label">允许使用的技能</span>
            <p v-if="!skills.length" class="field-label" style="margin: 4px 0">
              暂无可选技能（先在用户端「设置 - Skill」里创建）
            </p>
            <div v-else class="skill-list">
              <label v-for="s in skills" :key="s.id" class="skill-item">
                <input v-model="form.skillIds" type="checkbox" :value="s.id" />
                <span class="skill-name">{{ s.name }}</span>
                <small v-if="s.description">{{ s.description }}</small>
              </label>
            </div>
            <span class="field-label" style="margin-top: 6px">
              只注入勾选的技能；不勾选表示不注入任何技能（不会退化成「全部技能」）
            </span>
          </div>

          <div class="field">
            <label class="check-line">
              <input v-model="form.toolsRestricted" type="checkbox" />
              <span>限制可用的工具</span>
            </label>
            <p v-if="!form.toolsRestricted" class="field-label" style="margin: 4px 0 0">
              不勾选 = 按能力上限全量放行工具
            </p>
            <template v-else>
              <textarea
                v-model="toolNamesText"
                rows="3"
                placeholder="每行一个工具名，如&#10;read_file&#10;write_file"
              ></textarea>
              <span class="field-label" style="margin-top: 6px">
                只允许列出的工具；留空表示一个都不给
              </span>
            </template>
          </div>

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

    <!-- 发布授权 -->
    <div v-if="publishOpen" class="modal-mask" @click.self="publishOpen = false">
      <div class="modal-card">
        <div class="modal-head">
          <span>发布授权 · {{ publishTarget?.name }}</span>
          <button class="btn btn-sm btn-close" @click="publishOpen = false">
            <AdminIcon name="close" :size="14" />
          </button>
        </div>
        <div class="modal-body">
          <p class="field-label" style="margin: 0 0 10px">
            勾选可以使用这个 Agent 的账号。发布后他们会在用户端的 Agent 页看到它。
          </p>

          <div class="toolbar" style="margin-bottom: 10px">
            <input
              v-model="userKeyword"
              type="text"
              placeholder="搜索用户名或显示名"
              class="input-flex"
            />
            <label class="check-line">
              <input v-model="replaceMode" type="checkbox" />
              <span>覆盖现有名单</span>
            </label>
          </div>

          <div class="user-pick">
            <label v-for="u in filteredUsers" :key="u.id" class="user-item">
              <input
                type="checkbox"
                :checked="selectedUserIds.includes(u.id)"
                @change="toggleUser(u.id)"
              />
              <span class="strong">{{ u.username }}</span>
              <small v-if="u.displayName">{{ u.displayName }}</small>
            </label>
            <p v-if="!filteredUsers.length" class="field-label">没有匹配的账号</p>
          </div>

          <p class="field-label" style="margin: 10px 0 0">
            已选 {{ selectedUserIds.length }} 人
            <template v-if="replaceMode">（覆盖模式下，未勾选的人会被收回权限）</template>
            <template v-else>（追加模式下，只增加不收回）</template>
          </p>

          <p v-if="publishError" class="error-tip" style="margin: 12px 0 0">{{ publishError }}</p>
        </div>
        <div class="modal-foot">
          <button class="btn" @click="publishOpen = false">取消</button>
          <button class="btn btn-primary" :disabled="publishing" @click="doPublish">
            {{ publishing ? '发布中…' : '确认发布' }}
          </button>
        </div>
      </div>
    </div>
  </div>
</template>
<style scoped>
/* 根容器：只为让「面板 + 两个弹窗」合法地共处一个模板。
   不加任何布局属性（margin/padding 由 .panel 与 .modal-mask 自己负责）。 */
.agents-page {
  min-width: 0;
}

/* 说明条：位于 panel 内、表格之上。
   为什么单独一条而不是塞进 panel-head：
   1) 它是「使用规则」，不是标题的副标题，两者不该同级；
   2) panel-head 是 flex + 两端对齐，多一段文字会把工具栏挤到一边，
      在窄屏上还会折行，看起来更乱。 */
.hint-line {
  margin: 0;
  padding: 9px 16px;
  font-size: 12px;
  line-height: 1.6;
  color: var(--dsw-text-3);
  background: var(--dsw-bg-surface-2);
  border-bottom: 1px solid var(--dsw-border);
}

/* 分段控件（全部 / 我创建的）：与后台其它页的工具栏保持同一视觉语言 */
.seg {
  display: inline-flex;
  border: 1px solid var(--dsw-border-strong);
  border-radius: 8px;
  overflow: hidden;
}

.seg-item {
  background: transparent;
  border: 0;
  color: var(--dsw-text-3);
  padding: 5px 12px;
  font-size: 12px;
  cursor: pointer;
}

.seg-item.is-active {
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-1);
}

/* Agent 名称列：头像 + 名字 + 简介两行 */
.agent-cell {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.agent-avatar {
  font-size: 18px;
  line-height: 1;
  flex-shrink: 0;
}

.agent-cell-text {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.agent-cell-text small {
  color: var(--dsw-text-3);
  font-size: 11px;
  max-width: 260px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 编辑弹窗比默认宽一些：它有技能多选与工具清单，窄了会挤成一条 */
.modal-wide {
  max-width: 720px;
}

.field-row {
  display: flex;
  gap: 12px;
}

.field-row > .field {
  flex: 1;
  min-width: 0;
}

.field-avatar {
  flex: 0 0 72px !important;
}

/* 技能多选：用可滚动的卡片列表，而不是原生 select multiple
   （后者在 Windows 上按住 Ctrl 才能多选，几乎所有人第一次都会选错） */
.skill-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
  max-height: 180px;
  overflow-y: auto;
  border: 1px solid var(--dsw-border-strong);
  border-radius: 8px;
  padding: 8px;
}

.skill-item,
.user-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 2px;
  font-size: 12px;
  cursor: pointer;
}

.skill-item small,
.user-item small {
  color: var(--dsw-text-3);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.skill-name {
  min-width: 90px;
}

.check-line {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  cursor: pointer;
}

/* 发布弹窗的用户勾选列表 */
.user-pick {
  display: flex;
  flex-direction: column;
  gap: 2px;
  max-height: 260px;
  overflow-y: auto;
  border: 1px solid var(--dsw-border-strong);
  border-radius: 8px;
  padding: 8px;
}

.input-flex {
  flex: 1;
  min-width: 0;
}
</style>
