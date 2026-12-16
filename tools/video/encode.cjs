/**
 * 仅合成视频：把已渲染好的 tools/video/frames/*.jpg 编码成 MP4。
 *
 * 单独拆出来的原因：渲染 1500 帧要 2 分钟，但合成可能因为
 * ffmpeg.exe 被占用（比如 npm install 还在跑）而失败。
 * 拆开后失败只需重跑合成，不用重新渲染。
 */
const { execFileSync } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');

const fps = 30;
const outFile = process.argv[2] || 'html/harness-demo.mp4';
const framesDir = path.join(__dirname, 'frames');

// ffmpeg 解析顺序：
//   1) FFMPEG_PATH 环境变量（最可控，也是别人机器上唯一可靠的指定方式）
//   2) 用户目录下的 ~/bin/ffmpeg（本机实测可用：61MB，带 libx264）
//   3) ffmpeg-static（注意：下载不完整时会是几百 KB 的残包，spawn 会报 EFTYPE）
//   4) PATH 里的 ffmpeg
// 注意：这里刻意不写死某个绝对路径——把个人目录（含用户名）写进仓库会让别人克隆后必然失败。
const CANDIDATES = [
  process.env.FFMPEG_PATH,
  path.join(os.homedir(), 'bin', process.platform === 'win32' ? 'ffmpeg.exe' : 'ffmpeg'),
  (() => {
    try {
      return require('ffmpeg-static');
    } catch (e) {
      return null;
    }
  })(),
  'ffmpeg',
];
let ffmpeg = null;
for (const c of CANDIDATES) {
  if (!c) continue;
  if (c === 'ffmpeg') {
    try {
      execFileSync('ffmpeg', ['-version'], { stdio: 'ignore' });
      ffmpeg = 'ffmpeg';
      break;
    } catch (e) {
      continue;
    }
  }
  // 完整性校验：真实 ffmpeg 有几十 MB，残包只有几百 KB
  if (fs.existsSync(c) && fs.statSync(c).size > 10 * 1024 * 1024) {
    ffmpeg = c;
    break;
  }
}
if (!ffmpeg) {
  console.error('找不到可用的 ffmpeg（需要完整二进制，或用 FFMPEG_PATH 指定）');
  process.exit(1);
}

const files = fs.readdirSync(framesDir).filter((f) => f.endsWith('.jpg'));
console.log(`帧数 ${files.length}，ffmpeg=${ffmpeg}`);

// 校验帧序号连续（缺帧会让视频时长与分镜节奏错位）
const nums = files.map((f) => parseInt(f.slice(1, 6), 10)).sort((a, b) => a - b);
let missing = 0;
for (let i = 0; i < nums.length; i++) if (nums[i] !== i) missing++;
if (missing) {
  console.error('帧序号不连续，终止');
  process.exit(1);
}

try {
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
    { stdio: ['ignore', 'inherit', 'inherit'] }
  );
} catch (e) {
  console.error('合成失败: ' + e.message);
  process.exit(1);
}

const st = fs.statSync(outFile);
console.log(`完成: ${path.resolve(outFile)}  ${(st.size / 1024 / 1024).toFixed(1)} MB  时长约 ${(files.length / fps).toFixed(1)}s`);