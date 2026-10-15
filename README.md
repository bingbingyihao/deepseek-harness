# DeepSeek Harness

一个面向「对话式编程」的 DeepSeek 模型测试台（Harness）：以会话（Session）+ 工作区（Workspace）为组织单位，将真实 DeepSeek 模型接入对话，并基于 OpenAI function calling 提供**文件系统工具调用**能力 —— 模型可以在绑定目录内查看、搜索、读写文件并执行命令，就像在一个「AI 开发工作区」里干活。

- **前端**：Vue 3 + Vite，含文件夹选择器、工具调用卡片、思考过程（reasoning）流式展示
- **后端**：Spring Boot 3 + MyBatis-Plus + MySQL，SSE 流式对话，支持多轮工具调用循环
- **模型**：DeepSeek（OpenAI 兼容协议），支持 thinking 深度思考模式

## 功能特性

- **工作区管理**：新建会话时通过目录浏览器挑选一个本地文件夹作为工作区；同一路径复用同一工作区。工作区是文件/命令类工具的执行边界。
- **真实模型对话**：接入 DeepSeek API，SSE 流式输出，reasoning（深度思考）过程逐行下发。
- **内置工具调用**：模型可调用 `session_info` / `list_files` / `read_file` / `search_files` / `glob_files` / `recognize_image` / `file_info` / `git_*` / `security_scan` / `git_commit_check` / `unit_test` / `functional_test` / `builtin_workflow` / `edit_file` / `edit_lines` / `write_file` / `apply_patch` / `move_path` / `delete_path` / `create_directory` / `run_command` / `todo_write` 等工具，单条消息最多 200 轮工具往返（`MAX_TOOL_ROUNDS`）。
- **内置工程能力**：代码安全检查、单元测试、功能测试、Git 提交检查、代码优化、安全缺陷修复等（详见下文「内置能力」，按需触发，不强制每次都跑）。
- **图片识别（多模态）**：内置 `recognize_image` 工具，默认对接通义千问 VL（`qwen-vl-max`），可识别截图 / 照片 / 图表 / 扫描件（文字转写 + 内容描述）；端点、模型、Key、大小与数量限额在「设置-图片识别」中独立配置，因此可以「DeepSeek 对话 + 千问 VL 识图」。
- **权限分级**：会话权限分为「禁止 / 只读 / 自动（Ask）/ 全部允许」，按 `info / read / write` 三类能力过滤下发给模型的工具定义。
- **侧边栏按工作区分组**：会话按所属工作区折叠分组，展示工作区路径；支持搜索过滤、单条/批量删除与自定义确认弹窗。
- **消息体验**：Markdown 渲染 + 代码高亮（marked + highlight.js）、工具调用卡片、会话统计与交付文件展示、深浅主题切换（本地记忆）。

## 技术栈

| 端 | 技术 | 说明 |
| --- | --- | --- |
| 前端 | Vue 3.5 / Vite 5 | 组合式 API（`<script setup>`） |
| 前端 | marked / highlight.js | Markdown 渲染与代码高亮 |
| 前端 | MSW 2.x | 纯前端 Mock（可选，仅开发环境） |
| 后端 | Spring Boot 3.4.6 / Java 17 | REST + SSE 流式对话 |
| 后端 | MyBatis-Plus 3.5.17 | ORM |
| 后端 | MySQL | 数据存储（utf8mb4） |
| 后端 | Lombok / Validation | 代码简化与参数校验 |

## 目录结构

```
deepseek-harness
├── backend/                      # Spring Boot 后端
│   ├── doc/schema.sql            # MySQL 建表脚本
│   ├── pom.xml
│   └── src/main/
│       ├── java/com/deepseek/harness/
│       │   ├── DeepseekHarnessApplication.java   # 启动入口
│       │   ├── common/           # ApiResult / 全局异常处理
│       │   ├── config/           # CORS、DeepSeek 配置属性
│       │   └── business/
│       │       ├── controller/   # Session / Message / Workspace / Config / Context
│       │       ├── service/      # ChatStreamService（工具调用循环）、DeepSeekClient（SSE 客户端）等
│       │       ├── dao/          # MyBatis-Plus Mapper
│       │       ├── pojo/         # entity / dto / vo
│       │       └── tool/         # 工具框架与内置工具（Tool / ToolRegistry / ToolContext / ToolFs）
│       └── resources/
│           ├── application.yml       # 主配置（数据源、deepseek.*）
│           └── application-dev.yml   # dev profile（SQL 日志、DEBUG）
├── frontend/                     # Vue3 前端
│   ├── index.html / vite.config.js
│   └── src/
│       ├── api/index.js          # REST + SSE 客户端
│       ├── components/           # Sidebar / ChatHeader / MessageItem / Composer / DirectoryPicker / ToolCallCard 等
│       ├── mocks/                # MSW Mock（handlers / db）
│       ├── utils/                # markdown / theme / modal / message
│       └── App.vue
├── docs/api.md                   # REST / SSE 接口文档
├── scripts/format.ps1            # 一键格式化脚本
└── LICENSE
```

## 环境要求

- **JDK 17+**
- **Maven 3.6+**
- **MySQL 5.7+ / 8.x**
- **Node.js 18+**（建议 20+）
- **DeepSeek API Key**：前往 <https://platform.deepseek.com> 获取

## 快速开始

### 1. 初始化数据库

创建数据库并执行建表脚本（脚本不包含建库语句，需先建库）：

```bash
mysql -u root -p -e "CREATE DATABASE IF NOT EXISTS deepseek_harness DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
mysql -u root -p deepseek_harness < backend/doc/schema.sql
```

> 脚本幂等（`CREATE TABLE IF NOT EXISTS`），无种子数据；会话、消息由用户操作创建。若从旧版数据库升级，schema.sql 内附了逐条迁移语句，按注释挑选执行即可。

### 2. 启动后端（端口 8080）

先配置环境变量注入 API Key（默认从 `application.yml` 读取空值）：

**PowerShell**

```powershell
$env:DEEPSEEK_API_KEY = "sk-xxxxxxxx"
```

**Linux / macOS**

```bash
export DEEPSEEK_API_KEY=sk-xxxxxxxx
```

按需修改数据库连接（默认 `root/123456@localhost:3306/deepseek_harness`）后启动：

```bash
cd backend
mvn spring-boot:run
```

或在 IDE 中直接运行 `DeepseekHarnessApplication` 主类。如需打印 SQL 日志可带 dev profile：

```bash
mvn spring-boot:run -Dspring-boot.run.profiles=dev
```

启动成功后访问 <http://localhost:8080>（根路径无页面，仅为后端健康检查）。

### 3. 启动前端（端口 5173）

```bash
cd frontend
npm install
npm run dev
```

浏览器打开 <http://localhost:5173>。开发环境下 Vite 会把 `/api/v1` 请求代理到后端 8080（见 [vite.config.js](frontend/vite.config.js)），无需后端时也可开启纯前端 Mock，见下文。

### 4. 开始使用

1. 点击侧边栏「新建会话」，在弹出的目录浏览器中**选择一个本地文件夹作为工作区**（也可先空会话，稍后补选）。
2. 在输入框向模型提问，例如「帮我看看这个目录里有哪些 Java 文件」「把 README 的标题改成 XXX」。
3. 观察消息中的**思考过程**与**工具调用卡片**：模型按需调用文件/命令工具，执行结果会回传给模型继续作答。
4. 顶部/设置区可调整模型、预设、权限级别与推理等级。

## 配置说明

### 后端配置（`backend/src/main/resources/application.yml`）

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `server.port` | `8080` | 后端端口 |
| `spring.datasource.url` | `jdbc:mysql://localhost:3306/deepseek_harness` | 数据库连接 |
| `spring.datasource.username/password` | `root / 123456` | 数据库账号，请按环境修改 |
| `deepseek.base-url` | `https://api.deepseek.com` | 兼容 OpenAI 协议的基础地址（支持环境变量 `DEEPSEEK_BASE_URL` 覆盖） |
| `deepseek.api-key` | 空 | **必须通过环境变量 `DEEPSEEK_API_KEY` 注入**，不要硬编码到配置文件 |
| `deepseek.model` | `deepseek-v4-flash` | 默认对话模型（支持环境变量 `DEEPSEEK_MODEL` 覆盖） |
| `deepseek.timeout-seconds` | `300` | 等待模型响应头的超时（不影响流式读取） |
| `deepseek.idle-timeout-seconds` | `120` | 流式读取的空闲超时：超过该时长无任何数据即判定上游挂死并中断本轮（`0` 表示不启用） |
| `deepseek.thinking-enabled` | `true` | 是否开启深度思考（thinking） |

> 图片识别的端点 / 模型 / Key 不在 yml 中配置，而是运行时写入数据库（见下文「图片识别」）。

### 图片识别（多模态，可选）

右上角「设置 → 图片识别」可配置一个**独立于对话模型**的多模态端点（默认通义千问 VL），
配置保存在 `vision_config` 表。启用后 AI 会多出一个只读工具 `recognize_image`：

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| 启用图片识别工具 | 关 | 开启后才把 `recognize_image` 下发给模型（未开启时模型看不到该工具） |
| 接口地址（baseUrl） | `https://dashscope.aliyuncs.com/compatible-mode/v1` | 阿里云百炼（DashScope）OpenAI 兼容端点 |
| 模型名 | `qwen-vl-max` | 多模态模型，另有 `qwen-vl-plus` 等可选档位 |
| API Key | 空 | 留空时回退到「设置-模型」当前生效提供商的 Key |
| 单张图片上限 / 单次数量上限 | 10MB / 6 张 | 防止把过大/过多的图片灌进请求 |
| 识别超时 | 120s | 单次识别请求超时 |
| 允许识别公网图片 URL | 关 | 开启后仍会拦截内网/回环地址（防 SSRF） |
| 附加识别指令 | 空 | 追加到每次识别提示词后，如「所有输出使用简体中文」 |

使用方式（对话里直接说即可）：

- 「识别一下 assets/login.png 这张图里的报错信息」——工作区内相对路径，越界会被拒绝；
- 「看图：attachments/202601/xxx.png」——已上传附件的对象 key；
- 「识别这张图并转成 markdown 表格：`data:image/png;base64,...`」——内联图片。

> 端点与对话模型相互独立，因此可以「DeepSeek 对话 + 千问 VL 识图」；也可以在「设置-图片识别」
> 里用「测试识别」填一个附件 key 做一次真实调用，验证配置是否正确（详见 [docs/api.md](docs/api.md)）。
### 前端配置

| 环境变量 | 说明 |
| --- | --- |
| `VITE_ENABLE_MOCK=true` | 启用 MSW 纯前端 Mock（仅开发环境生效），不请求真实后端 |

**PowerShell** 中启动 Mock 模式：

```powershell
$env:VITE_ENABLE_MOCK = "true"; npm run dev
```

## 权限与工具调用

顶部「权限」下拉（默认「自动（Ask）」）决定模型可用的工具类别。**有活跃会话时权限落到该会话**
（会话级覆盖）；**无会话/空草稿时写入全局默认**，新会话未设置覆盖时沿用全局值。合法取值与含义：

| 权限 | 允许的工具能力 | 含义 |
| --- | --- | --- |
| 禁止 | 无 | 模型只做纯文本回答 |
| 只读 | `info` + `read` | 可查看目录、读取/搜索文件，不可修改 |
| 自动（Ask） | `info` + `read` + `write` | 只读工具自动执行；写类工具（`edit_file`/`run_command`/MCP 工具等）执行前弹出卡片等用户逐次批准，超时默认拒绝 |
| 全部允许 | `info` + `read` + `write` | 放行全部工具，无需审批 |

> 安全说明：权限按**白名单**解析，库中/请求中出现未知值一律等价于「禁止」，不会意外放行写工具。
> 会话级覆盖持久化在 `chat_session.permission`（空 = 跟随全局 `app_config.permission`）。

内置工具（详见 [backend `tool` 目录](backend/src/main/java/com/deepseek/harness/business/tool)）：

- `session_info` / `todo_write`：会话与工作区信息、多步任务清单
- `list_files` / `read_file` / `search_files` / `glob_files` / `file_info`：目录列举、带行号的分页读取、按内容/文件名搜索、通配符查找、文件元信息
- `recognize_image`：图片识别（多模态；需在「设置-图片识别」中启用，未启用时不注入该工具）
- `git_status` / `git_diff` / `git_log`：只读 git 查询（固定只读子命令，避免模型顺手执行写操作）
- `security_scan`：代码安全检查（只读），用固定规则集扫描硬编码凭据、SQL/命令注入、不安全反序列化、关闭 TLS 校验、XSS、目录穿越、弱加密、越权与调试开关等风险点，输出「文件:行号 + 规则编号 + 修复建议」
- `git_commit_check`：提交前检查（只读），汇总分支/暂存/改动规模，检查冲突标记、遗留调试代码与疑似密钥，给出「可以提交 / 不建议提交」结论与建议的提交信息（**不会**自行 commit / push）
- `unit_test` / `functional_test`：执行单元测试 / 功能测试（写类），自动识别技术栈（Maven/Gradle/npm/pnpm/yarn/pytest/go/cargo/dotnet）或按 `command(s)` 显式指定，返回退出码、耗时与失败摘要
- `builtin_workflow`：查询内置能力清单与详细执行流程（按需加载，避免流程细节常驻系统提示）
- `edit_file` / `edit_lines` / `write_file` / `apply_patch`：字符串替换、按行号编辑、创建/覆盖文件、多处编辑（全有或全无）
- `move_path` / `delete_path` / `create_directory`：移动/重命名、删除、建目录
- `run_command` / `process_status` / `process_stop`：命令执行与后台进程管理（写类操作）

安全边界：

- 文件/命令类工具**只能在会话绑定的工作区根目录内执行**，相对路径越界会被拒绝（`ToolContext.resolve`）。
- 会话未绑定工作区目录时，文件操作工具不可用（工具返回明确错误提示）。
- 模型最多连续发起 200 轮工具调用（`ChatStreamService.MAX_TOOL_ROUNDS`），避免死循环。
- 「自动（Ask）」权限下写类工具需人工批准：工具卡上点「允许执行/拒绝」，可勾选「本次任务都允许」后跳过后续询问；单个请求等待批准超时（300s）按拒绝处理。**写类工具的改动预览（简版 diff）会在批准前展示**，便于先看清将写入的内容。

## 内置能力（检查 / 验证 / 优化）

除通用文件与命令工具外，环境还预置了一组「工程能力」，定义集中在
[`BuiltinWorkflows`](backend/src/main/java/com/deepseek/harness/business/tool/BuiltinWorkflows.java)，
其摘要会随系统提示注入对话。**触发原则是「按需」而非「每次都跑」**：

- **用户明确要求时触发**：说出功能名或意图（如「安全扫描」「跑下单测」「提交前检查」）即执行；
- **编程任务中由模型判断时机自行触发**：改了实现代码 → 跑单元测试验证；改了涉及鉴权/输入校验/文件读写/密钥的代码
  → 顺手做一次范围限定的安全检查；准备汇报「改动完成」且涉及多个文件 → 做一次提交前检查；
- **默认不主动触发**，也不在回答里推销这些能力；改动很小（如改文案、改注释）且与某能力无关时直接跳过。

| 能力 | 承载方式 | 触发时机 |
| --- | --- | --- |
| 代码安全检查 | `security_scan` 工具 | 用户要求安全扫描；或刚改完鉴权/输入校验/文件读写/SQL 与命令拼接/密钥处理的代码准备收尾 |
| 单元测试 | `unit_test` 工具 | 用户要求跑单测；或改了实现代码需要验证没破坏既有行为 |
| 功能测试 | `functional_test` 工具 | 用户要求功能/端到端验证；或完成需要实际跑起来才能验证的改动 |
| Git 提交检查 | `git_commit_check` 工具 | 用户要求提交前检查；或准备汇报「改动完成」且本次涉及多个文件 |
| 代码优化 | 流程指导（playbook） | 用户要求优化/重构；或发现明显重复、低效、可读性问题且顺手即可收敛 |
| 代码安全缺陷修复 | 流程指导（playbook） | 用户要求修复漏洞；或 `security_scan` 扫出高危项后继续处理 |
| 代码审查 / Bug 定位 / 依赖安全检查 / 性能分析 | 流程指导（playbook） | 见 `builtin_workflow` 工具的能力清单 |

两类承载方式的取舍：**能用固定命令或固定规则确定完成的**（安全检查、测试执行、提交检查）做成专用工具，
保证结论可复现、不依赖模型当时的注意力；**需要模型自主判断与迭代的**（代码优化、安全修复、代码审查等）
做成流程指导（playbook），由模型按清单逐步执行，复用已有的读写/命令/搜索工具，不引入新的执行面。

流程细节不常驻系统提示：系统提示只说明「有什么、什么时候该用」，需要时由 `builtin_workflow` 工具
（`action=playbook&id=<代号>`）按需把某个能力的详细步骤拉进上下文，避免长提示挤占上下文预算。

安全检查的规则集见 [`SecurityRules`](backend/src/main/java/com/deepseek/harness/business/tool/SecurityRules.java)
（编号 `SEC001`~`SEC020`，分高危/中危/低危三档，默认只报中危以上）。规则只负责**确定性地定位可疑点**，
是否为真实漏洞由模型读代码判断；文档类文件（README/*.md 等）与依赖/构建产物目录统一跳过以减少噪音。

> 权限说明：`security_scan` / `git_commit_check` / `builtin_workflow` 为只读，只读权限下即可使用；
> `unit_test` / `functional_test` 会真实拉起进程，归为写类，`自动（Ask）` 下需批准后执行。

## 会话数据结构

工作区与会话在服务端落库（`workspace` / `chat_session` / `chat_message` / `app_config` 四张表）：

- 会话创建时按传入 `path` 自动复用或创建工作区（同名路径复用，取路径末尾目录名作为工作区名）。
- 会话标题默认空串，首次对话后自动取用户首条消息命名。
- 含工具调用的 assistant 轮次与 `role=tool` 的结果消息独立落库（含 OpenAI `tool_calls` JSON），供下一轮对话完整重建消息序列。
- 展示用的 reasoning / tools / stats / deliverables 以 JSON 存入 `chat_message` 对应字段。

## API 概览

- REST 基地址：`/api/v1`
- 接口风格：统一返回 `{ code, message, data }`，`code = 0` 表示成功
- 对话采用 **SSE** 流式接口，事件包括 `reasoning_start` / `reasoning_step` / `reasoning_end` / `message` 等

完整接口与数据模型说明见 [docs/api.md](docs/api.md)。

## 常用命令

### 后端

```bash
cd backend
mvn spring-boot:run                 # 启动
mvn test                            # 运行测试
mvn spotless:apply                  # 按 palantir-java-format 格式化 Java（CI 校验：mvn validate）
```

### 前端

```bash
cd frontend
npm run dev         # 开发服务器（5173，已配置 /api/v1 代理）
npm run build       # 生产构建
npm run preview     # 预览构建产物
npm run lint        # ESLint 并自动修复
npm run format      # Prettier 格式化
```

> Windows 下也可直接运行根目录 `scripts/format.ps1` 一键完成前后端格式化。

### 生产部署要点

前端 `npm run build` 产物为纯静态资源，需由 Nginx 等 Web 服务器托管，并把 `/api/v1` 反向代理到后端 8080（开发环境已由 Vite proxy 完成，生产环境不依赖 Vite）。部署时请注意：

- **后端默认仅监听 `127.0.0.1`**；如需被反代/局域网访问，用 `HARNESS_ADDRESS` 显式放开，并**务必设置强随机 `HARNESS_TOKEN`**（所有 `/api` 请求需携带 `X-Harness-Token`，由反代注入）。
- **更换 MySQL 默认口令**：默认配置为 `root/123456`（开发用），请改为独立账号与强口令并通过 `SPRING_DATASOURCE_USERNAME/PASSWORD` 注入，不要把生产口令写进 `application.yml`。
- 若反代侧托管静态页，建议补发 `Content-Security-Policy`（参考 `desktop/lib/proxy.js` 中已内置的策略）；图片预览等接口已带 `nosniff` / `X-Frame-Options` 等基础头。
- 桌面端 `settings.json` 中的 MySQL 口令与 API Key 在可用时使用系统级加密（Windows DPAPI）落盘；数据库内模型/对象存储密钥字段为明文，注意数据库本身的口令与访问控制。

## 常见问题（FAQ）

- **启动报数据库连接失败**：确认 MySQL 已启动、库已创建、`application.yml` 账号密码正确。
- **对话一直无回复 / 报鉴权错误**：未注入 `DEEPSEEK_API_KEY`，或 Key 无效/额度不足。
- **工具报「当前会话未绑定工作区目录」**：新建会话时选择了一个文件夹；对未绑定会话可用「绑定文件夹」补选。
- **工具报「路径超出工作区范围」**：模型给出的相对路径越界被安全拦截，属预期行为。
- **图片识别报「未配置图片识别接口地址 / 模型名」**：到「设置-图片识别」填写 baseUrl 与模型名（如 `qwen-vl-max`）并打开「启用图片识别工具」。
- **图片识别报鉴权失败 / 401**：该配置未单独填 Key 时会回退「设置-模型」当前生效提供商的 Key；若都不可用，请在「设置-图片识别」里单独填写 DashScope 的 API Key。
- **模型不会调用 `recognize_image`**：该工具仅在图片识别已启用且配置完整时才下发给模型；确认权限不是「禁止」，且已在「设置-图片识别」中启用。

见 [LICENSE](LICENSE)。
