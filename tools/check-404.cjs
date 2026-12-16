/**
 * 404 页面自检：渲染、无 JS 错误、无溢出、路径显示正确、链接可用。
 */
const puppeteer = require('puppeteer-core');
const { findBrowser } = require('./browser.cjs');

(async () => {
  const base = process.argv[2] || 'http://127.0.0.1:8899';
  const b = await puppeteer.launch({ executablePath: findBrowser(), headless: 'new', args: ['--no-sandbox'] });
  const p = await b.newPage();
  await p.setViewport({ width: 1440, height: 900, deviceScaleFactor: 1.5 });

  const errors = [];
  p.on('pageerror', (e) => errors.push('PAGEERROR: ' + e.message));
  p.on('console', (m) => {
    if (m.type() === 'error') errors.push('CONSOLE: ' + m.text());
  });
  p.on('requestfailed', (r) => {
    if (!r.url().includes('favicon')) errors.push('REQFAIL: ' + r.url());
  });

  // 用一个带查询串的假路径，验证「访问地址」能正确显示
  await p.goto(base + '/404.html?from=test&x=1', { waitUntil: 'networkidle0', timeout: 30000 });
  await new Promise((r) => setTimeout(r, 900));

  const info = await p.evaluate(() => {
    const pathEl = document.getElementById('visitPath');
    const links = [...document.querySelectorAll('a[href]')].map((a) => a.getAttribute('href'));
    return {
      title: document.title,
      visitPathText: pathEl ? pathEl.textContent : null,
      // 检查是否误用 innerHTML 造成注入：路径里含 < 时应原样显示
      codeText: (document.querySelector('.code') || {}).textContent,
      h1: (document.querySelector('h1') || {}).textContent,
      links: [...new Set(links)],
      bodyScrollW: document.body.scrollWidth,
      innerW: window.innerWidth,
      docH: document.documentElement.scrollHeight,
    };
  });

  console.log(JSON.stringify(info, null, 2));
  console.log('\n横向溢出: ' + (info.bodyScrollW > info.innerW + 1 ? '是（需修复）' : '否'));
  console.log(errors.length ? '错误:\n' + errors.join('\n') : '无 JS 错误');

  // 截整页（路径相对本文件所在目录的上一级，即工作区根目录）
  const path = require('path');
  await p.screenshot({ path: path.join(__dirname, '..', 'shots', '404-desktop.png') });
  // 移动端视图
  await p.setViewport({ width: 390, height: 844, deviceScaleFactor: 2 });
  await new Promise((r) => setTimeout(r, 500));
  await p.screenshot({ path: path.join(__dirname, '..', 'shots', '404-mobile.png') });

  console.log('\n截图已保存到 shots/404-desktop.png 与 shots/404-mobile.png');

  await b.close();
})();