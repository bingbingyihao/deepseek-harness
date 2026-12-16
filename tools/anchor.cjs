/**
 * 锚点导航自检：模拟点击导航链接，验证目标标题没有被固定导航遮住。
 */
const puppeteer = require('puppeteer-core');
const { findBrowser } = require('./browser.cjs');

(async () => {
  const url = process.argv[2] || 'http://127.0.0.1:8899/index.html';
  const b = await puppeteer.launch({ executablePath: findBrowser(), headless: 'new', args: ['--no-sandbox'] });
  const p = await b.newPage();
  await p.setViewport({ width: 1440, height: 900 });
  await p.goto(url, { waitUntil: 'networkidle0' });

  // 关键：页面开了 scroll-behavior:smooth，锚点跳转是异步动画，
  // 立刻测量会读到动画中间位置。测量期间强制改成瞬时滚动。
  await p.addStyleTag({ content: 'html{scroll-behavior:auto !important}' });

  const navH = await p.evaluate(() => document.querySelector('.nav').getBoundingClientRect().height);
  const ids = await p.evaluate(() => [...document.querySelectorAll('section[id],header[id]')].map((s) => s.id));

  const results = [];
  for (const id of ids) {
    // 用真实锚点跳转，而不是自己算滚动位置
    await p.evaluate((i) => {
      location.hash = '';
      location.hash = i;
    }, id);
    await new Promise((r) => setTimeout(r, 500));

    const info = await p.evaluate((i) => {
      const sec = document.getElementById(i);
      // 优先取区块自身的 eyebrow/h2，而不是子元素里的 .arch-label
      const own = [...sec.querySelectorAll('.eyebrow, .h2')];
      const first = own.length ? own[0] : null;
      const navEl = document.querySelector('.nav');
      const navBottom = navEl.getBoundingClientRect().bottom;
      const r = first ? first.getBoundingClientRect() : null;
      return {
        id: i,
        navBottom: Math.round(navBottom),
        firstTop: r ? Math.round(r.top) : null,
        firstText: first ? (first.textContent || '').trim().slice(0, 18) : null,
        covered: r ? r.top < navBottom - 1 : null,
      };
    }, id);

    results.push(info);
  }

  console.log('导航高度: ' + navH);
  console.log(JSON.stringify(results, null, 2));
  const bad = results.filter((r) => r.covered);
  console.log(bad.length ? '被遮挡的锚点: ' + bad.map((b) => b.id).join(', ') : '所有锚点标题均可见');
  await b.close();
})();