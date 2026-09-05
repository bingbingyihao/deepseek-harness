'use strict'

const { contextBridge, ipcRenderer } = require('electron')

contextBridge.exposeInMainWorld('harness', {
  getSettings: () => ipcRenderer.invoke('settings:get'),
  saveSettings: (data) => ipcRenderer.invoke('settings:save', data),
  skipSettings: () => ipcRenderer.invoke('settings:skip'),
  retry: () => ipcRenderer.invoke('boot:retry'),
  configure: () => ipcRenderer.invoke('boot:configure'),
  quit: () => ipcRenderer.invoke('boot:quit'),
})
