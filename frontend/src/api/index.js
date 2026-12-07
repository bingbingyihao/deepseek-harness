// API 客户端：封装 /api/v1 下的 REST 请求与 SSE 流式对话
// 接口定义见 docs/api.md

import { getToken } from '../utils/auth.js'

const BASE = '/api/v1'

/**
 * 把底层异常翻译成用户能看懂的话。
 *
 * <p>直接抛出 {@code e.message} 会让界面出现「Failed to fetch」「Unexpected token < in JSON」
 * 这类前端术语——用户既不知道发生了什么，也不知道该做什么。
 *
 * <p>映射原则：后端已经给了中文业务提示（如「会话不存在」）就原样保留；
 * 只有「根本没连上」「认证失效」「服务内部错误」这类技术性失败才统一改写。
 */
function friendlyMessage(status, serverMessage) {
  // 后端业务错误的 message 是中文且具体，直接用
  if (serverMessage && /[\u4e00-\u9fa5]/.test(serverMessage)) return serverMessage
  if (status === 0) return '连不上后端服务，请确认服务正在运行、地址和端口正确'
  if (status === 401) return '登录状态已失效，请重新登录'
  if (status === 403) return '没有访问权限：该操作需要更高权限'
  if (status === 404) return '要访问的资源不存在（可能已被删除）'
  if (status === 413) return '内容太大，超出了服务端允许的上限'
  if (status === 429) return '请求太频繁，请稍等一会儿再试'
  if (status >= 500) return '服务端出错了，请稍后重试；若持续出现请查看后端日志'
  if (serverMessage) return serverMessage
  return `请求失败（HTTP ${status}）`
}

/** 统一的 fetch 封装：网络层异常也转成带 status 的 Error，便于上层提示。 */
async function safeFetch(url, options) {
  try {
    return await fetch(url, options)
  } catch (e) {
    // fetch 只在网络层失败时 reject（断网、服务未启动、跨域被拒等）
    const err = new Error(friendlyMessage(0, null))
    err.code = 0
    err.status = 0
    err.cause = e
    throw err
  }
}

/**
 * 请求头里的登录令牌。
 *
 * <p>令牌放 localStorage 而不是 Cookie：本项目靠自定义头传令牌，
 * 浏览器不会自动附带，因此不存在 CSRF 面（见 utils/auth.js 的说明）。
 */
function authHeader() {
  const token = getToken()
  return token ? { 'X-Auth-Token': token } : {}
}

async function request(path, options = {}) {
  const res = await safeFetch(`${BASE}${path}`, {
    ...options,
    headers: { 'Content-Type': 'application/json', ...authHeader(), ...(options.headers || {}) },
  })
  // 空 body / 非 JSON 响应视为无数据，不抛出难懂的 JSON 解析错误
  const body = await res.json().catch(() => null)
  if (!res.ok || !body || body.code !== 0) {
    const err = new Error(friendlyMessage(res.status, body?.message))
    err.code = body?.code ?? res.status
    err.status = res.status
    throw err
  }
  return body.data
}

/** multipart 上传：浏览器自动设置 Content-Type（含 boundary），失败时抛出带 code 的错误。 */
async function uploadForm(path, formData) {
  // multipart 不能手写 Content-Type（浏览器要自己加 boundary），
  // 但登录令牌必须带上，否则上传接口会被 AuthFilter 拒成 401。
  const res = await safeFetch(`${BASE}${path}`, {
    method: 'POST',
    body: formData,
    headers: authHeader(),
  })
  const body = await res.json().catch(() => null)
  if (!res.ok || !body || body.code !== 0) {
    const err = new Error(friendlyMessage(res.status, body?.message))
    err.code = body?.code ?? res.status
    err.status = res.status
    throw err
  }
  return body.data
}
/**
 * 把下载令牌拼成查询参数。
 *
 * <p>只给「浏览器直发」的 URL 用（导出、下载、图片预览）：这类请求是顶层导航或
 * {@code <img src>}，无法附加 X-Auth-Token 请求头，只能把令牌放进 URL。
 * 令牌由 {@link api.createDownloadToken} 现取，几十秒后失效。
 */
function tokenQuery(token) {
  return token ? `?access_token=${encodeURIComponent(token)}` : ''
}

/**
 * 拼接带下载令牌的 URL：处理「已有查询参数」的情况（用 & 而不是 ?）。
 *
 * @param path 已带查询串的相对路径（可含 ?xxx）
 * @param token 下载令牌
 */
function withToken(path, token) {
  if (!token) return `${BASE}${path}`
  const sep = path.includes('?') ? '&' : '?'
  return `${BASE}${path}${sep}access_token=${encodeURIComponent(token)}`
}

export const api = {
  /**
   * 申请一个短时效「下载令牌」（默认 60 秒有效）。
   *
   * <p>用途：导出/下载/图片预览是浏览器直接发起的请求，加不上自定义请求头，
   * 只认 X-Auth-Token 就必然 401。前端先取这个令牌再拼进 URL。
   *
   * <p>为什么不直接用登录令牌拼 URL：URL 会进访问日志、浏览器历史、Referer，
   * 长效令牌出现在那里等于长期凭证泄露。短时效令牌被记录也会很快失效。
   */
  createDownloadToken: () => request('/auth/download-token', { method: 'POST' }),
  // 工作区（只读：会话内按文件夹自动生成，这里仅用于查看与目录浏览）
  getWorkspaces: () => request('/workspaces'),
  // 文件夹选择器：逐层列出目录
  browseWorkspaceDirs: (path) =>
    request(`/workspaces/browse${path ? `?path=${encodeURIComponent(path)}` : ''}`),

  // 会话
  getSessions: (workspaceId) =>
    request(`/sessions${workspaceId ? `?workspaceId=${encodeURIComponent(workspaceId)}` : ''}`),
  // 新建会话：path 为工作区文件夹绝对路径，后端按路径复用/自动创建工作区
  createSession: (path, title = '') =>
    request('/sessions', { method: 'POST', body: JSON.stringify({ title, path }) }),
  // 新建临时会话：后端在配置的父目录下按会话 uuid 建独立子目录（无需用户选文件夹）
  createTempSession: (title = '') =>
    request('/sessions/temp', { method: 'POST', body: JSON.stringify({ title }) }),
  getSession: (id) => request(`/sessions/${id}`),
  getSessionByUuid: (uuid) => request(`/sessions/by-uuid/${encodeURIComponent(uuid)}`),
  // 重命名会话
  renameSession: (id, title) =>
    request(`/sessions/${id}`, { method: 'PATCH', body: JSON.stringify({ title }) }),
  // 设置会话级权限覆盖（permission 为合法值；传空字符串表示清除覆盖、回退到全局配置）
  setSessionPermission: (id, permission) =>
    request(`/sessions/${id}/permission`, {
      method: 'PATCH',
      body: JSON.stringify({ permission }),
    }),
  // 清空会话全部消息（保留会话与工作区）
  clearMessages: (id) => request(`/sessions/${id}/messages`, { method: 'DELETE' }),
  // 为已存在但尚未绑定工作区的会话绑定文件夹
  bindSessionWorkspace: (id, path) =>
    request(`/sessions/${id}/workspace`, { method: 'POST', body: JSON.stringify({ path }) }),
  // 把这个会话转成我的 Agent（草稿态，只有自己能用）。
  // 名称留空时由服务端按「会话标题 → 我的 Agent」推导，不强制用户先想名字。
  // 要给别人用必须由管理员在后台发布：那是跨用户授权，不是作者能自己决定的事。
  // 转出 Agent：异步任务。立刻返回 { taskId }，用 agentCreateTask 轮询进度。
  //
  // 为什么改成异步：转出要跑两次模型调用，最坏接近两分钟；同步请求会被
  // Nginx 的 proxy_read_timeout（默认 60s）掐断，而服务端其实还在跑，
  // 用户重试就会造出第二个 Agent。
  createAgentFromSession: (sessionId, name) =>
    request(`/my-agents/from-session/${sessionId}`, {
      method: 'POST',
      body: JSON.stringify({ name: name || null }),
    }),
  /** 查询转出任务的进度（status: PENDING/RUNNING/DONE/FAILED）。 */
  agentCreateTask: (taskId) => request(`/my-agents/tasks/${taskId}`),
  // 临时会话转正：把临时目录产物复制到指定项目文件夹并改绑（原临时目录保持不动）
  promoteSession: (id, path) =>
    request(`/sessions/${id}/promote`, { method: 'POST', body: JSON.stringify({ path }) }),
  // 删除会话：软删除，移入「最近删除」（可恢复，消息不会被立刻销毁）
  // 删除会话：会**联动删除由它转出的 Agent**（返回体里带 removedAgents 名称列表）。
  deleteSession: (id) => request(`/sessions/${id}`, { method: 'DELETE' }),
  // 删除前的影响面：这个会话转出了哪些 Agent（用于确认框提示）
  sessionDeleteImpact: (id) => request(`/sessions/${id}/delete-impact`),
  // 「最近删除」列表：只含已软删除的会话
  getDeletedSessions: () => request('/sessions/deleted'),
  // 从最近删除恢复会话
  restoreSession: (id) => request(`/sessions/${id}/restore`, { method: 'POST' }),
  // 彻底删除（不可恢复）：只对已软删除的会话生效
  // 彻底删除：会**联动删除由该会话转出的 Agent**（返回体带 removedAgents）。
  // 软删除（deleteSession）刻意不联动：软删可恢复，而 Agent 删了回不来。
  purgeSession: (id) => request(`/sessions/${id}/purge`, { method: 'DELETE' }),
  // 回收站列表用：批量查这些会话各自转出了哪些 Agent（会话 id → 名称列表）
  deletedSessionsLinkedAgents: (ids) =>
    request(`/sessions/deleted/linked-agents?ids=${ids.join(',')}`),
  // 导出该会话的对话记录为 markdown：浏览器直链下载（走 GET，不经 fetch 包装）。
  // 必须带下载令牌——直链是浏览器顶层导航，加不上 X-Auth-Token 请求头。
  exportSessionUrl: (id, downloadToken = '') =>
    `${BASE}/sessions/${id}/export` + tokenQuery(downloadToken),
  // 绑定/解绑会话的远程服务器（serverId 传 null 表示解绑；服务器身份由用户指定，模型无法更改）
  bindSessionServer: (id, serverId) =>
    request(`/sessions/${id}/server`, { method: 'POST', body: JSON.stringify({ serverId }) }),

  // 消息
  getMessages: (id) => request(`/sessions/${id}/messages`),
  // 会话内全部提问的轻量锚点（右侧提问导航用）：独立于消息正文，覆盖全部提问
  getQuestionAnchors: (id) => request(`/sessions/${id}/messages/questions`),
  getCurrentStatus: (id) => request(`/sessions/${id}/messages/current`),
  // 中断当前正在执行的生成任务（用户点击「停止」）
  stopChat: (id) => request(`/sessions/${id}/messages/stop`, { method: 'POST' }),
  // Ask 权限：处理工具调用的人工审批
  // action 三态：allow=让 agent 执行 / manual=用户自己在终端执行 / deny=拒绝
  // manualOutput 为用户手动执行后粘贴回来的终端输出（可选）
  decideTool: (id, askId, action, { alwaysAllow = false, manualOutput = '' } = {}) =>
    request(`/sessions/${id}/messages/tool-decisions`, {
      method: 'POST',
      body: JSON.stringify({ askId, action, alwaysAllow, manualOutput }),
    }),
  // 生成过程中追加补充说明（不中断本轮，在下一个轮次边界注入模型上下文）
  // 返回 { applied, running }：applied=0 且 running=false 表示当前没有在跑的任务
  supplement: (id, content) =>
    request(`/sessions/${id}/messages/supplement`, {
      method: 'POST',
      body: JSON.stringify({ content }),
    }),
  // 「我来执行」后回填终端输出（信息获取类命令拿不到输出时 agent 无法继续分析）
  submitManualOutput: (id, askId, manualOutput) =>
    request(`/sessions/${id}/messages/manual-output`, {
      method: 'POST',
      body: JSON.stringify({ askId, manualOutput }),
    }),
  // 待用户手动执行的命令清单（提醒别忘了跑）
  getPendingManual: (id) => request(`/sessions/${id}/messages/pending-manual`),
  // 远程操作审计清单（命令/风险等级/执行者/退出码）
  getSshAudit: (id) => request(`/sessions/${id}/messages/ssh-audit`),
  // 远程操作总结（由代码从审计表确定性生成，非模型自述）
  getSshSummary: (id) => request(`/sessions/${id}/messages/ssh-summary`),

  // 「AI 解释命令」：让模型解释一条 Shell 命令（工具卡与远程审批卡使用）
  // refresh=true 跳过进程内缓存强制重新解释
  explainCommand: (id, command, refresh = false) =>
    request(`/sessions/${id}/messages/explain-command`, {
      method: 'POST',
      body: JSON.stringify({ command, refresh }),
    }),

  // 上下文
  getContext: (id) => request(`/sessions/${id}/context`),
  // 导入到新对话继续：把该会话的对话正文复制到新会话（原会话不变），返回新会话
  handoffSession: (id) => request(`/sessions/${id}/handoff`, { method: 'POST' }),
  // 手动压缩上下文：把已有对话汇总成摘要，作为后续对话的上下文起点（不限 80%，可随时触发）
  compressContext: (id) => request(`/sessions/${id}/context/compress`, { method: 'POST' }),
  // 我自己的 token 消耗（个人中心）。不带 userId 参数：身份只来自登录令牌，
  // 让前端传 userId 等于把「看谁的用量」交给客户端决定。
  myTokenUsage: (days = 14) => request(`/me/token-usage?days=${days}`),

  // 配置
  getConfig: () => request('/config'),
  updateConfig: (patch) => request('/config', { method: 'PATCH', body: JSON.stringify(patch) }),

  // 文件编辑器（root 为工作区根目录绝对路径，所有操作限定在 root 内）
  // 列出 dir（缺省为 root）下的直接子项
  getFileList: (root, dir = '') =>
    request(
      `/files/list?root=${encodeURIComponent(root)}${dir ? `&dir=${encodeURIComponent(dir)}` : ''}`
    ),
  // 读取文本文件内容
  readFile: (root, path) =>
    request(`/files/content?root=${encodeURIComponent(root)}&path=${encodeURIComponent(path)}`),
  // 图片预览地址：只读返回原始图片字节流（<img> 直接引用；不受 api.request 的 JSON 包装约束）。
  // <img src> 是浏览器直发请求，带不上 X-Auth-Token，因此需要下载令牌。
  filePreviewUrl: (root, path, downloadToken = '') =>
    withToken(
      `/files/preview?root=${encodeURIComponent(root)}&path=${encodeURIComponent(path)}`,
      downloadToken
    ),
  // 保存文本文件（UTF-8 覆盖写入）
  saveFile: (root, path, content) =>
    request('/files/content', { method: 'PUT', body: JSON.stringify({ root, path, content }) }),
  // 导出（下载）工作区目录为 ZIP：直接给出下载地址（<a> 引用时由浏览器接管下载与进度）。
  // 同样是浏览器直发请求，必须带下载令牌。
  exportWorkspaceUrl: (root, { dir = '', excludeNoise = true, downloadToken = '' } = {}) =>
    withToken(
      `/files/export?root=${encodeURIComponent(root)}` +
        `${dir ? `&dir=${encodeURIComponent(dir)}` : ''}&excludeNoise=${excludeNoise ? 'true' : 'false'}`,
      downloadToken
    ),

  // ---- 对话版本管理（只读）：每轮对话结束后由后端自动打的本地 git 快照 ----
  // 状态：是否启用 / git 是否已安装 / 该工作区快照数量与最近一次
  getVersionStatus: (workspacePath) =>
    request(`/version/status?workspacePath=${encodeURIComponent(workspacePath)}`),
  // 快照列表（新的在前）
  getVersionCommits: (workspacePath, limit = 0) =>
    request(
      `/version/commits?workspacePath=${encodeURIComponent(workspacePath)}&limit=${encodeURIComponent(limit)}`
    ),
  // 单个快照的变更文件清单
  // base 可选：缺省=该快照的父提交；传另一条快照哈希=与任意历史版本对比；传 'worktree'=与当前工作区对比
  getVersionCommit: (workspacePath, hash, base = '') =>
    request(
      `/version/commit?workspacePath=${encodeURIComponent(workspacePath)}` +
        `&hash=${encodeURIComponent(hash)}` +
        (base ? `&base=${encodeURIComponent(base)}` : '')
    ),
  // 某个快照里单文件的「前后全文内容」（前端用 diff 组件展示整体变化）
  // base 可选：缺省=该快照的父提交；传另一条快照哈希=与任意历史版本对比；传 'worktree'=与当前工作区对比
  getVersionFileDiff: (workspacePath, hash, path, base = '') =>
    request(
      `/version/file-diff?workspacePath=${encodeURIComponent(workspacePath)}` +
        `&hash=${encodeURIComponent(hash)}&path=${encodeURIComponent(path)}` +
        (base ? `&base=${encodeURIComponent(base)}` : '')
    ),
  // 回收版本仓库空间（reflog expire + gc）：排除规则只对新文件生效，
  // 历史遗留的依赖/构建产物只能靠它回收。返回 { beforeBytes, afterBytes, freedBytes, commitCount }
  gcVersion: (workspacePath) =>
    request(`/version/gc?workspacePath=${encodeURIComponent(workspacePath)}`, { method: 'POST' }),
  // 某个会话产生过的对话快照（已排除基线）：每条带 fileCount / messageId，
  // 聊天区域据此在每轮回复下显示「本轮改动 N 个文件」，无需逐条再查文件清单
  getSessionCommits: (workspacePath, sessionId, limit = 0) =>
    request(
      `/version/session-commits?workspacePath=${encodeURIComponent(workspacePath)}` +
        `&sessionId=${encodeURIComponent(sessionId)}&limit=${encodeURIComponent(limit)}`
    ),

  // ---- 团队协作（群聊）----
  // 角色模板：仅作「这个组大概会有谁」的参考，真实成员由组长按任务点名
  getTeamRoles: () => request('/teams/roles'),
  // 群列表
  getTeams: () => request('/teams'),
  // 新建群：后端只建一个共享工作目录 + 组长，帮手等组长看清任务后再点人
  createTeam: (title = '', goal = '') =>
    request('/teams', { method: 'POST', body: JSON.stringify({ title, goal }) }),
  getTeam: (id) => request(`/teams/${id}`),
  getTeamByUuid: (uuid) => request(`/teams/by-uuid/${encodeURIComponent(uuid)}`),
  renameTeam: (id, title) =>
    request(`/teams/${id}`, { method: 'PATCH', body: JSON.stringify({ title }) }),
  deleteTeam: (id) => request(`/teams/${id}`, { method: 'DELETE' }),
  // 最近删除的群：群作为「一条记录」进回收站，而不是把它下面十几个角色会话逐条列出
  getDeletedTeams: () => request('/teams/deleted'),
  // 恢复群（连同成员、消息、任务、产物一起回来）
  restoreTeam: (id) => request(`/teams/${id}/restore`, { method: 'POST' }),
  // 彻底删除群（不可恢复）
  purgeTeam: (id) => request(`/teams/${id}/purge`, { method: 'DELETE' }),
  // 群消息（limit 缺省取全量；长群可分页取最近 N 条）
  // 群消息（limit 缺省取全量；长群可分页取最近 N 条）
  getTeamMessages: (id, limit = 0) =>
    request(`/teams/${id}/messages${limit ? `?limit=${encodeURIComponent(limit)}` : ''}`),
  // 当前计划（计划卡局部刷新用；群详情里也带一份）
  getTeamPlan: (id) => request(`/teams/${id}/plan`),
  // 在群里发言：触发组长调度（异步执行，过程通过 events 长连接推送）
  sendTeamMessage: (id, content) =>
    request(`/teams/${id}/messages`, { method: 'POST', body: JSON.stringify({ content }) }),
  // 任务与产物
  getTeamTasks: (id) => request(`/teams/${id}/tasks`),
  getTeamArtifacts: (id) => request(`/teams/${id}/artifacts`),
  // 是否有调度在跑（刷新页面后判断要不要接续显示「进行中」）
  getTeamStatus: (id) => request(`/teams/${id}/status`),
  stopTeam: (id) => request(`/teams/${id}/stop`, { method: 'POST' }),
  // 调整成员：模型 / 是否启用（权限已统一为「全部允许」，不再提供开关）
  updateTeamMember: (id, roleKey, patch) =>
    request(`/teams/${id}/members/${encodeURIComponent(roleKey)}`, {
      method: 'PATCH',
      body: JSON.stringify(patch),
    }),
  // 移除某个帮手（组长点名加错人、或用户不想让他参与）
  removeTeamMember: (id, roleKey) =>
    request(`/teams/${id}/members/${encodeURIComponent(roleKey)}`, { method: 'DELETE' }),
  // 全群共享的工作目录（前端「看看他们的工作目录」入口）
  getTeamFiles: (id) => request(`/teams/${id}/files`),
  archiveTeam: (id) => request(`/teams/${id}/archive`, { method: 'POST' }),
  // 项目群导出与产物下载：同为浏览器直链，需要下载令牌
  exportTeamUrl: (id, downloadToken = '') => withToken(`/teams/${id}/export`, downloadToken),
  // 单个群产物的下载地址（浏览器直链下载，走 GET 而不是 fetch）
  artifactDownloadUrl: (id, artifactId, downloadToken = '') =>
    withToken(`/teams/${id}/artifacts/${artifactId}/download`, downloadToken),

  // ---- 设置-模型提供商 ----
  getProviders: () => request('/settings/providers'),
  getProviderPresets: () => request('/settings/providers/presets'),
  createProvider: (data) =>
    request('/settings/providers', { method: 'POST', body: JSON.stringify(data) }),
  updateProvider: (id, data) =>
    request(`/settings/providers/${id}`, { method: 'PATCH', body: JSON.stringify(data) }),
  deleteProvider: (id) => request(`/settings/providers/${id}`, { method: 'DELETE' }),
  activateProvider: (id) => request(`/settings/providers/${id}/activate`, { method: 'POST' }),

  // ---- 设置-MCP Server ----
  getMcpServers: () => request('/settings/mcp-servers'),
  createMcpServer: (data) =>
    request('/settings/mcp-servers', { method: 'POST', body: JSON.stringify(data) }),
  updateMcpServer: (id, data) =>
    request(`/settings/mcp-servers/${id}`, { method: 'PATCH', body: JSON.stringify(data) }),
  deleteMcpServer: (id) => request(`/settings/mcp-servers/${id}`, { method: 'DELETE' }),

  // ---- 设置-Skill ----
  getSkills: () => request('/settings/skills'),
  createSkill: (data) =>
    request('/settings/skills', { method: 'POST', body: JSON.stringify(data) }),
  updateSkill: (id, data) =>
    request(`/settings/skills/${id}`, { method: 'PATCH', body: JSON.stringify(data) }),
  deleteSkill: (id) => request(`/settings/skills/${id}`, { method: 'DELETE' }),

  // ---- 设置-对象存储 ----
  getObjectStorage: () => request('/settings/object-storage'),
  saveObjectStorage: (data) =>
    request('/settings/object-storage', { method: 'PUT', body: JSON.stringify(data) }),

  // ---- 设置-图片识别（多模态：默认通义千问 VL） ----
  getVision: () => request('/settings/vision'),
  getVisionPresets: () => request('/settings/vision/presets'),
  saveVision: (data) => request('/settings/vision', { method: 'PUT', body: JSON.stringify(data) }),
  // ---- 设置-服务器（远程 SSH 操作目标） ----
  // 注意：接口只回 passwordConfigured，永远拿不到密码明文
  getServers: () => request('/settings/servers'),
  createServer: (data) =>
    request('/settings/servers', { method: 'POST', body: JSON.stringify(data) }),
  updateServer: (id, data) =>
    request(`/settings/servers/${id}`, { method: 'PATCH', body: JSON.stringify(data) }),
  deleteServer: (id) => request(`/settings/servers/${id}`, { method: 'DELETE' }),
  // 连接测试 / 首次指纹探测：返回 { fingerprint, hostKeyVerified }，供用户核对后再确认
  testServer: (id) => request(`/settings/servers/${id}/test`, { method: 'POST' }),
  // 确认主机指纹（首次连接防中间人）：核对指纹后调用，落库后该服务器才允许连接
  confirmServerHostKey: (id, fingerprint) =>
    request(`/settings/servers/${id}/host-key`, {
      method: 'POST',
      body: JSON.stringify({ fingerprint }),
    }),
  // ---- 设置-全局记忆（跨会话的用户长期偏好） ----
  getMemories: () => request('/settings/memories'),
  getMemoryStats: () => request('/settings/memories/stats'),
  createMemory: (data) =>
    request('/settings/memories', { method: 'POST', body: JSON.stringify(data) }),
  updateMemory: (id, data) =>
    request(`/settings/memories/${id}`, { method: 'PATCH', body: JSON.stringify(data) }),
  deleteMemory: (id) => request(`/settings/memories/${id}`, { method: 'DELETE' }),
  clearMemories: () => request('/settings/memories', { method: 'DELETE' }),
  // 测试识别：用当前保存的配置识别一个已上传附件（key 为上传附件接口返回的 key）
  testVision: (key, prompt) =>
    request('/settings/vision/test', { method: 'POST', body: JSON.stringify({ key, prompt }) }),

  // ---- 上传：附件（上传到对象存储 OSS） ----
  uploadAttachment: (file) => {
    const fd = new FormData()
    fd.append('file', file)
    return uploadForm('/attachments', fd)
  },
  // ---- 上传：文件/目录到工作区（root 为工作区根目录绝对路径） ----
  uploadFilesToWorkspace: ({ root, files, paths = [], overwrite = false }) => {
    const fd = new FormData()
    fd.append('root', root)
    files.forEach((f) => fd.append('files', f, f.name))
    if (paths.length) fd.append('paths', JSON.stringify(paths))
    fd.append('overwrite', overwrite ? 'true' : 'false')
    return uploadForm('/files/upload', fd)
  },
}

/**
 * 消费 SSE 响应体，按帧解析后分发到 handlers（形如 { [eventName]: (data) => void }）。
 *
 * <p>解析 {@code id:} 字段并回调 {@code handlers.__cursor(id)}：后端为每条业务事件分配了
 * {@code <runId>-<seq>} 游标，前端把它记下来，断线/切会话回来后只补缺失的那一段，
 * 而不是让后端整轮重放（重放会与已经从库里拉到的内容重叠）。
 *
 * <p>游标回调放在分派<b>之前</b>：即使某个 handler 抛错，已经收到的位置也不该被丢掉。
 */
async function readEventStream(res, handlers) {
  if (!res.body) throw new Error('当前环境不支持流式响应')

  const reader = res.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let handlerError = null

  const dispatchFrame = (frame) => {
    if (!frame) return
    let event = 'message'
    let cursor = ''
    const dataLines = []
    for (const line of frame.split('\n')) {
      if (line.startsWith('event:')) event = line.slice(6).trim()
      else if (line.startsWith('id:')) cursor = line.slice(3).trim()
      else if (line.startsWith('data:')) dataLines.push(line.slice(5).trim())
    }
    if (!dataLines.length) return
    let data
    try {
      data = JSON.parse(dataLines.join('\n'))
    } catch {
      return
    }
    // heartbeat 只是保活（让 nginx/网关不把长连接当空闲回收），没有业务含义：
    // 统一在这里吞掉，调用方不必每条流都写一个空 handler。
    // 它的帧上没有 id（后端刻意不占号），因此不会推进游标。
    if (event === 'heartbeat') return
    if (cursor) handlers.__cursor?.(cursor)
    handlers[event]?.(data)
  }

  try {
    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      // 归一化换行：兼容以 \r\n\r\n 分帧的实现，统一转 \n 后按空行切分
      buffer += decoder.decode(value, { stream: true }).replace(/\r\n/g, '\n')
      let sep
      while ((sep = buffer.indexOf('\n\n')) !== -1) {
        const frame = buffer.slice(0, sep)
        buffer = buffer.slice(sep + 2)
        try {
          dispatchFrame(frame)
        } catch (e) {
          handlerError = e
          break
        }
      }
      if (handlerError) break
    }
    if (!handlerError) {
      // 流结束后处理残留尾部帧：最后一个事件没有结尾空行时不应被丢弃
      buffer += decoder.decode()
      if (buffer.trim()) {
        try {
          dispatchFrame(buffer.trim())
        } catch (e) {
          handlerError = e
        }
      }
    }
  } finally {
    // 无论正常结束、handler 抛错还是被外部 abort，都释放 reader（防连接泄漏）
    try {
      await reader.cancel()
    } catch {
      /* 已完成/已取消的流无需处理 */
    }
  }
  if (handlerError) throw handlerError
}

export async function streamChat(sessionId, content, handlers, options = {}) {
  const res = await safeFetch(`${BASE}/sessions/${sessionId}/messages`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...authHeader() },
    body: JSON.stringify({ content }),
    signal: options.signal,
  })
  if (!res.ok) {
    const err = await res.json().catch(() => null)
    throw new Error(friendlyMessage(res.status, err?.message))
  }
  await readEventStream(res, handlers)
}

// 续播：若该会话有正在后台生成的回合，接入其事件流（按游标回放缺失事件，再继续实时增量）；
// 无进行中任务时立即空流结束。返回的 Promise 在流结束后 resolve。
//
// options.cursor：上一次收到的最大事件游标（形如 <runId>-<seq>）。带上它就只补缺失的那一段。
// options.loaded：调用方刚拉过该会话的消息列表（切走又切回）。此时后端从「已落库水位」续播，
//                 避免与刚拉到的库内过程行在界面上叠成两份。
export async function resumeChat(sessionId, handlers, options = {}) {
  const params = new URLSearchParams()
  if (options.cursor) params.set('cursor', options.cursor)
  if (options.loaded) params.set('loaded', 'true')
  const query = params.toString() ? `?${params}` : ''
  const res = await safeFetch(`${BASE}/sessions/${sessionId}/messages/resume${query}`, {
    headers: authHeader(),
    signal: options.signal,
  })
  if (!res.ok) {
    const err = await res.json().catch(() => null)
    throw new Error(friendlyMessage(res.status, err?.message))
  }
  await readEventStream(res, handlers)
}
// 项目群事件流（常驻长连接）：调度过程中的消息、成员状态、任务进度都从这里来。
// handlers 形如 { hello, message, member, task, task_start, stage, notice, done }
// 与单会话 SSE 的区别：这条连接长期存在（群可能很久没事件），断开重连会自动回放进行中的过程。
export async function streamTeamEvents(teamId, handlers, options = {}) {
  const res = await safeFetch(`${BASE}/teams/${teamId}/events`, {
    headers: authHeader(),
    signal: options.signal,
  })
  if (!res.ok) {
    const err = await res.json().catch(() => null)
    throw new Error(friendlyMessage(res.status, err?.message))
  }
  await readEventStream(res, handlers)
}
// 全局群事件流（常驻长连接）：一次覆盖**所有群**的进度变化，供侧栏使用。
// 与 streamTeamEvents 的分工：那个只服务「用户正打开的这个群」，切走就断；
// 侧栏需要在同一屏展示全部群的进度，因此单独接这条，不依赖用户当前在哪个群。
// 每条事件都包成 { groupId, name, data }，handler 按 name 分派（见 App.vue）。
export async function streamAllTeamEvents(handlers, options = {}) {
  const res = await safeFetch(`${BASE}/teams/events/all`, {
    headers: authHeader(),
    signal: options.signal,
  })
  if (!res.ok) {
    const err = await res.json().catch(() => null)
    throw new Error(friendlyMessage(res.status, err?.message))
  }
  await readEventStream(res, handlers)
}
