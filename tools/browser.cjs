/**
 * 浏览器可执行文件定位（供各检查脚本共用）
 *
 * 为什么单独抽出：之前每个脚本都硬编码
 *   'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe'
 * 这在 32/64 位安装、Chrome 环境或 macOS/Linux 上都会失败。
 * 这里按「环境变量 → 常见安装路径 → PATH」依次探测，找到第一个存在的。
 *
 * 用法：const { findBrowser } = require('./browser.cjs');
 */
const fs = require('fs');
const os = require('os');
const path = require('path');

function candidates() {
  const list = [];
  if (process.env.BROWSER_PATH) list.push(process.env.BROWSER_PATH);

  if (process.platform === 'win32') {
    const bases = [
      process.env['PROGRAMFILES(X86)'],
      process.env.PROGRAMFILES,
      process.env.LOCALAPPDATA,
    ].filter(Boolean);
    for (const b of bases) {
      list.push(path.join(b, 'Microsoft', 'Edge', 'Application', 'msedge.exe'));
      list.push(path.join(b, 'Google', 'Chrome', 'Application', 'chrome.exe'));
    }
  } else if (process.platform === 'darwin') {
    list.push('/Applications/Google Chrome.app/Contents/MacOS/Google Chrome');
    list.push('/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge');
    list.push('/Applications/Chromium.app/Contents/MacOS/Chromium');
  } else {
    list.push('/usr/bin/google-chrome');
    list.push('/usr/bin/microsoft-edge');
    list.push('/usr/bin/chromium');
    list.push('/usr/bin/chromium-browser');
  }

  // 最后交给 puppeteer 自己按 PATH 找（executablePath 传 undefined）
  list.push(null);
  return list;
}

function findBrowser() {
  for (const c of candidates()) {
    if (c === null) return undefined; // 让 puppeteer 用默认查找
    if (fs.existsSync(c)) return c;
  }
  return undefined;
}

module.exports = { findBrowser };

// 直接执行时打印探测结果，便于排查环境问题
if (require.main === module) {
  const b = findBrowser();
  console.log('platform: ' + process.platform);
  console.log('home: ' + os.homedir());
  console.log('browser: ' + (b || '(交给 puppeteer 自动查找)'));
}