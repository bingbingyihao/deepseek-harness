# tools · 演示视频生成

这里只保留**官网演示视频**的生成工具，不属于产品运行时，也不参与后端/前端构建。

产物已提交到 `html/`（`index.html` / `404.html` / `harness-agent-demo.mp4` 等），
因此**日常开发不需要跑这里的任何脚本**。

> 大部分曾用于调试的校验脚本（官网布局测量、SSE 录制、安装脚本结构检查等）
> 已在收尾时清理掉。它们只在开发当时有意义，留在仓库里只会增加维护负担。

## 目录

```
tools/
  video/
    scene.html       视频分镜「舞台」页（1920x1080，JS 时间轴驱动）
    render.cjs       并行逐帧渲染 -> tools/video/frames/*.jpg
    encode.cjs       frames -> MP4（可单独重跑，不用重新渲染）
    check.cjs        抽取关键帧截图，人工核对分镜
    audit.cjs        分镜检查：超界/溢出/贴边
    audit-demo.cjs   官网视频区块检查：封面、播放键居中、标签对齐
    verify-site.cjs  官网视频资源加载检查
    shot-demo.cjs    单独截取视频区块
```

## 为什么视频用「逐帧渲染」而不是录屏

录屏依赖真实时钟：机器一卡就掉帧、动画节奏会抖，而且没法精确重跑某一帧。
这里把整个动画写成纯函数 `window.__seek(t)`（`scene.html` 里），
`t` 一确定画面就唯一确定，所以：

- 可以**并行**渲染（`render.cjs` 开多个页面各渲一段），大幅缩短耗时；
- 任意一帧可单独重渲，改了文案不用整段重来；
- 产物稳定，同样的输入永远得到同样的视频。

## 用法

需要 Node 18+ 与本机 Edge/Chrome（脚本用 `puppeteer-core` 驱动，不下载 Chromium）。

```bash
# 安装依赖（在项目根目录）
npm i puppeteer-core

# 1. 起本地静态服务
cd html && python -m http.server 8899 --bind 127.0.0.1
cd tools/video && python -m http.server 8898 --bind 127.0.0.1

# 2. 渲染并合成视频
node tools/video/render.cjs --fps 30 --workers 8 --out html/harness-demo.mp4

# 若渲染已完成、只是合成失败，可单独重跑
node tools/video/encode.cjs html/harness-demo.mp4

# 3. 抽封面图
ffmpeg -y -i html/harness-demo.mp4 -vf "select=eq(n\,75)" -frames:v 1 html/demo-poster.jpg
```

## 改文案后要做什么

1. 改 `tools/video/scene.html` 里对应场景的文字；
2. 重跑 `render.cjs`（或只重渲受影响的时间段）；
3. 重跑 `encode.cjs` 合成；
4. 重新抽封面 `demo-poster.jpg`。

> 说明：`html/harness-agent-demo.mp4`（agent 实际使用演示）是在真实服务器上
> 用浏览器自动化录制的，不由此目录生成。