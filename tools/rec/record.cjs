/**
 * 演示视频录制：真实部署的 Harness 跑「排序算法对比报告 + 论文」场景。
 *
 * 采集策略：不录屏，改为「固定节奏截帧 + ffmpeg 合成」。
 *   录屏在 headless 下帧率不稳；按固定间隔截帧再用 ffmpeg 合成，
 *   时长与观感可控且可重复。
 *
 * 踩坑记录（都已验证，别再走弯路）：
 *   1. puppeteer 24 无 setIgnoreHTTPSErrors()，自签名证书用
 *      launch 参数 --ignore-certificate-errors。
 *   2. 登录框是 Vue v-model，page.type() 偶发不触发 input，
 *      改为直接写 value + 派发 input/change 事件。
 *   3. 后端 LocalAccessFilter 校验 Origin，需把实际访问地址加入
 *      HARNESS_CORS_ALLOWED_ORIGINS，否则报「非法的 Origin 来源」。
 *   4. 阿里云 EIP 不能本机自环，必须用内网 IP 打开站点。
 *   5. 【本文件修正】发送消息在桌面端是 **Enter 键**，
 *      composer-icon-btn 是「+」等辅助按钮，点它不会发送。
 *
 * 安全约束：全程停在对话页，不进模型配置/对象存储/图片识别，
 * 不出现 API Key / Base URL / AK/SK。口令来自环境变量，不打印。
 */
const puppeteer = require('puppeteer-core');
const fs = require('fs');
const path = require('path');

// 站点地址与账号口令全部走环境变量：
// 不把具体服务器 IP / 口令写进仓库，避免泄露部署环境。
//   HX_SITE  例：https://127.0.0.1/（本机自测）或 https://<你的服务器IP>/
//   HX_USER / HX_PASS  登录凭据
const SITE = process.env.HX_SITE || 'https://127.0.0.1/';
const OUT_DIR = '/tmp/rec_frames';
const W = 1600;
const H = 900;
const USER = process.env.HX_USER || 'admin';
const PASS = process.env.HX_PASS || '';

// 演示任务：要求产出代码 + 对比报告 + 论文，能充分展示多步工具调用
const PROMPT = [
  '请做一个排序算法实验，在工作区输出这些成果：',
  '1) 用 Java 实现冒泡、插入、快速、归并四种排序；',
  '2) 在 1000/5000/20000/50000 四个规模下测量耗时；',
  '3) 生成《排序算法性能对比报告.md》：含实验方法、数据表格、结论分析；',
  '4) 生成《排序算法复杂度与实测差异探讨论文.md》：含摘要、方法、结果、讨论。',
  '完成后列出生成的文件。',
].join('\n');

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function ensureDir(p) {
  if (fs.existsSync(p)) fs.rmSync(p, { recursive: true, force: true });
  fs.mkdirSync(p, { recursive: true });
}

(async () => {
  ensureDir(OUT_DIR);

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

  let frame = 0;
  let capturing = false;
  let stop = false;

  const sampler = (async () => {
    while (!stop) {
      if (capturing) {
        const name = 'f' + String(frame).padStart(5, '0') + '.jpg';
        try {
          await page.screenshot({ path: path.join(OUT_DIR, name), type: 'jpeg', quality: 90 });
          frame++;
        } catch (e) {
          /* 导航瞬间失败，跳过 */
        }
      }
      await sleep(350);
    }
  })();

  const log = (...a) => console.log('[rec]', ...a);
  const marks = {};

  try {
    // ---------- 登录 ----------
    await page.goto(SITE, { waitUntil: 'networkidle0', timeout: 40000 });
    capturing = true;
    await sleep(1600);

    await page.evaluate(
      (u, p) => {
        const setVal = (el, v) => {
          const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
          setter.call(el, v);
          el.dispatchEvent(new Event('input', { bubbles: true }));
          el.dispatchEvent(new Event('change', { bubbles: true }));
        };
        const inputs = [...document.querySelectorAll('input')];
        const uEl = inputs.find((i) => i.type === 'text');
        const pEl = inputs.find((i) => i.type === 'password');
        if (uEl) setVal(uEl, u);
        if (pEl) setVal(pEl, p);
      },
      USER,
      PASS
    );
    await sleep(800);
    await page.click('.submit-btn');
    await sleep(5000);
    if (await page.evaluate(() => !!document.querySelector('.submit-btn'))) throw new Error('登录失败');
    log('登录成功');
    marks.login = frame;

    // ---------- 新建会话 ----------
    await sleep(2200);
    await page.evaluate(() => {
      const b = document.querySelector('button.new-session');
      if (b) b.click();
    });
    await sleep(3800);
    await page.screenshot({ path: '/tmp/rec_new_session.png' });
    marks.ready = frame;
    log('已进入新会话');

    // ---------- 输入任务 ----------
    await page.evaluate((text) => {
      const ta = document.querySelector('textarea');
      const setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set;
      setter.call(ta, text);
      ta.dispatchEvent(new Event('input', { bubbles: true }));
      ta.dispatchEvent(new Event('change', { bubbles: true }));
      ta.focus();
    }, PROMPT);
    await sleep(2200);
    marks.typed = frame;

    // ---------- 发送：桌面端 Enter ----------
    await page.focus('textarea');
    await page.keyboard.press('Enter');
    marks.sent = frame;
    log('已按 Enter 发送');

    // 立即确认是否真的发出去了（输入框应被清空 / 出现用户气泡）
    await sleep(3000);
    const sentOk = await page.evaluate(() => {
      const ta = document.querySelector('textarea');
      return {
        taEmpty: !ta || ta.value.trim() === '',
        bodyLen: document.body.innerText.length,
      };
    });
    log('发送后状态:', JSON.stringify(sentOk));
    if (!sentOk.taEmpty) {
      log('输入框未清空，尝试 Ctrl+Enter');
      await page.keyboard.down('Control');
      await page.keyboard.press('Enter');
      await page.keyboard.up('Control');
      await sleep(2000);
    }

    // ---------- 观察执行 ----------
    for (let i = 0; i < 18; i++) {
      await sleep(10000);
      const st = await page.evaluate(() => document.body.innerText.replace(/\s+/g, ' ').length);
      log(`第 ${i + 1} 段，页面文本长度 ${st}`);
      if (i === 1) await page.screenshot({ path: '/tmp/rec_run_20s.png' });
      if (i === 5) await page.screenshot({ path: '/tmp/rec_run_60s.png' });
      if (i === 11) await page.screenshot({ path: '/tmp/rec_run_120s.png' });
      if (i === 17) await page.screenshot({ path: '/tmp/rec_run_180s.png' });
    }
    marks.done = frame;

    await sleep(2500);
  } catch (e) {
    log('出错:', e.message);
    await page.screenshot({ path: '/tmp/rec_error.png' }).catch(() => {});
  } finally {
    stop = true;
    await sampler.catch(() => {});
    await browser.close();
    fs.writeFileSync(path.join(OUT_DIR, 'marks.json'), JSON.stringify(marks, null, 2));
    log('采集帧数:', frame);
    log('标记:', JSON.stringify(marks));
  }
})();