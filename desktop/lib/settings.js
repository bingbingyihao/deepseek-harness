'use strict'

const { app, safeStorage } = require('electron')
const fs = require('fs')
const path = require('path')

const DEFAULTS = {
  mysqlHost: '127.0.0.1',
  mysqlPort: 3306,
  mysqlUser: 'root',
  mysqlPassword: '123456',
  apiKey: '',
  configured: false,
}

// 敏感字段（MySQL 口令 / API Key）在可用时用系统级加密（Windows DPAPI）落盘：
// 值形如 enc:v1:<base64>；不可用时退回明文（并保持旧明文可读，下次保存自动迁移）。
const SECRET_FIELDS = ['mysqlPassword', 'apiKey']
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
    const merged = { ...DEFAULTS, ...data }
    for (const field of SECRET_FIELDS) {
      if (merged[field] != null) merged[field] = reveal(merged[field])
    }
    return merged
  } catch {
    return { ...DEFAULTS }
  }
}

function save(patch) {
  const next = { ...load(), ...patch }
  for (const field of SECRET_FIELDS) {
    if (next[field] != null) next[field] = protect(next[field])
  }
  fs.mkdirSync(path.dirname(file()), { recursive: true })
  fs.writeFileSync(file(), JSON.stringify(next, null, 2), 'utf8')
  return next
}

module.exports = { DEFAULTS, load, save, file }
