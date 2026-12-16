/**
 * 404 页布局测量：检查居中、元素间距、无重叠、移动端适配。
 */
const puppeteer = require('puppeteer-core');
const { findBrowser } = require('./browser.cjs');

(async () => {
  const base = process.argv[2] || 'http://127.0.0.1:8899';
  const b = await puppeteer.launch({
    executablePath: findBrowser(),
    headless: 'new',
    args: ['--no-sandbox'],
  });

  for (const vp of [
    { name: '桌面 1440x900', width: 1440, height: 900 },
    { name: '平板 768x1024', width: 768, height: 1024 },
    { name: '手机 390x844', width: 390, height: 844 },
    { name: '窄屏 320x640', width: 320, height: 640 },
  ]) {
    const p = await b.newPage();
    await p.setViewport({ width: vp.width, height: vp.height });
    await p.goto(base + '/404.html', { waitUntil: 'networkidle0' });
    await new Promise((r) => setTimeout(r, 700));

    const m = await p.evaluate(() => {
      const box = (sel) => {
        const el = document.querySelector(sel);
        if (!el) return null;
        const r = el.getBoundingClientRect();
        return { t: Math.round(r.top), b: Math.round(r.bottom), l: Math.round(r.left), r: Math.round(r.right), w: Math.round(r.width), h: Math.round(r.height) };
      };
      const wrap = box('.wrap');
      const code = box('.code');
      const h1 = box('h1');
      const actions = box('.actions');
      const quick = box('.quick');

      // 元素垂直重叠检测（相邻元素底/顶是否交叠）
      const seq = [code, h1, actions, quick].filter(Boolean);
      let overlaps = 0;
      for (let i = 1; i < seq.length; i++) {
        if (seq[i].t < seq[i - 1].b - 1) overlaps++;
      }

      return {
        docW: document.documentElement.scrollWidth,
        winW: window.innerWidth,
        wrap, code, h1, actions, quick,
        verticalOverlaps: overlaps,
        // 内容是否被裁出视口
        contentBottom: quick ? quick.b : (actions ? actions.b : 0),
        viewportH: window.innerHeight,
      };
    });

    const overflowX = m.docW > m.winW + 1;
    // 居中检查：wrap 左右留白差 < 2px
    const centerDiff = m.wrap ? Math.abs(m.wrap.l - (m.winW - m.wrap.r)) : -1;
    console.log(
      `${vp.name.padEnd(14)} 横向溢出=${overflowX ? '是' : '否'}  居中偏差=${centerDiff}px  垂直重叠=${m.verticalOverlaps}  ` +
        `内容底部=${m.contentBottom}/${m.viewportH}`
    );
    await p.close();
  }
  await b.close();
})();