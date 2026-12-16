/**
 * 官网视频区块自检：确认视频能真正加载、尺寸正确、封面可用、无遮挡。
 */
const puppeteer = require('puppeteer-core');
const { findBrowser } = require('../browser.cjs');

(async () => {
  const url = process.argv[2] || 'http://127.0.0.1:8899/index.html';
  const b = await puppeteer.launch({ executablePath: findBrowser(), headless: 'new', args: ['--no-sandbox'] });
  const p = await b.newPage();
  await p.setViewport({ width: 1440, height: 900 });

  const failed = [];
  p.on('requestfailed', (r) => failed.push(r.url() + ' :: ' + (r.failure() || {}).errorText));
  p.on('response', (r) => {
    if (r.status() >= 400) failed.push(r.url() + ' :: HTTP ' + r.status());
  });

  await p.goto(url, { waitUntil: 'networkidle0', timeout: 40000 });

  // 滚动到视频区块，确保它进入视口（部分浏览器懒加载媒体需要可见）
  await p.evaluate(() => document.getElementById('demo').scrollIntoView());
  await new Promise((r) => setTimeout(r, 800));

  const info = await p.evaluate(async () => {
    const v = document.getElementById('demoVideo');
    if (!v) return { error: '找不到 video 元素' };

    // 等 metadata 就位（最多 8 秒）
    if (v.readyState < 1) {
      await new Promise((res) => {
        const done = () => res();
        v.addEventListener('loadedmetadata', done, { once: true });
        setTimeout(done, 8000);
      });
    }

    const r = v.getBoundingClientRect();
    return {
      readyState: v.readyState,          // >=1 表示元数据已加载
      duration: isFinite(v.duration) ? +v.duration.toFixed(2) : v.duration,
      videoWidth: v.videoWidth,
      videoHeight: v.videoHeight,
      displayW: Math.round(r.width),
      displayH: Math.round(r.height),
      aspect: +(r.width / r.height).toFixed(4),
      poster: v.getAttribute('poster'),
      frameClass: document.getElementById('demoFrame').className,
      errorCode: v.error ? v.error.code : null,
    };
  });

  console.log(JSON.stringify(info, null, 2));
  console.log('16:9 期望 aspect=1.7778');

  const bad = failed.filter((f) => !f.includes('favicon'));
  console.log(bad.length ? '资源错误:\n' + bad.join('\n') : '资源加载正常（无 4xx/失败请求）');

  await b.close();
})();