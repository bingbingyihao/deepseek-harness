'use strict'

const { app, safeStorage } = require('electron')
const fs = require('fs')
const path = require('path')

const DEFAULTS = {
  // ---------------------------- 数据库类型 ----------------------------
  // 'mysql'（默认）/ 'h2'。
  //
  // h2 是「这台机器装不上 MySQL」时的兜底模式：不再连外部数据库，改用内嵌 H2
  // 文件库（落在 userData/db/harness.mv.db），后端自己建表。
  // 代价：数据与 MySQL 不互通，切回 MySQL 后 H2 里的账号/会话不会带过去。
  dbType: 'mysql',
  mysqlHost: '127.0.0.1',
  mysqlPort: 3306,
  mysqlUser: 'root',
  mysqlPassword: '123456',
  apiKey: '',
  // ---------------------------- 邮件（初始管理员凭据投递） ----------------------------
  // 用途：首次建号时把随机生成的「用户名 + 口令」发到下面配置的收件人。
  // 未启用或没收件人 = 不发信，不影响启动。
  mailEnabled: false,
  mailHost: 'smtp.qq.com',
  mailPort: 465,
  mailUsername: '',
  mailPassword: '',
  mailTo: '',
  // 465 端口是隐式 SSL；改用 587 走 STARTTLS 时设为 false
  mailSsl: true,
  // 邮件正文里的登录入口，留空则不写
  mailLoginUrl: '',
  configured: false,
}

// 敏感字段（MySQL 口令 / API Key / SMTP 授权码）在可用时用系统级加密（Windows DPAPI）落盘：
// 值形如 enc:v1:<base64>；不可用时退回明文（并保持旧明文可读，下次保存自动迁移）。
const SECRET_FIELDS = ['mysqlPassword', 'apiKey', 'mailPassword']
const ENC_PREFIX = 'enc:v1:'

function encryptionAvailable() {
  try {
    return safeStorage.isEncryptionAvailable()
  } catch {
    return false
  }
}

function protect(value) {
  if (value == null) return value
  const text = String(value)
  if (text.startsWith(ENC_PREFIX)) return text // 已加密，避免二次包裹
  if (!encryptionAvailable()) return text
  try {
    const buf = safeStorage.encryptString(text)
    return ENC_PREFIX + buf.toString('base64')
  } catch (e) {
    console.warn('[settings] encrypt failed, fallback to plaintext:', e && e.message)
    return text
  }
}

function reveal(value) {
  if (typeof value !== 'string' || !value.startsWith(ENC_PREFIX)) return value // 旧版明文直接透出
  if (!encryptionAvailable()) {
    console.warn('[settings] 系统加密不可用，无法还原受保护的字段')
    return ''
  }
  try {
    const buf = Buffer.from(value.slice(ENC_PREFIX.length), 'base64')
    return safeStorage.decryptString(buf)
  } catch (e) {
    // 密钥不可用（如数据目录换机/换用户）：无法还原，置空让用户重新填写
    console.warn('[settings] decrypt failed:', e && e.message)
    return ''
  }
}

function file() {
  return path.join(app.getPath('userData'), 'settings.json')
}

function load() {
  try {
    const raw = fs.readFileSync(file(), 'utf8')
    const data = JSON.parse(raw)
    if (!data || typeof data !== 'object' || Array.isArray(data)) throw new Error('settings 结构非法')
    const merged = { ...DEFAULTS, ...data }
    for (const field of SECRET_FIELDS) {
      if (merged[field] != null) merged[field] = reveal(merged[field])
    }
    return merged
  } catch (e) {
    // JSON 损坏/不可读：先把坏文件改名备份（保留密文原样），再回退默认值，
    // 避免后续基于默认值的 save() 把用户原配置（含加密字段）直接覆盖丢失
    try {
      if (fs.existsSync(file())) {
        const backup = `${file()}.corrupt-${Date.now()}`
        fs.renameSync(file(), backup)
        console.warn('[settings] settings.json 损坏，已备份到:', backup, '-', e && e.message)
      }
    } catch {
      /* 备份失败不阻塞启动 */
    }
    return { ...DEFAULTS }
  }
}

function save(patch) {
  const next = { ...load(), ...patch }
  for (const field of SECRET_FIELDS) {
    if (next[field] != null) next[field] = protect(next[field])
  }
  fs.mkdirSync(path.dirname(file()), { recursive: true })
  // 原子写：先写临时文件再 rename，避免中途崩溃留下写一半的损坏文件
  const tmp = `${file()}.tmp-${process.pid}`
  fs.writeFileSync(tmp, JSON.stringify(next, null, 2), 'utf8')
  try {
    fs.renameSync(tmp, file())
  } catch (e) {
    // 极少数平台上 rename 跨设备/被占用失败时退回直接写，尽力保存
    fs.rmSync(tmp, { force: true })
    fs.writeFileSync(file(), JSON.stringify(next, null, 2), 'utf8')
  }
  return next
}

module.exports = { DEFAULTS, load, save, file }
