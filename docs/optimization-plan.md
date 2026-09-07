# DeepSeek Harness 优化计划

基于一次全量代码走查（后端 / 前端 / 桌面端）整理的分批优化计划。
每批完成后运行基本编译/静态自查即可交付；`mvn spotless:apply`、`npm run format`、功能测试由人工执行。

---

## Batch 1：安全修复（本批）

| # | 问题 | 改动 |
| --- | --- | --- |
| 1 | 无 token 的本地直连存在 CSRF：恶意网页可用 `multipart/form-data`（CORS 简单请求，无需预检）POST `/api/v1/files/upload` 向本机任意可写目录落文件；无 body 的 POST（如 `/messages/stop`）也可被跨站触发 | [LocalAccessFilter](file:///c:\bbyh\workspace\IDEA\deepseek-harness\backend\src\main\java\com\deepseek\harness\config\LocalAccessFilter.java)：回环来源请求若携带 `Origin` 头且不在 `harness.cors-allowed-origins` 内 → 403（无 Origin 的本机进程如 curl 不受影响；非回环来源维持原有 token 校验） |
| 2 | `run_command` / 后台进程子进程继承宿主全部环境变量，模型可 `echo %DEEPSEEK_API_KEY%` 自取密钥；与 McpSession 的 stdio 环境白名单不一致 | 新增 `EnvGuard` 统一环境白名单（复用 McpSession 现有 BASE 变量表），`RunCommandTool` / `BackgroundProcessManager` 启动子进程前清空并仅回填白名单变量；`harness.command-env-allow-keys` 可追加白名单 |
| 3 | `GET /settings/mcp-servers` 把 `headers`（常含 Authorization）与 `env` 原样返回页面（Provider 已用 apiKeyConfigured 脱敏，MCP 未处理） | 新增 `McpServerVO`（`envConfigured` / `headersConfigured` 标记），Service/Controller 返回脱敏 VO；前端编辑表单改为「已配置，留空保持不变」，保存时留空不回传，避免静默清空密钥 |

## Batch 2：Ask 逐次审批（真实语义落地）

现状：权限「自动（Ask）」落到 default 分支直接放行全部写工具，与标签语义不符。

- 后端
  - 权限解析改为精确匹配：`Ask` 单独处理，与「全部允许」区分。
  - 单轮工具执行前（`run_command` / `edit_file` / MCP 工具等写类），先发出 SSE 事件 `tool_ask`（含工具名/参数摘要/round 内序号）并把该轮挂起，等待审批。
  - 新增决策接口（POST `sessions/{id}/tools/{index}/approve|deny` 或复用 SSE 上行通道）；带超时与「本次会话一律批准/拒绝」选项；超时/断线按拒绝处理。
  - 每会话一个挂起队列，与 `activeRuns` 生命周期一致；审批结果不回传给模型，被拒工具返回明确文本。
- 前端
  - 工具调用卡增加「允许 / 拒绝」按钮与状态（等待审批中）；支持「总是允许本次任务」。
- 收敛默认值：在审批可用前，若来不及上线可先把默认权限改为「只读」作为过渡（最终以 Ask 为准）。

## Batch 3：资源治理

| # | 问题 | 改动 |
| --- | --- | --- |
| 1 | MCP Server 删除/停用后，`McpManager` 会话缓存与 stdio 子进程不清理，子进程常驻 | `McpServerService` 增删改后回调 `mcpManager.invalidate(serverId)`；对长期空闲会话增加回收策略 |
| 2 | `Executors.newCachedThreadPool()` 无界，多会话并发/SSE 断开后台续跑会无限堆线程 | 有界线程池 + 全局并发上限（超限返回 429） |
| 3 | `Run.log` 无界增长，断线重连回放成本随回合变长线性放大 | 事件日志环形容量上限；`resume` 回放改批量发送 |
| 4 | 用户「停止」无法中断正在执行的前台工具（最长 120s） | CancelToken 与在途工具关联（run_command 前台直接杀进程树） |

## Batch 4：上下文与体验

| # | 问题 | 改动 |
| --- | --- | --- |
| 1 | 历史按「最近 100 条」截取而非 token 预算；工具结果全文回传/落库（read_file ≤512KB、MCP 结果无截断），多轮后超模型上下文 | 按 token 估算截取历史；tool 结果长度上限后再回传模型并精简落库 |
| 2 | `FileService.save` 无字节上限 | 保存内容设上限（对齐 read 侧 512KB 或更高可配） |
| 3 | 权限/技能/MCP 全局生效，无会话级粒度 | 会话级权限 + MCP/技能按会话挂载（可与 Batch 2 一并设计） |
| 4 | `MAX_TOOL_ROUNDS=200` 与 README「6 轮」不一致 | 收敛默认并统一文档 |
| 5 | `workspace.active` / `chat_session.active` 疑似死字段 | 实现或删除 |
| 6 | 桌面端 MySQL 口令经 `--spring.datasource.password=` 命令行透传 | 改环境变量 `SPRING_DATASOURCE_PASSWORD` 注入 |
| 7 | MCP 会话、`model_provider.api_key`、`object_storage.secret_key` 明文落库 | 可选对称加密/系统钥匙串（评估后再定） |

---

## 交付约定

- 每批交付：代码改动 + 后端 `mvn -Dspotless.check.skip=true compile` 编译通过 + 前端改动说明。
- 人工后续：`mvn spotless:apply`（格式）、`mvn test` / 功能测试。
