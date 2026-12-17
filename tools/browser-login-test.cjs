/**
 * 前端登录实测（在服务器上用无头浏览器模拟真实用户）
 *
 * 为什么要这样测：curl 直接打 API 只能证明接口通，
 * 但不能证明「用户在浏览器里点登录能成功」——中间还有
 * 前端构建产物、Nginx 静态托管、路由、以及浏览器自动带的 Origin。
 * 之前遇到的「页面能打开、点登录没反应」正是 curl 测不出来的那类问题。
 *
 * 检查项：
 *   1. 页面是否正常渲染（不是白屏/报错页）
 *   2. 登录表单是否可交互
 *   3. 提交后是否真的进入主界面（而不是停在登录页）
 *   4. 控制台有无报错
 *
 * 安全：不截图、不落任何凭据到磁盘，凭据由环境变量传入。
 */
const puppeteer = require('puppeteer-core');
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const SITE = process.env.HX_SITE || 'https://127.0.0.1:8443/';
const USER = process.env.HX_USER || 'admin';
const PASS = process.env.HX_PASS || '';

(async () => {
  const browser = await puppeteer.launch({
    executablePath: '/usr/bin/chromium-browser',
    headless: 'new',
    args: [
      '--no-sandbox',
      '--disable-dev-shm-usage',
      '--disable-gpu',
      '--ignore-certificate-errors',
      '--font-render-hinting=none',
    ],
  });
  const page = await browser.newPage();
  await page.setViewport({ width: 1600, height: 900 });

  const errors = [];
  page.on('pageerror', (e) => errors.push('PAGEERROR: ' + e.message));
  page.on('console', (m) => {
    if (m.type() === 'error') errors.push('CONSOLE: ' + m.text());
  });
  // 抓失败的请求（4xx/5xx），这是「登录点不动」最直接的证据
  const badReqs = [];
  page.on('response', (r) => {
    if (r.status() >= 400) badReqs.push(`${r.status()} ${r.url()}`);
  });

  try {
    console.log(`打开 ${SITE}`);
    const resp = await page.goto(SITE, { waitUntil: 'networkidle0', timeout: 40000 });
    console.log(`[1] 首页 HTTP ${resp.status()}  标题=${await page.title()}`);

    // 等登录表单出现
    await page.waitForSelector('input', { timeout: 15000 });
    const form = await page.evaluate(() => {
      const ins = [...document.querySelectorAll('input')];
      return {
        inputs: ins.map((i) => i.type),
        hasSubmit: !!document.querySelector('.submit-btn'),
        bodyLen: document.body.innerText.length,
      };
    });
    console.log(`[2] 表单: inputs=${JSON.stringify(form.inputs)} 登录按钮=${form.hasSubmit} 文本长度=${form.bodyLen}`);

    // 填表：Vue 的 v-model 需要派发 input 事件，直接赋值不生效
    await page.evaluate(
      (u, p) => {
        const set = (el, v) => {
          const s = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
          s.call(el, v);
          el.dispatchEvent(new Event('input', { bubbles: true }));
          el.dispatchEvent(new Event('change', { bubbles: true }));
        };
        const ins = [...document.querySelectorAll('input')];
        const uEl = ins.find((i) => i.type === 'text');
        const pEl = ins.find((i) => i.type === 'password');
        if (uEl) set(uEl, u);
        if (pEl) set(pEl, p);
      },
      USER,
      PASS
    );
    await sleep(500);

    console.log('[3] 点击登录…');
    await page.click('.submit-btn');
    await sleep(5000);

    // 判断是否真的进了主界面：登录页的标志是 .submit-btn 还在
    const after = await page.evaluate(() => ({
      stillLogin: !!document.querySelector('.submit-btn'),
      url: location.href,
      bodyLen: document.body.innerText.length,
      // 主界面的特征：出现会话侧栏或输入框
      hasTextarea: !!document.querySelector('textarea'),
      snippet: document.body.innerText.replace(/\s+/g, ' ').slice(0, 120),
    }));

    console.log(`[4] 登录后: 仍在登录页=${after.stillLogin} 有输入框=${after.hasTextarea} 文本长度=${after.bodyLen}`);
    console.log(`    页面片段: ${after.snippet}`);

    if (badReqs.length) {
      console.log('[5] 失败请求:');
      badReqs.slice(0, 6).forEach((r) => console.log('    ' + r));
    } else {
      console.log('[5] 无 4xx/5xx 请求');
    }

    if (errors.length) {
      console.log('[6] 控制台错误:');
      errors.slice(0, 6).forEach((e) => console.log('    ' + e));
    } else {
      console.log('[6] 无控制台错误');
    }

    const pass = !after.stillLogin && after.hasTextarea && resp.status() === 200;
    console.log('\n结论: ' + (pass ? 'PASS — 浏览器登录成功，已进入主界面' : 'FAIL — 登录未成功'));
    process.exit(pass ? 0 : 1);
  } catch (e) {
    console.log('执行出错: ' + e.message);
    process.exit(1);
  } finally {
    await browser.close();
  }
})();