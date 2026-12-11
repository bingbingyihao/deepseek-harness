'use strict'

const { app, BrowserWindow, ipcMain, Menu, shell } = require('electron')
const crypto = require('crypto')
const fs = require('fs')
const path = require('path')
const net = require('net')

const SettingsStore = require('./lib/settings')
const { checkJava, checkMySql } = require('./lib/env-check')
const { startProxyServer } = require('./lib/proxy')
const { spawnBackend, waitBackendReady, stopBackend, isH2 } = require('./lib/backend')

app.setName('deepseek-harness')

// 可选：通过环境变量把数据目录（settings.json、后端日志）重定向到指定位置，
// 用于便携/测试场景；未设置时使用系统默认（%APPDATA%\deepseek-harness）。
if (process.env.DEEPSEEK_HARNESS_DATA_DIR) {
  app.setPath('userData', process.env.DEEPSEEK_HARNESS_DATA_DIR)
}

// ---------------- 运行状态 ----------------
let backendProcess = null
let mainWindow = null
let settingsWindow = null
let errorWindow = null
let adminWindow = null // 管理后台独立窗口（从菜单打开，见 openAdminWindow）
let settingsDecision = null // 设置窗口决策的 resolve 回调
let bootInFlight = false // 引导流程进行中（防 boot:retry 连点并发拉起两个后端）

// 前端本地服务端口：固定端口使前端页面源（origin）跨启动保持一致，
// localStorage（如主题偏好）等按源隔离的数据才不会因每次随机端口而丢失。
const WEB_PORT = 48037

// ---------------- 路径（开发时用仓库内 resources/，打包后用安装目录 resources） ----------------
function resourcesDir() {
  return app.isPackaged ? process.resourcesPath : path.join(__dirname, 'resources')
}
const webDir = () => path.join(resourcesDir(), 'web')
const jarPath = () => path.join(resourcesDir(), 'server', 'app.jar')
const logFile = () => path.join(app.getPath('userData'), 'logs', 'backend.log')

if (!app.requestSingleInstanceLock()) {
  app.quit()
} else {
  app.whenReady().then(onReady)
  app.on('second-instance', () => {
    if (mainWindow) {
      if (mainWindow.isMinimized()) mainWindow.restore()
      mainWindow.focus()
    }
  })
  // 所有窗口关闭（含编辑器新标签页等子窗口只关剩主窗口的场景）即退出应用，确保触发下面的清理
  app.on('window-all-closed', () => {
    app.quit()
  })
  app.on('before-quit', () => {
    stopBackend(backendProcess)
    backendProcess = null
  })
}

async function onReady() {
  registerIpc()
  buildMenu()
  await runBootFlow()
}

// ---------------- 引导流程 ----------------
async function runBootFlow() {
  if (bootInFlight) return
  bootInFlight = true
  try {
    if (settingsWindow) return
    const settings = SettingsStore.load()
    // 首次运行：先让用户配置 MySQL 连接与 API Key（可跳过，使用默认值）
    if (!settings.configured) {
      const choice = await openSettingsWindow()
      if (!choice) return // 用户直接关闭了配置窗口
    }
    await boot()
  } finally {
    bootInFlight = false
  }
}

async function boot() {
  // 0. 运行时资源就绪（web/ 与 server/app.jar）
  if (!fs.existsSync(jarPath()) || !fs.existsSync(webDir())) {
    showError('resource')
    return
  }
  // 1. 环境预检：JDK 17+
  const java = await checkJava()
  if (!java.ok) {
    showError(java.found ? 'java-version' : 'java-missing', java.raw)
    return
  }
  // 2. 环境预检：MySQL 可达
  //
  //    H2 兜底模式跳过这一步：那正是「本机没有 MySQL」时才会选的模式，
  //    在这里探测必然会失败，然后把用户挡在「无法连接 MySQL」的错误页上——
  //    恰好是他选 H2 想绕开的问题。
  const settings = SettingsStore.load()
  if (!isH2(settings)) {
    const mysqlOk = await checkMySql(settings.mysqlHost, settings.mysqlPort)
    if (!mysqlOk) {
      showError('mysql', `${settings.mysqlHost}:${settings.mysqlPort}`)
      return
    }
  } else {
    console.log('[desktop] 数据库类型为 h2（兜底模式），跳过 MySQL 连通性预检')
  }
  // 3. 拉起后端 → 反代 → 打开主窗口
  await startRuntime()
}

async function startRuntime() {
  const settings = SettingsStore.load()
  const backendPort = await getFreePort()
  // 每次启动生成随机本地访问令牌：后端要求所有 /api 请求携带（见 lib/backend.js / lib/proxy.js）
  const localToken = crypto.randomBytes(24).toString('hex')
  backendProcess = spawnBackend(jarPath(), settings, backendPort, logFile(), localToken)
  console.log(`[desktop] backend is ready, port ${backendPort} (log: ${logFile()})`)

  const ready = await waitBackendReady({
    port: backendPort,
    child: backendProcess,
    timeoutMs: 120000,
    // 必须传令牌：后端启用了 HARNESS_TOKEN，探活请求不带 X-Harness-Token
    // 会被 LocalAccessFilter 拦成 401，看起来就像「后端没起来」。
    localToken,
  })
  if (!ready) {
    stopBackend(backendProcess)
    backendProcess = null
    showError('backend', tailFile(logFile(), 600))
    return
  }
  console.log('[desktop] backend is ready')

  try {
    const { port: webPort } = await startProxyServer({
      webDir: webDir(),
      backendHost: '127.0.0.1',
      backendPort,
      webPort: WEB_PORT,
      localToken,
    })
    console.log(`[desktop] web http://127.0.0.1:${webPort}/(redirect to -> ${backendPort})`)
    openMainWindow(webPort)
  } catch (err) {
    // 前端端口不可用等：停止后端并进入错误页，而不是 unhandledRejection
    console.error('[desktop] 启动本地 Web 服务失败:', err)
    stopBackend(backendProcess)
    backendProcess = null
    showError('backend', String((err && err.message) || err))
  }
}

async function restartForSettings() {
  stopBackend(backendProcess)
  backendProcess = null
  closeWindow(mainWindow)
  mainWindow = null
  const choice = await openSettingsWindow()
  if (choice) await boot()
}

// ---------------- 窗口 ----------------
function openMainWindow(webPort) {
  if (mainWindow) {
    mainWindow.loadURL(`http://127.0.0.1:${webPort}/`)
    mainWindow.show()
    return
  }
  mainWindow = new BrowserWindow({
    width: 1360,
    height: 900,
    minWidth: 960,
    minHeight: 640,
    title: 'DeepSeek Harness',
    webPreferences: {
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      webviewTag: false,
      webSecurity: true,
      allowRunningInsecureContent: false,
    },
  })
  openExternalLinksInBrowser(mainWindow)
  mainWindow.loadURL(`http://127.0.0.1:${webPort}/`)
  mainWindow.on('closed', () => {
    mainWindow = null
  })
}

function openSettingsWindow() {
  return new Promise((resolve) => {
    settingsDecision = resolve
    settingsWindow = new BrowserWindow({
      width: 560,
      height: 660,
      resizable: false,
      title: '首次启动配置',
      webPreferences: {
        preload: path.join(__dirname, 'boot', 'preload.js'),
        contextIsolation: true,
        nodeIntegration: false,
        sandbox: true,
        webviewTag: false,
        webSecurity: true,
        allowRunningInsecureContent: false,
      },
    })
    settingsWindow.setMenuBarVisibility(false)
    settingsWindow.loadFile(path.join(__dirname, 'boot', 'settings.html'))
    openExternalLinksInBrowser(settingsWindow)
    settingsWindow.on('closed', () => {
      settingsWindow = null
      resolveSettingsDecision(null)
    })
  })
}

function showError(type, detail = '') {
  if (errorWindow) return
  errorWindow = new BrowserWindow({
    width: 640,
    height: 500,
    resizable: false,
    title: 'DeepSeek Harness',
    webPreferences: {
      preload: path.join(__dirname, 'boot', 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      webviewTag: false,
      webSecurity: true,
      allowRunningInsecureContent: false,
    },
  })
  errorWindow.setMenuBarVisibility(false)
  errorWindow.loadFile(path.join(__dirname, 'boot', 'error.html'), { query: { type, detail } })
  openExternalLinksInBrowser(errorWindow)
  errorWindow.on('closed', () => {
    errorWindow = null
  })
}

function resolveSettingsDecision(choice) {
  const resolve = settingsDecision
  settingsDecision = null
  if (settingsWindow) {
    closeWindow(settingsWindow)
    settingsWindow = null
  }
  if (resolve) resolve(choice)
}

function closeWindow(win) {
  if (win && !win.isDestroyed()) win.close()
}

/**
 * 是否与应用自身页面同源：http://127.0.0.1:{当前端口} 或 http://localhost:{当前端口}。
 * file:// 的引导/错误窗口视为不同源（其外链一律走系统浏览器）。
 * 相比只查 hostname 的旧实现，这里同时校验协议与端口，杜绝把本机任意端口服务拉进应用窗口。
 */
function isSameAppOrigin(win, url) {
  try {
    const current = new URL(win.webContents.getURL())
    if (current.protocol !== 'http:' && current.protocol !== 'https:') return false
    const next = new URL(url)
    if (next.protocol !== current.protocol) return false
    const localHost = next.hostname === '127.0.0.1' || next.hostname === 'localhost'
    return localHost && next.port === current.port
  } catch {
    return false
  }
}

/**
 * 是否为管理后台地址（路径以 /admin 开头）。
 *
 * <p>只用来决定窗口尺寸/标题等外观，<b>不承担安全职责</b>——
 * 真正的访问控制在后端（AuthFilter 对 /api/v1/admin/** 强制 admin 角色）。
 */
function isAdminUrl(url) {
  try {
    return new URL(url).pathname.replace(/\/+$/, '').startsWith('/admin')
  } catch {
    return false
  }
}

function openExternalLinksInBrowser(win) {
  win.webContents.setWindowOpenHandler(({ url }) => {
    // 同源 window.open（如「文件编辑器」新标签页、管理后台）允许在 Electron 内开新窗口
    if (isSameAppOrigin(win, url)) {
      // 管理后台是宽表格布局，沿用主窗口尺寸会挤成一团；
      // 这里给 /admin 路径单独放宽下限（仍不超过屏幕可用区域）。
      const isAdmin = isAdminUrl(url)
      const bounds = win.getBounds()
      const width = isAdmin ? Math.max(bounds.width, 1280) : bounds.width
      const height = isAdmin ? Math.max(bounds.height, 860) : bounds.height
      return {
        action: 'allow',
        overrideBrowserWindowOptions: {
          width,
          height,
          minWidth: isAdmin ? 960 : undefined,
          minHeight: isAdmin ? 640 : undefined,
          title: isAdmin ? '管理后台 · DeepSeek Harness' : undefined,
          webPreferences: { contextIsolation: true, nodeIntegration: false, sandbox: true },
        },
      }
    }
    // 其余 http(s) 是真正的外链，交给系统浏览器；非 http(s)（file:/自定义协议等）一律拒绝
    if (/^https?:/i.test(url)) shell.openExternal(url)
    return { action: 'deny' }
  })
  // 导航策略：默认拒绝 + 白名单放行。除应用自身页面外的任何导航（含 file:/chrome:/自定义
  // 协议）一律拦截；http(s) 外链转交系统浏览器，避免被诱导跳转触发本机程序处理器。
  win.webContents.on('will-navigate', (e, url) => {
    if (isSameAppOrigin(win, url)) return
    // window.open 允许创建的新窗口在首次加载时当前页仍是 about:blank（尚无端口可比对），
    // 目标又是本机应用地址时放行——否则编辑器等子窗口的初始导航会被误判为外链丢给浏览器
    if (isAboutBlankFirstLoad(win, url)) return
    e.preventDefault()
    if (/^https?:/i.test(url)) shell.openExternal(url)
  })
  // 被允许的新窗口同样套用上述策略
  win.webContents.on('did-create-window', (child) => {
    openExternalLinksInBrowser(child)
  })
}

/**
 * 是否为「window.open 放行创建的新窗口」的首次加载：
 * 当前页仍是 about:blank，且目标为本机应用地址（127.0.0.1 / localhost 的 http(s)）。
 * 仅此引导场景放行；引导页（file://）等其它页面一旦导航即离开 about:blank，不再命中。
 */
function isAboutBlankFirstLoad(win, url) {
  try {
    const current = win.webContents.getURL()
    if (current && current !== 'about:blank') return false
    const u = new URL(url)
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return false
    return u.hostname === '127.0.0.1' || u.hostname === 'localhost'
  } catch {
    return false
  }
}

// ---------------- IPC ----------------
/** 是否来自引导/错误页窗口（file://…/boot/settings.html 或 error.html）——IPC 允许的唯一来源。 */
function isBootPageSender(event) {
  const frameUrl = event.senderFrame ? event.senderFrame.url : ''
  try {
    const u = new URL(frameUrl)
    if (u.protocol !== 'file:') return false
    const p = u.pathname.replace(/\\/g, '/')
    return p.endsWith('/boot/settings.html') || p.endsWith('/boot/error.html')
  } catch {
    return false
  }
}

function registerIpc() {
  const guard = (event) => {
    if (!isBootPageSender(event)) throw new Error('不允许的来源')
  }
  ipcMain.handle('settings:get', (event) => {
    guard(event)
    return SettingsStore.load()
  })
  ipcMain.handle('settings:save', (event, data) => {
    guard(event)
    SettingsStore.save(normalizeSettings(data))
    resolveSettingsDecision('saved')
    return { ok: true }
  })
  ipcMain.handle('settings:skip', (event) => {
    guard(event)
    SettingsStore.save({ ...SettingsStore.load(), configured: true })
    resolveSettingsDecision('skipped')
    return { ok: true }
  })
  ipcMain.handle('boot:retry', async (event) => {
    guard(event)
    closeWindow(errorWindow)
    errorWindow = null
    await runBootFlow()
    return { ok: true }
  })
  ipcMain.handle('boot:configure', async (event) => {
    guard(event)
    closeWindow(errorWindow)
    errorWindow = null
    const choice = await openSettingsWindow()
    if (choice) await boot()
    return { ok: true }
  })
  ipcMain.handle('boot:quit', (event) => {
    guard(event)
    app.quit()
  })
}

function normalizeSettings(data = {}) {
  const s = { ...SettingsStore.load(), ...data }
  // 数据库类型：只接受 mysql / h2，其余一律回落到 mysql。
  // 不能「原样存下来」——一个拼错的 'h2db' 会让后端继续连 MySQL，
  // 而用户在界面上明明选了 H2，排查时会完全摸不着头脑。
  const dbType = String(s.dbType || 'mysql').trim().toLowerCase()
  s.dbType = dbType === 'h2' ? 'h2' : 'mysql'
  s.mysqlHost = String(s.mysqlHost || '').trim()
  // mysqlHost 会原样拼进 JDBC URL：只允许主机名字符集（含 IPv6 字面量），
  // 禁止空白与 ? & ; # 等 URL 元字符，避免意外注入连接参数
  if (!s.mysqlHost || !/^[0-9A-Za-z.\-_:[\]]+$/.test(s.mysqlHost)) {
    s.mysqlHost = '127.0.0.1'
  }
  const port = parseInt(s.mysqlPort, 10)
  s.mysqlPort = Number.isInteger(port) && port > 0 && port <= 65535 ? port : 3306
  s.mysqlUser = String(s.mysqlUser || 'root').trim()
  s.mysqlPassword = s.mysqlPassword == null ? '' : String(s.mysqlPassword)
  s.apiKey = s.apiKey == null ? '' : String(s.apiKey).trim()

  // ---------------- 邮件配置的规范化 ----------------
  // 原则与 MySQL 那几项一致：非法/缺失一律回落到安全的默认值，绝不让脏值流到后端。
  s.mailEnabled = s.mailEnabled === true || s.mailEnabled === 'true'
  // SMTP 主机同样会拼进网络连接，只允许主机名字符集
  s.mailHost = String(s.mailHost || '').trim()
  if (!s.mailHost || !/^[0-9A-Za-z.\-_:[\]]+$/.test(s.mailHost)) {
    s.mailHost = 'smtp.qq.com'
  }
  const mailPort = parseInt(s.mailPort, 10)
  s.mailPort = Number.isInteger(mailPort) && mailPort > 0 && mailPort <= 65535 ? mailPort : 465
  s.mailUsername = String(s.mailUsername || '').trim()
  // 授权码原样保留（可能含空格，不能 trim 掉影响认证）；null 归一为空串
  s.mailPassword = s.mailPassword == null ? '' : String(s.mailPassword)
  // 收件人：支持逗号分隔多个，逐个去掉空白后重新拼接，顺手滤掉空项
  s.mailTo = String(s.mailTo || '')
    .split(',')
    .map((x) => x.trim())
    .filter((x) => x !== '')
    .join(',')
  s.mailSsl = s.mailSsl !== false && s.mailSsl !== 'false'
  s.mailLoginUrl = String(s.mailLoginUrl || '').trim()

  s.configured = true
  return s
}

// ---------------- 菜单 ----------------
function buildMenu() {
  const template = [
    {
      label: '文件',
      submenu: [
        { label: '打开管理后台', click: openAdminWindow },
        { type: 'separator' },
        { label: '重新配置（MySQL / API Key / 邮件）…', click: restartForSettings },
        { type: 'separator' },
        { role: 'quit', label: '退出' },
      ],
    },
  ]
  // 开发者工具/重新加载仅开发期提供，避免生产环境被用来绕过 CSP/调试
  if (!app.isPackaged) {
    template.push({
      label: '视图',
      submenu: [
        { role: 'reload', label: '重新加载' },
        { role: 'toggleDevTools', label: '开发者工具' },
      ],
    })
  }
  Menu.setApplicationMenu(Menu.buildFromTemplate(template))
}

/**
 * 打开管理后台（独立窗口）。
 *
 * <p>为什么用独立窗口而不是在主窗口里跳转：主窗口是用户的对话界面，
 * 跳到后台会顶掉他正在进行的对话；而且两者经常需要同时看着
 * （在后台改完用户，回来看用户端的表现）。
 *
 * <p>地址取自主窗口的源 + /admin/：管理端产物已由 prepare-resources.js
 * 放进 web/admin，与用户端同一个同源服务，因此 /api 请求自动带上
 * 既有的 Cookie 令牌，无需额外配置。
 */
function openAdminWindow() {
  if (!mainWindow) return // 还没启动完成（引导/错误页阶段）不提供该入口
  const base = mainWindow.webContents.getURL()
  let adminUrl
  try {
    adminUrl = new URL('/admin/', base).href
  } catch {
    return
  }
  if (adminWindow && !adminWindow.isDestroyed()) {
    adminWindow.loadURL(adminUrl)
    adminWindow.show()
    adminWindow.focus()
    return
  }
  adminWindow = new BrowserWindow({
    width: 1280,
    height: 860,
    minWidth: 960,
    minHeight: 640,
    title: '管理后台 · DeepSeek Harness',
    webPreferences: {
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      webviewTag: false,
      webSecurity: true,
      allowRunningInsecureContent: false,
    },
  })
  openExternalLinksInBrowser(adminWindow)
  adminWindow.loadURL(adminUrl)
  adminWindow.on('closed', () => {
    adminWindow = null
  })
}

// ---------------- 工具 ----------------
function getFreePort() {
  return new Promise((resolve, reject) => {
    const srv = net.createServer()
    srv.on('error', reject)
    srv.listen(0, '127.0.0.1', () => {
      const port = srv.address().port
      srv.close(() => resolve(port))
    })
  })
}

function tailFile(file, maxChars) {
  try {
    const size = fs.statSync(file).size
    const start = Math.max(0, size - maxChars)
    const fd = fs.openSync(file, 'r')
    const buf = Buffer.alloc(size - start)
    fs.readSync(fd, buf, 0, buf.length, start)
    fs.closeSync(fd)
    return buf.toString('utf8')
  } catch {
    return ''
  }
}
