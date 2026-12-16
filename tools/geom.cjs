/** 打印终端与文字行的精确几何，用于给浮卡选不遮挡的位置 */
const puppeteer = require('puppeteer-core');
const { findBrowser } = require('./browser.cjs');

(async () => {
  const b = await puppeteer.launch({ executablePath: findBrowser(), headless: 'new', args: ['--no-sandbox'] });
  const p = await b.newPage();
  await p.setViewport({ width: 1440, height: 900 });
  await p.goto(process.argv[2], { waitUntil: 'networkidle0' });
  const g = await p.evaluate(() => {
    const bb = (el) => { const r = el.getBoundingClientRect(); return { t: Math.round(r.top), b: Math.round(r.bottom), l: Math.round(r.left), r: Math.round(r.right), w: Math.round(r.width), h: Math.round(r.height) }; };
    const vis = document.querySelector('.hero-visual');
    const term = document.querySelector('.terminal');
    const body = document.querySelector('.term-body');
    const lines = [...document.querySelectorAll('.term-line, .term-out')].map(bb);
    return {
      visual: bb(vis),
      terminal: bb(term),
      termBody: bb(body),
      firstLine: lines[0],
      lastLine: lines[lines.length - 1],
      lineCount: lines.length,
      cards: [...document.querySelectorAll('.float-card')].map((c) => ({ cls: c.className.replace('float-card ', ''), ...bb(c) })),
    };
  });
  console.log(JSON.stringify(g, null, 2));
  await b.close();
})();