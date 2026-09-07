'use strict'

const { app, BrowserWindow, ipcMain, Menu, shell } = require('electron')
const crypto = require('crypto')
const fs = require('fs')
const path = require('path')
const net = require('net')

const SettingsStore = require('./lib/settings')
const { checkJava, checkMySql } = require('./lib/env-check')
const { startProxyServer } = require('./lib/proxy')
const { spawnBackend, waitBackendReady, stopBackend } = require('./lib/backend')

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
let settingsDecision = null // 设置窗口决策的 resolve 回调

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
  if (settingsWindow) return
  const settings = SettingsStore.load()
  // 首次运行：先让用户配置 MySQL 连接与 API Key（可跳过，使用默认值）
  if (!settings.configured) {
    const choice = await openSettingsWindow()
    if (!choice) return // 用户直接关闭了配置窗口
  }
  await boot()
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
  const settings = SettingsStore.load()
  const mysqlOk = await checkMySql(settings.mysqlHost, settings.mysqlPort)
  if (!mysqlOk) {
    showError('mysql', `${settings.mysqlHost}:${settings.mysqlPort}`)
    return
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

  const ready = await waitBackendReady({ port: backendPort, child: backendProcess, timeoutMs: 120000 })
  if (!ready) {
    stopBackend(backendProcess)
    backendProcess = null
    showError('backend', tailFile(logFile(), 600))
    return
  }
  console.log('[desktop] backend is ready')

  const { port: webPort } = await startProxyServer({
    webDir: webDir(),
    backendHost: '127.0.0.1',
    backendPort,
    webPort: WEB_PORT,
    localToken,
  })
  console.log(`[desktop] web http://127.0.0.1:${webPort}/(redirect to -> ${backendPort})`)
  openMainWindow(webPort)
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
    webPreferences: { contextIsolation: true, nodeIntegration: false },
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

// 应用自身页面（本地回环 http/https）视为“内部地址”，在应用内打开；
// 其余 http(s) 才是真正的外链，交给系统浏览器。
function isLocalAppUrl(url) {
  try {
    const { protocol, hostname } = new URL(url)
    if (protocol !== 'http:' && protocol !== 'https:') return false
    return hostname === '127.0.0.1' || hostname === 'localhost'
  } catch {
    return false
  }
}

function openExternalLinksInBrowser(win) {
  win.webContents.setWindowOpenHandler(({ url }) => {
    // 同源 window.open（如“文件编辑器”新标签页）允许在 Electron 内开新窗口
    if (isLocalAppUrl(url)) {
      const { width, height } = win.getBounds()
      return { action: 'allow', overrideBrowserWindowOptions: { width, height } }
    }
    if (/^https?:/i.test(url)) shell.openExternal(url)
    return { action: 'deny' }
  })
  win.webContents.on('will-navigate', (e, url) => {
    if (/^https?:/i.test(url) && !isLocalAppUrl(url)) {
      e.preventDefault()
      shell.openExternal(url)
    }
  })
  // 被允许的新窗口同样套用上述外链策略
  win.webContents.on('did-create-window', (child) => {
    openExternalLinksInBrowser(child)
  })
}

// ---------------- IPC ----------------
function registerIpc() {
  ipcMain.handle('settings:get', () => SettingsStore.load())
  ipcMain.handle('settings:save', (_e, data) => {
    SettingsStore.save(normalizeSettings(data))
    resolveSettingsDecision('saved')
    return { ok: true }
  })
  ipcMain.handle('settings:skip', () => {
    SettingsStore.save({ ...SettingsStore.load(), configured: true })
    resolveSettingsDecision('skipped')
    return { ok: true }
  })
  ipcMain.handle('boot:retry', () => {
    closeWindow(errorWindow)
    errorWindow = null
    runBootFlow()
  })
  ipcMain.handle('boot:configure', async () => {
    closeWindow(errorWindow)
    errorWindow = null
    const choice = await openSettingsWindow()
    if (choice) await boot()
  })
  ipcMain.handle('boot:quit', () => app.quit())
}

function normalizeSettings(data = {}) {
  const s = { ...SettingsStore.load(), ...data }
  s.mysqlHost = String(s.mysqlHost || '127.0.0.1').trim()
  const port = parseInt(s.mysqlPort, 10)
  s.mysqlPort = Number.isInteger(port) && port > 0 && port <= 65535 ? port : 3306
  s.mysqlUser = String(s.mysqlUser || 'root').trim()
  s.mysqlPassword = s.mysqlPassword == null ? '' : String(s.mysqlPassword)
  s.apiKey = s.apiKey == null ? '' : String(s.apiKey).trim()
  s.configured = true
  return s
}

// ---------------- 菜单 ----------------
function buildMenu() {
  const template = [
    {
      label: '文件',
      submenu: [
        { label: '重新配置（MySQL / API Key）…', click: restartForSettings },
        { type: 'separator' },
        { role: 'quit', label: '退出' },
      ],
    },
    {
      label: '视图',
      submenu: [{ role: 'reload', label: '重新加载' }, { role: 'toggleDevTools', label: '开发者工具' }],
    },
  ]
  Menu.setApplicationMenu(Menu.buildFromTemplate(template))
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
