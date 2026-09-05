'use strict'

const { app } = require('electron')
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

function file() {
  return path.join(app.getPath('userData'), 'settings.json')
}

function load() {
  try {
    const raw = fs.readFileSync(file(), 'utf8')
    const data = JSON.parse(raw)
    return { ...DEFAULTS, ...data }
  } catch {
    return { ...DEFAULTS }
  }
}

function save(patch) {
  const next = { ...load(), ...patch }
  fs.mkdirSync(path.dirname(file()), { recursive: true })
  fs.writeFileSync(file(), JSON.stringify(next, null, 2), 'utf8')
  return next
}

module.exports = { DEFAULTS, load, save, file }
