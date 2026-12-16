/**
 * 滚动条样式自检：确认 WebKit 滚动条规则生效（宽度变化 + 滑块颜色非默认）。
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
    const rules = [];
    for (const sheet of document.styleSheets) {
      let list;
      try { list = sheet.cssRules; } catch (e) { continue; }
      for (const rule of list) {
        if (rule.selectorText && rule.selectorText.includes('scrollbar')) {
          rules.push({ sel: rule.selectorText, css: rule.style.cssText.slice(0, 110) });
        }
      }
    }
    return {
      count: rules.length,
      rules,
      // 滚动条实际占用宽度：文档宽 - 客户端宽
      scrollbarWidth: window.innerWidth - document.documentElement.clientWidth,
      pageHeight: document.body.scrollHeight,
    };
  });

  console.log(JSON.stringify(r, null, 2));
  await b.close();
})();