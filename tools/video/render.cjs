/**
 * 视频渲染（并行版）
 *
 * 为什么并行：单页面 CDP 抓屏约 1.2s/帧，1500 帧要 20+ 分钟。
 * 开 6 个页面各自负责一段连续帧区间，可把总时间压到 4 分钟以内。
 * 每帧仍由 window.__seek(t) 纯函数计算，因此并行不影响结果一致性。
 *
 * 用法：node tools/video/render.cjs [--fps 30] [--workers 6] [--out html/harness-demo.mp4]
 */
const puppeteer = require('puppeteer-core');
const { execFileSync } = require('child_process');
const fs = require('fs');
const path = require('path');
const { findBrowser } = require('../browser.cjs');

const W = 1920;
const H = 1080;

function arg(name, def) {
  const i = process.argv.indexOf('--' + name);
  return i > -1 && process.argv[i + 1] ? process.argv[i + 1] : def;
}

(async () => {
  const fps = parseInt(arg('fps', '30'), 10);
  const workers = parseInt(arg('workers', '6'), 10);
  const outFile = arg('out', 'harness-demo.mp4');
  const sceneUrl = arg('url', 'http://127.0.0.1:8898/scene.html');
  const framesDir = path.join(__dirname, 'frames');

  let ffmpeg = null;
  try {
    ffmpeg = require('ffmpeg-static');
  } catch (e) {
    /* ignore */
  }
  if (!ffmpeg || !fs.existsSync(ffmpeg)) {
    try {
      execFileSync('ffmpeg', ['-version'], { stdio: 'ignore' });
      ffmpeg = 'ffmpeg';
    } catch (e) {
      console.error('找不到 ffmpeg');
      process.exit(1);
    }
  }

  if (fs.existsSync(framesDir)) fs.rmSync(framesDir, { recursive: true, force: true });
  fs.mkdirSync(framesDir, { recursive: true });

  const browser = await puppeteer.launch({
    executablePath: findBrowser(),
    headless: 'new',
    args: [
      '--no-sandbox',
      '--disable-dev-shm-usage',
      '--force-color-profile=srgb',
      '--hide-scrollbars',
      '--disable-gpu',
    ],
  });

  // 先开一个页面读总时长
  const probe = await browser.newPage();
  await probe.setViewport({ width: W, height: H, deviceScaleFactor: 1 });
  await probe.goto(sceneUrl, { waitUntil: 'networkidle0', timeout: 60000 });
  await probe.waitForFunction('window.__READY__ === true', { timeout: 20000 });
  const total = await probe.evaluate(() => window.__TOTAL__);
  await probe.close();

  const frameCount = Math.round(total * fps);
  console.log(`总时长 ${total}s，${fps}fps，共 ${frameCount} 帧，${workers} 路并行`);

  const per = Math.ceil(frameCount / workers);
  const t0 = Date.now();
  let doneTotal = 0;

  async function worker(from, to) {
    const page = await browser.newPage();
    await page.setViewport({ width: W, height: H, deviceScaleFactor: 1 });
    await page.goto(sceneUrl, { waitUntil: 'networkidle0', timeout: 60000 });
    await page.waitForFunction('window.__READY__ === true', { timeout: 20000 });

    const client = await page.target().createCDPSession();
    await client.send('Page.enable');

    for (let i = from; i < to; i++) {
      const t = i / fps;
      await page.evaluate((tt) => window.__seek(tt), t);
      const { data } = await client.send('Page.captureScreenshot', {
        format: 'jpeg',
        quality: 92,
        captureBeyondViewport: false,
      });
      fs.writeFileSync(path.join(framesDir, 'f' + String(i).padStart(5, '0') + '.jpg'), Buffer.from(data, 'base64'));

      doneTotal++;
      if (doneTotal % 30 === 0) {
        const el = (Date.now() - t0) / 1000;
        const eta = (el / doneTotal) * (frameCount - doneTotal);
        process.stdout.write(`\r  ${doneTotal}/${frameCount} 帧  已用 ${el.toFixed(0)}s  剩余约 ${eta.toFixed(0)}s   `);
      }
    }
    await page.close();
  }

  const tasks = [];
  for (let w = 0; w < workers; w++) {
    const from = w * per;
    const to = Math.min(from + per, frameCount);
    if (from >= to) break;
    tasks.push(worker(from, to));
  }
  await Promise.all(tasks);
  console.log('');

  await browser.close();

  // 校验帧完整性：缺帧会让视频时长与音画节奏对不上
  const files = fs.readdirSync(framesDir).filter((f) => f.endsWith('.jpg'));
  console.log(`实际产出 ${files.length} 帧（期望 ${frameCount}）`);
  if (files.length !== frameCount) {
    console.error('帧数不一致，终止合成');
    process.exit(1);
  }

  console.log('合成视频…');
  execFileSync(
    ffmpeg,
    [
      '-y',
      '-framerate', String(fps),
      '-i', path.join(framesDir, 'f%05d.jpg'),
      '-c:v', 'libx264',
      '-preset', 'slow',
      '-crf', '20',
      '-pix_fmt', 'yuv420p',
      '-movflags', '+faststart',
      outFile,
    ],
    { stdio: ['ignore', 'pipe', 'pipe'] }
  );

  const st = fs.statSync(outFile);
  console.log(
    `完成: ${path.resolve(outFile)}  ${(st.size / 1024 / 1024).toFixed(1)} MB  总耗时 ${((Date.now() - t0) / 1000).toFixed(0)}s`
  );
})();