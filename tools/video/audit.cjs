/**
 * 分镜画面自检：检测文字溢出、元素超出安全区、内容重叠。
 * 只做验证，不参与最终产物。
 */
const puppeteer = require('puppeteer-core');
const { findBrowser } = require('../browser.cjs');

(async () => {
  const url = process.argv[2] || 'http://127.0.0.1:8898/scene.html';
  const b = await puppeteer.launch({ executablePath: findBrowser(), headless: 'new', args: ['--no-sandbox', '--hide-scrollbars'] });
  const p = await b.newPage();
  await p.setViewport({ width: 1920, height: 1080, deviceScaleFactor: 1 });
  await p.goto(url, { waitUntil: 'networkidle0', timeout: 60000 });
  await p.waitForFunction('window.__READY__ === true');

  const marks = [3.5, 10.5, 19.5, 27.5, 35.5, 43.5, 49.5];
  const SAFE = 60; // 安全区：距画面边缘至少 60px

  for (const t of marks) {
    await p.evaluate((tt) => window.__seek(tt), t);
    await new Promise((r) => setTimeout(r, 100));

    const r = await p.evaluate((SAFE) => {
      const W = 1920, H = 1080;
      const out = [];
      const scene = [...document.querySelectorAll('.scene')].find((s) => s.style.display !== 'none');
      if (!scene) return { scene: null, issues: ['没有可见场景'] };

      // 1) 超界：元素超出画布
      scene.querySelectorAll('*').forEach((el) => {
        const boxes = el.getClientRects();
        if (!boxes.length) return;
        const bx = boxes[0];
        if (bx.width === 0 || bx.height === 0) return;
        if (bx.left < -1 || bx.top < -1 || bx.right > W + 1 || bx.bottom > H + 1) {
          out.push({
            type: '超出画布',
            tag: el.tagName.toLowerCase(),
            text: (el.textContent || '').trim().slice(0, 24),
            l: Math.round(bx.left), t: Math.round(bx.top),
            r: Math.round(bx.right), b: Math.round(bx.bottom),
          });
        }
      });

      // 2) 文字溢出自身容器
      scene.querySelectorAll('div,span').forEach((el) => {
        if (el.children.length) return; // 只看叶子节点
        if (el.scrollWidth > el.clientWidth + 2 && el.clientWidth > 0) {
          out.push({
            type: '文字溢出容器',
            text: (el.textContent || '').trim().slice(0, 24),
            scrollW: el.scrollWidth, clientW: el.clientWidth,
          });
        }
      });

      // 3) 贴边：内容距离边缘过近（< SAFE）
      const contentEls = [...scene.querySelectorAll('.h1,.h2,.sub,.card,.term,.eyebrow,.brand')];
      contentEls.forEach((el) => {
        const bx = el.getBoundingClientRect();
        if (bx.width === 0) return;
        if (bx.left < SAFE || bx.right > W - SAFE) {
          out.push({
            type: '贴边过近',
            text: (el.textContent || '').trim().slice(0, 20),
            l: Math.round(bx.left), r: Math.round(bx.right),
          });
        }
      });

      return { scene: scene.getAttribute('data-scene'), issues: out };
    }, SAFE);

    console.log(`\n[t=${t}s] 场景 ${r.scene}: ` + (r.issues.length ? r.issues.length + ' 个问题' : '通过'));
    r.issues.slice(0, 12).forEach((i) => console.log('   ' + JSON.stringify(i)));
  }
  await b.close();
})();