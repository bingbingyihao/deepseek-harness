/**
 * 页面截图自检脚本
 *
 * 用本机 Edge（免下载 Chromium）打开页面，按滚动位置逐屏截图，
 * 用于人工核对渲染效果 —— 只做验证，不参与部署。
 *
 * 用法：node tools/shoot.cjs <url> <输出目录>
 */
const puppeteer = require('puppeteer-core');
const fs = require('fs');
const path = require('path');
const { findBrowser } = require('./browser.cjs');

(async () => {
  const url = process.argv[2] || 'http://127.0.0.1:8899/index.html';
  const outDir = process.argv[3] || 'shots';
  fs.mkdirSync(outDir, { recursive: true });

  const browser = await puppeteer.launch({
    executablePath: findBrowser(),
    headless: 'new',
    args: ['--no-sandbox', '--disable-dev-shm-usage', '--force-color-profile=srgb'],
  });

  const page = await browser.newPage();
  await page.setViewport({ width: 1440, height: 900, deviceScaleFactor: 2 });

  const errors = [];
  page.on('pageerror', (e) => errors.push('PAGEERROR: ' + e.message));
  page.on('console', (m) => {
    if (m.type() === 'error') errors.push('CONSOLE: ' + m.text());
  });

  await page.goto(url, { waitUntil: 'networkidle0', timeout: 30000 });

  // 触发所有 reveal 动画：滚动到底再回到顶部，等动画结束
  await page.evaluate(async () => {
    const h = document.body.scrollHeight;
    for (let y = 0; y < h; y += 400) {
      window.scrollTo(0, y);
      await new Promise((r) => setTimeout(r, 45));
    }
    window.scrollTo(0, 0);
    await new Promise((r) => setTimeout(r, 1400));
  });

  // 整页高度与分屏截图
  const total = await page.evaluate(() => document.body.scrollHeight);
  const viewH = 900;
  const screens = Math.ceil(total / viewH);
  console.log(`页面总高 ${total}px，分 ${screens} 屏截图`);

  for (let i = 0; i < screens; i++) {
    await page.evaluate((y) => window.scrollTo(0, y), i * viewH);
    await new Promise((r) => setTimeout(r, 320));
    const file = path.join(outDir, `s${String(i + 1).padStart(2, '0')}.png`);
    await page.screenshot({ path: file });
    console.log('  已保存 ' + file);
  }

  // 额外截首屏整图（用于视频素材参考）
  await page.evaluate(() => window.scrollTo(0, 0));
  await new Promise((r) => setTimeout(r, 400));
  await page.screenshot({ path: path.join(outDir, 'hero.png') });

  console.log(errors.length ? '发现错误:\n' + errors.join('\n') : '无 JS 错误');
  await browser.close();
})();