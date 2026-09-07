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

## Batch 2：Ask 逐次审批（✅ 已完成）

现状：权限「自动（Ask）」落到 default 分支直接放行全部写工具，与标签语义不符。

实现落地：

- 后端（ChatStreamService）
  - Ask 与「全部允许」区分：仅 Ask 模式下写类工具（内置写工具 + 全部 MCP 工具）执行前需审批，只读工具自动放行。
  - 每个 Run 维护 `pendingAsks` 挂起队列与「本次任务都允许」标记（trustWrite）；执行线程以 `CompletableFuture` 阻塞等待用户决定（超时 300s 默认拒绝）。
  - 新增决策接口 `POST /sessions/{id}/messages/tool-decisions`（`{askId, approved, alwaysAllow}`）与 SSE `tool` 状态 `ask` / `denied`。
  - 用户「停止」时先按拒绝结束全部挂起审批，使等待线程快速醒来随中断收尾；`handle` 兜底清理残留审批。
  - 拒绝/超时的原因作为 `role=tool` 消息回传模型，模型据此调整；拒绝的工具卡以 `denied` 状态落库展示。
- 前端
  - `ToolCallCard` 新增 `ask`（等待批准 + 允许/拒绝 + 「本次任务都允许」）与 `denied` 状态；App.vue 经 provide/inject 提供 `onToolDecide`，api 新增 `decideTool`。
- 文档：README 权限表/安全边界同步；顺带修正 MAX_TOOL_ROUNDS=200 与 README「6 轮」的不一致。

## Batch 3：资源治理（✅ 已完成）

| # | 问题 | 改动 |
| --- | --- | --- |
| 1 | MCP Server 删除/停用后，`McpManager` 会话缓存与 stdio 子进程不清理，子进程常驻 | `McpServerService` 增删改后回调 `mcpManager.invalidate(id)` 关闭旧连接；`McpManager` 记录 lastUsed 并由 `@Scheduled` 每 10 分钟回收空闲超 30 分钟的会话（`harness.mcp-idle-scan-ms` 可调）；启动类启用 `@EnableScheduling` |
| 2 | `Executors.newCachedThreadPool()` 无界，多会话并发/SSE 断开后台续跑会无限堆线程 | 改固定线程池（16 线程）+ `Semaphore` 全局并发门控，超限新任务返回 429「同时进行的生成任务过多」 |
| 3 | `Run.log` 无界增长，断线重连回放成本随回合变长线性放大 | 事件日志环形上限 2000 条，超长回合只保留最近事件 |
| 4 | 用户「停止」无法中断正在执行的前台工具（最长 120s） | `CancelToken` 支持注册/移除取消任务；`ToolContext` 携带 token；`RunCommandTool` 前台命令执行期注册「终止进程树」任务，点停止即刻 kill，命令返回被中断说明 |

## Batch 4：上下文与体验（✅ 已完成）

| # | 问题 | 改动 |
| --- | --- | --- |
| 1 | 历史按「最近 100 条」截取而非 token 预算；工具结果全文回传（read_file ≤512KB、MCP 结果无截断） | `MessageService.buildLlmMessages` 改为按 token 估算预算（90k，2 字符≈1 token）从后往前保留最新并丢弃更早历史；窗口起点对齐到 user 消息，保证工具调用序列成对；单条消息发送前截断到 50k 字符（DB 原文保留） |
| 2 | `FileService.save` 无字节上限 | 保存内容上限 1MB，超限返回明确提示（read 侧 512KB 保持一致体验） |
| 4 | `MAX_TOOL_ROUNDS=200` 与 README「6 轮」不一致 | Batch 2 已一并修正 README |
| 5 | `workspace.active` / `chat_session.active` 死字段 | 从实体/VO/Service/接口文档移除；DB 列保留并注释为遗留字段，提供可选 DROP 迁移 |
| 6 | 桌面端 MySQL 口令经 `--spring.datasource.password=` 命令行透传 | 桌面启动改经 `SPRING_DATASOURCE_USERNAME/PASSWORD` 环境变量注入，进程命令行不再暴露明文 |

## Batch 5：延后项（评估后实施）

| # | 问题 | 改动 |
| --- | --- | --- |
| 3 | 权限/技能/MCP 全局生效，无会话级粒度 | 会话级权限（chat_session.permission 覆盖全局）+ MCP/技能按会话挂载（新增关联表 + 设置 UI），可与 Ask 审批联动 |
| 7 | MCP headers、`model_provider.api_key`、`object_storage.secret_key` 明文落库 | 对称加密（AES-GCM，密钥来自本地配置）或系统钥匙串集成，评估成本后再定 |

---

## 交付约定

- 每批交付：代码改动 + 后端 `mvn -Dspotless.check.skip=true compile` 编译通过 + 前端改动说明。
- 人工后续：`mvn spotless:apply`（格式）、`mvn test` / 功能测试。
