# DeepSeek Harness 优化修复计划

> 背景：对后端 / 桌面端 / 前端做了一轮安全与功能缺陷审查（详见对话记录）。
> 本文档按优先级分阶段列出问题与处置状态。**格式检查与功能测试由人工执行**，
> 每阶段改完后跑一次格式化与冒烟测试再进入下一阶段。

图例：✅ 已完成　⏳ 待实施

---

## 阶段 1：已验证失效的功能点（优先修）

| # | 位置 | 问题 | 处置 | 状态 |
|---|------|------|------|------|
| 1.1 | `desktop/boot/error.html` | 页面缺少 `configure` 元素，脚本对 `null.style` 操作抛 TypeError，导致 backend/mysql 错误页的“重试/退出”按钮永不绑定、全部失效 | 补上 configure 按钮并提前绑定事件、判空保护 | ✅ |
| 1.2 | `frontend/src/components/FileEditor.vue` | 活动栏“回到对话”调用了未定义的 `goChat`，点击即抛错；连点同一文件可产生重复标签 | 补充 `goChat`（关闭本标签页，兜底回首页，dirty 文件先确认）；`openFile` 增加在途去重 + 目录版本号，丢弃过期读取 | ✅ |
| 1.3 | `frontend/src/components/Composer.vue` | 回车发送无 IME 组合态判断，中文输入法确认候选词会误发送 | `handleKeydown` 增加 `e.isComposing / keyCode===229` 守卫 | ✅ |
| 1.4 | `frontend/src/App.vue` | ① 发送竞态：`sending` 在 `await ensureSession()` 之后才置位，首会话窗口内可双发；② 停止兜底 3s 定时器不清理，可能误杀下一轮请求；③ 切会话/清空/删除未断开旧流，旧流回写孤儿对象且 `sending` 卡死 | 引入 `sendSeq` 序号 + 停止兜底定时器句柄 + `stopLocalStream()`（切会话/清空/删除时统一调用），`onSend` 同步置位 | ✅ |
| 1.5 | `frontend/src/App.vue` `loadMessages` | 加载失败时无 catch：消息列表残留上一会话内容（跨会话数据可见），且产生 unhandled rejection | catch 内清空列表并复位轮询/续播状态 | ✅ |
| 1.6 | `frontend/src/utils/modal.js` | `confirmDialog` 只存一个 resolve，连点（如双击删除）时旧 Promise 永不 settle、调用方挂死 | 弹窗已打开时新请求直接返回 false（单飞） | ✅ |
| 1.7 | `desktop/main.js` | 上一轮导航策略引入回归：`window.open` 新建的编辑器子窗口初始为 about:blank，首次加载被 `will-navigate` 误判为外链丢给系统浏览器、Electron 窗口空白 | `will-navigate` 增加"约空白首载放行"：仅当新窗口仍在 about:blank 且目标为本机应用地址时允许 | ✅ |

## 阶段 2：后端命令执行可靠性

| # | 位置 | 问题 | 处置 | 状态 |
|---|------|------|------|------|
| 2.1 | `backend/.../tool/RunCommandTool.java` | 前台 `run_command` 先 `waitFor` 再读输出：stdout 管道无人抽干，输出超缓冲（Windows 上很小）时子进程阻塞写、无法退出，合法大输出命令被 30s 超时误杀 | 启动独立读取线程边执行边采集（有界滚动保留 MAX_RAW_BYTES），进程结束后 join 再统一解码 | ✅ |
| 2.2 | `backend/.../common/GlobalExceptionHandler.java` | 所有 `BizException` 一律回 HTTP 400，404/409/429 语义只在 body | 按 `e.getCode()` 映射 HTTP 状态码 | ✅ |
| 2.3 | `frontend/src/api/index.js` | ① `request()` 丢失 `code/status`、空 body 直接抛错；② SSE 解析只认 `\n\n`（CRLF 全丢）、流结束残留尾部 buffer 不处理、handler 抛错未取消 reader | ① 错误对象挂 `err.code/err.status`、body 判空；② 归一化换行 + 收尾解析残帧 + finally 取消 reader | ✅ |

## 阶段 3：桌面端安全加固

| # | 位置 | 问题 | 处置 | 状态 |
|---|------|------|------|------|
| 3.1 | `desktop/lib/proxy.js` | ① 静态路径用 `startsWith` 前缀判断越界（边界 bug）；② 无入站 Host 校验（DNS rebinding 面）；③ 无 Cookie 时仍透传客户端自带 `x-harness-token`；④ 令牌 Cookie 对 4xx/5xx 与静态资源无条件下发 | ① 改 `path.relative` 判越界；② 入站 Host 白名单（127.0.0.1/localhost/[::1] + 实际端口）；③ 无 Cookie 即删除该头；④ Cookie 仅随成功的 HTML 与 2xx/3xx 的 /api 下发 | ✅ |
| 3.2 | `desktop/main.js` | ① 导航/开窗策略只挡非本地 http(s)，`file:`/自定义协议放行且本地白名单不校验端口；② 窗口未显式声明 `sandbox/webSecurity/webviewTag`；③ IPC handler 无 sender 校验（含明文密钥下发）；④ `boot:retry` 连点可并发双拉后端；⑤ 生产菜单含 DevTools；⑥ `startProxyServer` 失败无兜底（unhandledRejection）；⑦ `mysqlHost` 未做字符集校验（可注入 JDBC URL） | ① 默认拒绝 + 精确同源（协议+端口）放行；② 显式加固；③ senderFrame 白名单；④ boot in-flight 锁；⑤ 仅 dev 显示 DevTools；⑥ try/catch → 错误页；⑦ 字符集白名单 | ✅ |
| 3.3 | `desktop/lib/backend.js` | child / logStream 无 `error` 监听（spawn 失败 uncaughtException）；`stopBackend` 先 end 日志流再 taskkill（EPIPE 面） | 补 error 监听；先杀进程树、后收日志流 | ✅ |
| 3.4 | `desktop/lib/env-check.js` | `checkJava` 无超时、不看退出码（误报“版本过低”） | 加 10s 超时 + 按退出码判定 | ✅ |
| 3.5 | `desktop/lib/settings.js` | 非原子写（写一半崩溃损坏文件）；JSON 解析失败静默用默认值覆盖原配置 | 临时文件 + rename 原子写；损坏时先改名备份再回退默认 | ✅ |

## 阶段 4：纵深与体验（相对低风险，可后续逐项做）

| # | 位置 | 建议 | 状态 |
|---|------|------|------|
| 4.1 | `frontend/src/utils/theme.js` | `localStorage` 读取加 try/catch，避免隐私模式/禁用存储时启动崩溃 | ✅ |
| 4.2 | `frontend/src/utils/markdown.js` | `//host` 协议相对链接并入 external 分支（`target=_blank` + `rel=noopener`）；渲染的 `<img>` 加 `referrerpolicy="no-referrer"`；DOMPurify 显式 `FORBID_ATTR:['style']` | ✅ |
| 4.3 | `frontend/index.html` | 补 CSP meta（script-src 'self' / object-src 'none' / frame-ancestors 'none' 等，兼容 dev HMR 的 ws） | ✅ |
| 4.4 | 前端 + `ProviderService` / `ObjectStorageService` / DTO | “清空已配置 Key”语义：新增 `clearApiKey/clearAccessKey/clearSecretKey` 标记，前端编辑态提供显式“清除”入口（留空不变 vs 清空不再混淆） | ✅ |
| 4.4b | `backend` / schema | 密钥明文落库（provider api_key / S3 key / MCP env-headers）：单机本地场景可接受，待评估列加密或密钥托管 | ⏳（待专项） |
| 4.5 | 全局 | 工具执行审计日志（会话/工具/参数摘要/耗时/结果） | ✅ |
| 4.5b | 全局 | `chat_message` 无限增长（长会话膨胀）、SSE 续播无客户端空闲看门狗、流式渲染 O(n²) | ⏳（单项评估后实施） |
| 4.6 | `frontend` | SettingsDialog 每次打开重新拉取（不再永久缓存）；Sidebar 底部连接状态定时轻量探测（断连变红并提示“未连接”） | ✅ |
| 4.7 | 隐私 | 工作区绝对路径写入 URL/history（App openEditor / FileEditor syncUrl）：跨标签页传参依赖 URL，单机场景建议后续改 sessionStorage 中转，暂缓 | ⏳（待专项） |

## 阶段 5：对话体验三项修复（本轮）

| # | 位置 | 问题 | 处置 | 状态 |
|---|------|------|------|------|
| 5.1 | `frontend/src/App.vue` | 侧栏标题要等整轮回复结束（`done`/`stopped` 才 `refreshSessions`）才更新，新会话/首条消息的命名反馈太迟 | 发送时先按后端同一规则（首行、≤20 字）本地即时命名，首个 SSE 事件到达再拉一次服务端标题与活跃时间；发送失败时回拉纠正 | ✅ |
| 5.2 | 全局 | 「压缩上下文」原先只存在于 80% 提示的语境里（原文注释还写着"不压缩历史"），用户无法在任意占用率下手动压缩 | 新增后端 `POST /api/v1/sessions/{id}/context/compress`（`ContextCompressService`：模型汇总 → `role=summary` 压缩点 → 之后只发摘要+新消息）；前端工具条新增「压缩」按钮，任意占用率可用；记录中以「上下文已压缩」卡片展示摘要（可展开，统计压缩前/后占用） | ✅ |
| 5.3 | `frontend/src/components/Composer.vue` | 「导入到新对话继续」提示条 `margin-top: 0`，紧贴输入框上边框；单段密集文字与右侧按钮、关闭按钮挤在一行，观感不协调 | 上间距 12px、圆角与内边距加大；改为「标题（占用率加粗）+ 说明」两行结构，图标/按钮/关闭按钮垂直居中；同时在说明里点出可改用「压缩」 | ✅ |

> 5.2 的取舍：压缩发生在**原会话内**（不新建会话、不改写历史），原文仍可回看，只是不再进入模型上下文；
> 与 `handoff`（导入到新对话继续，只带正文、原会话不动）互为补充。若想要「轻量版压缩」（直接丢弃思考/工具、不调模型），
> 可在此结构上换成不调用模型的就地精简。

## 阶段 5 补充测试点

- **5.1**：新会话发出首条消息后，侧栏标题与顶部标题应立即出现（不必等回复结束）；发送失败（如 409）时标题回退为「新会话」。
- **5.2**：占用仅 2% 时点「压缩」→ 出现「上下文已压缩」卡片（展开可看摘要、含压缩前后占用），占用条立即下降；生成中点该按钮应禁用；压缩后再点（无新对话）按钮置灰并提示「上次压缩之后还没有新对话」。
- **5.3**：把窗口压到触发 80% 提示，检查提示条与上方内容、下方输入框的间距是否均衡；窄窗口下按钮不换行、文字不溢出。

## 建议的测试清单（每阶段完成后人工验证）

- **1.1**：删掉 app.jar 或用错误 MySQL 口令启动，错误页应能点击“重试/退出/重新配置”。
- **1.2**：打开“文件编辑器”新标签页 → 点活动栏鲸鱼按钮 → 应关闭标签页；有未保存文件时应弹确认；连点同一文件只开一个标签。
- **1.3**：中文输入法打候选词按回车，不应发送消息；Shift+Enter 仍换行。
- **1.4**：新会话选好文件夹后快速连按两次发送，只应发出一条；生成中点停止再立刻发送新消息，不被旧停止定时器中断；生成中切到别的会话再切回，后台应续播。
- **1.6**：Sidebar 快速双击“删除”只会弹一次确认。
- **1.7 / 3.2**：桌面端点右上角“文件编辑器”→ Electron 内新窗口正常显示 /editor，不再跳系统浏览器；点开 http(s) 外链仍走系统浏览器。
- **2.1**：`run_command` 跑一条输出很大但能正常结束的命令（如递归打印 5 万行）应正常返回并截断，而不是“超时被杀”。
- **2.2**：后端返回 404/409 时 HTTP 状态码与 body.code 一致。
- **2.3**：SSE 回复正常增量显示；断线重连续播正常结束（done 不被丢）。
- **3.x**：桌面端正常启动聊天/编辑器/设置无回归；本地页面仍能正常请求；`/%2e%2e/…` 类畸形路径不越权；错误页（backend 类型）三个按钮都可点。
- **4.2**：AI 输出里 `//host` 开头的链接应作为外链新标签打开；带 style 属性的注入被清洗。
- **4.3**：开发模式 HMR/页面渲染正常，Console 无 “Refused to connect/execute” 类 CSP 报错。
- **4.4**：编辑一个已保存 Key 的提供商/对象存储 → 出现“清除已配置”，勾选并保存后，重开显示“未配置 Key / AK”。
- **4.6**：设置弹窗每次打开都刷新；停掉后端进程后，Sidebar 底部约 12s 内变红并显示“未连接”。
