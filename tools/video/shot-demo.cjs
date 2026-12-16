/** 单独截取视频区块，用于目视核对 */
const puppeteer = require('puppeteer-core');
const { findBrowser } = require('../browser.cjs');

(async () => {
  const b = await puppeteer.launch({ executablePath: findBrowser(), headless: 'new', args: ['--no-sandbox'] });
  const p = await b.newPage();
  await p.setViewport({ width: 1440, height: 1000, deviceScaleFactor: 1.5 });
  await p.goto(process.argv[2] || 'http://127.0.0.1:8899/index.html', { waitUntil: 'networkidle0' });
  await p.evaluate(() => document.getElementById('demo').scrollIntoView({ block: 'center' }));
  await new Promise((r) => setTimeout(r, 1200));
  const el = await p.$('#demo');
  await el.screenshot({ path: 'shots/demo-section.png' });
  console.log('ok');
  await b.close();
})();