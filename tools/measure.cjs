/**
 * 布局自检：测量元素盒模型，找出溢出容器/超出视口的元素。
 * 只做验证，不参与部署。
 */
const puppeteer = require('puppeteer-core');
const { findBrowser } = require('./browser.cjs');

(async () => {
  const url = process.argv[2] || 'http://127.0.0.1:8899/index.html';
  const browser = await puppeteer.launch({ executablePath: findBrowser(), headless: 'new', args: ['--no-sandbox'] });
  const page = await browser.newPage();
  await page.setViewport({ width: 1440, height: 900 });
  await page.goto(url, { waitUntil: 'networkidle0' });

  const report = await page.evaluate(() => {
    const out = { viewport: window.innerWidth, docWidth: document.documentElement.scrollWidth, issues: [] };
    const vw = window.innerWidth;

    // 1) 横向溢出：任何元素右边界超出视口
    document.querySelectorAll('body *').forEach((el) => {
      const r = el.getBoundingClientRect();
      if (r.width === 0 || r.height === 0) return;
      const cs = getComputedStyle(el);
      if (cs.position === 'fixed') return;
      if (r.right > vw + 1 || r.left < -1) {
        out.issues.push({
          type: '溢出视口',
          tag: el.tagName.toLowerCase(),
          cls: el.className && el.className.toString().slice(0, 60),
          left: Math.round(r.left),
          right: Math.round(r.right),
          overflowRight: Math.round(r.right - vw),
        });
      }
    });

    // 2) 首屏左右留白是否对称
    const hero = document.querySelector('.hero-grid');
    if (hero) {
      const hr = hero.getBoundingClientRect();
      const term = document.querySelector('.terminal');
      const tr = term && term.getBoundingClientRect();
      out.hero = {
        gridLeft: Math.round(hr.left),
        gridRight: Math.round(hr.right),
        gapToViewportLeft: Math.round(hr.left),
        gapToViewportRight: Math.round(vw - hr.right),
      };
      if (tr) {
        out.hero.terminal = {
          left: Math.round(tr.left),
          right: Math.round(tr.right),
          exceedsGridRight: Math.round(tr.right - hr.right),
        };
      }
    }

    // 3) 浮卡与终端是否重叠（重叠即遮挡正文）
    const cards = [...document.querySelectorAll('.float-card')];
    const termEl = document.querySelector('.terminal');
    if (termEl) {
      const t = termEl.getBoundingClientRect();
      out.cardOverlap = cards.map((c) => {
        const r = c.getBoundingClientRect();
        const ox = Math.max(0, Math.min(r.right, t.right) - Math.max(r.left, t.left));
        const oy = Math.max(0, Math.min(r.bottom, t.bottom) - Math.max(r.top, t.top));
        return { cls: c.className.replace('float-card ', ''), overlapW: Math.round(ox), overlapH: Math.round(oy), area: Math.round(ox * oy) };
      });
    }

    // 3b) 关键：浮卡是否压住真实文字行（这才是"看起来文字被切断"的根因）
    const lines = [...document.querySelectorAll('.term-line, .term-out, .term-bar .term-title')];
    out.textHit = [];
    cards.forEach((c) => {
      const r = c.getBoundingClientRect();
      lines.forEach((ln) => {
        const lr = ln.getBoundingClientRect();
        const ox = Math.max(0, Math.min(r.right, lr.right) - Math.max(r.left, lr.left));
        const oy = Math.max(0, Math.min(r.bottom, lr.bottom) - Math.max(r.top, lr.top));
        if (ox > 2 && oy > 2) {
          out.textHit.push({
            card: c.className.replace('float-card ', ''),
            line: (ln.textContent || '').trim().slice(0, 42),
            hitW: Math.round(ox),
            hitH: Math.round(oy),
          });
        }
      });
    });
    out.textHitCount = out.textHit.length;

    // 4) 文本溢出容器（scrollWidth 超出 clientWidth）
    document.querySelectorAll('h1,h2,h3,h4,p,td,th,.chip,.f-tag').forEach((el) => {
      if (el.scrollWidth > el.clientWidth + 2 && el.clientWidth > 0) {
        out.issues.push({
          type: '文本溢出',
          tag: el.tagName.toLowerCase(),
          cls: el.className && el.className.toString().slice(0, 40),
          text: (el.textContent || '').trim().slice(0, 30),
          scrollW: el.scrollWidth,
          clientW: el.clientWidth,
        });
      }
    });

    return out;
  });

  console.log(JSON.stringify(report, null, 2));
  await browser.close();
})();