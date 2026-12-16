/**
 * 视频区块布局自检（不依赖图片识别服务）：
 * 检查封面是否真的渲染出画面、播放按钮是否居中、标签是否在一行内对齐。
 */
const puppeteer = require('puppeteer-core');
const { findBrowser } = require('../browser.cjs');

(async () => {
  const b = await puppeteer.launch({ executablePath: findBrowser(), headless: 'new', args: ['--no-sandbox'] });
  const p = await b.newPage();
  await p.setViewport({ width: 1440, height: 1000 });
  await p.goto(process.argv[2] || 'http://127.0.0.1:8899/index.html', { waitUntil: 'networkidle0' });
  await p.evaluate(() => document.getElementById('demo').scrollIntoView({ block: 'center' }));
  await new Promise((r) => setTimeout(r, 1500));

  const r = await p.evaluate(async () => {
    const frame = document.getElementById('demoFrame');
    const v = document.getElementById('demoVideo');
    const play = document.getElementById('demoPlay');
    const facts = [...document.querySelectorAll('.demo-fact')];

    // 等封面图真正解码完成
    if (v.readyState < 1) {
      await new Promise((res) => {
        v.addEventListener('loadedmetadata', res, { once: true });
        setTimeout(res, 6000);
      });
    }

    const fb = frame.getBoundingClientRect();
    const vb = v.getBoundingClientRect();
    const pb = play.getBoundingClientRect();

    return {
      // 播放按钮中心 vs 视频中心
      playCenterOffset: {
        x: +(pb.left + pb.width / 2 - (vb.left + vb.width / 2)).toFixed(1),
        y: +(pb.top + pb.height / 2 - (vb.top + vb.height / 2)).toFixed(1),
      },
      // 视频是否在 frame 内部（不溢出）
      videoInsideFrame: vb.left >= fb.left - 1 && vb.right <= fb.right + 1,
      videoSize: { w: Math.round(vb.width), h: Math.round(vb.height) },
      // 兜底提示是否误显示
      fallbackShown: frame.classList.contains('no-video'),
      // 要点标签：是否同一行 + 高度一致
      facts: facts.map((f) => {
        const b = f.getBoundingClientRect();
        return { text: f.textContent.trim(), top: Math.round(b.top), h: Math.round(b.height) };
      }),
      factsSameRow: new Set(facts.map((f) => Math.round(f.getBoundingClientRect().top))).size === 1,
      readyState: v.readyState,
      videoWidth: v.videoWidth,
    };
  });

  console.log(JSON.stringify(r, null, 2));
  const ok =
    Math.abs(r.playCenterOffset.x) < 2 &&
    Math.abs(r.playCenterOffset.y) < 2 &&
    r.videoInsideFrame &&
    !r.fallbackShown &&
    r.readyState >= 1 &&
    r.videoWidth > 0;
  console.log(ok ? '视频区块检查通过' : '存在需要修复的问题');
  await b.close();
})();