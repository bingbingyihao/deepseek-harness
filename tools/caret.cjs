/**
 * caret 垂直对齐自检：比较光标块与同行文字的中心线偏差。
 */
const puppeteer = require('puppeteer-core');
const { findBrowser } = require('./browser.cjs');

(async () => {
  const url = process.argv[2];
  const b = await puppeteer.launch({ executablePath: findBrowser(), headless: 'new', args: ['--no-sandbox'] });
  const p = await b.newPage();
  await p.setViewport({ width: 1440, height: 900 });
  await p.goto(url, { waitUntil: 'networkidle0' });

  const r = await p.evaluate(() => {
    const line = document.querySelector('.term-line .caret').closest('.term-line');
    const caret = line.querySelector('.caret');
    const cmd = line.querySelector('.cmd');
    const prompt = line.querySelector('.prompt');
    const box = (el) => {
      const b = el.getBoundingClientRect();
      return { top: +b.top.toFixed(1), bottom: +b.bottom.toFixed(1), center: +((b.top + b.bottom) / 2).toFixed(1), h: +b.height.toFixed(1) };
    };
    const c = box(caret), t = box(cmd), pr = box(prompt);
    return {
      lineBox: box(line),
      caret: c,
      cmd: t,
      prompt: pr,
      // 正数 = 光标中心比文字中心更靠上（偏上）；接近 0 表示对齐
      caretVsCmdCenter: +(c.center - t.center).toFixed(1),
      caretVsPromptCenter: +(c.center - pr.center).toFixed(1),
      alignSelf: getComputedStyle(caret).alignSelf,
    };
  });
  console.log(JSON.stringify(r, null, 2));
  await b.close();
})();