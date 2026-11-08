# DeepSeek Harness

本地优先的 AI 编程助手：在浏览器/桌面端与模型对话，让它读代码、改文件、跑命令、做代码检查。

模型走 OpenAI 兼容接口（默认 DeepSeek），工具的执行范围被限制在你选择的本地文件夹（工作区）内。

## 功能特性

- **流式对话**：思考过程、正文、工具调用卡片实时增量展示；页面刷新/断线后仍可续播正在后台执行的回合，不丢内容
- **工作区**：新建会话时选择一个本地文件夹，文件读写与命令执行都限定在该目录内
- **内置工具 27+**：文件增删改查、全文搜索、git 查看、命令执行与后台进程管理，以及 `security_scan`（安全检查）、`unit_test`、`git_commit_check`（提交前检查）等工程能力，`memory_save` / `memory_search`（全局记忆读写）
- **权限分级**：`禁止` / `只读` / `全部允许` / `自动（Ask）`；Ask 模式下写类操作弹出审批，并附改动预览
- **上下文管理**：实时显示 token 占用，一键把历史压缩成摘要，长会话不爆窗口
- **配套能力**：会话统计、重命名/清空、工作区导出 ZIP、Monaco 文件编辑器（多标签）、图片上传与识图（多模态）
- **对话版本历史**：每轮对话结束后若工作区有文件变更，自动在本地打一次快照提交（独立仓库，不污染工作区），
可回看「这一轮改了什么」并用 v-code-diff 查看每个文件的整份前后内容
- **设置中心**：多模型提供商切换、MCP Server、技能（Skill）、全局记忆、S3 兼容对象存储、图片识别端点，密钥只标记「已配置」不回传明文
- **全局记忆**：跨会话记住你的使用习惯（包管理器、代码风格、提交规范），经你批准后写入、随对话自动参考；设置页可查看/编辑/停用/删除
- **三种形态**：开发模式（Vite + Spring Boot）、服务器部署（Nginx 反代 / Docker Compose）、Windows 桌面安装包（Electron + 内置后端 jar，复用本机 JDK 与 MySQL）
- **团队协作（群聊）**：新建一个群，里面只有一位**组长（核心 agent）**。你说一句话，组长会拆计划、按需**自己点帮手**（写论文就找研究员和撰稿人，做行程就找路线和预算，写代码就找实施和审校——角色由它按任务决定，不是写死的），然后把互不依赖的活**同时派出去并行做**。全组在同一个工作目录里干活，产出彼此可见；每批做完组长会回来复盘并用人话告诉你「拿到了什么、下一步干嘛」。做完可封存并导出完整记录。详见 [docs/team-collab-agents.md](docs/team-collab-agents.md)
- **可选 GMSSH**：一键把 [GMSSH](https://github.com/GMSSH/GMSSH)（浏览器里的 SSH 桌面）作为独立服务跑起来，界面留跳转入口；不启用则完全不影响现有功能

## 技术栈

| 层 | 技术 |
| --- | --- |
| 前端 | Vue 3 + Vite + Monaco Editor + v-code-diff + marked/highlight.js（MSW 可选 mock） |
| 后端 | Java 17 + Spring Boot 3.4 + MyBatis-Plus + MySQL |
| 桌面 | Electron 33 + electron-builder（NSIS） |
| 部署 | Nginx 反向代理（含 SSE 免缓冲配置）/ Docker Compose |

## 目录结构

```
backend/    Spring Boot 后端（业务、工具、SSE 网关）；doc/schema.sql 为建表脚本
frontend/   Vue 3 前端（对话界面、设置中心、文件编辑器）
desktop/    Electron 桌面壳（启动本地后端 + 反代 + 窗口/引导页）
docker/     Docker 部署（后端/前端/GMSSH 镜像定义、Nginx 站点与反代模板）
config/     部署用配置与初始化脚本
bash/       Linux 部署脚本（安装、启动、停止、Nginx、维护模式、GMSSH）
scripts/    Windows 一键脚本（启动开发环境、打包桌面版、GMSSH、代码格式化）
docs/       API 文档与部署文档
docker-compose.yml  Docker 一键编排（MySQL + 后端 + 前端/网关，可选 + GMSSH）
```

## 快速开始

### 前置要求

- JDK 17+、Maven 3.6+、Node.js 18+、MySQL 8
- 一个 OpenAI 兼容的模型 API Key（默认对接 DeepSeek）

### 1. 初始化数据库

```bash
mysql -u root -p -e "CREATE DATABASE IF NOT EXISTS deepseek_harness DEFAULT CHARSET utf8mb4;"
mysql -u root -p deepseek_harness < backend/doc/schema.sql
```

> 已有数据库请同时执行 `backend/doc/schema.sql` 末尾的**迁移语句**：把 `chat_message` 的
> `tool_calls` / `stats` / `deliverables` 从 `TEXT` 升级为 `MEDIUMTEXT`。旧库不迁移也能运行
> （后端会按列真实容量截断兜底），但长工具结果会被截断存储。

按需修改 `backend/src/main/resources/application.yml` 中的数据库账号密码（默认 `root/123456`）。

### 2. 启动

Windows 一键拉起前后端（首次会自动 `npm install`）：

```powershell
.\scripts\start-dev.ps1 -ApiKey sk-xxxx
# 若被执行策略拦截：powershell -ExecutionPolicy Bypass -File scripts\start-dev.ps1
```

手动启动：

```bash
# 后端 → http://localhost:8080
cd backend && mvn spring-boot:run

# 前端 → http://localhost:5173（/api/v1 已代理到 8080）
cd frontend && npm install && npm run dev
```

纯前端调试（不连后端，走 MSW mock）：`VITE_ENABLE_MOCK=true npm run dev`。

### 3. 使用

1. 打开 http://localhost:5173 ，点「新建会话」并选择一个本地文件夹作为工作区
2. 输入需求开始对话；模型需要改文件/执行命令时会展示工具卡片，Ask 权限下先由你批准
3. 顶栏可切换模型/权限/推理等级；右上角进入设置中心、文件编辑器、工作区导出、会话统计

## 常用配置

配置集中在 `backend/src/main/resources/application.yml`，支持环境变量覆盖：

| 环境变量 | 说明 |
| --- | --- |
| `DEEPSEEK_API_KEY` | 模型 API Key（也可在设置中心配置提供商） |
| `DEEPSEEK_BASE_URL` | 接口地址，默认 `https://api.deepseek.com` |
| `DEEPSEEK_MODEL` | 默认模型，默认 `deepseek-v4-flash` |
| `HARNESS_ADDRESS` | 监听地址，默认 `127.0.0.1`（仅本机可访问） |
| `HARNESS_TOKEN` | 本地访问令牌，设置后所有请求须带 `X-Harness-Token` |
| `VITE_ENABLE_MOCK` | 前端启动时值为 `true` 则使用 mock 数据 |
| `DEEPSEEK_HARNESS_DATA_DIR` | 桌面版数据目录（配置与后端日志）位置 |
| `HARNESS_VERSION_CONTROL_ENABLED` | 是否启用对话级版本快照，默认 `true` |
| `HARNESS_VERSION_CONTROL_DIR` | 版本仓库根目录，默认 `{数据目录}/version-control` |
| `HARNESS_GIT_PATH` | git 可执行文件（默认 `git`；Windows 自动识别不到时填 `git.exe` 绝对路径） |
| `HARNESS_TEAM_WORK_DIR` | 团队协作根目录（每个群在其下按 uuid 建一个共享工作目录，全组共用），默认 `{数据目录}/teams` |
| `HARNESS_TEAM_MAX_PARALLEL` | 单批最多同时开跑的活数，默认 10（组长派得更多时超出部分顺延到下一批） |
| `HARNESS_TEAM_MAX_STEPS` | 组长单轮最多决策几次（每次 = 一批派活 + 一次复盘），默认 20 |
| `HARNESS_TEAM_TASK_TIMEOUT` | 单个成员单次执行的最长等待秒数，默认 18000 |
| `HARNESS_TEAM_CONTEXT_MESSAGES` | 拼给成员的群消息上下文条数（从最新往前取），默认 200 |

`harness.*` 下的安全项（Host/Origin 白名单、`file-roots` 编辑器目录白名单、MCP 允许的命令与主机）见 `HarnessProperties` 注释。

### 对话级版本管理（需要本机安装 git）

每轮对话结束后，如果工作区里的文件有变更，后端会在**本地**打一次快照提交，
前端点顶栏「版本历史」即可按「对话前后」查看每个文件的**整份内容差异**
（[v-code-diff](https://github.com/Shimada666/v-code-diff)，GitHub 风格并排/单列对比）。

- 仓库数据独立存放在 `harness.version-control.dir` 下（默认 `{数据目录}/version-control`），
  采用 `git --git-dir=… --work-tree=…` 的分离写法，**不会在你的工作区里生成 `.git`**，
  也不影响你项目自己的 git 仓库；
- 一轮对话开始时会自动 `git init` 并打一次「基线快照」（对话前的样子），
  之后每轮有变更才提交，没有变更不会产生空提交；
- **依赖/构建产物不会进版本库**：`node_modules`、`target`、`dist`、`.venv`、`vendor`、
  `Pods`、`.terraform` 等数十种常见目录默认排除（写进仓库的 `info/exclude`，不会往你项目里加文件），
  且**不计入变更文件数**；规则收紧后还会把历史上误入库的这类文件自动停止跟踪（只改索引，不删你的文件）；
- **变更过多不再丢快照**：单轮超过 `max-files`（默认 2000）时降级为「只记录源码类文件」
  并在聊天区提示「另有 N 个文件未记录」；单个超大文件（默认 >5MB）只剔除该文件，其余照常提交；
- **仓库占用可见可清理**：版本历史弹窗顶部显示仓库体积，点旁边的清理按钮可回收历史遗留对象
  （不删快照、不动工作区；已被快照引用的对象不会被回收，这是 git 的正常行为）；
- **没装 git 也能正常用**：只是没有版本历史（前端会提示「请先安装 git」），
  任何一步失败都只记日志，绝不影响对话本身；
- 安装 git：Windows 从 <https://git-scm.com/download/win> 安装；macOS `brew install git`；
  Debian/Ubuntu `sudo apt install git`；CentOS `sudo yum install git`。装完重启服务即可。
  Docker 部署的后端镜像已内置 git，无需额外操作。

**在聊天里就能看到本轮改了什么**：每轮回复下方会显示一条轻量提示
「本轮改动 3 个文件 +42 -7」，点开可就地展开文件清单（每个文件标新增/修改/删除与增删行数），
再点某个文件会直接打开版本历史并定位到这一轮的该文件——不必先想起来去点顶栏按钮。
普通问答不改文件时，这条提示完全不会出现。

**可以在任意指定版本上再调整**：版本历史弹窗顶部有「上一版本 / 指定版本 / 当前工作区」三档对比口径——
看这一轮改了什么、看这两次快照之间总共改了什么、或看快照之后工作区又被改了什么（含手工改动）；
快照列表里还会标出哪些是「本会话」产生的（同一工作区被多个会话共用时很有用）。

**变更文件按目录树展示**（与文件编辑器同一套交互）：跨多个目录的改动不再是一长串平铺路径，
可以逐目录展开/折叠、一键全部展开，目录行显示其下文件数与增删汇总；
打开某个文件时，树会自动展开它所在的沿途目录，不会出现「diff 已经切过去、树里却看不到高亮」。

## 桌面版

```powershell
.\scripts\package-desktop.ps1 -Mirror   # -Mirror 使用国内镜像下载 Electron
```

产物：`desktop/dist/DeepSeek Harness-0.1.0-setup.exe`。安装后首次启动会引导填写 MySQL 连接与 API Key（口令用系统级加密落盘），随后由应用拉起内置后端与本地 Web 服务（仅监听回环），MySQL 库表自动创建。

## Linux 服务器部署

### 方式一：Docker Compose（推荐，一条命令）

不需要在宿主机装 JDK/Maven/Node/MySQL/Nginx，基础镜像与依赖全部走国内源。

```bash
cp .env.example .env               # Windows: copy .env.example .env
# 编辑 .env：至少填 MYSQL_ROOT_PASSWORD 与 DEEPSEEK_API_KEY
docker compose up -d --build       # 首次构建约 5~15 分钟
# 打开 http://localhost:8080
```

默认只绑定 `127.0.0.1`。要让局域网/公网访问，把 `.env` 里的 `HOST_BIND_IP` 改成 `0.0.0.0`，
并**必须**同时设置 `HARNESS_TOKEN`（随机长字符串）。

常用命令：

```bash
docker compose ps                    # 状态与健康检查
docker compose logs -f backend       # 后端日志
docker compose down                  # 停止（保留数据卷）
docker compose down -v               # 停止并删数据（慎用）
```

完整说明（国内源清单、数据持久化与备份、工作区目录、常见问题）见 [docs/docker-deploy.md](docs/docker-deploy.md)。

### 方式二：脚本直装

```bash
cd bash
# 参考 install.sh 安装 MySQL/JDK17/Node/nginx 并导入 schema.sql
dos2unix *.sh && ./start_backend.sh      # 启动后端（Java 17 环境自动探测）
./start_front.sh && sudo ./sync_nginx.sh # 构建前端并同步到 Nginx
./nginx_mod.sh                           # 写入 Nginx 配置（含 SSE 免缓冲）
./stop.sh                                # 停止服务
```

### 可选：附带 GMSSH（在浏览器里连服务器）

[GMSSH](https://github.com/GMSSH/GMSSH) 是官方开源的 SSH 桌面，能在浏览器里连服务器做终端、文件管理、资源监控、AI 运维。本项目把当成**独立服务**接入，不改动主应用架构：

```bash
# Docker：加一个 profile 即可，映射到 8081
docker compose --profile gmssh up -d --build

# 无 Docker 的 Linux：装成 systemd 服务
sudo bash bash/install_gmssh.sh -p 8081
```

然后在 `.env` 里告诉主应用它在哪，界面就会出现入口：

```ini
HARNESS_GMSSH_URL=http://127.0.0.1:8081
docker compose up -d --force-recreate backend   # 让后端读到新值
```

入口出现在两个位置：**对话页顶栏的服务器图标**（桌面端）／「更多」抽屉里的「打开 GMSSH」（移动端），以及**设置 → 服务器**页里的 GMSSH 卡片。`HARNESS_GMSSH_URL` 留空则入口整体隐藏。

> 它必须独立端口，不能挂在主前端的 `/gmssh/` 子路径下 —— GMSSH 前端资源的引用前缀是硬编码的绝对路径（新版 `/newweb/`、旧版 `/web/`），挂子路径会整站 404。
>
> 访问根路径 `/` 会被 301 跳到 `/newweb`，这是 GMSSH 自己的行为（由 `config.json` 的 `versionType` 决定）。所以**不要**为了省体积删掉离线包里的 `new_www/` 目录，否则端口通、容器 Up，但页面 404。详见 [docs/docker-deploy.md](docs/docker-deploy.md) 的「端口通但页面 404」。
>
> Windows 只有桌面客户端和在线 Web 版（没有服务端二进制），用 `.\scripts\install-gmssh.ps1` 选择方式。

> SSE 流式输出依赖反向代理关闭响应缓冲（`proxy_buffering off` + `gzip off`），`nginx_mod.sh` 已配置好；若自行改写 Nginx 配置，注意保留该 location 段。Docker 方案的等价配置在 `docker/nginx/default.conf.template`。

## 内置工具

对话中模型可调用：`session_info`、`todo_write`、`list_files`、`read_file`、`search_files`、`glob_files`、`file_info`、`git_status`、`git_diff`、`git_log`、`security_scan`、`git_commit_check`、`builtin_workflow`、`recognize_image`、`edit_file`、`edit_lines`、`write_file`、`apply_patch`、`move_path`、`delete_path`、`create_directory`、`run_command`、`process_status`、`process_stop`、`unit_test`、`functional_test`。

写大文件用 `write_file` 分段：先写第一段，再用 `write_file(append=true)` 逐段追加（单次建议 ≤32KB），避免单次内容过长导致调用失败或中断。读取大文件用 `read_file` 的 `offset`/`limit` 分段读。

按会话权限下发：`只读` 仅给信息与只读类工具，`自动（Ask）` 下写类工具需审批，`禁止` 不下发任何工具。

完整接口、事件与字段说明见 [docs/api.md](docs/api.md)。

## 安全说明

后端默认只监听回环地址，并对所有请求做 Host / Origin 白名单校验（防 DNS Rebinding 与 CSRF），设置 `HARNESS_TOKEN` 后还需携带访问令牌。文件与命令类工具均被限制在当前会话的工作区内。若要把服务暴露到局域网或公网，请自行评估并补齐鉴权，不要直接关闭这些校验。

## 开发约定

```bash
mvn spotless:apply            # 后端格式化（validate 阶段会强制检查，务必先格式化）
npm run lint && npm run format  # 前端
.\scripts\format.ps1          # 一键格式化（后端 + 前端）
```

## License

[Apache License 2.0](LICENSE)
