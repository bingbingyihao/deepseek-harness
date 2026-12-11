# 自动安装与启动

`install/` 目录下提供两个**逻辑完全一致**的安装脚本（只有命令不同）：

| 平台 | 脚本 | 说明 |
| --- | --- | --- |
| Windows | `auto_install.ps1` | PowerShell 5.1+ / 7+ |
| Linux | `auto_install.bash` | 需要 `bash`、`curl`（或 `wget`） |

脚本会依次完成：**检测环境 → 下载源码 → 安装缺失依赖 → 部署启动 → 输出访问地址**。
重复执行是安全的（幂等），不会推翻已有环境。

## 快速开始

### Linux（一条命令）

```bash
# 交互式安装（推荐首次使用）
curl -fsSL https://gitee.com/bingbingyihao/deepseek-harness/raw/master/install/auto_install.bash -o auto_install.bash
sudo bash auto_install.bash
```

### Windows

```powershell
# 下载脚本后执行（首次会自己拉取仓库）
Invoke-WebRequest -Uri https://gitee.com/bingbingyihao/deepseek-harness/raw/master/install/auto_install.ps1 -OutFile auto_install.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File .\auto_install.ps1
```

> 如果已在仓库目录内，直接 `.\install\auto_install.ps1` 即可，会自动复用当前代码。

## 两种部署方式

### 方式一：Docker（推荐）

选择后脚本会：

1. 检测 Docker CLI / daemon / Compose 三层状态（缺哪层装哪层）；
2. Windows 上用 `winget` 装 Docker Desktop，Linux 上用官方脚本 + 包管理器兜底；
3. Docker Desktop 未启动时自动拉起，并轮询到 daemon 就绪为止；
4. 生成 `.env`，并**主动探测镜像源可用性**（`.`env` 里的旧镜像站失效时自动换掉）；
5. `docker compose up -d --build`，然后轮询页面直到真正可访问才报成功。

优点：环境隔离、自带 Nginx、`docker compose down` 即可停服。

### 方式二：本机直接安装

选择后脚本会：

1. 检查 JDK 17+ / Maven / Node.js，缺失则安装；
2. **让你选择**数据库与缓存：
   - 数据库：`MySQL`（未装则自动装）或 `H2`（零依赖）
   - 缓存：`Redis`（未装则自动装）或 `进程内`（零依赖）
3. 如果检测到**已有** MySQL / Redis 在运行，会提示输入连接信息复用它们，而不是重复安装；
4. 打包后端（先 `mvn spotless:apply` 格式化，再 `mvn package`）、构建前端（`vite build`）；
   > 为什么要先格式化：pom 把 `spotless:check` 绑在 `validate` 阶段，校验不过就直接 BUILD FAILURE。
   > 而 spotless 的 Java 格式含「行尾符」判定 —— Windows 上要求 CRLF，而 Gitee 的 zip 包是 LF，
   > 于是一份代码没动，359 个文件也会全部被判违规。Docker 构建走 `-Dspotless.check.skip=true`，
   > 本机直装按 `bash/start_backend.sh` 的既有做法先 `spotless:apply`。
5. 建库 + 导入表结构（幂等）；
6. 启动后端 jar 与前端 `vite preview`，输出访问地址。

> 直装模式用 `vite preview` 托管前端，适合试用与内网验证。
> **长期运行请用 Docker 部署**（自带 Nginx 与进程守护）。

## 常用参数

两个脚本参数名完全一致（PS 用 `-Name value`，Bash 用 `--name value`）：

| 参数 | 说明 |
| --- | --- |
| `-Mode docker\|native` / `--mode` | 部署方式（不填则交互选择） |
| `-Database mysql\|h2` / `--database` | 直装模式的数据库 |
| `-Cache redis\|memory` / `--cache` | 直装模式的缓存 |
| `-InstallDir` / `--install-dir` | 安装目录（Linux 默认 `/opt/deepseek-harness`） |
| `-DbHost/-DbPort/-DbUser/-DbPassword/-DbName` | MySQL 连接信息 |
| `-RedisHost/-RedisPort/-RedisPassword` | Redis 连接信息 |
| `-FrontendPort` / `--port` | 对外端口（默认 8080） |
| `-BindIp` / `--bind` | 监听地址（默认 `127.0.0.1`） |
| `-ApiKey` / `--api-key` | 模型 API Key（可之后在设置中心配） |
| `-CheckOnly` / `--check-only` | **只做环境检查**，不安装、不启动 |
| `-Yes` / `--yes` | 非交互，全部取默认值 |
| `-NoClone` / `--no-clone` | 使用已有代码，不下载 |

### 全自动示例

```bash
# Docker，对外暴露
sudo bash auto_install.bash --mode docker --yes --bind 0.0.0.0

# 直装 + 零外部依赖（H2 + 进程内缓存）
sudo bash auto_install.bash --mode native --database h2 --cache memory --yes

# 只体检，不改动系统
bash auto_install.bash --check-only --mode native
```

```powershell
.\auto_install.ps1 -Mode docker -Yes
.\auto_install.ps1 -CheckOnly -Mode native
```

## 排障

- **先跑 `-CheckOnly` / `--check-only`**：它只探测不安装，能快速看出缺什么。
- 每次执行的完整日志：
  - Windows：`%TEMP%\dsh-install-<时间戳>.log`
  - Linux：`/tmp/dsh-install-<时间戳>.log`
- 直装模式的运行配置与日志在安装目录下：`install/.env.native`、`install/logs/`。

### 长任务会实时显示进度

Docker 构建、`mvn package`、`npm install` 等长步骤不会让屏幕空着：

- 子进程输出**逐行实时打印**到控制台；
- 若连续 5 秒没有新输出，会打印一行心跳（已运行时长 + 旋转指示），
  例如 `正在构建镜像 … 已运行 02:35 /`，让人知道它没卡死。

Windows 侧的实现刻意用了「不重定向子进程输出、只轮询退出状态」的朴素写法。
原因是在 PowerShell 5.1 上其它几种写法都有硬伤（详见脚本内注释）：
用 `Start-Process -PassThru` 拿不到 `ExitCode`，会把**构建失败误判成成功**；
用 `Diagnostics.Process` 的异步输出事件则会因「scriptblock 不能作为
.NET 事件委托在后台线程执行」而让整个进程崩溃。

因为输出直接进控制台，这类步骤不会把完整输出写进安装日志（日志里只有
退出码与耗时）。需要完整输出时用 `docker compose logs` 或手动重定向。

### 默认账号

首次启动会自动创建管理员：**`admin` / `admin123`**，登录后请立即在「个人中心 → 修改口令」里改掉。

## 实现说明

两个脚本刻意保持**逐函数对应**（函数名相同，仅命令不同）：
`show_system_info` / `fetch_source` / `detect_docker` / `install_mysql` / `build_backend` …
修改其中一边时请同步另一边。

几个刻意为之的设计：

- **优先下载压缩包而非 `git clone`**：干净服务器往往没有 git，压缩包只走一次 HTTP；git 仅作兜底。
- **端口探测而非命令探测**：判断 MySQL/Redis 是否可用看端口能否连通，因为「装了但没启动」太常见。
- **工具检测三重判断**：MySQL/Redis 用「进程 or 服务 or 命令」，避免「装了且在跑但不在 PATH」被误判成未安装。
- **预检不越界**：`-CheckOnly` 只报告结论，绝不安装任何东西。
- **等到真能访问才算成功**：容器 Up / 进程起来都不等于应用可用，脚本会轮询 HTTP 再报结果。