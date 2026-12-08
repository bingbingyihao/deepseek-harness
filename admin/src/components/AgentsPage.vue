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
const toolsList = ref([]) // 可挑选的内置工具（来自 /my-agents/tools）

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
 * 能力类别的中文名与说明。
 *
 * <p>为什么要给说明：三个类别名（info/read/write）本身猜不出差别，而它们直接决定
 * 「这个 Agent 能不能改动文件」。让操作者看清代价，比事后发现「只读 Agent 却勾了写工具
 * 却毫无作用」要好——后者是权限 min 的正常结果，但界面上看不出原因。
 */
const CAPABILITY_META = {
  info: { label: '信息', hint: '只读取环境/项目信息，不改动任何东西' },
  read: { label: '只读', hint: '读取文件内容与目录结构' },
  write: { label: '写操作', hint: '会修改、创建或删除文件' },
}

/** 按能力类别把工具分组，便于按「我要给它多少能力」来挑，而不是面对一串平铺名字。 */
const toolGroups = computed(() => {
  const groups = new Map()
  toolsList.value.forEach((t) => {
    const cap = t.capability || 'other'
    if (!groups.has(cap)) groups.set(cap, [])
    groups.get(cap).push(t)
  })
  // 固定顺序：信息 → 只读 → 写操作（由轻到重），未知类别排最后
  const order = ['info', 'read', 'write']
  return [...groups.entries()]
    .sort((a, b) => {
      const ia = order.indexOf(a[0])
      const ib = order.indexOf(b[0])
      return (ia < 0 ? 99 : ia) - (ib < 0 ? 99 : ib)
    })
    .map(([cap, items]) => ({
      key: cap,
      ...(CAPABILITY_META[cap] || { label: cap, hint: '' }),
      items,
    }))
})

/** 勾选/取消一个工具（v-model 对数组 checkbox 也能用，但显式函数更容易加日志与校验）。 */
function toggleTool(name) {
  const list = form.value.toolNames || []
  const idx = list.indexOf(name)
  if (idx >= 0) list.splice(idx, 1)
  else list.push(name)
  form.value.toolNames = list
}

/** 某能力类别下是否「全选」，用于分组头的全选勾选框。 */
function groupAllChecked(group) {
  return (
    group.items.length > 0 &&
    group.items.every((t) => (form.value.toolNames || []).includes(t.name))
  )
}

/** 全选/取消全选某一类别。 */
function toggleGroup(group) {
  const list = form.value.toolNames || []
  if (groupAllChecked(group)) {
    form.value.toolNames = list.filter((n) => !group.items.some((t) => t.name === n))
  } else {
    const names = new Set(list)
    group.items.forEach((t) => names.add(t.name))
    form.value.toolNames = [...names]
  }
}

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

/**
 * 拉一次「可挑选项」：技能与工具。
 *
 * <p>两者都属于「平台既有能力」，不随 Agent 变化，因此只在第一次打开编辑器时拉。
 *
 * <p>走 adminApi（它内部仍是 /my-agents/**，因为管理员自己也是用户）而不是
 * 组件里手写 fetch：复用 401 统一处理与友好错误文案，也避免清单逻辑出现两份。
 *
 * <p>拉取失败不阻塞编辑：技能与工具都是增强项，拿不到就显示为空，
 * 让人「先填名称保存」比整页打不开好。
 */
async function loadPickers() {
  if (!skills.value.length) {
    try {
      const res = await adminApi.agentSkills()
      skills.value = res?.items || []
    } catch {
      skills.value = []
    }
  }
  if (!toolsList.value.length) {
    try {
      const res = await adminApi.agentTools()
      toolsList.value = res?.items || []
    } catch {
      toolsList.value = []
    }
  }
}

/**
 * 打开 Agent 对话页「体验」当前这条 Agent。
 *
 * <p>为什么必须有这个入口：管理员改完技能/权限/提示词之后，
 * 唯一的验证手段就是把它真的跑起来看看。此前后台只有「编辑 / 发布 / 下架」，
 * 改完配置只能等发布后借别人的账号去看——那时改错的代价已经付出去了。
 *
 * <p>新标签页打开（而不是当前页跳转）：管理员的语境是「我在后台干活，
 * 顺手验证一下」，验证完还要回来继续配。跳走会丢掉后台的滚动位置与筛选状态。
 *
 * <p>后端对应能力：{@code /agent-chat/agents/{id}/options} 走
 * {@code getAgentForPreview}，管理员可预览<b>任意</b> Agent（含他人创建的草稿与已下架）。
 */
function openAgentPreview(row) {
  if (!row?.id) return
  window.open(`/agent/${row.id}`, '_blank', 'noopener')
}

function openCreate() {
  editing.value = null
  form.value = emptyForm()
  formError.value = ''
  editorOpen.value = true
  loadPickers()
}

async function openEdit(row) {
  formError.value = ''
  editorOpen.value = true
  loadPickers()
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
  // 注意：confirmDialog 收的是**对象参数**（见 utils/modal.js 的签名）。
  // 之前这里传的是三个位置参数，解构后 title/message 全是 undefined，
  // 弹窗里一个字都没有——用户根本不知道自己在确认什么。
  const ok = await confirmDialog({
    title: '下架 Agent',
    message: `下架「${row.name}」后，被授权用户将无法再开新对话；已有会话转为只读，历史仍可查看。`,
    confirmText: '确认下架',
  })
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
  // 同上：必须是对象参数，否则弹窗没有任何文字。
  const ok = await confirmDialog({
    title: '删除 Agent',
    message:
      `删除「${row.name}」将同时清除它的授权名单、知识库目录，以及它名下的全部对话。\n\n` +
      '使用者已有的对话记录会一并清理，无法恢复。只想停止服务请用「下架」。',
    confirmText: '确认删除',
    danger: true,
  })
  if (!ok) return
  try {
    await adminApi.deleteAgent(row.id)
    showSuccess('已删除')
    await load()
  } catch (e) {
    showError(e.message || '删除失败')
  }
}

// 暴露 load 给父级（admin/src/App.vue 的「刷新」按钮）：
// 它按 pageRefs[activeKey].value.load() 统一调用各页面的刷新，
// 缺这个导出时按钮点了完全没反应——而 eslint / build 都不会报错。
defineExpose({ load })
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
                <button class="btn btn-sm" @click="openAgentPreview(row)">体验</button>
                <button class="btn btn-sm" style="margin-left: 6px" @click="openEdit(row)">
                  编辑
                </button>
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

            <p v-if="!form.toolsRestricted" class="field-hint">
              不勾选 = 按能力上限全量放行。想收窄成指定几个工具时勾上上面这项。
            </p>

            <template v-else>
              <p v-if="!toolsList.length" class="field-hint">
                工具清单加载失败，可先取消勾选再保存。
              </p>
              <div v-else class="tool-groups">
                <div v-for="g in toolGroups" :key="g.key" class="tool-group">
                  <label class="tool-group-head">
                    <input type="checkbox" :checked="groupAllChecked(g)" @change="toggleGroup(g)" />
                    <span class="tool-group-label">{{ g.label }}</span>
                    <small class="tool-group-hint">{{ g.hint }}</small>
                  </label>
                  <div class="tool-items">
                    <label v-for="t in g.items" :key="t.name" class="tool-item">
                      <input
                        type="checkbox"
                        :checked="(form.toolNames || []).includes(t.name)"
                        @change="toggleTool(t.name)"
                      />
                      <span class="tool-name">{{ t.name }}</span>
                      <small v-if="t.description">{{ t.description }}</small>
                    </label>
                  </div>
                </div>
              </div>
              <p class="field-hint">
                已选 {{ (form.toolNames || []).length }} 个；
                <span class="tool-warn">一个都不选 = 该 Agent 一个工具都用不了。</span>
              </p>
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
      <div class="modal-card publish-card">
        <div class="modal-head">
          <span>发布授权</span>
          <button class="btn btn-sm btn-close" @click="publishOpen = false">
            <AdminIcon name="close" :size="14" />
          </button>
        </div>

        <div class="modal-body publish-body">
          <!-- Agent 摘要：让人在勾人之前先确认「我要发布的是这一个」。
               标题里塞 "· {{ name }}" 会把长名字挤到按钮上，因此单列一行。 -->
          <div class="publish-target">
            <span class="publish-avatar">{{ publishTarget?.avatar || '🤖' }}</span>
            <div class="publish-target-text">
              <strong>{{ publishTarget?.name }}</strong>
              <small>
                发布后，被勾选的账号会在用户端的 Agent 页看到它；使用时的权限上限为 「{{
                  publishTarget?.permission || '只读'
                }}」，且不会超过对方自身权限。
              </small>
            </div>
          </div>

          <!-- 模式选择：用两个互斥的按钮而不是一个 checkbox。
               「覆盖」与「追加」是两种语义完全不同的操作，用一个勾选框表达
               「勾上=覆盖」很容易在提交前忘了自己勾没勾，而后果是收回别人的权限。 -->
          <div class="publish-mode">
            <button
              class="mode-item"
              :class="{ 'is-active': replaceMode }"
              @click="replaceMode = true"
            >
              <span class="mode-title">覆盖名单</span>
              <span class="mode-desc">没勾的人会被收回权限</span>
            </button>
            <button
              class="mode-item"
              :class="{ 'is-active': !replaceMode }"
              @click="replaceMode = false"
            >
              <span class="mode-title">追加授权</span>
              <span class="mode-desc">只增加，不收回已有的人</span>
            </button>
          </div>

          <div class="publish-search">
            <input v-model="userKeyword" type="text" placeholder="搜索用户名或显示名" />
            <span class="publish-count">已选 {{ selectedUserIds.length }} 人</span>
          </div>

          <div class="user-pick">
            <label v-for="u in filteredUsers" :key="u.id" class="user-item">
              <input
                type="checkbox"
                :checked="selectedUserIds.includes(u.id)"
                @change="toggleUser(u.id)"
              />
              <span class="user-name">{{ u.username }}</span>
              <small v-if="u.displayName">{{ u.displayName }}</small>
            </label>
            <p v-if="!filteredUsers.length" class="field-hint">
              {{ userKeyword.trim() ? '没有匹配的账号' : '暂无可授权的账号' }}
            </p>
          </div>

          <p class="field-hint publish-tip">
            <template v-if="replaceMode"> 覆盖模式：提交后，未勾选的人将失去权限。 </template>
            <template v-else>追加模式：只新增授权，已有的人保持不变。</template>
          </p>

          <p v-if="publishError" class="error-tip" style="margin: 10px 0 0">{{ publishError }}</p>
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

/* ---------- checkbox 与文本输入框的冲突 ----------
   admin.css 里的 .field input 是「宽度撑满 + 高 38px」的文本控件样式，
   但它按标签名选中了**所有** input，于是 checkbox 也被拉成一条横贯的方块。
   必须显式把 checkbox 还原成原生尺寸，否则「限制可用的工具」那一行
   看起来就是一个空的大方框（本次问题的直接原因）。 */
.field input[type='checkbox'],
.check-line input[type='checkbox'],
.tool-group-head input[type='checkbox'],
.tool-item input[type='checkbox'],
.modal-body input[type='checkbox'] {
  width: 14px;
  height: 14px;
  min-width: 14px;
  padding: 0;
  margin: 0;
  border-radius: 3px;
  flex-shrink: 0;
  appearance: auto;
  cursor: pointer;
  accent-color: var(--dsw-accent, #4d6bfe);
}

/* 表单里的辅助说明：比 field-label 更淡、更小，用于解释「不勾选会怎样」 */
.field-hint {
  margin: 0;
  font-size: 11.5px;
  line-height: 1.6;
  color: var(--dsw-text-3);
}

/* 工具选择器：按能力类别分组（信息 / 只读 / 写操作） */
.tool-groups {
  display: flex;
  flex-direction: column;
  gap: 10px;
  max-height: 260px;
  overflow-y: auto;
  border: 1px solid var(--dsw-border-strong);
  border-radius: 8px;
  padding: 10px 12px;
}

.tool-group-head {
  display: flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
  padding-bottom: 4px;
  border-bottom: 1px dashed var(--dsw-border);
}

.tool-group-label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.tool-group-hint {
  font-size: 11px;
  color: var(--dsw-text-3);
}

.tool-items {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding-top: 4px;
}

/* 单个工具项：三列网格「勾选框 / 工具名 / 描述」。
 *
 * 为什么不用 flex + baseline：工具名是等宽短词，描述却可能是一整段长文本
 * （如 recognize_image 的说明有 200+ 字）。以基线对齐时，描述会先被强制挤成一行、
 * 再用省略号截断，既读不到内容，勾选框也被拽得与工具名错位——整块看起来"没对齐"。
 *
 * 改成 grid 后：勾选框固定在首列并与工具名顶部对齐（checkbox 用 margin-top 微调
 * 到文字视觉中线），工具名占第二列，描述跨列到第二列下方并允许换行。
 * 长描述因此能完整读到，而每项的高度只随自己的描述增长，不影响相邻项的对齐。 */
.tool-item {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  column-gap: 8px;
  row-gap: 1px;
  align-items: start;
  padding: 5px 8px 5px 10px;
  font-size: 12px;
  cursor: pointer;
  min-width: 0;
  border-radius: 5px;
}

/* 勾选框在「工具名那一行」内垂直居中：
 *
 * 不用固定 margin-top 微调——那是个依赖 fontSize/lineHeight 的魔法数字，
 * 字号一改就会偏。align-self: center 让它在 grid-row 1（工具名所在行）里
 * 自动居中，与等宽字体的视觉中线对齐，且与字号解耦。
 *
 * 注意必须写 align-self：容器上是 align-items: start（描述那块要从顶开始排），
 * 单独把勾选框拉回 center 才两者兼得。 */
.tool-item input[type='checkbox'] {
  grid-column: 1;
  grid-row: 1;
  align-self: center;
  /* 覆盖通用规则里的 margin: 0 无关紧要，这里显式声明是为了让意图明确：
     勾选框不参与网格的额外位移，位置完全由 align-self 决定 */
  margin: 0;
}

.tool-item:hover {
  background: var(--dsw-bg-surface-2);
}

.tool-name {
  grid-column: 2;
  grid-row: 1;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--dsw-text-1);
  /* 工具名不会太长，但仍要能在窄屏下截断而不撑破网格 */
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 描述独立占一行并允许换行：这正是"看得清"与"对得齐"能同时成立的原因。
   行高与字号略小于工具名，形成层次；最多 3 行，避免个别超长说明把列表拉得很长。 */
.tool-item small {
  grid-column: 2;
  grid-row: 2;
  color: var(--dsw-text-3);
  font-size: 11px;
  line-height: 1.55;
  /* 允许换行（原先 white-space: nowrap + 省略号会把长描述截成一句看不懂的开头） */
  white-space: normal;
  overflow: hidden;
  /* 最多 3 行，超出用省略号收尾：列表整体仍有边界，不会因某个工具说明特别长而失衡 */
  display: -webkit-box;
  -webkit-line-clamp: 3;
  -webkit-box-orient: vertical;
  /* 长英文/下划线串（如 data:image/png;base64,…）必须能断行，否则会横向溢出网格 */
  word-break: break-word;
  overflow-wrap: anywhere;
}

/* 选中项：给一条极淡的主色底 + 左侧色条，便于在长列表里一眼看出勾了哪些。
   用背景而不是只靠 checkbox，是因为描述文字区域很大，勾选态不够显眼。 */
.tool-item:has(input[type='checkbox']:checked) {
  background: var(--dsw-accent-soft, rgba(77, 107, 254, 0.1));
  box-shadow: inset 2px 0 0 var(--dsw-accent, #4d6bfe);
}

/* 「一个都不选 = 用不了工具」这种会静默失效的选项，用警示色提醒 */
.tool-warn {
  color: var(--dsw-amber);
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

.skill-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 2px;
  font-size: 12px;
  cursor: pointer;
}

.skill-item small {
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

/* ---------- 发布授权弹窗 ----------
   这个弹窗的信息比编辑弹窗多（目标摘要 + 模式 + 搜索 + 名单 + 计数），
   宽度给到 520px 才不至于把用户名挤成一行一个字。 */
.publish-card {
  max-width: 520px;
}

/* 让 body 自己滚动，头部与底部按钮固定：
   名单可能有几十上百条，底部「确认发布」不该被推到看不见的地方。 */
.publish-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
  overflow-y: auto;
  min-height: 0;
}

/* 目标摘要：确认「我要发布的是这一个」 */
.publish-target {
  display: flex;
  gap: 10px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border);
}

.publish-avatar {
  font-size: 22px;
  line-height: 1.2;
  flex-shrink: 0;
}

.publish-target-text {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}

.publish-target-text strong {
  font-size: 13px;
  color: var(--dsw-text-1);
}

.publish-target-text small {
  font-size: 11.5px;
  line-height: 1.55;
  color: var(--dsw-text-3);
}

/* 模式选择：两个互斥按钮。不用 checkbox 的原因见模板里的注释 */
.publish-mode {
  display: flex;
  gap: 8px;
}

.mode-item {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 8px 10px;
  text-align: left;
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  border-radius: 8px;
  color: var(--dsw-text-2);
  cursor: pointer;
  transition:
    border-color 0.13s,
    background 0.13s;
}

.mode-item:hover {
  border-color: var(--dsw-border-accent);
}

.mode-item.is-active {
  border-color: var(--dsw-border-accent);
  background: var(--dsw-bg-surface);
}

.mode-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.mode-desc {
  font-size: 11px;
  color: var(--dsw-text-3);
}

/* 搜索行：输入框占满，计数贴在右侧而不是另起一行 */
.publish-search {
  display: flex;
  align-items: center;
  gap: 10px;
}

.publish-search input {
  flex: 1;
  min-width: 0;
  height: 32px;
  padding: 0 10px;
  border-radius: 8px;
  border: 1px solid var(--dsw-border-strong);
  background: var(--dsw-bg-input);
  color: var(--dsw-text-1);
  font-size: 12.5px;
  outline: none;
}

.publish-search input:focus {
  border-color: var(--dsw-border-accent);
}

.publish-count {
  font-size: 12px;
  color: var(--dsw-text-3);
  white-space: nowrap;
  flex-shrink: 0;
}

/* 账号名单：固定高度的滚动区，避免勾选时整个弹窗高度跳动 */
.user-pick {
  display: flex;
  flex-direction: column;
  gap: 2px;
  height: 220px;
  overflow-y: auto;
  border: 1px solid var(--dsw-border-strong);
  border-radius: 8px;
  padding: 6px;
}

/* 一行账号：复选框 · 用户名 · 角色标签（靠右）
   上一版与 .skill-item 共用样式，导致三个元素挤在左侧、标签离名字太近、
   复选框与文字基线也错开。这里单独定义并把布局意图写清楚。 */
.user-item {
  display: flex;
  align-items: center;
  /* 复选框与文字之间留固定距离，不要靠 gap 去猜 */
  gap: 8px;
  /* 固定行高：勾选时文字不会因为换行而让整行高度跳动 */
  min-height: 30px;
  padding: 0 8px;
  border-radius: 6px;
  font-size: 12.5px;
  cursor: pointer;
  transition: background 0.13s;
}

.user-item:hover {
  background: var(--dsw-bg-hover);
}

/* 复选框：显式对齐到行的垂直中线。
   父级 align-items:center 已经把整行拉齐，这里再保证它不被其它规则撑高
   （.field input 会把 input 拉成 38px 高，本文件前面已针对性重置过）。 */
.user-item input[type='checkbox'] {
  align-self: center;
  margin: 0;
}

/* 用户名占满剩余空间，过长时省略而不是把角色标签挤走 */
.user-name {
  flex: 1;
  min-width: 0;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
  color: var(--dsw-text-1);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 角色/备注标签：做成右侧的小胶囊，与名字之间有明确分隔 */
.user-item small {
  flex-shrink: 0;
  padding: 0 6px;
  border-radius: var(--dsw-radius-pill, 999px);
  background: var(--dsw-bg-surface-2);
  font-size: 10.5px;
  line-height: 16px;
  color: var(--dsw-text-3);
}

.publish-tip {
  padding-top: 2px;
}
</style>
