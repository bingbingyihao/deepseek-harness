# tools · 发布物料生成工具

这里放的是**生成官网演示物料**的一次性工具，不属于产品运行时，也不参与后端/前端构建。
产物已提交到 `html/`（`index.html` / `404.html` / `harness-demo.mp4` / `demo-poster.jpg`），
因此**日常开发不需要跑这里的任何脚本**。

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
  shoot.cjs          官网整页分屏截图
  measure.cjs        官网布局测量：溢出、浮卡压字、左右留白
  anchor.cjs         官网锚点导航：标题是否被固定导航遮挡
  caret.cjs          终端光标垂直对齐检查
  zoom.cjs           终端区域高清截图
  scrollbar.cjs      滚动条样式是否生效
  browser.cjs        浏览器可执行文件探测（跨平台，各脚本共用）
  check-404.cjs      404 页渲染自检：标题、链接、溢出、JS 错误
  check-404-xss.cjs  404 页 XSS 防护验证（路径回显是否安全）
  check-404-layout.cjs 404 页多视口布局检查
```

## 为什么视频用「逐帧渲染」而不是录屏

录屏依赖真实时钟：机器一卡就掉帧、动画节奏会抖，而且没法精确重跑某一帧。
这里把整个 50 秒动画写成纯函数 `window.__seek(t)`（`scene.html` 里），
`t` 一确定画面就唯一确定，所以：

- 可以**并行**渲染（`render.cjs` 开 8 个页面各渲一段），把 1500 帧从 20 分钟压到 2 分钟；
- 任意一帧可单独重渲，改了文案不用整段重来；
- 产物稳定，同样的输入永远得到同样的视频。

## 用法

需要 Node 18+ 与本机 Edge（脚本里用 `puppeteer-core` 驱动，不下载 Chromium）。

```bash
# 1. 起本地静态服务（两个端口分别对应官网与视频舞台）
cd html && python -m http.server 8899 --bind 127.0.0.1
cd tools/video && python -m http.server 8898 --bind 127.0.0.1

# 2. 渲染并合成视频
node tools/video/render.cjs --fps 30 --workers 8 --out html/harness-demo.mp4

# 若渲染已完成、只是合成失败，可单独重跑（不必重新渲染）
node tools/video/encode.cjs html/harness-demo.mp4

# 3. 抽封面图
ffmpeg -y -i html/harness-demo.mp4 -vf "select=eq(n\,75)" -frames:v 1 html/demo-poster.jpg
```

## 依赖说明

- `puppeteer-core`：驱动本机已装的 Edge/Chrome，**不下载 Chromium**。
  装法：`npm i puppeteer-core`（可装在 `tools/` 下，避免污染根目录）。
- `ffmpeg`：`encode.cjs` 按 `FFMPEG_PATH` → 本机常见路径 → `ffmpeg-static` → `PATH` 的顺序查找，
  并会校验体积（>10MB），因为 `ffmpeg-static` 下载中断会留下几百 KB 的残包，
  执行时报 `EFTYPE` 而不是「找不到文件」，很容易误判。

## 改文案后要做什么

1. 改 `tools/video/scene.html` 里对应场景的文字；
2. 重跑 `render.cjs`（或只重渲受影响的时间段）；
3. 重跑 `encode.cjs` 合成；
4. 重新抽封面 `demo-poster.jpg`；
5. 用 `audit-demo.cjs` / `measure.cjs` / `anchor.cjs` 复验官网。

## 部署到 OSS（静态站）

`html/` 是完整的发布目录，共 4 个文件：

```
html/index.html          官网首页
html/404.html            404 页（与首页同一套视觉）
html/harness-demo.mp4    演示视频
html/demo-poster.jpg     视频封面
```

**OSS 上的两个必配项**（少一个就会出问题）：

| 配置 | 位置 | 值 | 不配会怎样 |
| --- | --- | --- | --- |
| 静态网站托管 · 默认首页 | bucket → 数据管理 → 静态页面 | `index.html` | 访问 `/` 返回 403（根路径被当成 ListObjects，公共读桶无该权限） |
| 静态网站托管 · 默认 404 页 | 同上 | `404.html` | 访问不存在的路径时显示 OSS 的原始 XML 报错 |

> 关于那个经典的 403：错误信息是 `The bucket you access does not belong to you.`
> 它**与归属无关**，是 OSS 为避免暴露桶存在性而给的模糊提示。
> 真正的判断依据是：`/index.html` 能返回 200 就说明桶、区域、权限、域名绑定全都正常。

若想确认部署是否正常，直接看这两个响应：

```bash
curl -s -o /dev/null -w "%{http_code} %{content_type}\n" https://<你的域名>/
curl -s -o /dev/null -w "%{http_code} %{content_type}\n" -H "Range: bytes=0-1023" https://<你的域名>/harness-demo.mp4
# 期望：200 text/html  和  206 video/mp4
```