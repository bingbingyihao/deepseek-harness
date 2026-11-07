<script>
// 项目群聊页面的组件名（便于在 devtools 里辨认）
export default {
  name: 'TeamChat',
}
</script>

<script setup>
import { ref, reactive, computed, onMounted, onBeforeUnmount, nextTick, watch } from 'vue'
import { api, streamTeamEvents } from '../api/index.js'
import { renderMarkdown } from '../utils/markdown.js'
import { showMessage } from '../utils/message.js'
import { confirmDialog } from '../utils/modal.js'
import { useIsMobile } from '../utils/device.js'
import AppIcon from './AppIcon.vue'
import TeamMemberPanel from './TeamMemberPanel.vue'
import TeamMessageItem from './TeamMessageItem.vue'
import TeamSidePanel from './TeamSidePanel.vue'

const props = defineProps({
  // 群 uuid（来自 URL /team/{uuid}）
  teamUuid: { type: String, default: '' },
})

const isMobile = useIsMobile()

const team = ref(null)
const members = ref([])
const messages = ref([])
const tasks = ref([])
const artifacts = ref([])
const loading = ref(true)
const sending = ref(false)
const running = ref(false)
const draft = ref('')
const statusText = ref('')
const mobileDrawer = ref('') // '' | 'members' | 'tasks'

const listEl = ref(null)
const autoFollow = ref(true)

let eventsAbort = null
let reloadTimer = null
let disposed = false

const teamId = computed(() => team.value?.id || null)
const isArchived = computed(() => team.value?.status === 'archived')
const memberMap = computed(() => {
  const map = new Map()
  for (const m of members.value) map.set(m.roleKey, m)
  return map
})

/** 阶段进度条：把当前阶段映射到 0-100，让用户一眼看出走到哪了。 */
const stages = ['requirement', 'design', 'code', 'test', 'deploy', 'accept', 'done']
const stageIndex = computed(() => {
  const idx = stages.indexOf(team.value?.stage || 'requirement')
  return idx < 0 ? 0 : idx
})

const canSend = computed(() => {
  const text = draft.value.trim()
  return !!text && !sending.value && !isArchived.value
})

function hhmm(value) {
  if (!value) return ''
  const d = new Date(String(value).replace(' ', 'T'))
  if (Number.isNaN(d.getTime())) return ''
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
}

/** 加载群详情 + 消息 + 任务 + 产物（进页面、切换群、调度结束后都走这里）。 */
async function loadAll() {
  if (!props.teamUuid) {
    loading.value = false
    return
  }
  try {
    const detail = await api.getTeamByUuid(props.teamUuid)
    if (disposed) return
    team.value = detail
    members.value = detail.members || []
    running.value = !!detail.running
    const [msgRes, taskRes, artRes] = await Promise.all([
      api.getTeamMessages(detail.id),
      api.getTeamTasks(detail.id),
      api.getTeamArtifacts(detail.id),
    ])
    if (disposed) return
    messages.value = msgRes.items || []
    tasks.value = taskRes.items || []
    artifacts.value = artRes.items || []
    loading.value = false
    scrollToBottom()
  } catch (e) {
    loading.value = false
    showMessage(e.message || '加载项目群失败', 'error')
  }
}

/** 追加一条消息（带 id 去重：SSE 推送与主动刷新可能重复到同一条）。 */
function appendMessage(message) {
  if (!message || message.id == null) return
  if (messages.value.some((m) => m.id === message.id)) return
  messages.value.push(message)
  if (autoFollow.value) scrollToBottom()
}

function scrollToBottom() {
  nextTick(() => {
    const el = listEl.value
    if (!el) return
    el.scrollTop = el.scrollHeight
  })
}

/** 用户往上翻时不要强行把他拽回底部——只有贴近底部才自动跟随。 */
function onListScroll() {
  const el = listEl.value
  if (!el) return
  const gap = el.scrollHeight - el.scrollTop - el.clientHeight
  autoFollow.value = gap < 120
}

/** 接上群事件流：整个过程（谁接手、谁干完、任务状态）都由它推送。 */
async function connectEvents() {
  const id = teamId.value
  if (!id) return
  disconnectEvents()
  const ac = new AbortController()
  eventsAbort = ac
  try {
    await streamTeamEvents(
      id,
      {
        hello: (d) => {
          running.value = !!d?.running
        },
        message: (d) => appendMessage(d),
        member: (d) => {
          const target = members.value.find((m) => m.roleKey === d?.roleKey)
          if (target) target.status = d.status
        },
        stage: (d) => {
          if (team.value && d) {
            team.value.stage = d.stage
            team.value.stageLabel = d.label
          }
        },
        task_start: (d) => {
          running.value = true
          statusText.value = `${d.roleName || '同事'}正在处理：${d.stageLabel || ''}`
        },
        task: () => {
          // 任务有新状态就刷新任务面板：任务卡片要显示结论与耗时，只靠事件拼不完整
          refreshTasks()
        },
        notice: (d) => {
          if (d?.message) showMessage(d.message, 'info')
        },
        done: () => {
          running.value = false
          statusText.value = ''
          // 调度结束：消息/任务/产物都可能变了，统一重拉一次，保证与服务端一致
          scheduleReload()
        },
      },
      { signal: ac.signal }
    )
  } catch (e) {
    if (disposed || ac.signal.aborted) return
    // 连接断了（网络抖动/服务重启）：稍后重连，群页面不该因此变成死页面
    setTimeout(() => {
      if (!disposed) connectEvents()
    }, 3000)
  }
}

function disconnectEvents() {
  if (eventsAbort) {
    eventsAbort.abort()
    eventsAbort = null
  }
}

/** 调度结束后统一重拉（防抖：一轮可能连发多个 done 相关事件）。 */
function scheduleReload() {
  if (reloadTimer) clearTimeout(reloadTimer)
  reloadTimer = setTimeout(() => {
    reloadTimer = null
    reload()
  }, 400)
}

/** 轻量刷新（不动 loading 骨架）：消息、任务、产物一起对齐。 */
async function reload() {
  const id = teamId.value
  if (!id) return
  try {
    const [msgRes, taskRes, artRes, detail] = await Promise.all([
      api.getTeamMessages(id),
      api.getTeamTasks(id),
      api.getTeamArtifacts(id),
      api.getTeam(id),
    ])
    if (disposed) return
    messages.value = msgRes.items || []
    tasks.value = taskRes.items || []
    artifacts.value = artRes.items || []
    team.value = detail
    members.value = detail.members || []
    running.value = !!detail.running
    scrollToBottom()
  } catch (e) {
    // 静默失败：下一次事件会再触发刷新
  }
}

async function refreshTasks() {
  const id = teamId.value
  if (!id) return
  try {
    const res = await api.getTeamTasks(id)
    if (!disposed) tasks.value = res.items || []
  } catch (e) {
    /* 任务面板刷新失败不影响主流程 */
  }
}

/** 发言：立即返回（调度在后台跑），过程通过事件流回来。 */
async function onSend() {
  const content = draft.value.trim()
  const id = teamId.value
  if (!content || !id || sending.value) return
  sending.value = true
  draft.value = ''
  autoFollow.value = true
  try {
    await api.sendTeamMessage(id, content)
    running.value = true
    statusText.value = '正在安排…'
    // 用户消息由后端落库后经事件流推回；这里先本地插入一条乐观占位会与推送重复，
    // 所以只在推送迟迟不来时兜底刷新（正常几十毫秒内就到了）
    setTimeout(() => {
      if (!disposed && !messages.value.some((m) => m.role === 'user' && m.content === content)) {
        reload()
      }
    }, 1500)
  } catch (e) {
    draft.value = content
    showMessage(e.message || '发送失败', 'error')
  } finally {
    sending.value = false
  }
}

function onKeydown(event) {
  // Enter 发送，Shift+Enter 换行（与主对话页一致）
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault()
    onSend()
  }
}

async function onStop() {
  const id = teamId.value
  if (!id) return
  try {
    await api.stopTeam(id)
    running.value = false
    statusText.value = ''
    showMessage('已停止当前调度', 'info')
    reload()
  } catch (e) {
    showMessage(e.message || '停止失败', 'error')
  }
}

async function onToggleMember(member) {
  const id = teamId.value
  if (!id) return
  try {
    await api.updateTeamMember(id, member.roleKey, { enabled: !member.enabled })
    await reload()
  } catch (e) {
    showMessage(e.message || '调整失败', 'error')
  }
}

async function onChangeMemberPermission(member, permission) {
  const id = teamId.value
  if (!id) return
  try {
    await api.updateTeamMember(id, member.roleKey, { permission })
    showMessage(`${member.displayName}的权限已更新`, 'success')
    await reload()
  } catch (e) {
    showMessage(e.message || '调整失败', 'error')
  }
}

async function onArchive() {
  const id = teamId.value
  if (!id) return
  const archiving = !isArchived.value
  const ok = await confirmDialog({
    title: archiving ? '封存该项目群？' : '解封该项目群？',
    message: archiving
      ? '封存后转为只读，不能再发消息触发调度。记录与产物都会保留，可随时导出归档。'
      : '解封后可以继续在群里推进需求。',
    confirmText: archiving ? '封存' : '解封',
  })
  if (!ok) return
  try {
    if (archiving) await api.archiveTeam(id)
    else await api.unarchiveTeam(id)
    await reload()
    showMessage(archiving ? '已封存' : '已解封', 'success')
  } catch (e) {
    showMessage(e.message || '操作失败', 'error')
  }
}

function onExport() {
  const id = teamId.value
  if (!id) return
  window.location.href = api.exportTeamUrl(id)
}

function onBack() {
  window.location.href = '/'
}

onMounted(async () => {
  await loadAll()
  if (teamId.value) connectEvents()
})

onBeforeUnmount(() => {
  disposed = true
  disconnectEvents()
  if (reloadTimer) clearTimeout(reloadTimer)
})

// uuid 变化（浏览器前进/后退）时重新加载，不必整页刷新
watch(
  () => props.teamUuid,
  async () => {
    loading.value = true
    messages.value = []
    tasks.value = []
    artifacts.value = []
    await loadAll()
    connectEvents()
  }
)
</script>

<template>
  <div class="team-page">
    <header class="team-header">
      <button class="icon-btn" title="返回" @click="onBack">
        <AppIcon name="chevron-left" :size="18" />
      </button>
      <div class="team-head-main">
        <div class="team-title-row">
          <span class="team-title">{{ team?.title || '项目群' }}</span>
          <span v-if="isArchived" class="team-tag">已封存</span>
          <span v-else-if="running" class="team-tag running">
            <span class="team-dot"></span>
            进行中
          </span>
        </div>
        <div class="team-sub">
          <span class="team-stage">{{ team?.stageLabel || '需求收集与分析' }}</span>
          <span v-if="team?.goal" class="team-goal" :title="team.goal">· {{ team.goal }}</span>
        </div>
      </div>
      <div class="team-head-actions">
        <button v-if="isMobile" class="pill" @click="mobileDrawer = 'members'">
          <AppIcon name="users" :size="14" />
          成员
        </button>
        <button v-if="isMobile" class="pill" @click="mobileDrawer = 'tasks'">
          <AppIcon name="list" :size="14" />
          任务
        </button>
        <button class="pill" :title="isArchived ? '解封' : '封存（转为只读）'" @click="onArchive">
          <AppIcon :name="isArchived ? 'unlock' : 'archive'" :size="14" />
          <span class="hide-compact">{{ isArchived ? '解封' : '封存' }}</span>
        </button>
        <button class="pill" title="导出群记录（zip）" @click="onExport">
          <AppIcon name="download" :size="14" />
          <span class="hide-compact">导出</span>
        </button>
      </div>
    </header>

    <div class="team-stage-bar">
      <div class="team-stage-track">
        <div
          class="team-stage-fill"
          :style="{ width: `${((stageIndex + 1) / stages.length) * 100}%` }"
        ></div>
      </div>
      <div class="team-stage-labels">
        <span
          v-for="(stage, i) in stages"
          :key="stage"
          class="team-stage-item"
          :class="{ active: i === stageIndex, passed: i < stageIndex }"
        >
          {{ ['需求', '设计', '编码', '测试', '部署', '验收', '完成'][i] }}
        </span>
      </div>
    </div>

    <div class="team-body">
      <TeamMemberPanel
        v-if="!isMobile"
        class="team-left"
        :members="members"
        :team-id="teamId"
        :running="running"
        @toggle="onToggleMember"
        @change-permission="onChangeMemberPermission"
      />

      <main class="team-main">
        <div ref="listEl" class="team-messages" @scroll.passive="onListScroll">
          <div v-if="loading" class="team-loading">加载中…</div>
          <div v-else-if="!messages.length" class="team-empty">
            <div class="team-empty-icon">🧭</div>
            <p class="team-empty-title">团队已就位</p>
            <p class="team-empty-desc">
              直接说出你想做什么，项目经理会判断该由谁来接手。<br />
              需求、设计、代码、测试、部署、验收，每个环节的产出都会出现在这里。
            </p>
          </div>
          <TeamMessageItem
            v-for="m in messages"
            :key="m.id"
            :message="m"
            :time="hhmm(m.createdAt)"
            :member="memberMap.get(m.senderRoleKey)"
          />
          <div v-if="running" class="team-typing">
            <span class="team-dot"></span>
            <span class="team-dot"></span>
            <span class="team-dot"></span>
            <span class="team-typing-text">{{ statusText || '正在处理…' }}</span>
          </div>
        </div>

        <div class="team-composer">
          <div v-if="isArchived" class="team-composer-locked">
            该项目群已封存，转为只读。可点右上角「解封」继续推进，或「导出」归档。
          </div>
          <template v-else>
            <textarea
              v-model="draft"
              class="team-input"
              rows="2"
              :placeholder="
                running
                  ? '有事可以直接说，会排进它的上下文（Enter 发送，Shift+Enter 换行）'
                  : '说说你想做什么，或者对它刚做的结果提意见（Enter 发送，Shift+Enter 换行）'
              "
              @keydown="onKeydown"
            />
            <div class="team-composer-actions">
              <button v-if="running" class="pill danger" @click="onStop">
                <AppIcon name="stop" :size="14" />
                停止
              </button>
              <button class="team-send" :disabled="!canSend" @click="onSend">
                <AppIcon name="send" :size="16" />
              </button>
            </div>
          </template>
        </div>
      </main>

      <TeamSidePanel
        v-if="!isMobile"
        class="team-right"
        :tasks="tasks"
        :artifacts="artifacts"
        :team-id="teamId"
        :running="running"
      />
    </div>

    <!-- 移动端：成员与任务收进底部抽屉 -->
    <div v-if="mobileDrawer" class="team-sheet-scrim" @click="mobileDrawer = ''"></div>
    <div v-if="mobileDrawer" class="team-sheet">
      <div class="team-sheet-head">
        <span>{{ mobileDrawer === 'members' ? '团队成员' : '任务与产物' }}</span>
        <button class="icon-btn" @click="mobileDrawer = ''">
          <AppIcon name="x" :size="16" />
        </button>
      </div>
      <div class="team-sheet-body">
        <TeamMemberPanel
          v-if="mobileDrawer === 'members'"
          :members="members"
          :team-id="teamId"
          :running="running"
          @toggle="onToggleMember"
          @change-permission="onChangeMemberPermission"
        />
        <TeamSidePanel
          v-else
          :tasks="tasks"
          :artifacts="artifacts"
          :team-id="teamId"
          :running="running"
        />
      </div>
    </div>
  </div>
</template>

<style scoped>
.team-page {
  display: flex;
  flex-direction: column;
  height: 100%;
  background: var(--dsw-bg-base);
}

/* ---------- 顶部 ---------- */
.team-header {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 16px;
  border-bottom: 1px solid var(--dsw-border);
  background: var(--dsw-bg-header);
  backdrop-filter: blur(12px);
  flex-shrink: 0;
}

.team-head-main {
  flex: 1;
  min-width: 0;
}

.team-title-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.team-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--dsw-text-1);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.team-tag {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  flex-shrink: 0;
  padding: 1px 8px;
  border-radius: var(--dsw-radius-pill);
  border: 1px solid var(--dsw-border);
  background: var(--dsw-bg-surface-2);
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

.team-tag.running {
  border-color: rgba(47, 191, 113, 0.4);
  background: var(--dsw-green-soft);
  color: var(--dsw-green);
}

.team-sub {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 2px;
  font-size: 12.5px;
  color: var(--dsw-text-3);
  overflow: hidden;
}

.team-stage {
  color: var(--dsw-accent-hover);
  flex-shrink: 0;
}

.team-goal {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.team-head-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

/* ---------- 阶段进度 ---------- */
.team-stage-bar {
  padding: 8px 16px 10px;
  border-bottom: 1px solid var(--dsw-border);
  background: var(--dsw-bg-surface);
  flex-shrink: 0;
}

.team-stage-track {
  height: 3px;
  border-radius: 2px;
  background: var(--dsw-bg-surface-2);
  overflow: hidden;
}

.team-stage-fill {
  height: 100%;
  border-radius: 2px;
  background: linear-gradient(90deg, var(--dsw-accent), var(--dsw-accent-hover));
  transition: width 0.4s ease;
}

.team-stage-labels {
  display: flex;
  justify-content: space-between;
  margin-top: 6px;
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

.team-stage-item.passed {
  color: var(--dsw-text-2);
}

.team-stage-item.active {
  color: var(--dsw-accent-hover);
  font-weight: 600;
}

/* ---------- 三栏 ---------- */
.team-body {
  flex: 1;
  display: flex;
  min-height: 0;
}

.team-left,
.team-right {
  width: 232px;
  flex-shrink: 0;
  border-right: 1px solid var(--dsw-border);
  background: var(--dsw-bg-sidebar);
  overflow-y: auto;
}

.team-right {
  border-right: none;
  border-left: 1px solid var(--dsw-border);
  width: 292px;
}

.team-main {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
}

.team-messages {
  flex: 1;
  overflow-y: auto;
  padding: 18px 20px 8px;
  scroll-behavior: smooth;
}

.team-loading {
  padding: 40px 0;
  text-align: center;
  color: var(--dsw-text-3);
  font-size: 13px;
}

.team-empty {
  max-width: 420px;
  margin: 8vh auto 0;
  text-align: center;
}

.team-empty-icon {
  font-size: 34px;
  margin-bottom: 12px;
}

.team-empty-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--dsw-text-1);
  margin-bottom: 8px;
}

.team-empty-desc {
  font-size: 13px;
  line-height: 1.75;
  color: var(--dsw-text-3);
}

/* 正在处理时的三点动画 */
.team-typing {
  display: flex;
  align-items: center;
  gap: 5px;
  padding: 6px 2px 14px;
  color: var(--dsw-text-3);
  font-size: 12.5px;
}

.team-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--dsw-accent);
  animation: team-dot-bounce 1.2s infinite ease-in-out;
}

.team-dot:nth-child(2) {
  animation-delay: 0.15s;
}

.team-dot:nth-child(3) {
  animation-delay: 0.3s;
}

@keyframes team-dot-bounce {
  0%,
  80%,
  100% {
    opacity: 0.3;
    transform: translateY(0);
  }
  40% {
    opacity: 1;
    transform: translateY(-3px);
  }
}

.team-typing-text {
  margin-left: 6px;
}

/* ---------- 输入区 ---------- */
.team-composer {
  flex-shrink: 0;
  padding: 10px 20px 16px;
}

.team-composer-locked {
  padding: 14px;
  border: 1px dashed var(--dsw-border-strong);
  border-radius: var(--dsw-radius-md);
  text-align: center;
  font-size: 12.5px;
  color: var(--dsw-text-3);
}

.team-input {
  width: 100%;
  min-height: 56px;
  max-height: 180px;
  padding: 11px 14px;
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-lg);
  background: var(--dsw-bg-input);
  color: var(--dsw-text-1);
  font-size: 14px;
  line-height: 1.6;
  resize: none;
  outline: none;
  transition: border-color 0.15s;
}

.team-input:focus {
  border-color: var(--dsw-border-accent);
}

.team-input::placeholder {
  color: var(--dsw-text-3);
}

.team-composer-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 8px;
}

.team-send {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 34px;
  height: 34px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-accent);
  color: #fff;
  transition:
    background 0.15s,
    opacity 0.15s;
}

.team-send:hover:not(:disabled) {
  background: var(--dsw-accent-hover);
}

.team-send:disabled {
  opacity: 0.4;
  cursor: default;
}

.pill.danger {
  color: var(--dsw-red);
  border-color: rgba(242, 97, 97, 0.35);
}

/* ---------- 移动端抽屉 ---------- */
.team-sheet-scrim {
  position: fixed;
  inset: 0;
  background: rgba(0, 0, 0, 0.5);
  z-index: 40;
}

.team-sheet {
  position: fixed;
  inset: auto 0 0 0;
  max-height: 72vh;
  display: flex;
  flex-direction: column;
  background: var(--dsw-bg-surface);
  border-radius: var(--dsw-radius-xl) var(--dsw-radius-xl) 0 0;
  box-shadow: var(--dsw-shadow-pop);
  z-index: 41;
}

.team-sheet-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  border-bottom: 1px solid var(--dsw-border);
  font-size: 14px;
  font-weight: 600;
}

.team-sheet-body {
  overflow-y: auto;
  padding: 12px;
}

/* ---------- 窄屏适配 ---------- */
@media (max-width: 1024px) {
  .hide-compact {
    display: none;
  }

  .team-messages {
    padding: 14px 12px 6px;
  }

  .team-composer {
    padding: 8px 12px 12px;
  }
}

@media (max-width: 768px) {
  .team-header {
    padding: 8px 10px;
    gap: 6px;
  }

  .team-stage-bar {
    padding: 6px 10px 8px;
  }

  .team-stage-labels {
    font-size: 10.5px;
  }
}
</style>
