/**
 * 冒烟测试：确认服务器上的无头 Chromium 能启动并打开 HTTPS 站点（自签名证书）。
 *
 * 踩过的坑，记录下来避免重复：
 *   1. puppeteer 24 已经没有 page.setIgnoreHTTPSErrors()，调用会静默无效；
 *      在 goto 的 options 里写 ignoreHTTPSErrors 也无效。
 *      → 正确做法是在 launch 的 args 里加 --ignore-certificate-errors。
 *   2. root 下必须 --no-sandbox，否则 Chromium 起不来。
 *   3. 中文要能渲染，需系统已装中文字体（否则全是方框）。
 */
const puppeteer = require('puppeteer-core');

(async () => {
  const browser = await puppeteer.launch({
    executablePath: '/usr/bin/chromium-browser',
    headless: 'new',
    args: [
      '--no-sandbox',
      '--disable-dev-shm-usage',
      '--disable-gpu',
      '--ignore-certificate-errors',
      '--ignore-certificate-errors-spki-list',
      '--disable-web-security',
    ],
  });
  const page = await browser.newPage();
  await page.setViewport({ width: 1600, height: 900 });

  const resp = await page.goto('https://127.0.0.1/', {
    waitUntil: 'networkidle0',
    timeout: 30000,
  });

  console.log('HTTP status:', resp.status());
  console.log('title:', await page.title());

  const info = await page.evaluate(() => ({
    len: document.body.innerText.length,
    snippet: document.body.innerText.replace(/\s+/g, ' ').slice(0, 100),
    // 检查中文字体是否真的渲染出来（宽度对比法过于复杂，这里只取文本）
  }));
  console.log('文本长度:', info.len);
  console.log('片段:', JSON.stringify(info.snippet));

  await page.screenshot({ path: '/tmp/smoke.png' });
  console.log('截图已存 /tmp/smoke.png');

  await browser.close();
})();