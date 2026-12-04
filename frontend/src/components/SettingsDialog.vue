<script setup>
import { ref, computed, watch } from 'vue'
import AppIcon from './AppIcon.vue'
import GeneralPanel from './settings/GeneralPanel.vue'
import { api } from '../api/index.js'
import { showMessage } from '../utils/message.js'
import { confirmDialog } from '../utils/modal.js'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
})
/**
 * 配置变更通知。
 *
 * <p>{@code config-changed} 用于「设置页改了会影响顶栏胶囊的东西」——
 * 主要是模型提供商的增删/激活（顶栏的「模型」下拉读的是同一份数据）。
 * 不通知的话用户会看到「设置里切了模型，顶栏还显示旧的」，得刷新页面才同步。
 *
 * <p>为什么不用轮询：它只在设置页内发生，事件通知比定时拉取精确得多。
 */
const emit = defineEmits(['update:modelValue', 'config-changed'])

const tab = ref('model')

/**
 * 设置页的页签定义。
 *
 * <p>从模板内联数组提到这里，是为了让「弹窗标题」也能显示当前页名：
 * 手机上页签换行成两行后，标题里带上页名能让人一眼确认自己在哪一页，
 * 不必再去两行页签里找高亮项。
 */
const TABS = [
  { key: 'model', label: '模型', icon: 'sparkles' },
  { key: 'mcp', label: 'MCP', icon: 'box-package' },
  { key: 'skill', label: 'Skill', icon: 'book-open' },
  { key: 'server', label: '服务器', icon: 'terminal' },
  { key: 'memory', label: '记忆', icon: 'brain' },
  { key: 'vision', label: '图片识别', icon: 'image' },
  { key: 'storage', label: '对象存储', icon: 'archive' },
  { key: 'general', label: '通用', icon: 'settings' },
]

/** 当前页签的中文名（找不到时留空，不显示多余的面包屑）。 */
const currentTabLabel = computed(() => TABS.find((t) => t.key === tab.value)?.label || '')

// ---------- 模型提供商 ----------
const providers = ref([])
const presets = ref([])
const providerForm = ref(null) // null=未编辑; {} =新增; {row}=编辑
const providerSaving = ref(false)
const providerKeys = [
  'deepseek',
  'openai',
  'moonshot',
  'zhipu',
  'qwen',
  'siliconflow',
  'ollama',
  'custom',
]

// ---------- MCP ----------
const mcpServers = ref([])
const mcpForm = ref(null)
const mcpSaving = ref(false)

// ---------- Skill ----------
const skills = ref([])
const skillForm = ref(null)
const skillSaving = ref(false)
// ---------- 服务器（远程 SSH 操作目标） ----------
const servers = ref([])
const serverForm = ref(null) // null=未编辑; {} =新增; {row}=编辑
const serverSaving = ref(false)
// 首次连接需确认主机指纹：核对后落库，之后连接会在密钥交换阶段强校验
const pendingFingerprint = ref(null)
// 正在做连接测试（探测指纹）的服务器 id：用于按钮 loading 态
const testingServerId = ref(null)

// ---------- 服务器命令执行策略（与会话权限相互独立） ----------
//
// 为什么单独一项：会话权限管的是「本地工具能不能用」，而远程命令的风险面完全不同。
// 用户希望「只读命令别老问我」，却不希望本地改文件的一次「允许」顺带放开生产服务器。
// 默认「逐条确认」：放宽必须是用户在设置里的显式动作，而不是开箱即用的行为。
const remotePolicy = ref('')
const remotePolicySaving = ref(false)

/**
 * 三种策略的说明文案。
 *
 * <p>description 解释「会发生什么」，warning 只在可能放宽时出现——
 * 让用户在按下按钮前就看到代价，而不是事后从「怎么没人问我了」里体会。
 */
const REMOTE_POLICY_OPTIONS = [
  {
    value: '逐条确认',
    label: '逐条确认（推荐）',
    description: '每一条远程命令都要你点「允许 / 我来执行 / 拒绝」。',
    warning: '',
  },
  {
    value: '只读自动',
    label: '只读自动',
    description:
      '只看不改的命令（ls / cat / df / systemctl status…）直接执行，变更与高危仍逐条确认。',
    warning: '省掉大部分审批噪音，但 AI 读到的内容你不再逐条过目。',
  },
  {
    value: '统一允许',
    label: '统一允许',
    description: '除禁止规则命中的命令外一律直接执行，不再询问。',
    warning: '生产服务器上的变更将无人把关；建议只在测试机上使用。',
  },
]

/** 当前策略对应的说明（找不到时按最保守的「逐条确认」展示）。 */
const currentRemotePolicy = computed(
  () =>
    REMOTE_POLICY_OPTIONS.find((o) => o.value === remotePolicy.value) || REMOTE_POLICY_OPTIONS[0]
)

/** 读取命令执行策略（与 servers 一起在打开设置时拉取）。 */
async function loadRemotePolicy() {
  try {
    const cfg = await api.getConfig()
    remotePolicy.value = cfg.remotePolicy || '逐条确认'
  } catch (e) {
    // 读取失败不打断设置页：按最保守值展示，用户保存时后端还会再校验一次
    remotePolicy.value = '逐条确认'
    console.warn('load remote policy failed:', e)
  }
}

/**
 * 切换命令执行策略并立即保存。
 *
 * <p>不做「先选后点保存」：这一项只有三个取值，用户点下去就是他的决定；
 * 多一步保存反而让人不确定「到底生效了没」。失败时回滚选中项并提示原因。
 */
async function chooseRemotePolicy(value) {
  if (remotePolicySaving.value || value === remotePolicy.value) return
  const prev = remotePolicy.value
  remotePolicy.value = value
  remotePolicySaving.value = true
  try {
    await api.updateConfig({ remotePolicy: value })
    showMessage('命令执行策略已更新为「' + value + '」')
  } catch (e) {
    remotePolicy.value = prev
    showMessage(e.message, 'error')
  } finally {
    remotePolicySaving.value = false
  }
}

function emptyServerForm() {
  return {
    id: null,
    name: '',
    host: '',
    port: 22,
    username: '',
    authType: 'password',
    password: '',
    clearPassword: false,
    keyPath: '',
    remark: '',
    enabled: true,
    passwordConfigured: false,
    hostKeyFp: '',
  }
}

async function loadServers() {
  try {
    servers.value = await api.getServers()
  } catch (e) {
    showMessage(e.message, 'error')
  }
}

// ---------- GMSSH（独立部署的 Web 版 SSH 桌面） ----------
//
// 这里只做「发现 + 跳转」：地址来自后端（HARNESS_GMSSH_URL），为空说明没部署。
// 不在设置页做开关：它的启停属于部署侧的事（docker compose --profile gmssh），
// 前端放个假开关只会让人以为点了就会生效。
const gmsshUrl = ref('')

async function loadGmssh() {
  try {
    const cfg = await api.getConfig()
    gmsshUrl.value = cfg.gmsshUrl || ''
  } catch (e) {
    // 读不到就当没部署，隐藏入口即可；不打断设置页其它内容
    gmsshUrl.value = ''
    console.warn('load gmssh url failed:', e)
  }
}

/** 新标签页打开 GMSSH。 */
function openGmssh() {
  if (!gmsshUrl.value) return
  window.open(gmsshUrl.value, '_blank', 'noopener')
}

/**
 * 切换「清除已保存的密码」。
 *
 * <p>打开时清空输入框：开关的语义是「这次保存后不再有密码」，
 * 如果输入框里还留着刚敲的内容，界面说的和保存后实际发生的就不是一回事。
 * （输入框不置灰：开错了直接键入新密码即可，见 onServerPasswordInput）
 */
function toggleServerClearPassword() {
  const f = serverForm.value
  if (!f) return
  f.clearPassword = !f.clearPassword
  if (f.clearPassword) f.password = ''
}

/**
 * 密码框键入新值时自动取消「清除」。
 *
 * <p>用户打开清除后又改主意、直接填了新密码：此时按「改密码」走才符合直觉，
 * 否则提交上去既要求清空又带着新密码，语义自相矛盾。
 */
function onServerPasswordInput() {
  const f = serverForm.value
  if (f && f.clearPassword && f.password) {
    f.clearPassword = false
  }
}

function editServer(row) {
  serverForm.value = {
    ...emptyServerForm(),
    id: row.id,
    name: row.name,
    host: row.host,
    port: row.port,
    username: row.username,
    authType: row.authType,
    keyPath: row.keyPath || '',
    remark: row.remark || '',
    enabled: row.enabled,
    passwordConfigured: row.passwordConfigured,
    hostKeyFp: row.hostKeyFp || '',
  }
  pendingFingerprint.value = null
}

function cancelServer() {
  serverForm.value = null
  pendingFingerprint.value = null
}

async function saveServer() {
  const f = serverForm.value
  if (!f || serverSaving.value) return
  if (!f.name.trim() || !f.host.trim() || !f.username.trim()) {
    showMessage('请填写名称、主机地址与用户名', 'error')
    return
  }
  // 密码认证下「有没有可用密码」要分三种情况判断：
  //   新增 / 已有密码但没填新的 → 靠已保存的密码；两者都没有才是真的缺密码；
  //   显式清除 → 保存后库里的密码会被删掉，这次就不再有可用密码，必须当场拦住，
  //   否则保存看似成功、连接时才报「该服务器未保存密码」。
  if (f.authType === 'password') {
    const typed = (f.password || '').trim()
    if (f.clearPassword && !typed) {
      showMessage(
        '已开启「清除已保存的密码」：密码认证需要密码，请填写新密码或改用私钥认证',
        'error'
      )
      return
    }
    if (!typed && !(f.id && f.passwordConfigured)) {
      showMessage('密码认证需要填写密码', 'error')
      return
    }
  }
  if (f.authType === 'key' && !f.keyPath.trim()) {
    showMessage('私钥认证需要填写私钥文件路径', 'error')
    return
  }
  serverSaving.value = true
  try {
    const payload = {
      name: f.name.trim(),
      host: f.host.trim(),
      port: Number(f.port) || 22,
      username: f.username.trim(),
      authType: f.authType,
      keyPath: f.keyPath.trim(),
      remark: f.remark.trim(),
      enabled: f.enabled,
    }
    // 密码语义与模型提供商一致：留空=保持原值，填写=覆盖，clearPassword=显式清空。
    // 两者互斥地提交：带上新密码就不再带 clearPassword —— 一起发的话服务端会按「清空」处理，
    // 刚填的新密码被静默丢弃，接着报「密码认证需要填写密码」，指向一个明明已经填过的字段。
    if (f.password) payload.password = f.password
    else if (f.clearPassword) payload.clearPassword = true
    if (f.id) await api.updateServer(f.id, payload)
    else await api.createServer(payload)
    serverForm.value = null
    pendingFingerprint.value = null
    showMessage('已保存')
    await loadServers()
  } catch (e) {
    showMessage(e.message, 'error')
  } finally {
    serverSaving.value = false
  }
}

async function removeServer(row) {
  const ok = await confirmDialog({
    title: '删除服务器',
    message: `确定删除「${row.name}」吗？已保存的密码会一并移除。`,
    confirmText: '删除',
    danger: true,
  })
  if (!ok) return
  try {
    await api.deleteServer(row.id)
    showMessage('已删除')
    await loadServers()
  } catch (e) {
    showMessage(e.message, 'error')
  }
}

/**
 * 确认主机指纹（TOFU）。
 *
 * <p>这是防中间人的关键一步：确认后连接会在密钥交换阶段强校验该指纹，
 * 不匹配直接拒绝，密码不会发给对方。
 */
async function confirmFingerprint(row, fingerprint) {
  const fp = fingerprint || row.hostKeyFp
  if (!fp) {
    showMessage('未获取到指纹，请检查服务器地址与登录信息', 'error')
    return
  }
  try {
    await api.confirmServerHostKey(row.id, fp)
    pendingFingerprint.value = null
    showMessage('已确认主机指纹')
    await loadServers()
  } catch (e) {
    showMessage(e.message, 'error')
  }
}

/**
 * 连接测试 / 首次指纹探测。
 *
 * <p>成功后把观测到的指纹放进 {@code pendingFingerprint} 供用户与服务器上的
 * {@code ssh-keygen -lf /etc/ssh/ssh_host_*_key.pub} 输出逐字核对，
 * 核对一致再点「确认指纹」。这一步不能省：指纹是本项目防中间人的唯一信任根。
 */
async function testServer(row) {
  testingServerId.value = row.id
  try {
    const res = await api.testServer(row.id)
    if (res?.fingerprint) {
      pendingFingerprint.value = { id: row.id, name: row.name, fingerprint: res.fingerprint }
      showMessage('已获取主机指纹，请核对后确认')
    } else {
      showMessage('未获取到指纹，请检查主机地址与登录信息', 'error')
    }
    await loadServers()
  } catch (e) {
    showMessage(e.message, 'error')
  } finally {
    testingServerId.value = null
  }
}

// ---------- 对象存储 ----------
const storage = ref(null)
const storageSaving = ref(false)

// ---------- 图片识别（多模态：默认通义千问 VL） ----------
const vision = ref(null)
const visionPresets = ref([])
const visionSaving = ref(false)
// 测试识别：附件 key + 提示词 + 结果
// ---------- 全局记忆（跨会话的用户长期偏好） ----------
const memories = ref([])
const memoryStats = ref(null)
const memoryForm = ref(null) // null=未编辑; {} =新增; {row}=编辑
const memorySaving = ref(false)
const memoryCategories = [
  { key: 'preference', label: '偏好' },
  { key: 'habit', label: '习惯' },
  { key: 'env', label: '环境' },
  { key: 'tool', label: '工具链' },
]
const visionTest = ref({ key: '', prompt: '', busy: false, result: null, error: '' })

const show = computed({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v),
})

function close() {
  show.value = false
}

watch(
  () => props.modelValue,
  async (open) => {
    if (!open) return
    // 每次打开都重新拉取：同步会话头/其它入口对配置的修改，避免长期展示过期数据
    await Promise.all([
      loadProviders(),
      loadMcp(),
      loadSkills(),
      loadServers(),
      loadRemotePolicy(),
      loadStorage(),
      loadVision(),
      loadMemories(),
      loadGmssh(),
    ])
  }
)
async function loadProviders() {
  try {
    const [p, ps] = await Promise.all([api.getProviders(), api.getProviderPresets()])
    providers.value = p
    presets.value = ps
  } catch (e) {
    showMessage('加载模型配置失败: ' + e.message, 'error')
  }
}

async function loadMcp() {
  try {
    mcpServers.value = await api.getMcpServers()
  } catch (e) {
    showMessage('加载 MCP 配置失败: ' + e.message, 'error')
  }
}

async function loadSkills() {
  try {
    skills.value = await api.getSkills()
  } catch (e) {
    showMessage('加载技能配置失败: ' + e.message, 'error')
  }
}

async function loadStorage() {
  try {
    const s = await api.getObjectStorage()
    // 明文 Key 不回传：本地仅保留空串用于“留空不变”提示；清空标记每次重新加载时复位
    s.accessKey = ''
    s.secretKey = ''
    s.clearAccessKey = false
    s.clearSecretKey = false
    storage.value = s
  } catch (e) {
    showMessage('加载对象存储配置失败: ' + e.message, 'error')
  }
}
async function loadMemories() {
  try {
    const [list, stats] = await Promise.all([api.getMemories(), api.getMemoryStats()])
    memories.value = list
    memoryStats.value = stats
  } catch (e) {
    showMessage('加载记忆失败: ' + e.message, 'error')
  }
}

function emptyMemoryForm() {
  return { content: '', category: 'habit' }
}

function startAddMemory() {
  memoryForm.value = emptyMemoryForm()
}

function startEditMemory(row) {
  memoryForm.value = { id: row.id, content: row.content, category: row.category }
}

function cancelMemory() {
  memoryForm.value = null
}

async function saveMemory() {
  const form = memoryForm.value
  if (!form.content?.trim()) {
    showMessage('请填写记忆内容', 'error')
    return
  }
  memorySaving.value = true
  try {
    const payload = { content: form.content.trim(), category: form.category }
    if (form.id) await api.updateMemory(form.id, payload)
    else await api.createMemory(payload)
    showMessage(form.id ? '记忆已更新' : '记忆已添加')
    memoryForm.value = null
    await loadMemories()
  } catch (e) {
    showMessage(e.message, 'error')
  } finally {
    memorySaving.value = false
  }
}

async function toggleMemoryEnabled(row) {
  try {
    await api.updateMemory(row.id, { enabled: !row.enabled })
    await loadMemories()
  } catch (e) {
    showMessage(e.message, 'error')
  }
}

async function removeMemory(row) {
  const ok = await confirmDialog({
    title: '删除记忆',
    message: `删除记忆「${row.content}」？删除后模型不会再参考这条偏好。`,
    danger: true,
    confirmText: '删除',
  })
  if (!ok) return
  try {
    await api.deleteMemory(row.id)
    await loadMemories()
    showMessage('已删除')
  } catch (e) {
    showMessage(e.message, 'error')
  }
}

async function clearAllMemories() {
  const ok = await confirmDialog({
    title: '清空全部记忆',
    message: `将删除全部 ${memories.value.length} 条记忆，之后模型不再参考任何历史偏好。此操作不可恢复。`,
    danger: true,
    confirmText: '清空',
  })
  if (!ok) return
  try {
    const res = await api.clearMemories()
    await loadMemories()
    showMessage(`已清空 ${res?.deleted ?? 0} 条记忆`)
  } catch (e) {
    showMessage(e.message, 'error')
  }
}

/** 「来源会话」跳转：记忆是自动提炼的，用户需要能回到原始对话核查。 */
function memorySourceHint(row) {
  return row.sourceSessionId ? `来源会话 #${row.sourceSessionId}` : '手动添加'
}

async function loadVision() {
  try {
    const [v, ps] = await Promise.all([api.getVision(), api.getVisionPresets()])
    // 明文 Key 不回传：本地仅保留空串用于“留空不变”提示；清空标记每次重新加载时复位
    v.apiKey = ''
    v.clearApiKey = false
    vision.value = v
    visionPresets.value = ps
    syncVisionPresetKey()
    visionTest.value = {
      key: visionTest.value.key || '',
      prompt: visionTest.value.prompt || '',
      busy: false,
      result: null,
      error: '',
    }
  } catch (e) {
    showMessage('加载图片识别配置失败: ' + e.message, 'error')
  }
}

/** 当前预设下拉的选中项：按「名称」匹配（预设名唯一，便于用户辨认）。 */
const visionPresetKey = ref('')

/** 套用预设：预填名称/接口地址/模型名，并记录预设 key。 */
function applyVisionPreset(p) {
  const v = vision.value
  if (!v) return
  v.providerKey = p.key
  v.name = p.name
  v.baseUrl = p.baseUrl
  v.model = p.model
  visionPresetKey.value = p.name
  showMessage(`已套用「${p.name}」预设${p.note ? '（' + p.note + '）' : ''}`)
}

/**
 * 根据已保存配置反查当前预设（名称 + 接口地址一致即视为该预设），
 * 使下拉框展示与实际配置保持同步；用户手改过时不强改配置，仅把下拉置为「自定义」。
 */
function syncVisionPresetKey() {
  const v = vision.value
  if (!v) return
  const match = visionPresets.value.find((p) => p.name === v.name && p.baseUrl === v.baseUrl)
  visionPresetKey.value = match
    ? match.name
    : visionPresets.value.find((p) => p.key === 'custom')?.name || ''
}

/** 用户主动切换预设下拉时才套用，避免打开面板就把已保存配置覆盖掉。 */
function onVisionPresetChange() {
  const preset = visionPresets.value.find((p) => p.name === visionPresetKey.value)
  if (preset) applyVisionPreset(preset)
}

/** API Key 输入框键入新 Key 时，自动取消“清除已配置”勾选，避免语义冲突。 */
function onVisionKeyInput() {
  const v = vision.value
  if (v && v.clearApiKey && v.apiKey) v.clearApiKey = false
}

function onToggleClearVisionKey() {
  const v = vision.value
  if (v && v.clearApiKey) v.apiKey = ''
}

/** 当前生效的识别端点来源提示：Key 是否复用「设置-模型」中当前生效的提供商。 */
const visionKeyHint = computed(() => {
  const v = vision.value
  if (!v) return ''
  if (v.clearApiKey)
    return '保存后将清空已保存的 Key，届时会回退到「设置-模型」当前生效提供商的 Key'
  if (v.apiKeyConfigured) return '已单独配置该识别的 API Key（明文不回显，留空保持不变）'
  return '未单独配置 Key：将复用「设置-模型」中当前生效提供商的 API Key（也可在此单独填写）'
})

async function saveVision() {
  const v = vision.value
  if (!v) return
  if (v.enabled && (!v.baseUrl?.trim() || !v.model?.trim())) {
    showMessage('启用图片识别需要填写接口地址与模型名（如 qwen-vl-max）', 'error')
    return
  }
  visionSaving.value = true
  try {
    await api.saveVision({
      enabled: !!v.enabled,
      providerKey: v.providerKey || 'custom',
      name: v.name?.trim() || null,
      baseUrl: v.baseUrl?.trim() || null,
      // Key 语义：输入了新值则覆盖；勾选“清除已配置”则显式清空；否则保持原值
      apiKey: v.clearApiKey ? '' : v.apiKey || undefined,
      clearApiKey: v.clearApiKey || undefined,
      model: v.model?.trim() || null,
      maxImageMb: Number(v.maxImageMb) || undefined,
      maxImages: Number(v.maxImages) || undefined,
      timeoutSeconds: Number(v.timeoutSeconds) || undefined,
      allowRemote: !!v.allowRemote,
      extraPrompt: v.extraPrompt?.trim() || null,
    })
    await loadVision()
    showMessage('图片识别配置已保存')
  } catch (e) {
    showMessage(e.message, 'error')
  } finally {
    visionSaving.value = false
  }
}

/** 测试识别：用已保存的配置识别一个已上传附件（需先在输入框上传附件拿到 key）。 */
async function runVisionTest() {
  const t = visionTest.value
  if (!t.key?.trim()) {
    showMessage('请填写要识别的附件 key（上传附件接口返回的 key）', 'error')
    return
  }
  t.busy = true
  t.result = null
  t.error = ''
  try {
    t.result = await api.testVision(t.key.trim(), t.prompt?.trim() || undefined)
  } catch (e) {
    t.error = e.message || '识别失败'
  } finally {
    t.busy = false
  }
}

function emptyProviderForm() {
  return {
    providerKey: 'deepseek',
    name: '',
    baseUrl: '',
    apiKey: '',
    originalHasKey: false, // 编辑态：该提供商原本是否已保存 Key（决定是否提供“清除”入口）
    clearApiKey: false,
    model: '',
    contextWindow: '', // 上下文窗口（单位 k tokens）；留空=后端默认 1000k
    thinking: true,
    enabled: true,
  }
}

function startAddProvider() {
  providerForm.value = { ...emptyProviderForm() }
}

function startEditProvider(row) {
  providerForm.value = {
    id: row.id,
    providerKey: row.providerKey,
    name: row.name,
    baseUrl: row.baseUrl,
    apiKey: '',
    originalHasKey: !!row.apiKeyConfigured,
    clearApiKey: false,
    model: row.model,
    // 后端存的是 token 数，界面按 k tokens 展示（1000k 比 1000000 好读）
    contextWindow: row.contextWindow ? Math.round(row.contextWindow / 1000) : '',
    thinking: row.thinking,
    enabled: row.enabled,
  }
}

function cancelProvider() {
  providerForm.value = null
}

/** 切换预设：预填 name/baseUrl/model/thinking（用户已填内容不被覆盖）。 */
function onPresetChange() {
  const form = providerForm.value
  const preset = presets.value.find((p) => p.key === form.providerKey)
  if (!preset) return
  if (!form.name) form.name = preset.name
  if (!form.baseUrl) form.baseUrl = preset.baseUrl
  if (!form.model) form.model = preset.model
  form.thinking = !!preset.thinking
}

async function saveProvider() {
  const form = providerForm.value
  if (!form.name?.trim() || !form.baseUrl?.trim() || !form.model?.trim()) {
    showMessage('请填写名称、接口地址与默认模型', 'error')
    return
  }
  // 上下文窗口：界面按 k tokens 填，提交时换算成 token 数；留空表示用后端默认值。
  // 留空要显式传 0 而不是 undefined：undefined 会被后端的「缺省字段保持原值」语义吃掉，
  // 用户清空后旧值仍然生效。传 0 由后端 normalizeWindow 归一为 null 并真正落库为 NULL。
  let contextWindow
  const rawWindow = String(form.contextWindow ?? '').trim()
  if (rawWindow) {
    const k = Number(rawWindow)
    if (!Number.isFinite(k) || k <= 0) {
      showMessage('上下文窗口请填写大于 0 的数字（单位 k tokens，如 128 表示 128k）', 'error')
      return
    }
    contextWindow = Math.round(k * 1000)
  } else {
    contextWindow = 0
  }
  providerSaving.value = true
  try {
    if (form.id) {
      // apiKey 语义：输入了新 Key 则覆盖；勾选“清除已配置”则显式清空；否则保持原值
      await api.updateProvider(form.id, {
        name: form.name.trim(),
        baseUrl: form.baseUrl.trim(),
        model: form.model.trim(),
        apiKey: form.clearApiKey ? '' : form.apiKey || undefined,
        clearApiKey: form.clearApiKey || undefined,
        contextWindow,
        thinking: form.thinking,
        enabled: form.enabled,
      })
    } else {
      await api.createProvider({
        providerKey: form.providerKey,
        name: form.name.trim(),
        baseUrl: form.baseUrl.trim(),
        model: form.model.trim(),
        apiKey: form.apiKey || '',
        contextWindow,
        thinking: form.thinking,
        enabled: form.enabled,
      })
    }
    showMessage(form.id ? '模型提供商已更新' : '模型提供商已添加')
    providerForm.value = null
    await loadProviders()
    // 顶栏的「模型」下拉读同一份数据，保存后要让它同步
    emit('config-changed')
  } catch (e) {
    showMessage(e.message, 'error')
  } finally {
    providerSaving.value = false
  }
}

/** API Key 输入框开始键入新 Key 时，自动取消“清除已配置”勾选，避免两者语义冲突。 */
function onProviderKeyInput() {
  const form = providerForm.value
  if (form && form.clearApiKey && form.apiKey) {
    form.clearApiKey = false
  }
}

/** 勾选“清除已配置的 Key”时清空输入框，让界面与提交语义一致。 */
function onToggleClearProviderKey() {
  const form = providerForm.value
  if (form && form.clearApiKey) {
    form.apiKey = ''
  }
}

/** 对象存储 AK/SK 输入框键入新值时，自动取消对应“清除”标记。 */
function onStorageKeyInput() {
  const s = storage.value
  if (!s) return
  if (s.clearAccessKey && s.accessKey) s.clearAccessKey = false
  if (s.clearSecretKey && s.secretKey) s.clearSecretKey = false
}

/** 点击“清除已配置 AK/SK”：标记清空并清空输入框，保存时随 clearAccessKey/clearSecretKey 提交。 */
function onClearStorageKey(kind) {
  const s = storage.value
  if (!s) return
  if (kind === 'accessKey') {
    s.clearAccessKey = true
    s.accessKey = ''
  } else {
    s.clearSecretKey = true
    s.secretKey = ''
  }
}

async function activateProvider(row) {
  try {
    await api.activateProvider(row.id)
    await loadProviders()
    showMessage(`已切换为「${row.name}」`)
    // 当前生效提供商变了：顶栏「模型」胶囊必须同步，否则显示的还是旧的
    emit('config-changed')
  } catch (e) {
    showMessage(e.message, 'error')
  }
}

async function toggleProviderEnabled(row) {
  try {
    await api.updateProvider(row.id, { enabled: !row.enabled })
    await loadProviders()
    // 停用会影响顶栏下拉里能看到哪些选项（停用的不显示）
    emit('config-changed')
  } catch (e) {
    showMessage(e.message, 'error')
  }
}

async function removeProvider(row) {
  const ok = await confirmDialog({
    title: '删除模型提供商',
    message: `删除「${row.name}」？${row.active ? '（当前生效提供商，删除后将自动切换）' : ''}`,
    danger: true,
    confirmText: '删除',
  })
  if (!ok) return
  try {
    await api.deleteProvider(row.id)
    await loadProviders()
    showMessage('已删除')
    // 删除可能连带切换了活跃项，顶栏要重算
    emit('config-changed')
  } catch (e) {
    showMessage(e.message, 'error')
  }
}

function emptyMcpForm() {
  return {
    name: '',
    transport: 'stdio',
    command: '',
    args: '[]',
    env: '{}',
    url: '',
    headers: '{}',
    enabled: true,
  }
}

function startAddMcp() {
  mcpForm.value = emptyMcpForm()
}

function startEditMcp(row) {
  mcpForm.value = {
    id: row.id,
    name: row.name,
    transport: row.transport,
    command: row.command || '',
    args: row.args || '[]',
    // env/headers 服务端已脱敏：已配置时以空串占位，保存留空表示保持不变
    env: row.env || (row.envConfigured ? '' : '{}'),
    url: row.url || '',
    headers: row.headers || (row.headersConfigured ? '' : '{}'),
    enabled: !!row.enabled,
    _envKeep: !!row.envConfigured,
    _headersKeep: !!row.headersConfigured,
  }
}

function cancelMcp() {
  mcpForm.value = null
}

async function saveMcp() {
  const form = mcpForm.value
  if (!form.name?.trim() || !form.transport) {
    showMessage('请填写 MCP Server 名称与传输方式', 'error')
    return
  }
  if (form.transport === 'stdio' && !form.command?.trim()) {
    showMessage('stdio 类型需要填写启动命令（如 npx）', 'error')
    return
  }
  if (form.transport === 'http' && !form.url?.trim()) {
    showMessage('http 类型需要填写端点 URL', 'error')
    return
  }
  mcpSaving.value = true
  try {
    const payload = {
      name: form.name.trim(),
      transport: form.transport,
      command: form.command?.trim() || null,
      args: form.args || null,
      env: form.env || null,
      url: form.url?.trim() || null,
      headers: form.headers || null,
      enabled: form.enabled ? 1 : 0,
    }
    if (form.id) await api.updateMcpServer(form.id, payload)
    else await api.createMcpServer(payload)
    showMessage(form.id ? 'MCP Server 已更新（新会话生效）' : 'MCP Server 已添加（新会话生效）')
    mcpForm.value = null
    await loadMcp()
  } catch (e) {
    showMessage(e.message, 'error')
  } finally {
    mcpSaving.value = false
  }
}

async function toggleMcpEnabled(row) {
  try {
    await api.updateMcpServer(row.id, { enabled: row.enabled ? 0 : 1 })
    await loadMcp()
  } catch (e) {
    showMessage(e.message, 'error')
  }
}

async function removeMcp(row) {
  const ok = await confirmDialog({
    title: '删除 MCP Server',
    message: `删除「${row.name}」？`,
    danger: true,
    confirmText: '删除',
  })
  if (!ok) return
  try {
    await api.deleteMcpServer(row.id)
    await loadMcp()
    showMessage('已删除')
  } catch (e) {
    showMessage(e.message, 'error')
  }
}

function emptySkillForm() {
  return { name: '', description: '', instruction: '', enabled: false }
}

function startAddSkill() {
  skillForm.value = emptySkillForm()
}

function startEditSkill(row) {
  skillForm.value = {
    id: row.id,
    name: row.name,
    description: row.description || '',
    instruction: row.instruction || '',
    enabled: !!row.enabled,
  }
}

function cancelSkill() {
  skillForm.value = null
}

async function saveSkill() {
  const form = skillForm.value
  if (!form.name?.trim() || !form.instruction?.trim()) {
    showMessage('请填写技能名称与指令内容', 'error')
    return
  }
  skillSaving.value = true
  try {
    const payload = {
      name: form.name.trim(),
      description: form.description?.trim() || null,
      instruction: form.instruction,
      enabled: form.enabled ? 1 : 0,
    }
    if (form.id) await api.updateSkill(form.id, payload)
    else await api.createSkill(payload)
    showMessage(form.id ? '技能已更新' : '技能已添加')
    skillForm.value = null
    await loadSkills()
  } catch (e) {
    showMessage(e.message, 'error')
  } finally {
    skillSaving.value = false
  }
}

async function toggleSkillEnabled(row) {
  try {
    // enabled 走 Skill 实体直收（Integer），必须传 0/1：传 boolean 会被 Jackson 拒为 400
    await api.updateSkill(row.id, { enabled: row.enabled ? 0 : 1 })
    await loadSkills()
  } catch (e) {
    showMessage(e.message, 'error')
  }
}

async function removeSkill(row) {
  const ok = await confirmDialog({
    title: '删除技能',
    message: `删除技能「${row.name}」？`,
    danger: true,
    confirmText: '删除',
  })
  if (!ok) return
  try {
    await api.deleteSkill(row.id)
    await loadSkills()
    showMessage('已删除')
  } catch (e) {
    showMessage(e.message, 'error')
  }
}

// ---------- 对象存储 ----------
/** 常用对象存储的快捷预设（决定访问风格与示例 endpoint/region）。 */
const STORAGE_PRESETS = [
  {
    kind: 'minio',
    label: 'MinIO / 自建',
    pathStyle: true,
    endpoint: 'http://127.0.0.1:9000',
    region: '',
    note: '路径风格访问',
  },
  {
    kind: 'oss',
    label: '阿里云 OSS',
    pathStyle: false,
    endpoint: 'https://oss-cn-hangzhou.aliyuncs.com',
    region: 'cn-hangzhou',
    note: '虚拟主机风格访问（OSS 强制）',
  },
  {
    kind: 'cos',
    label: '腾讯云 COS',
    pathStyle: false,
    endpoint: 'https://cos.ap-beijing.myqcloud.com',
    region: 'ap-beijing',
    note: '虚拟主机风格访问',
  },
  {
    kind: 'aws',
    label: 'AWS S3',
    pathStyle: false,
    endpoint: 'https://s3.us-east-1.amazonaws.com',
    region: 'us-east-1',
    note: '虚拟主机风格访问',
  },
]

function applyStoragePreset(p) {
  const s = storage.value
  if (!s) return
  if (!s.endpoint?.trim()) s.endpoint = p.endpoint
  if (!s.region?.trim()) s.region = p.region
  s.pathStyle = p.pathStyle
  showMessage(`已套用 ${p.label} 预设（${p.note}）`)
}

async function saveStorage() {
  const s = storage.value
  if (!s) return
  if (!s.endpoint?.trim() || !s.bucket?.trim()) {
    showMessage('请至少填写 endpoint 与 bucket', 'error')
    return
  }
  storageSaving.value = true
  try {
    await api.saveObjectStorage({
      endpoint: s.endpoint.trim(),
      region: s.region?.trim() || null,
      // AK/SK 语义：填写了新值则覆盖；点了“清除”则显式清空；否则保持原值
      accessKey: s.clearAccessKey ? '' : s.accessKey || undefined,
      secretKey: s.clearSecretKey ? '' : s.secretKey || undefined,
      clearAccessKey: s.clearAccessKey || undefined,
      clearSecretKey: s.clearSecretKey || undefined,
      bucket: s.bucket.trim(),
      pathStyle: !!s.pathStyle,
      pathPrefix: s.pathPrefix?.trim() || 'attachments',
      publicBase: s.publicBase?.trim() || null,
      enabled: !!s.enabled,
    })
    await loadStorage()
    showMessage('对象存储配置已保存')
  } catch (e) {
    showMessage(e.message, 'error')
  } finally {
    storageSaving.value = false
  }
}

/** MCP stdio 参数展示：JSON 数组 → 命令式字符串。 */
function parseArgs(args) {
  if (!args) return ''
  try {
    const arr = JSON.parse(args)
    return Array.isArray(arr)
      ? arr.map((a) => (String(a).includes(' ') ? `"${a}"` : a)).join(' ')
      : ''
  } catch {
    return args
  }
}

const presetName = (key) => presets.value.find((p) => p.key === key)?.name || key

const storageHint = computed(() => {
  const s = storage.value
  if (!s) return ''
  if (s.publicBase?.trim()) {
    return `已配置公开访问前缀：附件发送给模型时会使用 ${s.publicBase}/… 形式的公网直链`
  }
  const direct =
    s.pathStyle === false && s.endpoint && s.bucket
      ? `${s.bucket}.` + s.endpoint.replace(/^https?:\/\//i, '')
      : ''
  return (
    (direct
      ? `未配置公开前缀，将自动使用公网直链 ${direct.replace(/\/$/, '')}/…（要求 Bucket 开启“公开读”）。`
      : '') +
    '图片预览与本机访问走后端代理不受影响；若需外部模型长期访问，请填写公开访问前缀或开启 Bucket 公开读。'
  )
})

// MCP env/headers 已配置但被服务端脱敏：编辑时留空表示保持不变
const envFieldPlaceholder = computed(() =>
  mcpForm.value?._envKeep
    ? '已配置（留空保持不变，修改请直接输入完整 JSON）'
    : '如 {"API_TOKEN":"xxx"}'
)
const headersFieldPlaceholder = computed(() =>
  mcpForm.value?._headersKeep
    ? '已配置（留空保持不变，修改请直接输入完整 JSON）'
    : '如 {"Authorization":"Bearer xxx"}'
)
</script>

<template>
  <Teleport to="body">
    <Transition name="modal">
      <div v-if="show" class="set-mask" @click.self="close">
        <div class="set-card">
          <div class="set-head">
            <h2 class="set-title">
              设置
              <span class="set-title-sub">{{ currentTabLabel }}</span>
            </h2>
            <button class="set-close" title="关闭" @click="close">
              <AppIcon name="x" :size="16" />
            </button>
          </div>

          <!-- 页签：移动端不横向滚动（那样会藏住右半边页签），改为可换行网格 -->
          <div class="set-tabs" role="tablist">
            <button
              v-for="t in TABS"
              :key="t.key"
              class="set-tab"
              :class="{ active: tab === t.key }"
              role="tab"
              :aria-selected="tab === t.key"
              @click="tab = t.key"
            >
              <AppIcon :name="t.icon" :size="14" class="set-tab-icon" />
              <span class="set-tab-text">{{ t.label }}</span>
            </button>
          </div>

          <div class="set-body">
            <!-- ================= 模型 ================= -->
            <div v-if="tab === 'model'" class="set-panel">
              <template v-if="providerForm">
                <div class="panel-head">
                  <h3>{{ providerForm.id ? '编辑提供商' : '添加提供商' }}</h3>
                  <button class="text-btn" @click="cancelProvider">返回列表</button>
                </div>
                <div class="form-grid">
                  <label class="field">
                    <span>预设 / 类型</span>
                    <select v-model="providerForm.providerKey" @change="onPresetChange">
                      <option v-for="key in providerKeys" :key="key" :value="key">
                        {{ presetName(key) }}
                      </option>
                    </select>
                  </label>
                  <label class="field">
                    <span>名称 <em>*</em></span>
                    <input v-model="providerForm.name" placeholder="如 DeepSeek" />
                  </label>
                  <label class="field span2">
                    <span>接口地址（baseUrl）<em>*</em></span>
                    <input v-model="providerForm.baseUrl" placeholder="https://api.deepseek.com" />
                  </label>
                  <div class="field span2">
                    <span class="field-label-row">
                      <span>API Key</span>
                      <label v-if="providerForm.originalHasKey" class="key-clear">
                        <input
                          v-model="providerForm.clearApiKey"
                          type="checkbox"
                          @change="onToggleClearProviderKey"
                        />
                        清除已配置的 Key
                      </label>
                    </span>
                    <input
                      v-model="providerForm.apiKey"
                      :placeholder="
                        providerForm.clearApiKey
                          ? '保存后将清空已保存的 Key'
                          : providerForm.originalHasKey
                            ? '留空保持不变'
                            : 'sk-…'
                      "
                      type="password"
                      @input="onProviderKeyInput"
                    />
                  </div>
                  <label class="field">
                    <span>默认模型 <em>*</em></span>
                    <input v-model="providerForm.model" placeholder="如 deepseek-chat" />
                  </label>
                  <label class="field">
                    <span>上下文窗口（k tokens）</span>
                    <input
                      v-model="providerForm.contextWindow"
                      placeholder="留空默认 1000；如 128"
                      inputmode="numeric"
                    />
                    <span class="field-hint">
                      决定上下文占用条的总量与实际模型窗口对齐；填错会让占用率虚高或虚低
                    </span>
                  </label>
                  <label class="field">
                    <span>启用</span>
                    <div class="switch-line">
                      <span
                        class="switch"
                        :class="{ on: providerForm.enabled }"
                        @click="providerForm.enabled = !providerForm.enabled"
                      ></span>
                    </div>
                  </label>
                  <label class="field">
                    <span>深度思考（thinking）</span>
                    <div class="switch-line">
                      <span
                        class="switch"
                        :class="{ on: providerForm.thinking }"
                        @click="providerForm.thinking = !providerForm.thinking"
                      ></span>
                    </div>
                  </label>
                </div>
                <div class="form-actions">
                  <button class="btn primary" :disabled="providerSaving" @click="saveProvider">
                    {{ providerSaving ? '保存中…' : '保存' }}
                  </button>
                  <button class="btn" @click="cancelProvider">取消</button>
                </div>
              </template>

              <template v-else>
                <div class="panel-head">
                  <h3>模型提供商（{{ providers.length }}）</h3>
                  <button class="btn primary sm" @click="startAddProvider">+ 添加</button>
                </div>
                <p class="panel-tip">
                  当前生效的提供商将作为对话实际使用的模型端点；首次使用自动内置
                  DeepSeek。权限为「禁止/只读」时对话仅使用内置只读工具。
                </p>
                <div v-if="!providers.length" class="empty-tip">
                  还没有配置任何提供商，点击右上角「+ 添加」开始。
                </div>
                <div
                  v-for="p in providers"
                  :key="p.id"
                  class="row-card"
                  :class="{ 'row-active': p.active }"
                >
                  <div class="row-main">
                    <div class="row-title">
                      <span class="name">{{ p.name }}</span>
                      <span v-if="p.active" class="tag tag-accent">当前生效</span>
                      <span v-else-if="!p.enabled" class="tag">已停用</span>
                      <!--
                        shared = 系统默认（数据库中 user_id 为 NULL），对所有用户可见。
                        必须标出来：否则用户会以为是自己建的，去改却发现改不动。
                      -->
                      <span
                        v-if="p.shared"
                        class="tag"
                        title="由系统提供，对所有用户可用，不能编辑"
                      >
                        系统默认
                      </span>
                      <span v-if="p.apiKeyConfigured" class="tag tag-ok">已配置 Key</span>
                      <span v-else class="tag">未配置 Key</span>
                    </div>
                    <div class="row-sub mono">{{ p.baseUrl }}</div>
                    <div class="row-sub mono">
                      模型: {{ p.model }}{{ p.thinking ? ' · 深度思考' : '' }}
                    </div>
                  </div>
                  <div class="row-actions">
                    <button
                      v-if="!p.active && p.enabled"
                      class="text-btn"
                      @click="activateProvider(p)"
                    >
                      设为当前
                    </button>
                    <!-- 共享行只能「设为当前」和「启用停用」，改内容会影响到所有用户 -->
                    <template v-if="!p.shared">
                      <button class="text-btn" @click="toggleProviderEnabled(p)">
                        {{ p.enabled ? '停用' : '启用' }}
                      </button>
                      <button class="text-btn" @click="startEditProvider(p)">编辑</button>
                      <button class="text-btn danger" @click="removeProvider(p)">删除</button>
                    </template>
                  </div>
                </div>
              </template>
            </div>

            <!-- ================= MCP ================= -->
            <div v-if="tab === 'mcp'" class="set-panel">
              <template v-if="mcpForm">
                <div class="panel-head">
                  <h3>{{ mcpForm.id ? '编辑 MCP Server' : '添加 MCP Server' }}</h3>
                  <button class="text-btn" @click="cancelMcp">返回列表</button>
                </div>
                <div class="form-grid">
                  <label class="field">
                    <span>名称 <em>*</em></span>
                    <input v-model="mcpForm.name" placeholder="如 filesystem" />
                  </label>
                  <label class="field">
                    <span>传输方式</span>
                    <select v-model="mcpForm.transport">
                      <option value="stdio">stdio（本地进程）</option>
                      <option value="http">http（Streamable HTTP）</option>
                    </select>
                  </label>
                  <template v-if="mcpForm.transport === 'stdio'">
                    <label class="field span2">
                      <span>启动命令 <em>*</em></span>
                      <input v-model="mcpForm.command" placeholder="如 npx" />
                    </label>
                    <label class="field span2">
                      <span>参数（JSON 数组）</span>
                      <textarea
                        v-model="mcpForm.args"
                        placeholder='如 ["-y","@modelcontextprotocol/server-filesystem","D:/workspace"]'
                        class="mono"
                      />
                    </label>
                    <label class="field span2">
                      <span>环境变量（JSON 对象，可选）</span>
                      <textarea
                        v-model="mcpForm.env"
                        :placeholder="envFieldPlaceholder"
                        class="mono"
                      />
                    </label>
                  </template>
                  <template v-else>
                    <label class="field span2">
                      <span>端点 URL <em>*</em></span>
                      <input v-model="mcpForm.url" placeholder="https://…/mcp" class="mono" />
                    </label>
                    <label class="field span2">
                      <span>请求头（JSON 对象，可选，如 Authorization）</span>
                      <textarea
                        v-model="mcpForm.headers"
                        :placeholder="headersFieldPlaceholder"
                        class="mono"
                      />
                    </label>
                  </template>
                  <label class="field">
                    <span>启用</span>
                    <div class="switch-line">
                      <span
                        class="switch"
                        :class="{ on: mcpForm.enabled }"
                        @click="mcpForm.enabled = !mcpForm.enabled"
                      ></span>
                    </div>
                  </label>
                </div>
                <div class="form-actions">
                  <button class="btn primary" :disabled="mcpSaving" @click="saveMcp">
                    {{ mcpSaving ? '保存中…' : '保存' }}
                  </button>
                  <button class="btn" @click="cancelMcp">取消</button>
                </div>
              </template>

              <template v-else>
                <div class="panel-head">
                  <h3>MCP Server（{{ mcpServers.length }}）</h3>
                  <button class="btn primary sm" @click="startAddMcp">+ 添加</button>
                </div>
                <p class="panel-tip">
                  配置并启用后，其工具会自动注入对话（需要「自动（Ask）/全部允许」权限）。示例：filesystem
                  服务可用
                  <code>npx -y @modelcontextprotocol/server-filesystem &lt;目录&gt;</code>。
                </p>
                <div v-if="!mcpServers.length" class="empty-tip">还没有配置 MCP Server。</div>
                <div v-for="s in mcpServers" :key="s.id" class="row-card">
                  <div class="row-main">
                    <div class="row-title">
                      <span class="name">{{ s.name }}</span>
                      <span class="tag">{{ s.transport }}</span>
                      <span v-if="!s.enabled" class="tag">已停用</span>
                      <span v-else class="tag tag-ok">已启用</span>
                    </div>
                    <div v-if="s.transport === 'stdio'" class="row-sub mono">
                      {{ s.command }} {{ parseArgs(s.args) }}
                    </div>
                    <div v-else class="row-sub mono">{{ s.url }}</div>
                  </div>
                  <div class="row-actions">
                    <button class="text-btn" @click="toggleMcpEnabled(s)">
                      {{ s.enabled ? '停用' : '启用' }}
                    </button>
                    <button class="text-btn" @click="startEditMcp(s)">编辑</button>
                    <button class="text-btn danger" @click="removeMcp(s)">删除</button>
                  </div>
                </div>
              </template>
            </div>

            <!-- ================= Skill ================= -->
            <div v-if="tab === 'skill'" class="set-panel">
              <template v-if="skillForm">
                <div class="panel-head">
                  <h3>{{ skillForm.id ? '编辑技能' : '添加技能' }}</h3>
                  <button class="text-btn" @click="cancelSkill">返回列表</button>
                </div>
                <div class="form-grid">
                  <label class="field span2">
                    <span>技能名称 <em>*</em></span>
                    <input v-model="skillForm.name" placeholder="如 代码评审专家" />
                  </label>
                  <label class="field span2">
                    <span>简介</span>
                    <input v-model="skillForm.description" placeholder="一句话说明该技能适用场景" />
                  </label>
                  <label class="field span2">
                    <span>指令内容（注入系统提示）<em>*</em></span>
                    <textarea
                      v-model="skillForm.instruction"
                      rows="12"
                      placeholder="描述启用该技能后模型应如何工作、遵循什么规范…"
                    ></textarea>
                  </label>
                  <label class="field">
                    <span>启用（注入所有对话）</span>
                    <div class="switch-line">
                      <span
                        class="switch"
                        :class="{ on: skillForm.enabled }"
                        @click="skillForm.enabled = !skillForm.enabled"
                      ></span>
                    </div>
                  </label>
                </div>
                <div class="form-actions">
                  <button class="btn primary" :disabled="skillSaving" @click="saveSkill">
                    {{ skillSaving ? '保存中…' : '保存' }}
                  </button>
                  <button class="btn" @click="cancelSkill">取消</button>
                </div>
              </template>

              <template v-else>
                <div class="panel-head">
                  <h3>技能（{{ skills.length }}）</h3>
                  <button class="btn primary sm" @click="startAddSkill">+ 添加</button>
                </div>
                <p class="panel-tip">
                  技能是自定义指令：启用后其「指令内容」会作为额外系统提示注入到每次对话，让模型按你的要求工作。
                </p>
                <div v-if="!skills.length" class="empty-tip">还没有配置技能。</div>
                <div v-for="s in skills" :key="s.id" class="row-card">
                  <div class="row-main">
                    <div class="row-title">
                      <span class="name">{{ s.name }}</span>
                      <span v-if="s.enabled" class="tag tag-ok">启用中</span>
                      <span v-else class="tag">未启用</span>
                    </div>
                    <div v-if="s.description" class="row-sub">{{ s.description }}</div>
                    <div class="row-sub instruction-preview">{{ s.instruction }}</div>
                  </div>
                  <div class="row-actions">
                    <button class="text-btn" @click="toggleSkillEnabled(s)">
                      {{ s.enabled ? '停用' : '启用' }}
                    </button>
                    <button class="text-btn" @click="startEditSkill(s)">编辑</button>
                    <button class="text-btn danger" @click="removeSkill(s)">删除</button>
                  </div>
                </div>
              </template>
            </div>
            <!-- ================= 服务器（远程 SSH 操作目标） ================= -->
            <div v-if="tab === 'server'" class="set-panel">
              <template v-if="serverForm">
                <div class="panel-head">
                  <h3>{{ serverForm.id ? '编辑服务器' : '添加服务器' }}</h3>
                  <button class="text-btn" @click="cancelServer">返回列表</button>
                </div>
                <div class="form-grid">
                  <label class="field">
                    <span>名称 <em>*</em></span>
                    <input
                      v-model="serverForm.name"
                      placeholder="如 prod-web（模型也只看到这个名字）"
                    />
                  </label>
                  <label class="field">
                    <span>主机地址 <em>*</em></span>
                    <input
                      v-model="serverForm.host"
                      placeholder="如 10.0.0.5 或 server.example.com"
                    />
                  </label>
                  <label class="field">
                    <span>端口</span>
                    <input v-model="serverForm.port" type="number" min="1" max="65535" />
                  </label>
                  <label class="field">
                    <span>用户名 <em>*</em></span>
                    <input v-model="serverForm.username" placeholder="如 deploy" />
                  </label>
                  <label class="field">
                    <span>认证方式</span>
                    <select v-model="serverForm.authType">
                      <option value="password">密码</option>
                      <option value="key">私钥文件</option>
                    </select>
                  </label>
                  <!-- 密码 + 「清除已保存的密码」同属一个字段：
                       拆成两个 span2 字段时，开关那格没有输入框撑着，标题占一行、开关占一行，
                       中间还夹着 grid 的 12px 间距，看上去像两块互不相干的控件。
                       这里让清除成为密码框的附属操作（与 API Key 的「清除已配置」同一形态）：
                       开关并入标题行右侧，解释文字挂在输入框下方，视觉上归为一组。 -->
                  <label v-if="serverForm.authType === 'key'" class="field span2">
                    <span>私钥路径 <em>*</em></span>
                    <input v-model="serverForm.keyPath" placeholder="如 C:\Users\me\.ssh\id_rsa" />
                  </label>
                  <div v-else class="field span2">
                    <span class="field-label-row">
                      <span>
                        密码
                        <template v-if="serverForm.id && serverForm.passwordConfigured">
                          （已保存，留空则保持不变）
                        </template>
                        <em v-else>*</em>
                      </span>
                      <label
                        v-if="serverForm.id && serverForm.passwordConfigured"
                        class="switch-inline"
                        @click.prevent="toggleServerClearPassword"
                      >
                        <span class="switch" :class="{ on: serverForm.clearPassword }"></span>
                        <span class="switch-text">清除已保存的密码</span>
                      </label>
                    </span>
                    <input
                      v-model="serverForm.password"
                      type="password"
                      autocomplete="new-password"
                      :placeholder="
                        serverForm.clearPassword
                          ? '保存后将清空已保存的密码'
                          : serverForm.id && serverForm.passwordConfigured
                            ? '留空表示不修改已保存的密码'
                            : '登录密码'
                      "
                      @input="onServerPasswordInput"
                    />
                    <p v-if="serverForm.clearPassword" class="field-note warn">
                      保存后将删除已保存的密码；如需继续用密码认证，请关闭此开关并填写新密码。
                    </p>
                    <p
                      v-else-if="serverForm.id && serverForm.passwordConfigured"
                      class="field-note"
                    >
                      关闭开关即保留现有密码；填写新密码则覆盖（填写后会自动取消清除）。
                    </p>
                  </div>
                  <label class="field span2">
                    <span>备注</span>
                    <input v-model="serverForm.remark" placeholder="用途说明，如 生产环境前端机" />
                  </label>
                  <label class="field">
                    <span>启用</span>
                    <div class="switch-line">
                      <span
                        class="switch"
                        :class="{ on: serverForm.enabled }"
                        @click="serverForm.enabled = !serverForm.enabled"
                      ></span>
                    </div>
                  </label>
                </div>
                <p class="panel-tip">
                  密码经 AES-256-GCM 加密后存入本地数据库，<strong>不会发送给模型</strong>；
                  模型只能调用内置工具在你的这台服务器上执行命令，且每条命令都需你人工确认。
                </p>
                <div class="form-actions">
                  <button class="btn primary" :disabled="serverSaving" @click="saveServer">
                    {{ serverSaving ? '保存中…' : '保存' }}
                  </button>
                  <button class="btn" @click="cancelServer">取消</button>
                </div>
              </template>

              <template v-else>
                <!-- GMSSH 入口：独立部署的 Web 版 SSH 桌面（终端 / 文件 / 监控 / AI 运维）。
                     地址来自后端 HARNESS_GMSSH_URL，为空表示没部署 —— 此时整块不渲染，
                     免得给出一个点了打不开的按钮。启停属于部署侧（compose --profile gmssh），
                     前端不放假开关。 -->
                <div v-if="gmsshUrl" class="policy-card gmssh-card">
                  <div class="policy-head">
                    <AppIcon name="server" :size="15" />
                    <div class="policy-head-text">
                      <h3>GMSSH 服务器桌面</h3>
                      <p class="policy-sub">
                        已在本次部署中启用。用它连服务器做终端、文件管理、资源监控等图形化操作，
                        与上面的「AI 远程命令」是两条独立通道：<strong
                          >AI 的命令仍受上面的策略审批</strong
                        >，你在 GMSSH 里的操作则完全由你自己掌握。
                      </p>
                    </div>
                  </div>
                  <div class="gmssh-actions">
                    <button class="btn primary sm" @click="openGmssh">
                      <AppIcon name="external-link" :size="14" />
                      打开 GMSSH
                    </button>
                    <code class="gmssh-url">{{ gmsshUrl }}</code>
                  </div>
                </div>

                <!-- 命令执行策略：与会话权限独立的全局开关，放在列表之前（先定规则再看机器） -->
                <div class="policy-card">
                  <div class="policy-head">
                    <AppIcon name="shield" :size="15" />
                    <div class="policy-head-text">
                      <h3>命令执行策略</h3>
                      <p class="policy-sub">
                        决定服务器命令是否需要你逐条确认。<strong>与会话权限相互独立</strong>：
                        调这里不会放开本地文件写入，反之亦然。
                      </p>
                    </div>
                  </div>

                  <div class="policy-options">
                    <button
                      v-for="opt in REMOTE_POLICY_OPTIONS"
                      :key="opt.value"
                      class="policy-option"
                      :class="{ active: remotePolicy === opt.value }"
                      :disabled="remotePolicySaving"
                      @click="chooseRemotePolicy(opt.value)"
                    >
                      <span class="policy-radio" :class="{ on: remotePolicy === opt.value }"></span>
                      <span class="policy-text">
                        <span class="policy-label">{{ opt.label }}</span>
                        <span class="policy-desc">{{ opt.description }}</span>
                        <span v-if="opt.warning" class="policy-warning">
                          <AppIcon name="zap" :size="11" />
                          {{ opt.warning }}
                        </span>
                      </span>
                    </button>
                  </div>

                  <p class="policy-foot">
                    无论选哪一种，<strong>命中禁止规则的命令永远不会被执行</strong> （如 rm -rf
                    /、mkfs、dd 写裸设备），主机指纹校验也照旧生效。 当前：<em>{{
                      currentRemotePolicy.label
                    }}</em>
                    <span v-if="remotePolicySaving">（保存中…）</span>
                  </p>
                </div>

                <div class="panel-head">
                  <h3>服务器（{{ servers.length }}）</h3>
                  <button class="btn primary sm" @click="serverForm = emptyServerForm()">
                    + 添加
                  </button>
                </div>
                <p class="panel-tip">
                  配置可被 AI 操作的远程服务器。连接时会强校验主机指纹防中间人；
                  首次连接需核对指纹后确认，之后才允许执行命令。
                </p>
                <div v-if="!servers.length" class="empty-tip">还没有配置服务器。</div>
                <div v-for="s in servers" :key="s.id" class="row-card">
                  <div class="row-main">
                    <div class="row-title">
                      <span class="name">{{ s.name }}</span>
                      <span v-if="s.enabled" class="tag tag-ok">启用中</span>
                      <span v-else class="tag">已停用</span>
                      <span v-if="s.hostKeyVerified" class="tag tag-ok">指纹已确认</span>
                      <span v-else class="tag tag-warn">指纹待确认</span>
                    </div>
                    <div class="row-sub">
                      {{ s.username }}@{{ s.host }}:{{ s.port }} ·
                      {{ s.authType === 'key' ? '私钥认证' : '密码认证' }}
                      <template v-if="s.passwordConfigured">· 密码已保存</template>
                    </div>
                    <div v-if="s.remark" class="row-sub">{{ s.remark }}</div>
                    <div v-if="s.hostKeyFp" class="row-sub fingerprint">
                      指纹：{{ s.hostKeyFp }}
                    </div>
                    <!-- 首次指纹待确认：先测试拿到指纹，再核对确认，之后才允许执行命令 -->
                    <div
                      v-if="pendingFingerprint && pendingFingerprint.id === s.id"
                      class="row-sub fingerprint fp-pending"
                    >
                      本次观测到：{{ pendingFingerprint.fingerprint }}
                    </div>
                  </div>
                  <div class="row-actions">
                    <button
                      class="text-btn"
                      :disabled="testingServerId === s.id"
                      @click="testServer(s)"
                    >
                      {{ testingServerId === s.id ? '测试中…' : '连接测试' }}
                    </button>
                    <button
                      v-if="!s.hostKeyVerified"
                      class="text-btn"
                      :disabled="!pendingFingerprint || pendingFingerprint.id !== s.id"
                      :title="
                        pendingFingerprint && pendingFingerprint.id === s.id
                          ? '与服务器上的 ssh-keygen -lf 输出核对一致后再确认'
                          : '请先点「连接测试」获取指纹'
                      "
                      @click="confirmFingerprint(s, pendingFingerprint?.fingerprint)"
                    >
                      确认指纹
                    </button>
                    <button class="text-btn" @click="editServer(s)">编辑</button>
                    <button class="text-btn danger" @click="removeServer(s)">删除</button>
                  </div>
                </div>
              </template>
            </div>
            <!-- ================= 记忆 ================= -->
            <div v-if="tab === 'memory'" class="set-panel">
              <template v-if="memoryForm">
                <div class="panel-head">
                  <h3>{{ memoryForm.id ? '编辑记忆' : '添加记忆' }}</h3>
                  <button class="text-btn" @click="cancelMemory">返回列表</button>
                </div>
                <div class="form-grid">
                  <label class="field span2">
                    <span>记忆内容 <em>*</em></span>
                    <textarea
                      v-model="memoryForm.content"
                      rows="3"
                      placeholder="一句可读的偏好，如「前端包管理偏好使用 pnpm 而不是 npm」"
                    ></textarea>
                  </label>
                  <label class="field">
                    <span>分类</span>
                    <select v-model="memoryForm.category">
                      <option v-for="c in memoryCategories" :key="c.key" :value="c.key">
                        {{ c.label }}
                      </option>
                    </select>
                  </label>
                </div>
                <div class="form-actions">
                  <button class="btn primary" :disabled="memorySaving" @click="saveMemory">
                    {{ memorySaving ? '保存中…' : '保存' }}
                  </button>
                  <button class="btn" @click="cancelMemory">取消</button>
                </div>
              </template>

              <template v-else>
                <div class="panel-head">
                  <h3>记忆（{{ memories.length }}）</h3>
                  <div class="row-actions">
                    <button
                      v-if="memories.length"
                      class="text-btn danger"
                      @click="clearAllMemories"
                    >
                      清空全部
                    </button>
                    <button class="btn primary sm" @click="startAddMemory">+ 添加</button>
                  </div>
                </div>
                <p class="panel-tip">
                  记忆是跨会话的长期用户偏好（如包管理器、代码风格、提交规范）。它会被作为
                  <em>背景信息</em
                  >注入每次对话，让模型更贴合你的习惯；与你的当前要求冲突时以当前要求为准。
                  内容由模型在对话中主动提议、<em>经你批准后</em>写入，也可在此手动增删改。
                </p>
                <p v-if="memoryStats" class="panel-tip tip-inline">
                  常驻注入占用：<em
                    >{{ memoryStats.injectedChars }} / {{ memoryStats.injectBudgetChars }}</em
                  >
                  字符 （启用 {{ memoryStats.enabled }} 条，上限接近时会优先保留确认次数最多的）。
                  单条最长 {{ memoryStats.maxContentChars }} 字——记忆宜少而准。
                </p>
                <div v-if="!memories.length" class="empty-tip">
                  还没有记录任何记忆。对话中模型发现稳定偏好时会请求记录，你批准后即出现在这里。
                </div>
                <div v-for="m in memories" :key="m.id" class="row-card">
                  <div class="row-main">
                    <div class="row-title">
                      <span class="tag tag-accent">{{ m.categoryLabel }}</span>
                      <span v-if="m.enabled" class="tag tag-ok">生效中</span>
                      <span v-else class="tag">已停用</span>
                      <span v-if="m.hits > 1" class="tag">确认 {{ m.hits }} 次</span>
                    </div>
                    <div class="row-sub memory-content">{{ m.content }}</div>
                    <div class="row-sub">
                      {{ memorySourceHint(m) }}
                      <template v-if="m.lastUsedAt"> · 最近使用 {{ m.lastUsedAt }}</template>
                    </div>
                  </div>
                  <div class="row-actions">
                    <button class="text-btn" @click="toggleMemoryEnabled(m)">
                      {{ m.enabled ? '停用' : '启用' }}
                    </button>
                    <button class="text-btn" @click="startEditMemory(m)">编辑</button>
                    <button class="text-btn danger" @click="removeMemory(m)">删除</button>
                  </div>
                </div>
              </template>
            </div>

            <!-- ================= 对象存储 ================= -->
            <!-- 通用：本机显示与隐私偏好。独立组件，状态完全自包含（见 settings/GeneralPanel.vue） -->
            <GeneralPanel v-if="tab === 'general'" />

            <div v-if="tab === 'storage'" class="set-panel">
              <template v-if="storage">
                <div class="panel-head">
                  <h3>对象存储（上传附件用，S3 兼容）</h3>
                </div>
                <p class="panel-tip">
                  附件「上传到 OSS 并把文件名与链接交给模型」。支持阿里云 OSS / MinIO / 腾讯 COS 等
                  S3 兼容服务；使用前请在对应平台开通并创建 Bucket。
                </p>
                <div class="preset-row">
                  <span class="preset-label">存储类型：</span>
                  <button
                    v-for="p in STORAGE_PRESETS"
                    :key="p.kind"
                    class="preset-btn"
                    :class="{ on: storage.pathStyle === p.pathStyle }"
                    @click="applyStoragePreset(p)"
                  >
                    {{ p.label }}
                  </button>
                </div>
                <p class="panel-tip tip-inline">
                  选择存储类型会自动设置「访问风格」：<em
                    >阿里云 OSS / 腾讯云 COS / AWS S3 强制虚拟主机风格</em
                  >（URL 为 bucket.域名，否则返回 “Please use virtual hosted style to
                  access.”）；MinIO / 自建使用路径风格。
                </p>
                <div class="form-grid">
                  <label class="field span2">
                    <span>Endpoint <em>*</em></span>
                    <input
                      v-model="storage.endpoint"
                      placeholder="如 https://oss-cn-hangzhou.aliyuncs.com"
                      class="mono"
                    />
                  </label>
                  <label class="field">
                    <span>Region（可空）</span>
                    <input
                      v-model="storage.region"
                      placeholder="OSS 填 cn-hangzhou，COS 填 ap-xxx，MinIO 可留空"
                    />
                  </label>
                  <label class="field">
                    <span>Bucket <em>*</em></span>
                    <input v-model="storage.bucket" placeholder="my-harness" class="mono" />
                  </label>
                  <label class="field">
                    <span>访问风格</span>
                    <div class="switch-line switch-inline">
                      <span
                        class="switch"
                        :class="{ on: storage.pathStyle }"
                        @click="storage.pathStyle = !storage.pathStyle"
                      ></span>
                      <span class="style-note">{{
                        storage.pathStyle
                          ? '路径风格（MinIO / 自建）'
                          : '虚拟主机风格（OSS / COS / AWS）'
                      }}</span>
                    </div>
                  </label>
                  <div class="field">
                    <span class="field-label-row">
                      <span>AccessKey</span>
                      <button
                        v-if="storage.accessKeyConfigured && !storage.clearAccessKey"
                        type="button"
                        class="text-btn"
                        @click="onClearStorageKey('accessKey')"
                      >
                        清除已配置
                      </button>
                      <em v-else-if="storage.clearAccessKey" class="key-clear-hint"
                        >保存后将清空</em
                      >
                    </span>
                    <input
                      v-model="storage.accessKey"
                      type="password"
                      :placeholder="
                        storage.clearAccessKey
                          ? '保存后将清空该 Key'
                          : storage.accessKeyConfigured
                            ? '已配置，留空保持不变'
                            : 'AK…'
                      "
                      @input="onStorageKeyInput"
                    />
                  </div>
                  <div class="field">
                    <span class="field-label-row">
                      <span>SecretKey</span>
                      <button
                        v-if="storage.secretKeyConfigured && !storage.clearSecretKey"
                        type="button"
                        class="text-btn"
                        @click="onClearStorageKey('secretKey')"
                      >
                        清除已配置
                      </button>
                      <em v-else-if="storage.clearSecretKey" class="key-clear-hint"
                        >保存后将清空</em
                      >
                    </span>
                    <input
                      v-model="storage.secretKey"
                      type="password"
                      :placeholder="
                        storage.clearSecretKey
                          ? '保存后将清空该 Key'
                          : storage.secretKeyConfigured
                            ? '已配置，留空保持不变'
                            : 'SK…'
                      "
                      @input="onStorageKeyInput"
                    />
                  </div>
                  <label class="field">
                    <span>对象 key 前缀</span>
                    <input v-model="storage.pathPrefix" placeholder="attachments" class="mono" />
                  </label>
                  <label class="field span2">
                    <span>公开访问前缀（可选）</span>
                    <input
                      v-model="storage.publicBase"
                      placeholder="如 https://cdn.example.com（Bucket 须公开读）"
                      class="mono"
                    />
                  </label>
                  <p class="field span2 tip-text">{{ storageHint }}</p>
                  <label class="field">
                    <span>启用附件上传</span>
                    <div class="switch-line">
                      <span
                        class="switch"
                        :class="{ on: storage.enabled }"
                        @click="storage.enabled = !storage.enabled"
                      ></span>
                    </div>
                  </label>
                </div>
                <div class="form-actions">
                  <button class="btn primary" :disabled="storageSaving" @click="saveStorage">
                    {{ storageSaving ? '保存中…' : '保存配置' }}
                  </button>
                </div>
              </template>
            </div>

            <!-- ================= 图片识别 ================= -->
            <div v-if="tab === 'vision'" class="set-panel">
              <template v-if="vision">
                <div class="panel-head">
                  <h3>图片识别（多模态模型）</h3>
                </div>
                <p class="panel-tip">
                  配置一个多模态模型（默认通义千问 VL）做「看图」：启用后 AI 会多出一个
                  <code>recognize_image</code>
                  工具，可直接识别工作区内的图片、已上传附件与内联图片，
                  把图中的文字与内容读出来。与「设置-模型」相互独立，因此可以继续用 DeepSeek
                  对话、用千问 VL 识图。
                </p>
                <div class="form-grid">
                  <label class="field span2">
                    <span>预设 / 类型</span>
                    <select v-model="visionPresetKey" @change="onVisionPresetChange">
                      <option v-for="p in visionPresets" :key="p.name" :value="p.name">
                        {{ p.name }}
                      </option>
                    </select>
                  </label>
                  <label class="field">
                    <span>名称</span>
                    <input v-model="vision.name" placeholder="如 通义千问 VL" />
                  </label>
                  <label class="field span2">
                    <span>接口地址（baseUrl）<em>*</em></span>
                    <input
                      v-model="vision.baseUrl"
                      placeholder="https://dashscope.aliyuncs.com/compatible-mode/v1"
                      class="mono"
                    />
                  </label>
                  <label class="field span2">
                    <span>模型名 <em>*</em></span>
                    <input v-model="vision.model" placeholder="如 qwen-vl-max" class="mono" />
                  </label>
                  <div class="field span2">
                    <span class="field-label-row">
                      <span>API Key</span>
                      <label v-if="vision.apiKeyConfigured" class="key-clear">
                        <input
                          v-model="vision.clearApiKey"
                          type="checkbox"
                          @change="onToggleClearVisionKey"
                        />
                        清除已配置的 Key
                      </label>
                    </span>
                    <input
                      v-model="vision.apiKey"
                      type="password"
                      :placeholder="
                        vision.clearApiKey
                          ? '保存后将清空已保存的 Key'
                          : vision.apiKeyConfigured
                            ? '留空保持不变'
                            : 'sk-…（留空则复用「设置-模型」的 Key）'
                      "
                      @input="onVisionKeyInput"
                    />
                    <p class="tip-text">{{ visionKeyHint }}</p>
                  </div>
                  <label class="field">
                    <span>单张图片上限（MB）</span>
                    <input v-model.number="vision.maxImageMb" type="number" min="1" max="50" />
                  </label>
                  <label class="field">
                    <span>单次图片数量上限</span>
                    <input v-model.number="vision.maxImages" type="number" min="1" max="20" />
                  </label>
                  <label class="field">
                    <span>识别超时（秒）</span>
                    <input
                      v-model.number="vision.timeoutSeconds"
                      type="number"
                      min="10"
                      max="600"
                    />
                  </label>
                  <label class="field">
                    <span>允许识别公网图片 URL</span>
                    <div class="switch-line">
                      <span
                        class="switch"
                        :class="{ on: vision.allowRemote }"
                        @click="vision.allowRemote = !vision.allowRemote"
                      ></span>
                    </div>
                  </label>
                  <label class="field span2">
                    <span>附加识别指令（可选，追加到每次识别提示词后）</span>
                    <textarea
                      v-model="vision.extraPrompt"
                      rows="3"
                      placeholder="如「所有输出使用简体中文，表格转成 markdown」"
                    ></textarea>
                  </label>
                  <label class="field">
                    <span>启用图片识别工具</span>
                    <div class="switch-line">
                      <span
                        class="switch"
                        :class="{ on: vision.enabled }"
                        @click="vision.enabled = !vision.enabled"
                      ></span>
                    </div>
                  </label>
                </div>

                <div class="form-actions">
                  <button class="btn primary" :disabled="visionSaving" @click="saveVision">
                    {{ visionSaving ? '保存中…' : '保存配置' }}
                  </button>
                  <button class="btn" :disabled="visionTest.busy" @click="loadVision">
                    重新加载
                  </button>
                </div>

                <!-- 测试识别：直接验证端点 / Key / 模型是否可用 -->
                <div class="panel-head vision-test-head">
                  <h3>测试识别</h3>
                </div>
                <p class="panel-tip">
                  填一个已上传附件的 <code>key</code>（上传附件接口返回的 key，形如
                  <code>attachments/202601/xxx.png</code
                  >），用当前保存的配置做一次真实调用，验证配置是否正确。
                </p>
                <div class="form-grid">
                  <label class="field span2">
                    <span>附件 key <em>*</em></span>
                    <input
                      v-model="visionTest.key"
                      placeholder="attachments/202601/xxxx.png"
                      class="mono"
                    />
                  </label>
                  <label class="field span2">
                    <span>提示词（可选，留空用默认提示词）</span>
                    <input v-model="visionTest.prompt" placeholder="如「提取图中所有文字」" />
                  </label>
                </div>
                <div class="form-actions">
                  <button class="btn primary" :disabled="visionTest.busy" @click="runVisionTest">
                    {{ visionTest.busy ? '识别中…' : '开始测试识别' }}
                  </button>
                </div>
                <p v-if="visionTest.error" class="vision-test-error">{{ visionTest.error }}</p>
                <div v-if="visionTest.result" class="vision-test-result">
                  <div class="vision-test-meta">
                    模型 {{ visionTest.result.model }} · {{ visionTest.result.imageCount }} 张 ·
                    {{ (visionTest.result.elapsedMs / 1000).toFixed(1) }}s
                  </div>
                  <pre class="vision-test-text">{{ visionTest.result.text }}</pre>
                </div>
              </template>
              <div v-else class="empty-tip">正在加载图片识别配置…</div>
            </div>
          </div>
        </div>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.set-mask {
  position: fixed;
  inset: 0;
  z-index: 100;
  background: rgba(0, 0, 0, 0.45);
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
}

.set-card {
  width: min(680px, 100%);
  max-height: 92vh;
  display: flex;
  flex-direction: column;
  background: var(--dsw-bg-surface);
  border: 1px solid var(--dsw-border-strong);
  border-radius: 16px;
  box-shadow: var(--dsw-shadow-pop);
  overflow: hidden;
}

.set-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 18px;
  border-bottom: 1px solid var(--dsw-border);
}

.set-title {
  display: flex;
  align-items: baseline;
  gap: 8px;
  min-width: 0;
  font-size: 15px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

/* 标题里的当前页名：窄屏下页签换行后，靠它确认「我在哪一页」 */
.set-title-sub {
  font-size: 12.5px;
  font-weight: 500;
  color: var(--dsw-text-3);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* 页名与标题之间用斜杠分隔，形成「设置 / 服务器」的层级感 */
.set-title-sub::before {
  content: '/';
  margin-right: 6px;
  color: var(--dsw-border-strong);
}

.set-close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border-radius: 7px;
  color: var(--dsw-text-3);
  transition: all 0.13s;
}
.set-close:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

/* 桌面端：一行下划线页签（带图标，便于扫视）；页签多时整体可横向滚动 */
.set-tabs {
  display: flex;
  gap: 2px;
  padding: 8px 18px 0;
  border-bottom: 1px solid var(--dsw-border);
  overflow-x: auto;
  scrollbar-width: none;
}

.set-tabs::-webkit-scrollbar {
  display: none;
}

.set-tab {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
  padding: 8px 12px 10px;
  font-size: 13.5px;
  color: var(--dsw-text-2);
  border-bottom: 2px solid transparent;
  white-space: nowrap;
  transition:
    color 0.13s,
    border-color 0.13s,
    background 0.13s;
}

.set-tab:hover {
  color: var(--dsw-text-1);
}

.set-tab .set-tab-icon {
  color: var(--dsw-text-3);
  transition: color 0.13s;
}

.set-tab:hover .set-tab-icon {
  color: var(--dsw-text-2);
}

.set-tab.active {
  color: var(--dsw-accent-hover);
  border-bottom-color: var(--dsw-accent-hover);
}

.set-tab.active .set-tab-icon {
  color: var(--dsw-accent-hover);
}

.set-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 14px 18px 18px;
}

.set-panel {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.panel-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.panel-head h3 {
  white-space: nowrap;
  font-size: 14px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.panel-tip {
  font-size: 12px;
  line-height: 1.7;
  color: var(--dsw-text-3);
  background: var(--dsw-bg-input);
  border: 1px dashed var(--dsw-border);
  border-radius: 8px;
  padding: 8px 10px;
}

.panel-tip code {
  font-family: var(--dsw-font-mono);
  color: var(--dsw-accent-hover);
  font-size: 11px;
  word-break: break-all;
}

.empty-tip {
  padding: 26px 0;
  text-align: center;
  font-size: 12.5px;
  color: var(--dsw-text-3);
}

.row-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 12px;
  border: 1px solid var(--dsw-border);
  border-radius: 10px;
  background: var(--dsw-bg-surface-2);
}
.row-card.row-active {
  border-color: var(--dsw-accent-hover);
  box-shadow: 0 0 0 2px var(--dsw-accent-softer);
}

.row-main {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.row-title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.row-title .name {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
}
.row-sub {
  font-size: 12px;
  color: var(--dsw-text-3);
}
.row-sub.mono {
  font-family: var(--dsw-font-mono);
  font-size: 11px;
  word-break: break-all;
}
.instruction-preview {
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
/* 记忆内容不截断：它是用户需要核查的正文，且单条已限 500 字 */
.memory-content {
  color: var(--dsw-text-1);
  line-height: 1.5;
  word-break: break-word;
}

.row-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}

.tag {
  font-size: 10.5px;
  padding: 2px 7px;
  border-radius: 999px;
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-2);
}
.tag-accent {
  background: var(--dsw-accent-softer);
  color: var(--dsw-accent-hover);
}
.tag-ok {
  background: rgba(40, 167, 69, 0.12);
  color: #2ea043;
}

.text-btn {
  font-size: 12px;
  color: var(--dsw-accent-hover);
  padding: 4px 8px;
  border-radius: 6px;
  transition: all 0.13s;
  white-space: nowrap;
}
.text-btn:hover {
  background: var(--dsw-bg-hover);
}
.text-btn.danger {
  color: var(--dsw-red);
}
.text-btn.danger:hover {
  background: var(--dsw-red-soft);
}

.btn {
  padding: 7px 16px;
  border-radius: 8px;
  font-size: 13px;
  border: 1px solid var(--dsw-border-strong);
  color: var(--dsw-text-2);
  background: var(--dsw-bg-surface-2);
  transition: all 0.13s;
}
.btn:hover {
  background: var(--dsw-bg-hover);
}
.btn.primary {
  background: var(--dsw-accent);
  border-color: transparent;
  color: #fff;
}
.btn.primary:hover {
  background: var(--dsw-accent-hover);
}
.btn.sm {
  padding: 5px 12px;
  font-size: 12.5px;
}
.btn:disabled {
  opacity: 0.6;
  cursor: default;
}

.form-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
  margin-top: 6px;
}
.field {
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 12.5px;
  color: var(--dsw-text-2);
}
.field.span2 {
  grid-column: span 2;
}
.field em {
  color: var(--dsw-red);
  font-style: normal;
}
/* 字段补充说明：解释该配置的影响，避免用户填了不知道会改变什么 */
.field-hint {
  font-size: 11.5px;
  line-height: 1.45;
  color: var(--dsw-text-3);
}
.field input,
.field select,
.field textarea {
  width: 100%;
  padding: 7px 10px;
  font-size: 13px;
  border-radius: 8px;
  border: 1px solid var(--dsw-border-strong);
  background: var(--dsw-bg-input);
  color: var(--dsw-text-1);
  outline: none;
  transition: border-color 0.13s;
  appearance: none;
}
.field input:focus,
.field select:focus,
.field textarea:focus {
  border-color: var(--dsw-border-accent);
}
.field textarea {
  resize: none;
  font-family: inherit;
  line-height: 1.6;
}
.field .mono,
input.mono,
textarea.mono {
  font-family: var(--dsw-font-mono);
  font-size: 12px;
}
textarea.mono {
  resize: none;
  height: 120px;
}

/* 字段标题行（右侧放“清除已配置”类小操作） */
.field-label-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  width: 100%;
}
.key-clear {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  color: var(--dsw-text-3);
  cursor: pointer;
  user-select: none;
  white-space: nowrap;
}
.key-clear input {
  margin: 0;
  width: auto;
  height: auto;
  padding: 0;
  border: none;
  border-radius: 0;
  background: none;
  box-shadow: none;
  appearance: auto;
  accent-color: var(--dsw-accent);
  flex-shrink: 0;
}
.field .key-clear .text-btn {
  font-size: 11.5px;
  padding: 0;
  border: none;
  background: none;
  color: var(--dsw-accent-hover);
  text-decoration: underline;
}
.field .key-clear-hint {
  font-size: 11.5px;
  color: var(--dsw-text-3);
  font-style: normal;
}

.tip-text {
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

/* 对象存储：存储类型快捷预设 */
.preset-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.preset-label {
  font-size: 12.5px;
  color: var(--dsw-text-2);
}
.preset-btn {
  padding: 4px 10px;
  border-radius: 999px;
  font-size: 12px;
  border: 1px solid var(--dsw-border-strong);
  background: var(--dsw-bg-surface-2);
  color: var(--dsw-text-2);
  transition: all 0.13s;
}
.preset-btn:hover {
  border-color: var(--dsw-border-accent);
  color: var(--dsw-text-1);
}
.preset-btn.on {
  background: var(--dsw-accent-softer);
  border-color: var(--dsw-accent-hover);
  color: var(--dsw-accent-hover);
}
.panel-tip.tip-inline em {
  color: var(--dsw-accent-hover);
  font-style: normal;
}
.switch-inline {
  display: flex;
  align-items: center;
  gap: 8px;
  padding-top: 4px;
}
.style-note {
  font-size: 11.5px;
  color: var(--dsw-text-3);
}

.form-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 12px;
}

.switch-line {
  padding-top: 4px;
}

/* 标题行右侧的开关：与标题同一基线居中对齐。
   早先把「清除密码」做成独立字段时，标题占一行、开关占下一行，
   开关还带着 .switch-line 的 4px 上内边距，于是看起来既不居中、又和下方说明黏在一起。
   这里归零内边距，靠 .field-label-row 的 align-items:center 让三者中线对齐。 */
.field-label-row .switch-inline {
  padding-top: 0;
  gap: 7px;
  align-items: center;
  font-weight: 400;
  color: var(--dsw-text-3);
  cursor: pointer;
  user-select: none;
  white-space: nowrap;
  transition: color 0.13s;
}
.field-label-row .switch-inline:hover {
  color: var(--dsw-text-2);
}
.field-label-row .switch-inline .switch {
  flex-shrink: 0;
}
.switch-text {
  font-size: 12px;
  line-height: 1;
}

/* 字段下方的补充说明：间距沿用 .field 的 gap，行高放宽到 1.5 避免多行挤成一坨 */
.field-note {
  margin: 0;
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--dsw-text-3);
}
.field-note.warn {
  color: var(--dsw-amber);
}

/* 标题行的最小高度：开关比 12.5px 的标题文字高，不撑一下会把标题挤成细条 */
.field > .field-label-row {
  min-height: 18px;
}
.switch {
  display: inline-block;
  width: 34px;
  height: 19px;
  border-radius: 999px;
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  position: relative;
  cursor: pointer;
  transition: all 0.16s;
}
.switch::after {
  content: '';
  position: absolute;
  top: 2px;
  left: 2px;
  width: 13px;
  height: 13px;
  border-radius: 50%;
  background: var(--dsw-text-3);
  transition: all 0.16s;
}
.switch.on {
  background: var(--dsw-accent);
  border-color: var(--dsw-accent);
}
.switch.on::after {
  left: 17px;
  background: #fff;
}

.modal-enter-active,
.modal-leave-active {
  transition:
    opacity 0.18s,
    transform 0.18s;
}
.modal-enter-from,
.modal-leave-to {
  opacity: 0;
}
.modal-enter-active .set-card,
.modal-leave-active .set-card {
  transition: transform 0.18s;
}
.modal-enter-from .set-card,
.modal-leave-to .set-card {
  transform: translateY(-10px) scale(0.98);
}

/* 图片识别：测试识别结果区 */
.vision-test-head {
  margin-top: 6px;
  padding-top: 10px;
  border-top: 1px solid var(--dsw-border);
}

.vision-test-error {
  padding: 8px 10px;
  border: 1px solid var(--dsw-red);
  border-radius: 8px;
  background: var(--dsw-red-soft);
  color: var(--dsw-red);
  font-size: 12.5px;
  line-height: 1.6;
  word-break: break-all;
}

.vision-test-result {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.vision-test-meta {
  font-size: 12px;
  color: var(--dsw-text-3);
  font-variant-numeric: tabular-nums;
}

.vision-test-text {
  margin: 0;
  max-height: 260px;
  overflow: auto;
  padding: 10px;
  border: 1px solid var(--dsw-border);
  border-radius: 8px;
  background: var(--dsw-bg-input);
  color: var(--dsw-text-1);
  font-family: var(--dsw-font-mono);
  font-size: 12px;
  line-height: 1.65;
  white-space: pre-wrap;
  word-break: break-word;
}
/* ============================================================
   命令执行策略卡片（设置-服务器）
   ------------------------------------------------------------
   三个选项需要「一眼看出差别 + 清楚放宽的代价」，因此用整块可点的单选卡片，
   而不是下拉框：下拉框会把 three-of-three 的对比关系藏起来，
   而这里最关键的信息恰恰是「另外两个选项更宽松/更严格」。
   ============================================================ */
.policy-card {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px;
  border: 1px solid var(--dsw-border);
  border-radius: 10px;
  background: var(--dsw-bg-surface-2);
}

.policy-head {
  display: flex;
  align-items: flex-start;
  gap: 8px;
}

.policy-head > svg {
  flex-shrink: 0;
  margin-top: 2px;
  color: var(--dsw-accent-hover);
}

.policy-head-text {
  min-width: 0;
}

.policy-head-text h3 {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.policy-sub {
  margin-top: 3px;
  font-size: 12px;
  line-height: 1.6;
  color: var(--dsw-text-3);
}

.policy-sub strong,
.policy-foot strong {
  color: var(--dsw-text-2);
  font-weight: 600;
}

/* GMSSH 卡片：与策略卡同一外观，只在底部多一行「打开 + 地址」 */
.gmssh-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

/* 让按钮里的图标与文字垂直居中对齐 */
.gmssh-actions .btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

/* 地址只是给人核对用的（比如确认跳的是 8081 而不是别的端口），可换行、可选中 */
.gmssh-url {
  font-family: var(--dsw-font-mono, ui-monospace, SFMono-Regular, Menlo, monospace);
  font-size: 11.5px;
  color: var(--dsw-text-3);
  word-break: break-all;
}

.policy-options {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.policy-option {
  display: flex;
  align-items: flex-start;
  gap: 9px;
  width: 100%;
  padding: 9px 10px;
  border: 1px solid var(--dsw-border);
  border-radius: 8px;
  background: var(--dsw-bg-input);
  text-align: left;
  transition:
    border-color 0.13s,
    background 0.13s;
}

.policy-option:hover:not(:disabled) {
  border-color: var(--dsw-border-accent);
}

.policy-option:disabled {
  opacity: 0.6;
  cursor: default;
}

.policy-option.active {
  border-color: var(--dsw-accent-hover);
  background: var(--dsw-accent-softer);
}

/* 单选圆点：比原生 radio 更容易在深色背景上看清选中态 */
.policy-radio {
  flex-shrink: 0;
  width: 15px;
  height: 15px;
  margin-top: 1px;
  border: 1.5px solid var(--dsw-border-strong);
  border-radius: 50%;
  position: relative;
  transition:
    border-color 0.13s,
    background 0.13s;
}

.policy-radio.on {
  border-color: var(--dsw-accent-hover);
}

.policy-radio.on::after {
  content: '';
  position: absolute;
  inset: 3px;
  border-radius: 50%;
  background: var(--dsw-accent-hover);
}

.policy-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.policy-label {
  font-size: 13px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.policy-desc {
  font-size: 12px;
  line-height: 1.55;
  color: var(--dsw-text-3);
}

/* 放宽的代价：用琥珀色而非红色——它是需要留意，不是错误 */
.policy-warning {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-top: 2px;
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--dsw-amber, #b8860b);
}

.policy-warning > svg {
  flex-shrink: 0;
}

.policy-foot {
  font-size: 11.5px;
  line-height: 1.6;
  color: var(--dsw-text-3);
}

.policy-foot em {
  font-style: normal;
  color: var(--dsw-accent-hover);
  font-weight: 600;
}

/* 服务器指纹待确认提示：等宽字体便于逐字核对，醒目但不刺眼 */
.fingerprint.fp-pending {
  color: #b8860b;
}
/* ============================================================
   移动端设置页：控件尺度统一
   ------------------------------------------------------------
   手机上最容易失控的是「每个控件各长一点」：输入框加内边距、按钮加
   min-height、行卡片按钮加边框……单看都合理，叠起来就成了
   「有的特别高、有的特别宽」的拼凑感。

   因此这里不逐条打补丁，而是先定一套尺度，再让所有控件对齐它：
     · 主控件（输入框 / 下拉框）  高度 40px
     · 文字按钮（行卡片操作）      高度 36px
     · 小按钮（+ 添加）            高度 32px
     · 纵向节奏（字段 / 表单间距） 8px
   16px 的字号是刻意保留的：iOS 聚焦时小于 16px 会自动放大页面。
   ============================================================ */
@media (max-width: 768px) {
  .set-mask {
    padding: 0;
    align-items: flex-end;
  }

  .set-card {
    width: 100%;
    /* 留出顶部空隙：让人仍能感知「下面还有对话」，键盘弹出时也不会顶满整屏 */
    max-height: 90dvh;
    border-radius: 16px 16px 0 0;
    border-bottom: none;
    padding-bottom: env(safe-area-inset-bottom, 0px);
  }

  .set-head {
    padding: 10px 14px;
    gap: 10px;
  }

  .set-title {
    font-size: 15px;
  }

  /* 关闭按钮：36px 已足够好点，再大只会把标题栏撑高 */
  .set-close {
    width: 36px;
    height: 36px;
    flex-shrink: 0;
  }

  /* 页签：4 列网格让 7 个页签一次看全（不做横向滚动，否则右半边页签会被藏掉）。
     高度收到 44px —— 这是舒适触控的下限，再高就只是白白吃掉内容区。 */
  .set-tabs {
    display: grid;
    grid-template-columns: repeat(4, minmax(0, 1fr));
    gap: 5px;
    padding: 8px 12px 10px;
    overflow: visible;
    border-bottom: 1px solid var(--dsw-border);
  }

  .set-tab {
    flex-direction: column;
    justify-content: center;
    gap: 2px;
    min-height: 44px;
    padding: 4px 3px;
    border-bottom: none;
    border: 1px solid var(--dsw-border);
    border-radius: var(--dsw-radius-sm);
    background: var(--dsw-bg-surface-2);
    font-size: 11.5px;
    white-space: normal;
    text-align: center;
    line-height: 1.2;
  }

  /* 触屏没有 hover：改为「按下即高亮」的即时反馈 */
  .set-tab:active {
    background: var(--dsw-bg-hover);
  }

  .set-tab.active {
    border-color: var(--dsw-accent-hover);
    background: var(--dsw-accent-softer);
    color: var(--dsw-accent-hover);
  }

  .set-tab .set-tab-icon {
    width: 14px;
    height: 14px;
  }

  .set-tab .set-tab-text {
    max-width: 100%;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .set-body {
    padding: 12px 14px 14px;
  }

  .set-panel {
    gap: 8px;
  }

  /* 两列表单压成一列：手机上双列会把 label 与输入框挤到不可读 */
  .form-grid {
    grid-template-columns: minmax(0, 1fr);
    gap: 8px;
    margin-top: 4px;
  }

  .field.span2 {
    grid-column: auto;
  }

  .field {
    gap: 5px;
  }

  /* 标题行右侧挂了开关（如「清除已保存的密码」）：
     窄屏上一行放不下标题 + 开关，禁止换行会把两者挤到重叠或溢出屏幕。
     允许折行、开关整体不收缩，标题照常完整显示。 */
  .field-label-row {
    flex-wrap: wrap;
    row-gap: 6px;
  }

  .field-label-row .switch-inline {
    flex-shrink: 0;
    white-space: normal;
  }

  /* 开关在标题行里：移动端加大了尺寸（38x22），标题行高度跟着放宽，避免被压扁 */
  .field > .field-label-row {
    min-height: 22px;
  }

  /* 开关文字与标题同为说明性文案，字号随行高一起放一点，避免小到看不清 */
  .switch-text {
    font-size: 12.5px;
  }

  /* 输入框 / 下拉框：固定 40px 高。
     字号必须保持 16px（iOS 聚焦小于 16px 会放大整页），
     所以靠「收紧内边距」把高度压回 40px，而不是缩字号。 */
  .field input,
  .field select {
    height: 40px;
    padding: 0 10px;
    font-size: 16px;
    border-radius: 8px;
  }

  /* 下拉框：全局把 appearance 置为 none，于是系统箭头也没了，
     看起来和普通文本框一样、根本不知道能点。这里补一个不依赖系统的箭头。 */
  .field select {
    padding-right: 30px;
    background-image: url("data:image/svg+xml;charset=utf-8,%3Csvg xmlns='http://www.w3.org/2000/svg' width='12' height='12' viewBox='0 0 24 24' fill='none' stroke='%238a919c' stroke-width='2.5' stroke-linecap='round' stroke-linejoin='round'%3E%3Cpath d='m6 9 6 6 6-6'/%3E%3C/svg%3E");
    background-repeat: no-repeat;
    background-position: right 10px center;
    background-size: 12px 12px;
  }

  /* 多行输入框：跟着 16px 字号走，但别用桌面那个 120px 固定高度（手机上太占屏） */
  .field textarea {
    padding: 8px 10px;
    font-size: 16px;
    line-height: 1.5;
    border-radius: 8px;
  }

  /* 等宽控件（JSON / URL / 路径）：高度收短，但字号必须回到 16px。
     · 低于 16px 会让 iOS 聚焦时放大整页（点一下输入框界面就跳）；
     · 选择器要和桌面规则 `.field .mono` 同特异度，否则 12px 会赢 ——
       这是「明明写了 16px 却不生效」的典型原因。 */
  .field .mono,
  .field input.mono,
  .field textarea.mono,
  input.mono,
  textarea.mono {
    font-size: 16px;
  }

  /* 等宽多行框（JSON / 路径）：桌面是 120px，手机上太高 ——
     内容通常只有 [] 或 {} 这类短值，120px 会留下一大片空白，
     把表单拉长到必须滚动才能看见底部按钮。收短到 64px（约 2 行半）。
     不用 :placeholder-shown 做「空时更矮」：MCP 的 args/env 默认值是
     [] / {}，属于有值状态，那个选择器根本不成立。 */
  textarea.mono {
    height: 64px;
    line-height: 1.5;
  }

  /* 行卡片：内容与操作分两行 */
  .row-card {
    flex-wrap: wrap;
    align-items: stretch;
    gap: 8px;
    padding: 10px 12px;
  }

  .row-main {
    width: 100%;
  }

  /* 行卡片里的操作按钮：横向排开、平分整行，放不下才换行。
     刻意不用「2 列网格 + 每个按钮加边框」——那会把 4 个短词撑成
     两行大白盒子，既高又空。 */
  .row-card .row-actions {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
    width: 100%;
  }

  .row-card .row-actions .text-btn {
    flex: 1 1 auto;
    min-width: 0;
    min-height: 36px;
    padding: 6px 10px;
    border: 1px solid var(--dsw-border);
    border-radius: var(--dsw-radius-sm);
    text-align: center;
  }

  .row-card .row-actions .text-btn:active {
    background: var(--dsw-bg-hover);
  }

  /* 标题行：标题占满左侧，按钮收紧不换行 */
  .panel-head {
    gap: 8px;
  }

  .panel-head h3 {
    flex: 1;
    min-width: 0;
    font-size: 13.5px;
    white-space: normal;
  }

  .panel-head .btn,
  .panel-head .text-btn {
    flex-shrink: 0;
  }

  /* 标题行里也会放一组操作（如记忆页的「清空全部 / + 添加」）：
     这里只需横排且不换行，不套用行卡片那套「平分整行」的规则 */
  .panel-head .row-actions {
    display: flex;
    align-items: center;
    gap: 6px;
    width: auto;
    flex-shrink: 0;
  }

  .panel-head .row-actions .text-btn {
    min-height: 32px;
    padding: 4px 8px;
    border: none;
    border-radius: var(--dsw-radius-sm);
  }

  .panel-head .btn.sm {
    height: 32px;
    padding: 0 12px;
  }

  /* 底部操作区：独占一行并加上分隔线。
     没有分隔线时，最后一个字段（如「启用」开关）和「保存/取消」会落在同一
     水平带上，左边一个孤立开关、右边两个按钮，看不出「字段到此结束」。
     · 宽度回到内容所需（原来 flex:1 会把两个两字按钮拉成各半屏宽的大色块）
     · 高度与输入框对齐（40px），整列控件才是同一套尺度 */
  .form-actions {
    justify-content: flex-end;
    gap: 8px;
    margin-top: 14px;
    padding-top: 12px;
    /* 用 border-strong 而不是 border：后者在深色下只有 0.07 透明度，
       几乎看不见，操作区就会显得「像表单的最后一行」而不是独立区域 */
    border-top: 1px solid var(--dsw-border-strong);
  }

  .form-actions .btn {
    flex: 0 0 auto;
    min-width: 88px;
    height: 40px;
    padding: 0 18px;
  }

  /* 策略选项：44px 是舒适触控的下限；原来 52px 三个叠起来过于臃肿 */
  .policy-card {
    padding: 10px;
    gap: 8px;
  }

  .policy-option {
    min-height: 44px;
    padding: 8px 10px;
  }

  .policy-option:active:not(:disabled) {
    background: var(--dsw-bg-hover);
  }

  .policy-label {
    font-size: 13px;
  }

  .policy-desc {
    font-size: 12px;
  }

  /* 开关：略微加大便于点按，但不必撑到 40px 宽 */
  .switch {
    width: 38px;
    height: 22px;
  }

  .switch::after {
    width: 16px;
    height: 16px;
  }

  .switch.on::after {
    left: 18px;
  }

  /* 说明文字：窄屏行宽有限，行高略收以降低整块高度 */
  .panel-tip {
    line-height: 1.6;
    padding: 8px 10px;
  }
}
</style>
