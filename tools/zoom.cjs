/** 终端区域高清截图，用于目视核对 caret 等细节 */
const puppeteer = require('puppeteer-core');
const { findBrowser } = require('./browser.cjs');

(async () => {
  const b = await puppeteer.launch({ executablePath: findBrowser(), headless: 'new', args: ['--no-sandbox'] });
  const p = await b.newPage();
  await p.setViewport({ width: 1440, height: 900, deviceScaleFactor: 3 });
  await p.goto(process.argv[2] || 'http://127.0.0.1:8899/index.html', { waitUntil: 'networkidle0' });
  await new Promise((r) => setTimeout(r, 900));
  const el = await p.$('.terminal');
  await el.screenshot({ path: 'shots/term-zoom.png' });
  // 同时截取最后一行的局部
  const line = await p.$('.term-line:last-of-type');
  if (line) await line.screenshot({ path: 'shots/caret-zoom.png' });
  console.log('ok');
  await b.close();
})();