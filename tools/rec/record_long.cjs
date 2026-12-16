/**
 * 演示视频录制（长版）：完整录制一次 agent 任务执行全过程。
 *
 * 与短版的区别：短版是「完成后浏览结果」只有 17 秒；本版从提问开始
 * 一直录到交付，包含真实的思考、工具调用、自检过程，时长数分钟。
 *
 * 【为什么执行期用低频截图（1 帧/3 秒）而不是高频】
 *   之前实测：agent 执行中高频截图（350ms/帧）会把 SSE 长连接拖断，
 *   后端日志出现「连接中断」，agent 提前终止，任务做不完。
 *   降到低频后连接稳定。而执行期的观感本来就不需要高帧率
 *   （画面变化慢），成片时再按需停留即可。
 *
 * 【为什么不并发跑采样器】
 *   同一 page 上并发调用 screenshot() 会互相干扰，导致部分帧损坏或
 *   文件名错乱。因此全程单协程顺序截图。
 *
 * 安全：只读 UI，不进设置页，不出现任何密钥。
 */
const puppeteer = require('puppeteer-core');
const fs = require('fs');
const path = require('path');

const SITE = process.env.HX_SITE || 'https://172.17.198.211/';
const OUT = process.env.HX_OUT || '/tmp/vidL';
const W = 1600;
const H = 900;
const USER = process.env.HX_USER || 'admin';
const PASS = process.env.HX_PASS || '';
const MAX_SEC = parseInt(process.env.HX_MAX_SEC || '300', 10);

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

(async () => {
  if (fs.existsSync(OUT)) fs.rmSync(OUT, { recursive: true, force: true });
  fs.mkdirSync(OUT, { recursive: true });

  const browser = await puppeteer.launch({
    executablePath: '/usr/bin/chromium-browser',
    headless: 'new',
    args: [
      '--no-sandbox',
      '--disable-dev-shm-usage',
      '--disable-gpu',
      '--ignore-certificate-errors',
      '--font-render-hinting=none',
      '--force-color-profile=srgb',
    ],
  });
  const page = await browser.newPage();
  await page.setViewport({ width: W, height: H, deviceScaleFactor: 1 });

  let n = 0;
  const t0 = Date.now();
  const elapsed = () => (Date.now() - t0) / 1000;

  const shot = async () => {
    try {
      const name = 'f' + String(n).padStart(5, '0') + '.jpg';
      await page.screenshot({ path: path.join(OUT, name), type: 'jpeg', quality: 86 });
      n++;
    } catch (e) {
      /* 忽略 */
    }
  };
  const log = (...a) => console.log(`[rec ${elapsed().toFixed(0)}s f${n}]`, ...a);

  // 让对话区贴底，跟随最新输出
  const followBottom = async () => {
    await page.evaluate(() => {
      const cands = [...document.querySelectorAll('[class*="scroll"],[class*="message"],main,.chat')];
      for (const el of cands) {
        if (el.scrollHeight > el.clientHeight + 60) {
          el.scrollTop = el.scrollHeight;
          return;
        }
      }
      window.scrollTo(0, document.body.scrollHeight);
    });
  };

  try {
    // ---------- 登录 ----------
    await page.goto(SITE, { waitUntil: 'networkidle0', timeout: 40000 });
    await sleep(1200);
    await shot();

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
    await sleep(700);
    await shot();
    await page.click('.submit-btn');
    await sleep(5000);
    await shot();
    if (await page.evaluate(() => !!document.querySelector('.submit-btn'))) throw new Error('登录失败');
    log('登录成功');

    // ---------- 新建会话 ----------
    await sleep(1200);
    await page.evaluate(() => {
      const b = document.querySelector('button.new-session');
      if (b) b.click();
    });
    await sleep(3500);
    await shot();
    log('已新建会话');

    // ---------- 输入任务 ----------
    const PROMPT = [
      '请在工作区新建 Java 项目 demo_algo，完成：',
      '1) 实现二分查找、哈希查找、二叉搜索树查找三种算法；',
      '2) 构造 10 万条数据，测量不同规模下的查找耗时；',
      '3) 写单元测试验证三种算法结果一致；',
      '4) 生成《查找算法性能对比分析.md》：实验方法、数据表、复杂度分析、结论。',
      '请实际运行代码得到真实数据，不要编造。',
    ].join('\n');

    await page.evaluate((text) => {
      const ta = document.querySelector('textarea');
      const s = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set;
      s.call(ta, text);
      ta.dispatchEvent(new Event('input', { bubbles: true }));
      ta.dispatchEvent(new Event('change', { bubbles: true }));
      ta.focus();
    }, PROMPT);
    await sleep(2500);
    await shot();
    log('任务已填入');

    // ---------- 发送 ----------
    await page.focus('textarea');
    await page.keyboard.press('Enter');
    await sleep(3000);
    await shot();
    log('已发送');

    // ---------- 全程观察（视频主体） ----------
    // 每 3 秒采一帧；同时检测页面文本长度是否停止增长
    let lastLen = 0;
    let stagnant = 0;
    while (elapsed() < MAX_SEC) {
      await followBottom();
      await shot();
      const st = await page.evaluate(() => document.body.innerText.length);
      if (st === lastLen) stagnant++;
      else stagnant = 0;
      lastLen = st;

      if (elapsed() % 30 < 3) log(`执行中 文本长度=${st} 静止计数=${stagnant}`);

      // 连续 12 次（约 36 秒）无变化，判定任务结束
      if (stagnant >= 12) {
        log('输出长期无变化，判定完成');
        break;
      }
      await sleep(3000);
    }

    // ---------- 收尾：回滚展示产物 ----------
    await sleep(1500);
    await shot();
    log('录制结束');
  } catch (e) {
    log('出错:', e.message);
  } finally {
    await browser.close();
    log('总帧数:', n);
    fs.writeFileSync(path.join(OUT, 'count.txt'), String(n));
  }
})();