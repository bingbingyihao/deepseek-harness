<script setup>
import { ref, computed, watch, nextTick, onMounted, onBeforeUnmount } from 'vue'
import AppIcon from './AppIcon.vue'
import BottomSheet from './BottomSheet.vue'
import { api } from '../api/index.js'
import { getTheme, setTheme } from '../utils/theme.js'

const props = defineProps({
  title: { type: String, default: '' },
  // 当前会话 id（无会话草稿时为 null）：权限修改将落到该会话
  sessionId: { type: Number, default: null },
  // 会话级权限覆盖（无覆盖为 null → 跟随全局配置）
  sessionPermission: { type: String, default: null },
  // 当前会话绑定的工作区目录（为空表示尚未选择文件夹，此时禁用导出入口）
  workspacePath: { type: String, default: '' },
  // 移动端（≤768px）：切换为「☰ + 标题 + ⋯」单行，次要操作收进底部抽屉
  isMobile: { type: Boolean, default: false },
  // 移动端当前打开的底部抽屉（''/'actions'/'status'）：由父组件统一持有，保证与其他抽屉互斥
  sheet: { type: String, default: '' },
  // 当前会话绑定的远程服务器 id / 名称（null/空表示未绑定）
  sessionServerId: { type: Number, default: null },
  sessionServerName: { type: String, default: '' },
  // 是否为临时会话：顶栏据此在标题旁打「临时」标记，说明产物在临时目录、删会话会一并清理
  sessionTemp: { type: Boolean, default: false },
})

const pills = ref(null)
const pillGroupEl = ref(null)
const serverPillEl = ref(null)
const openMenu = ref(null)
const theme = ref(getTheme())

// open-search（打开会话内搜索，等价 Ctrl/Cmd+F）、open-version（打开版本历史）、
// open-nav（移动端：打开左侧会话抽屉）、update:sheet（移动端：切换底部抽屉）
const emit = defineEmits([
  'open-editor',
  'open-settings',
  'open-deleted',
  'export-workspace',
  'export-session',
  'clear-messages',
  'permission-changed',
  'rename',
  'open-stats',
  'open-version',
  'open-search',
  'open-nav',
  'update:sheet',
  'server-changed',
  // 把这个会话转成可复用的 Agent（草稿态，只有自己能用；
  // 要给别人用需要管理员在后台发布——那是跨用户授权，属管理动作）
  'convert-to-agent',
])

// 下拉菜单可选项的 key 顺序（每个 pill 拥有独立下拉框）
const menuKeys = ['model', 'preset', 'permission', 'thinking']

/**
 * 工作模式的一句话说明（显示在「预设」下拉的每项下面）。
 *
 * <p>为什么需要它：四个模式的名字猜不出差别——尤其「PTC」，不看说明
 * 没人知道它是「把多步操作写成一段程序一次跑完」。文案必须与后端
 * {@code WorkModes} 的实际行为一致，否则又变成误导。
 */
const MODE_HINTS = {
  标准: '全套工具，直接开干；可先写计划稿给你审',
  PTC: '工具同标准，但多步操作写成脚本一次跑完，省往返',
  极简: '只留终端与文件读写，不联网不连远程；基准测试用',
  创造: '鼓励自写脚本扩工作流，可存下来以后复用',
}

// 移动端「状态」抽屉中各分组的标题（与 menuKeys 一一对应）。
//
// 这个常量此前只留了注释、没有定义，而模板里两处都在用它（分组标题与返回栏文案）——
// 于是抽屉一打开就打印 Vue 警告「menuLabels was accessed during render but is not defined」，
// 分组标题位置显示空白。这类缺失编译期抓不到（AppIcon 缺图标也是同样的问题），
// 由 npm run check:sfc 兜住。
const menuLabels = {
  model: '模型',
  preset: '预设',
  permission: '权限',
  thinking: '推理等级',
}

/**
 * 服务器分组在状态抽屉里的特殊 key。
 *
 * <p>它不是 pills 里的一项（数据来自 api.getServers，选项是动态的），
 * 但要和模型/预设/权限/推理等级放在同一个「分组列表 → 选项列表」两层结构里，
 * 因此用这个哨兵值区分「当前展开的是普通 pill 还是服务器」。
 */
const SERVER_GROUP = '__server__'

// 移动端两个抽屉的开合：直接读写父组件下发的 sheet（而不是各留一份本地状态），
// 这样「顶栏更多」与「输入区工具」两条抽屉天然互斥，不会同时展开。
const actionsOpen = computed({
  get: () => props.sheet === 'actions',
  set: (v) => emit('update:sheet', v ? 'actions' : ''),
})

const statusOpen = computed({
  get: () => props.sheet === 'status',
  set: (v) => emit('update:sheet', v ? 'status' : ''),
})

// 全局配置中的权限值缓存（无会话级覆盖时生效）
const globalPermission = ref('')

function permissionLabel() {
  return props.sessionPermission || globalPermission.value || ''
}

function syncPermissionPill() {
  if (!pills.value) return
  pills.value.permission.label = permissionLabel()
}

async function loadConfig() {
  try {
    const cfg = await api.getConfig()
    globalPermission.value = cfg.permission || ''
    // GMSSH 入口：后端返回空串表示没部署，此时不渲染按钮（见 ConfigVO#gmsshUrl）
    gmsshUrl.value = cfg.gmsshUrl || ''
    pills.value = {
      model: { label: cfg.model, icon: 'sparkles', options: cfg.options.models },
      preset: { label: cfg.preset, icon: 'box-package', options: cfg.options.presets },
      permission: {
        label: permissionLabel(),
        icon: 'shield',
        options: cfg.options.permissions,
      },
      thinking: { label: cfg.thinking, icon: 'brain', options: cfg.options.thinking },
    }
  } catch (e) {
    // 必须自己吞掉：这是 onMounted 里发起的、没人 await 的请求。
    // 不处理的话 401/网络错误会变成「未处理的 Promise 拒绝」，被全局兜底
    // 转成一条红条「异步操作出错了」——而顶栏配置拉取失败只是一个可降级的问题
    // （下拉里少几个选项），远不该以「出错了」的形式惊动用户。
    // 401 的跳转由 App 的心跳/闸门统一负责，这里不重复处理。
    console.warn('[顶栏] 拉取配置失败，模型/权限下拉可能为空:', e?.message || e)
  }
}

// ---------- GMSSH 入口（独立的 Web 版 SSH 桌面） ----------
//
// 为什么是整页跳转而不是内嵌 iframe：GMSSH 有自己的登录态与完整桌面交互，
// 挤在小窗格里基本没法用，而且它的响应头可能带 X-Frame-Options 直接拒掉内嵌。
// 地址由后端下发（HARNESS_GMSSH_URL），为空表示未部署，入口整体隐藏。
const gmsshUrl = ref('')

/** 新标签页打开 GMSSH（noopener 防止新页面通过 window.opener 反向操作本页面）。 */
function openGmssh() {
  if (!gmsshUrl.value) return
  window.open(gmsshUrl.value, '_blank', 'noopener')
}

// 会话切换/覆盖变化后同步权限 pill 的展示
watch(
  () => props.sessionPermission,
  () => syncPermissionPill()
)

// 打开/关闭某个 pill 的下拉框（同一时刻只允许一个浮层展开）
function toggleMenu(key) {
  openMenu.value = openMenu.value === key ? null : key
}

// ---------- 远程服务器绑定（会话级：决定 ssh_* 命令打到哪台机器） ----------
const serverList = ref([])
const serverMenuOpen = ref(false)
// 绑定标签文本：未绑定则提示「选择服务器」，否则显示服务器名
const serverLabel = computed(() => props.sessionServerName || '选择服务器')
// 已绑定时的简短展示值（移动端抽屉右侧显示当前绑定了谁）
const serverValue = computed(() => props.sessionServerName || '未绑定')

/** 拉取可选服务器清单（桌面下拉与移动端抽屉共用；失败只告警，不打断界面）。 */
async function loadServerList() {
  try {
    serverList.value = await api.getServers()
  } catch (e) {
    console.warn('load servers failed:', e)
  }
}

async function toggleServerMenu() {
  if (!props.sessionId) return
  const next = !serverMenuOpen.value
  serverMenuOpen.value = next
  openMenu.value = null
  if (next) await loadServerList()
}

/**
 * 移动端：在「状态与设置」抽屉里展开服务器分组。
 *
 * <p>进入分组时按需拉取清单（而不是打开抽屉就拉）：多数用户只是来调模型/权限，
 * 没必要为一次设置操作多发一个请求。
 */
async function openServerGroup() {
  openStateGroup.value = SERVER_GROUP
  if (!serverList.value.length) await loadServerList()
}

/** 移动端抽屉里选中服务器：复用与桌面下拉相同的绑定逻辑。 */
async function chooseServerInSheet(id) {
  await chooseServer(id)
  openStateGroup.value = null // 选完退回分组列表，便于继续调其它项
}

/**
 * 切换会话绑定的服务器（传 null 表示解绑）。
 *
 * <p>服务器身份必须由用户在这里显式选定：模型不能通过工具参数切换目标，
 * 否则工作区里的恶意文件就能诱导它把命令发到别的机器。
 */
async function chooseServer(id) {
  if (!props.sessionId) return
  serverMenuOpen.value = false
  try {
    await api.bindSessionServer(props.sessionId, id)
    emit('server-changed')
  } catch (e) {
    console.warn('bind server failed:', e)
  }
}

async function choose(key, value) {
  const prev = pills.value[key].label
  pills.value[key].label = value
  openMenu.value = null
  try {
    if (key === 'permission' && props.sessionId) {
      // 有活跃会话：权限落到该会话（可覆盖全局）；无会话时仍写入全局默认
      await api.setSessionPermission(props.sessionId, value)
      emit('permission-changed')
    } else {
      await api.updateConfig({ [key]: value })
      if (key === 'permission') globalPermission.value = value
    }
  } catch (e) {
    // 配置更新失败时回滚为失败前的展示值
    pills.value[key].label = prev
    console.warn('updateConfig failed:', e)
  }
}

function toggleTheme() {
  theme.value = theme.value === 'dark' ? 'light' : 'dark'
  setTheme(theme.value)
}

function closeMenus() {
  openMenu.value = null
}

// 点击下拉框外部区域时关闭菜单（服务器下拉是同级的另一个浮层，需一并判断）
function onDocClick(e) {
  if (serverMenuOpen.value && !serverPillEl.value?.contains(e.target)) {
    serverMenuOpen.value = false
  }
  if (!openMenu.value) return
  if (pillGroupEl.value?.contains(e.target)) return
  closeMenus()
}

// Escape 关闭下拉菜单
onMounted(() => {
  loadConfig()
  document.addEventListener('click', onDocClick)
  window.addEventListener('keydown', onKeydown)
})

/**
 * 对外暴露重载入口：设置页改了模型提供商之后由 App 调用，让顶栏胶囊立即同步。
 *
 * <p>为什么需要它：顶栏的「模型」下拉与设置页的提供商列表读的是同一份数据，
 * 设置页保存后如果不刷新顶栏，用户会看到「设置里切了模型，顶栏还显示旧的」，
 * 只能刷新整页才同步——这是很差的手感。
 */
defineExpose({ reload: loadConfig })

onBeforeUnmount(() => {
  document.removeEventListener('click', onDocClick)
  window.removeEventListener('keydown', onKeydown)
})

function onKeydown(e) {
  if (e.key === 'Escape') closeMenus()
}

// ---------- 重命名会话：标题旁按钮 → 就地编辑（仅已有会话可用，空会话草稿无记录可改） ----------
const renaming = ref(false)
const renameInput = ref('')
const renameEl = ref(null)

/** 进入编辑态：以当前标题预填并聚焦全选，让用户直接覆写。 */
async function startRename() {
  if (!props.sessionId) return
  closeMenus()
  renaming.value = true
  renameInput.value = props.title || ''
  await nextTick()
  renameEl.value?.focus()
  renameEl.value?.select()
}

/** 退出编辑态（不提交）。 */
function cancelRename() {
  renaming.value = false
  renameInput.value = ''
}

function commitRename() {
  if (!renaming.value) return
  const next = renameInput.value.trim()
  const current = (props.title || '').trim()
  renaming.value = false
  if (!next || next === current) return
  emit('rename', next)
}

// ---------- 移动端顶部抽屉 ----------
// 状态抽屉里当前展开的分组（null=只显示四个分组标题，点开后显示该组的选项列表）
const openStateGroup = ref(null)

/** 打开「更多」抽屉：先收起桌面用下拉菜单，避免两套菜单同时存在。 */
function openActions() {
  closeMenus()
  emit('update:sheet', 'actions')
}

/** 打开「状态」抽屉：每次打开都回到分组列表首页，不保留上一次展开的分组。 */
function openStatus() {
  closeMenus()
  openStateGroup.value = null
  emit('update:sheet', 'status')
}

/** 在状态抽屉里选中某项：复用桌面端同一套 choose()（含会话级权限覆盖逻辑）。 */
function chooseInSheet(key, value) {
  choose(key, value)
  openStateGroup.value = null // 选完退回分组列表，便于继续调其它项
}

/**
 * 「更多」抽屉里的动作：先收起抽屉再执行。
 *
 * <p>必须先收起：① 后续动作常会打开弹窗/确认框（z-index 低于抽屉），不收会被盖住；
 * ② 遮罩留在屏上会让人以为点击没生效。
 */
function emitAction(name, payload) {
  emit('update:sheet', '')
  emit(name, payload)
}
</script>

<template>
  <header class="chat-header">
    <!-- ===== 移动端（≤768px）单行顶栏：☰ 会话抽屉 · 标题 · ⋯ 更多 ===== -->
    <div v-if="isMobile" class="header-bar">
      <button class="icon-btn" title="会话列表" @click="emit('open-nav')">
        <AppIcon name="menu" :size="18" />
      </button>

      <div class="header-bar-title">
        <input
          v-if="renaming"
          ref="renameEl"
          v-model="renameInput"
          class="header-title-input"
          type="text"
          maxlength="100"
          placeholder="会话标题"
          @keydown.enter.prevent="commitRename"
          @keydown.esc.prevent="cancelRename"
          @blur="commitRename"
        />
        <template v-else>
          <h1 class="header-title">{{ title }}</h1>
          <span
            v-if="sessionTemp"
            class="title-temp-tag"
            title="临时会话：产物在临时目录中，删除会话时一并清理"
            >临时</span
          >
          <button
            v-if="sessionId"
            class="icon-btn rename-btn"
            title="重命名会话"
            @click="startRename"
          >
            <AppIcon name="pencil" :size="14" />
          </button>
        </template>
      </div>

      <button class="icon-btn" title="状态与设置" @click="openStatus">
        <AppIcon name="sliders-h" :size="18" />
      </button>

      <button class="icon-btn" title="更多" @click="openActions">
        <AppIcon name="more-horizontal" :size="18" />
      </button>
    </div>

    <!-- ===== 桌面端：第一行标题 + 右侧操作 ===== -->
    <div v-else class="header-top">
      <div class="header-title-wrap">
        <input
          v-if="renaming"
          ref="renameEl"
          v-model="renameInput"
          class="header-title-input"
          type="text"
          maxlength="100"
          placeholder="会话标题"
          @keydown.enter.prevent="commitRename"
          @keydown.esc.prevent="cancelRename"
          @blur="commitRename"
        />
        <template v-else>
          <h1 class="header-title">{{ title }}</h1>
          <span
            v-if="sessionTemp"
            class="title-temp-tag"
            title="临时会话：产物在临时目录中，删除会话时一并清理"
            >临时</span
          >
          <button
            v-if="sessionId"
            class="icon-btn rename-btn"
            title="重命名会话"
            @click="startRename"
          >
            <AppIcon name="pencil" :size="14" />
          </button>
        </template>
      </div>

      <div class="header-actions">
        <button class="icon-btn" title="在当前会话中查找（Ctrl+F）" @click="emit('open-search')">
          <AppIcon name="search" />
        </button>
        <button class="icon-btn" title="文件编辑器（新标签页）" @click="emit('open-editor')">
          <AppIcon name="file-code" />
        </button>
        <button
          class="icon-btn"
          :disabled="!workspacePath"
          :title="workspacePath ? '导出工作区为 ZIP' : '选择文件夹后即可导出工作区'"
          @click="emit('export-workspace')"
        >
          <AppIcon name="download" />
        </button>
        <!-- 版本历史：每轮对话结束后的文件变更快照（后端本地 git 仓库，不在工作区里生成 .git） -->
        <button
          class="icon-btn"
          :disabled="!workspacePath"
          :title="
            workspacePath ? '版本历史（查看每轮对话改了哪些文件）' : '选择文件夹后即可查看版本历史'
          "
          @click="emit('open-version')"
        >
          <AppIcon name="history" />
        </button>
        <button
          class="icon-btn"
          :title="theme === 'dark' ? '切换到浅色主题' : '切换到深色主题'"
          @click="toggleTheme"
        >
          <AppIcon :name="theme === 'dark' ? 'moon' : 'sun'" />
        </button>
        <!-- 导出对话记录：把这个会话的提问与回复导成一份 markdown（与工作区 ZIP 是两件事） -->
        <button
          class="icon-btn"
          :disabled="!sessionId"
          :title="sessionId ? '导出对话记录（markdown）' : '新会话还没有可导出的内容'"
          @click="emit('export-session')"
        >
          <AppIcon name="file-text" />
        </button>
        <button
          class="icon-btn"
          :disabled="!sessionId"
          :title="sessionId ? '会话统计' : '新会话暂无可统计的数据'"
          @click="emit('open-stats')"
        >
          <AppIcon name="gauge" />
        </button>
        <!-- 清空会话记录：破坏性且不可恢复。加 danger 类让它在悬停时显红，
             与右边的「最近删除」（可恢复）在视觉上彻底区分开——
             两个按钮挨在一起，若都只是灰图标，误点一次就丢光对话。 -->
        <!-- 转为 Agent：把这个会话沉淀成可复用的配置。
             放在「清空」左边而不是塞进设置菜单里——它是一个正向的产出入口，
             而清空是销毁；两者的后果完全相反，不该挨着同一个心智。 -->
        <button
          v-if="sessionId"
          class="icon-btn"
          title="把这个会话转为 Agent（可在左侧菜单里反复使用）"
          @click="emit('convert-to-agent')"
        >
          <AppIcon name="sparkles" />
        </button>
        <button
          v-if="sessionId"
          class="icon-btn danger"
          title="清空本会话的全部消息（不可恢复）"
          @click="emit('clear-messages')"
        >
          <AppIcon name="trash" />
        </button>
        <!-- GMSSH：独立的 Web 版 SSH 桌面，新标签页打开；未部署时（gmsshUrl 为空）不渲染 -->
        <button
          v-if="gmsshUrl"
          class="icon-btn"
          :title="`打开 GMSSH（${gmsshUrl}）`"
          @click="openGmssh"
        >
          <AppIcon name="server" />
        </button>
        <!-- 分组分隔：左边是「作用于当前会话」的操作，右边是「跨会话/全局」的入口。
             视觉上断一下，可以减少「想点最近删除却点到清空」这类误触。 -->
        <span class="action-divider" aria-hidden="true"></span>
        <!-- 最近删除：删掉的会话还能从这里恢复（删除是软删除）。
             图标用 trash-restore（带返回箭头）而不是 trash：与「清空会话记录」
             语义完全相反（一个可恢复、一个不可恢复），图标必须区分开。 -->
        <button
          class="icon-btn"
          title="最近删除（删掉的会话可在这里恢复）"
          @click="emit('open-deleted')"
        >
          <AppIcon name="trash-restore" />
        </button>
        <button class="icon-btn" title="设置" @click="emit('open-settings')">
          <AppIcon name="settings" />
        </button>
      </div>
    </div>

    <!-- 第二行：状态区（模型 / 预设 / 权限 / 推理等级），每个下拉框锚定在自己的 pill 下。
         移动端不渲染：改为 ⋯ 抽屉里的「状态」列表（见下方 BottomSheet），保持单行顶栏。 -->
    <div v-if="pills && !isMobile" class="header-pills">
      <div ref="pillGroupEl" class="pill-group">
        <div v-for="key in menuKeys" :key="key" class="pill-wrap">
          <button class="pill" @click="toggleMenu(key)">
            <AppIcon :name="pills[key].icon" />
            <span>{{ pills[key].label }}</span>
            <AppIcon name="chevron-down" :size="12" />
          </button>
          <transition name="menu">
            <div v-if="openMenu === key" class="pill-menu">
              <!--
                预设 = 工作模式，各模式差别在「拿到哪些工具、怎么用」，
                光看名字猜不出差异，所以这里给一行说明。
              -->
              <button
                v-for="opt in pills[key].options"
                :key="opt"
                class="pill-menu-item"
                :class="{ selected: pills[key].label === opt }"
                @click="choose(key, opt)"
              >
                <span class="pill-menu-text">
                  <span>{{ opt }}</span>
                  <span v-if="key === 'preset' && MODE_HINTS[opt]" class="pill-menu-hint">
                    {{ MODE_HINTS[opt] }}
                  </span>
                </span>
                <AppIcon v-if="pills[key].label === opt" name="check" :size="14" />
              </button>
            </div>
          </transition>
        </div>
      </div>
      <!-- 远程服务器绑定：决定 ssh_* 命令作用在哪台机器上（仅会话内可选） -->
      <div v-if="sessionId" ref="serverPillEl" class="pill-wrap pill-server">
        <button
          class="pill"
          :class="{ 'pill-bound': !!sessionServerId }"
          title="选择当前会话操作的远程服务器（AI 的远程命令只作用于这台机器）"
          @click="toggleServerMenu"
        >
          <AppIcon name="terminal" />
          <span>{{ serverLabel }}</span>
          <AppIcon name="chevron-down" :size="12" />
        </button>
        <transition name="menu">
          <div v-if="serverMenuOpen" class="pill-menu server-menu">
            <button v-if="sessionServerId" class="pill-menu-item" @click="chooseServer(null)">
              <span>解绑（不使用远程服务器）</span>
              <AppIcon name="x" :size="14" />
            </button>
            <div v-if="!serverList.length" class="server-empty">
              还没有配置服务器，请到「设置 - 服务器」添加
            </div>
            <button
              v-for="s in serverList"
              :key="s.id"
              class="pill-menu-item"
              :class="{ selected: sessionServerId === s.id }"
              :disabled="!s.enabled"
              @click="chooseServer(s.id)"
            >
              <span>
                {{ s.name }}
                <em v-if="!s.enabled" class="server-off">已停用</em>
                <em v-else-if="!s.hostKeyVerified" class="server-warn">指纹待确认</em>
              </span>
              <AppIcon v-if="sessionServerId === s.id" name="check" :size="14" />
            </button>
          </div>
        </transition>
      </div>

      <!--
        输入提示：只提真实存在的功能。
        之前这里写「@ 引用文件 · / 技能」，但两者都没实现——是虚假宣传。
        本次实现了 @ 引用工作区文件；「/ 技能」不做快捷入口，因为技能本来就会
        自动注入每次对话（见 injectEnabledSkills），再加快捷入口收益很低。
      -->
      <span class="header-hint">@ 引用文件</span>
    </div>

    <!-- ===== 移动端「更多」抽屉：顶部操作按钮的列表形态 ===== -->
    <BottomSheet v-if="isMobile" v-model="actionsOpen" title="更多">
      <button class="sheet-item" @click="emitAction('open-search')">
        <AppIcon name="search" :size="17" />
        <span class="sheet-item-label">查找消息</span>
        <span class="sheet-item-note">关键词</span>
      </button>
      <button class="sheet-item" @click="emitAction('open-editor')">
        <AppIcon name="file-code" :size="17" />
        <span class="sheet-item-label">文件编辑器</span>
        <span class="sheet-item-note">新标签页</span>
      </button>
      <!-- GMSSH：与桌面端顶栏同一个入口，未部署时（gmsshUrl 为空）不渲染 -->
      <button v-if="gmsshUrl" class="sheet-item" @click="openGmssh">
        <AppIcon name="server" :size="17" />
        <span class="sheet-item-label">打开 GMSSH</span>
        <span class="sheet-item-note">服务器桌面</span>
      </button>
      <button class="sheet-item" :disabled="!workspacePath" @click="emitAction('export-workspace')">
        <AppIcon name="download" :size="17" />
        <span class="sheet-item-label">导出工作区</span>
        <span class="sheet-item-note">{{ workspacePath ? 'ZIP' : '需先选择文件夹' }}</span>
      </button>
      <button class="sheet-item" :disabled="!workspacePath" @click="emitAction('open-version')">
        <AppIcon name="history" :size="17" />
        <span class="sheet-item-label">版本历史</span>
        <span class="sheet-item-note">{{ workspacePath ? '对话前后对比' : '需先选择文件夹' }}</span>
      </button>
      <button class="sheet-item" @click="toggleTheme">
        <AppIcon :name="theme === 'dark' ? 'moon' : 'sun'" :size="17" />
        <span class="sheet-item-label">切换主题</span>
        <span class="sheet-item-note">{{ theme === 'dark' ? '当前深色' : '当前浅色' }}</span>
      </button>
      <button class="sheet-item" :disabled="!sessionId" @click="emitAction('export-session')">
        <AppIcon name="file-text" :size="17" />
        <span class="sheet-item-label">导出对话记录</span>
        <span class="sheet-item-note">{{ sessionId ? 'markdown' : '暂无可导出内容' }}</span>
      </button>
      <button class="sheet-item" :disabled="!sessionId" @click="emitAction('open-stats')">
        <AppIcon name="gauge" :size="17" />
        <span class="sheet-item-label">会话统计</span>
        <span class="sheet-item-note">{{ sessionId ? '' : '新会话暂无数据' }}</span>
      </button>
      <button v-if="sessionId" class="sheet-item danger" @click="emitAction('clear-messages')">
        <AppIcon name="trash" :size="17" />
        <span class="sheet-item-label">清空会话记录</span>
        <span class="sheet-item-note">保留会话与工作区</span>
      </button>
      <button class="sheet-item" @click="emitAction('open-deleted')">
        <AppIcon name="trash-restore" :size="17" />
        <span class="sheet-item-label">最近删除</span>
        <span class="sheet-item-note">恢复误删的会话</span>
      </button>
      <button class="sheet-item" @click="emitAction('open-settings')">
        <AppIcon name="settings" :size="17" />
        <span class="sheet-item-label">设置</span>
      </button>
    </BottomSheet>

    <!-- ===== 移动端「状态」抽屉：模型 / 预设 / 权限 / 推理等级 + 远程服务器 =====
         两层结构：先看各分组的当前值，点开某一组再选具体选项（避免所有长列表堆在一起）。
         「远程服务器」=== 桌面端那个 pill 的移动端等价入口：桌面端状态区在 ≤768px 不渲染，
         若不放进这里，手机上就完全没有「选择服务器」的入口。 -->
    <BottomSheet v-if="isMobile" v-model="statusOpen" title="状态与设置">
      <template v-if="pills">
        <template v-if="!openStateGroup">
          <p class="sheet-group-title">会话状态</p>
          <button
            v-for="key in menuKeys"
            :key="key"
            class="sheet-item"
            @click="openStateGroup = key"
          >
            <AppIcon :name="pills[key].icon" :size="17" />
            <span class="sheet-item-label">{{ menuLabels[key] }}</span>
            <span class="sheet-item-value">{{ pills[key].label }}</span>
            <AppIcon name="chevron-right" :size="14" class="sheet-item-arrow" />
          </button>

          <!-- 远程服务器：决定 ssh_* 命令作用在哪台机器上（仅会话内可选） -->
          <template v-if="sessionId">
            <p class="sheet-group-title">远程服务器</p>
            <button class="sheet-item" @click="openServerGroup">
              <AppIcon name="terminal" :size="17" />
              <span class="sheet-item-label">操作目标</span>
              <span class="sheet-item-value" :class="{ 'is-bound': !!sessionServerId }">
                {{ serverValue }}
              </span>
              <AppIcon name="chevron-right" :size="14" class="sheet-item-arrow" />
            </button>
          </template>
        </template>

        <!-- 服务器分组：解绑 + 可选服务器列表（与桌面下拉同一份数据、同一套绑定逻辑） -->
        <template v-else-if="openStateGroup === SERVER_GROUP">
          <button class="sheet-back" @click="openStateGroup = null">
            <AppIcon name="arrow-left" :size="15" />
            操作目标
          </button>
          <button v-if="sessionServerId" class="sheet-item" @click="chooseServerInSheet(null)">
            <AppIcon name="x" :size="16" />
            <span class="sheet-item-label">解绑（不使用远程服务器）</span>
          </button>
          <div v-if="!serverList.length" class="sheet-tip">
            还没有配置服务器，请到「设置 - 服务器」添加。
          </div>
          <button
            v-for="s in serverList"
            :key="s.id"
            class="sheet-item"
            :class="{ selected: sessionServerId === s.id }"
            :disabled="!s.enabled"
            @click="chooseServerInSheet(s.id)"
          >
            <span class="sheet-item-label">
              {{ s.name }}
              <em v-if="!s.enabled" class="server-off">已停用</em>
              <em v-else-if="!s.hostKeyVerified" class="server-warn">指纹待确认</em>
            </span>
            <AppIcon
              v-if="sessionServerId === s.id"
              name="check"
              :size="15"
              class="sheet-item-check"
            />
          </button>
          <p class="sheet-tip">
            AI 的远程命令只作用于这台服务器。
            <template v-if="sessionServerId">更换目标会立即生效，下一条命令即打到新机器。</template>
          </p>
        </template>

        <template v-else>
          <button class="sheet-back" @click="openStateGroup = null">
            <AppIcon name="arrow-left" :size="15" />
            {{ menuLabels[openStateGroup] }}
          </button>
          <button
            v-for="opt in pills[openStateGroup].options"
            :key="opt"
            class="sheet-item"
            :class="{ selected: pills[openStateGroup].label === opt }"
            @click="chooseInSheet(openStateGroup, opt)"
          >
            <span class="sheet-item-label">
              {{ opt }}
              <span v-if="openStateGroup === 'preset' && MODE_HINTS[opt]" class="sheet-item-hint">
                {{ MODE_HINTS[opt] }}
              </span>
            </span>
            <AppIcon
              v-if="pills[openStateGroup].label === opt"
              name="check"
              :size="15"
              class="sheet-item-check"
            />
          </button>
          <p v-if="openStateGroup === 'permission'" class="sheet-tip">
            权限将覆盖到当前会话；未设置时跟随全局配置。
            <strong>此项只影响本地工具</strong>，服务器命令的审批在「设置 - 服务器 -
            命令执行策略」里单独配置。
          </p>
          <p v-if="openStateGroup === 'preset'" class="sheet-tip">
            工作模式决定 AI 拿到哪些工具、怎么用：极简只留终端与文件读写（不联网、不连远程）， PTC
            会把多步操作写成脚本一次跑完。模式只做减法，不会突破上面的权限设置。
          </p>
        </template>
      </template>
      <div v-else class="sheet-loading">加载中…</div>
    </BottomSheet>
  </header>
</template>

<style scoped>
.chat-header {
  position: relative;
  padding: 12px 20px 10px;
  border-bottom: 1px solid var(--dsw-border);
  background: var(--dsw-bg-header);
  backdrop-filter: blur(10px);
  z-index: 20;
}

.header-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 10px;
}

.header-title-wrap {
  display: flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
}

/* 「临时会话」小标签：贴在标题右侧，不抢标题的省略号空间 */
.title-temp-tag {
  flex-shrink: 0;
  padding: 0 5px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-surface-2);
  font-size: 10px;
  line-height: 15px;
  font-weight: 400;
  color: var(--dsw-text-3);
}

.header-title {
  font-size: 15px;
  font-weight: 600;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  max-width: 420px;
}

/* 重命名就地编辑框：外观贴近标题文本，避免编辑时布局跳动 */
.header-title-input {
  width: 260px;
  max-width: 42vw;
  padding: 3px 8px;
  border: 1px solid var(--dsw-border-accent);
  border-radius: var(--dsw-radius-sm);
  background: var(--dsw-bg-surface);
  color: var(--dsw-text-1);
  font-size: 15px;
  font-weight: 600;
  outline: none;
}

/* 重命名入口：常显但低对比度，悬浮时才突出（触屏下也保持可见可点） */
.rename-btn {
  flex-shrink: 0;
  color: var(--dsw-text-3);
}

.rename-btn:hover {
  color: var(--dsw-accent-hover);
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

/* 禁用态（如未绑定工作区时的导出入口）：仅降透明度，按钮不位移 */
.header-actions .icon-btn:disabled {
  opacity: 0.35;
  cursor: default;
}

.header-pills {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.pill-group {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

/* 每个 pill 作为其下拉框的定位锚点 */
.pill-wrap {
  position: relative;
}

.header-hint {
  font-size: 12px;
  color: var(--dsw-text-3);
  white-space: nowrap;
  flex: 1;
  text-align: right;
}

.pill-menu {
  position: absolute;
  top: calc(100% + 6px);
  left: 0;
  z-index: 30;
  min-width: 190px;
  padding: 5px;
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  border-radius: var(--dsw-radius-md);
  box-shadow: var(--dsw-shadow-pop);
}
/* 远程服务器绑定 pill：绑定后高亮，提醒当前命令作用在哪台机器 */
.pill-server .pill.pill-bound {
  color: var(--dsw-accent, #4c8dff);
  border-color: var(--dsw-accent, #4c8dff);
}

.server-menu {
  min-width: 220px;
  max-height: 320px;
  overflow-y: auto;
}

.server-empty {
  padding: 8px 10px;
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--dsw-text-3, var(--dsw-text-2));
}

.server-off,
.server-warn {
  margin-left: 6px;
  font-style: normal;
  font-size: 11.5px;
}

.server-off {
  color: var(--dsw-text-3, var(--dsw-text-2));
}

.server-warn {
  color: #b8860b;
}

/* 移动端抽屉里已绑定服务器时的当前值高亮（与桌面 pill 的绑定态保持一致） */
.sheet-item-value.is-bound {
  color: var(--dsw-accent-hover);
  font-weight: 500;
}

/* 设置页：服务器指纹展示（等宽字体便于逐字核对） */
.fingerprint {
  font-family: var(--dsw-font-mono, monospace);
  font-size: 11.5px;
  word-break: break-all;
}

.pill-menu-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  width: 100%;
  padding: 7px 10px;
  border-radius: 6px;
  font-size: 13px;
  color: var(--dsw-text-2);
  text-align: left;
  transition:
    background 0.13s,
    color 0.13s;
}

.pill-menu-item:hover {
  background: var(--dsw-bg-hover);
  /* 带说明的项（预设）在菜单里可以更宽一些，否则一行说明会被挤断 */
  .pill-menu:has(.pill-menu-hint) {
    min-width: 260px;
  }

  /*
  移动端抽屉里的模式说明。
  全局 .sheet-item-label 是 white-space: nowrap + 省略号（为了一行放不下时截断），
  而模式说明需要换行显示完整——这里覆盖掉，并允许整块更高。
*/
  .sheet-item-label:has(.sheet-item-hint) {
    white-space: normal;
    overflow: visible;
  }

  .sheet-item-hint {
    display: block;
    margin-top: 2px;
    font-size: 11px;
    line-height: 1.4;
    color: var(--dsw-text-3);
    white-space: normal;
  }
}

/* 模式说明：主名与说明上下两行，说明用小字弱化，避免下拉变宽变吵 */
.pill-menu-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.pill-menu-hint {
  font-size: 11px;
  line-height: 1.4;
  color: var(--dsw-text-3);
}

/* 带说明的项（预设）在菜单里可以更宽一些，否则一行说明会被挤断 */
.pill-menu:has(.pill-menu-hint) {
  min-width: 260px;
}

.menu-enter-active,
.menu-leave-active {
  transition:
    opacity 0.12s,
    transform 0.12s;
}

.menu-enter-from,
.menu-leave-to {
  opacity: 0;
  transform: translateY(-4px);
}

/* ===== 移动端单行顶栏 ===== */
.header-bar {
  display: flex;
  align-items: center;
  gap: 8px;
}

/* 移动端顶栏图标按钮：直接放大本体到触控目标（而不是靠覆盖层扩命中区，
   那样在 gap 只有 8px 的按钮组里会互相重叠、点「状态」命中旁边的「更多」）。 */
.header-bar .icon-btn {
  width: 40px;
  height: 40px;
  flex-shrink: 0;
}

.header-bar-title {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
}

.header-bar-title .header-title {
  max-width: 100%;
  text-align: center;
}

/* 移动端就地编辑框占满标题区，避免窄屏下宽度不足 */
.header-bar-title .header-title-input {
  width: 100%;
  max-width: none;
  font-size: 16px; /* iOS 聚焦不放大 */
}

/* 抽屉内的分组小标题（如「会话状态」「远程服务器」），把不相关设置分开 */
.sheet-group-title {
  padding: 8px 12px 2px;
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: 0.02em;
  color: var(--dsw-text-3);
}

/* ===== 抽屉内的列表项外观统一放在 theme.css 的「底部抽屉内的通用列表样式」区，
   （.sheet-item / -label / -note / -value / -check / -arrow / .sheet-tip / .sheet-loading）
   这里只保留本组件特有的部分：状态抽屉的「返回分组」入口 ===== */
.sheet-back {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  padding: 8px 12px 10px;
  font-size: 13px;
  font-weight: 600;
  color: var(--dsw-accent-hover);
  text-align: left;
}

/* ===== 窄屏适配 ===== */
@media (max-width: 1024px) {
  .chat-header {
    padding: 10px 14px 8px;
  }
}

@media (max-width: 768px) {
  .chat-header {
    /* 安全区：刘海/状态栏不遮挡顶栏 */
    padding: 8px 10px;
    padding-top: calc(8px + env(safe-area-inset-top, 0px));
  }

  .header-bar-title .rename-btn {
    width: 28px;
    height: 28px;
  }
}
</style>
