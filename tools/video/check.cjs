/** 抽取若干关键时间点的画面，用于核对分镜效果 */
const puppeteer = require('puppeteer-core');
const fs = require('fs');
const path = require('path');
const { findBrowser } = require('../browser.cjs');

(async () => {
  const url = process.argv[2] || 'http://127.0.0.1:8898/scene.html';
  const outDir = 'shots/scene';
  fs.mkdirSync(outDir, { recursive: true });

  const b = await puppeteer.launch({ executablePath: findBrowser(), headless: 'new', args: ['--no-sandbox', '--hide-scrollbars'] });
  const p = await b.newPage();
  await p.setViewport({ width: 1920, height: 1080, deviceScaleFactor: 1 });
  await p.goto(url, { waitUntil: 'networkidle0', timeout: 60000 });
  await p.waitForFunction('window.__READY__ === true', { timeout: 20000 });

  const total = await p.evaluate(() => window.__TOTAL__);
  // 每个场景取末尾（动画完成态）作为检查点
  const marks = [3.5, 10.5, 19.5, 27.5, 35.5, 43.5, 49.5];
  console.log('总时长 ' + total + 's');

  for (const t of marks) {
    await p.evaluate((tt) => window.__seek(tt), t);
    await new Promise((r) => setTimeout(r, 120));
    const f = path.join(outDir, 't' + String(t).replace('.', '_') + '.png');
    await p.screenshot({ path: f });
    console.log('  ' + f);
  }
  await b.close();
})();