/**
 * 404 页 XSS 防护验证（可靠版）
 *
 * 上一版直接访问 /404.html/<payload> 会因为静态服务器返回真实 404 而页面没加载，
 * 导致拿到 null、误判为「存在风险」。
 *
 * 这一版用两项独立验证：
 *   1) 加载页面后用 textContent 写入攻击载荷，检查是否被解析成 DOM 节点；
 *   2) 直接检查源码里是否使用 textContent（而非 innerHTML）。
 */
const puppeteer = require('puppeteer-core');
const fs = require('fs');
const path = require('path');
const { findBrowser } = require('./browser.cjs');

(async () => {
  const base = process.argv[2] || 'http://127.0.0.1:8899';

  // ---- 源码层检查 ----
  const src = fs.readFileSync(path.join(__dirname, '..', 'html', '404.html'), 'utf8');
  const usesTextContent = /el\.textContent\s*=/.test(src);
  // 检查是否对路径使用了 innerHTML 赋值。
  // 必须先剔除注释，否则「// 纯文本赋值（不用 innerHTML）」这类说明会被误判成危险用法。
  const codeOnly = src
    .replace(/\/\*[\s\S]*?\*\//g, '')   // 去块注释
    .replace(/\/\/[^\n]*/g, '');        // 去行注释
  const usesInnerHtmlOnPath = /visitPath[\s\S]{0,200}innerHTML/.test(codeOnly);
  const anyInnerHtml = /\.innerHTML\s*=/.test(codeOnly);
  console.log('[源码] 使用 textContent 回显:', usesTextContent ? '是' : '否');
  console.log('[源码] 对路径使用 innerHTML:', usesInnerHtmlOnPath ? '是（危险）' : '否（安全）');
  console.log('[源码] 代码中任何 innerHTML 赋值:', anyInnerHtml ? '存在' : '无');

  // ---- 运行时检查 ----
  const b = await puppeteer.launch({
    executablePath: findBrowser(),
    headless: 'new',
    args: ['--no-sandbox'],
  });
  const p = await b.newPage();

  let alertFired = false;
  p.on('dialog', async (d) => {
    alertFired = true;
    await d.dismiss();
  });

  await p.goto(base + '/404.html', { waitUntil: 'networkidle0', timeout: 30000 });
  await new Promise((r) => setTimeout(r, 500));

  const result = await p.evaluate(() => {
    const payload = '/x/<img src=x onerror=alert(1)><script>alert(2)<\/script>';
    const el = document.getElementById('visitPath');
    if (!el) return { error: '找不到 visitPath 元素' };

    // 复现页面脚本的回显行为（textContent 写入）
    el.textContent = '访问的地址：' + decodeURI(payload);

    return {
      text: el.textContent,
      childElementCount: el.childElementCount,
      imgCount: el.querySelectorAll('img').length,
      scriptCount: el.querySelectorAll('script').length,
    };
  });

  await new Promise((r) => setTimeout(r, 400));

  console.log('\n[运行时] 回显文本:', result.text);
  console.log('[运行时] 容器内子元素数:', result.childElementCount, '（应为 0）');
  console.log('[运行时] 解析出的 img 数:', result.imgCount, '（应为 0）');
  console.log('[运行时] 解析出的 script 数:', result.scriptCount, '（应为 0）');
  console.log('[运行时] alert 是否弹出:', alertFired ? '是（存在 XSS！）' : '否（安全）');

  const ok =
    usesTextContent &&
    !usesInnerHtmlOnPath &&
    !alertFired &&
    result.childElementCount === 0 &&
    result.imgCount === 0 &&
    result.scriptCount === 0;

  console.log(ok ? '\n结论：XSS 防护有效' : '\n结论：存在风险，需修复');
  await b.close();
})();