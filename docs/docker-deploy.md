# Docker 部署

用 Docker Compose 一条命令拉起整套服务（MySQL + 后端 + 前端/网关），不需要在宿主机装 JDK、Maven、Node、Nginx。

> **装不上 MySQL？** 本文档以 MySQL 为默认形态；如果目标机器拉不到 / 装不了 MySQL，
> 可以改用 H2 兜底模式（内嵌文件库，不需要 MySQL 容器）：
> 见 [H2 兜底模式（没有 MySQL 时）](#h2-兜底模式没有-mysql-时)。

## 为什么用这套方案

| 传统方式（`bash/*.sh`） | Docker 方式（本目录） |
| --- | --- |
| 宿主机装 MySQL、JDK 17、Maven、Node、Nginx | 只装 Docker |
| 多脚本按顺序执行（install → start_backend → start_front → sync_nginx → nginx_mod） | `docker compose up -d --build` |
| Maven / npm 依赖装在宿主机 | 依赖都在镜像层，互不污染 |
| 升级要重新装环境 | 重新 build 即可，数据在卷里 |
| 手写 Nginx 配置覆盖 `/etc/nginx/nginx.conf` | 配置随镜像走，可版本化 |

原有的 `bash/` 脚本、`scripts/` 脚本、桌面版打包**都保留不动**，Docker 是新增的一种部署方式，不影响现有功能。

## 四种部署组合（推荐用脚本一键切换）

项目依赖的两个中间件都可以省掉，因此有四种组合。
**不需要手动改 `.env`**：脚本会按参数选好 compose 文件组合并注入环境变量。

| 命令 | MySQL | Redis | 适用场景 |
| --- | --- | --- | --- |
| `.\scripts\docker-default.ps1` | 需要 | 需要 | 正式部署（完整能力） |
| `.\scripts\docker-default.ps1 -h2` | — | 需要 | 装不上 MySQL |
| `.\scripts\docker-default.ps1 -memory` | — | — | 只想要一键跑起来 |
| `.\scripts\docker-default.ps1 -h2 -memory` | — | — | 同上（显式写法） |

> `-memory` 本身就会带上 H2（因为「省掉 Redis」的场景通常也不想装 MySQL），
> 所以 `-memory` 与 `-h2 -memory` 等价，两种写法都支持。

其它开关：

| 开关 | 作用 |
| --- | --- |
| `-Down` | 停止当前组合（会用同一组 `-f`，因此能正确清理） |
| `-Logs` | 启动后持续跟踪 backend 日志 |
| `-NoBuild` | 跳过 `--build`，复用已有镜像（改完代码后不要加） |

示例：

```powershell
# 最省事：没有 MySQL、也没有 Redis
.\scripts\docker-default.ps1 -h2 -memory

# 看日志
.\scripts\docker-default.ps1 -h2 -memory -Logs

# 停掉
.\scripts\docker-default.ps1 -h2 -memory -Down
```

脚本做了这几件事，避免踩坑：

1. **首次运行自动从 `.env.example` 生成 `.env`**（compose 缺少 `MYSQL_ROOT_PASSWORD` 会拒绝启动），并提示你先填口令；
2. **切换组合时清理上一个组合遗留的容器**。例如从 `-h2`（有 redis）切到 `-h2 -memory`（不需要 redis），
   脚本会主动删除残留的 `redis` 容器——否则你会看到一个本该不存在的容器，误以为内存模式仍依赖 Redis；
3. **启动后打印访问地址、初始账号与停止命令**，不用回翻文档。

> 若执行策略阻止运行：
> `powershell -ExecutionPolicy Bypass -File scripts\docker-default.ps1 -h2 -memory`

### 不使用脚本时

脚本只是把 compose 参数拼好，等价于手动执行：

```bash
# 默认：MySQL + Redis
docker compose up -d --build

# 只有 H2
docker compose -f docker-compose.yml -f docker-compose.h2.yml up -d --build

# H2 + 进程内缓存（MySQL、Redis 都不需要）
docker compose -f docker-compose.yml -f docker-compose.h2.yml -f docker-compose.memory.yml up -d --build
```


## 国内镜像源

拉取速度是这套方案的重点，全部默认走国内源，实测可用：

| 用途 | 默认值 | 换源方式 |
| --- | --- | --- |
| 基础镜像（Docker Hub） | `docker.m.daocloud.io/library` | `.env` 里 `DOCKERHUB_MIRROR` |
| Maven 依赖 | `https://maven.aliyun.com/repository/public` | `.env` 里 `MAVEN_MIRROR` |
| npm 依赖 | `https://registry.npmmirror.com` | `.env` 里 `NPM_REGISTRY` |
| 运行时 apt（装 curl） | `https://mirrors.aliyun.com/ubuntu` | `.env` 里 `APT_MIRROR` |

`DOCKERHUB_MIRROR` 备选值：

- `docker.m.daocloud.io/library`（默认，DaoCloud 公共镜像）
- `docker.1ms.run/library`
- `dockerproxy.net/library`

如果只想换某一个镜像的来源，也可以在 `daemon.json` 里配 `registry-mirrors`，`Dockerfile` 不用改。

## 前置要求

- Docker 20.10+ 与 Docker Compose v2（`docker compose version` 能输出版本号）
- 至少 4GB 可用内存（Maven 构建阶段建议 6GB）
- 一个 OpenAI 兼容的模型 API Key

## 快速开始

### 1. 准备环境变量

```bash
cp .env.example .env      # Windows: copy .env.example .env
```

最少要改两项：

```ini
MYSQL_ROOT_PASSWORD=改成你自己的口令
DEEPSEEK_API_KEY=sk-xxxx
```

### 2. 一键启动

```bash
docker compose up -d --build
```

首次构建会下载基础镜像与依赖（后端 Maven + 前端 npm），大约 5~15 分钟。之后改代码再 build 走缓存，通常 1~2 分钟。

### 3. 访问

打开 http://localhost:8080 ，新建会话时选择工作区目录（容器内对应 `/workspace`）。

> 默认只绑定 `127.0.0.1`，仅本机可访问。

## 常用命令

```bash
docker compose ps                          # 查看服务状态与健康检查
docker compose logs -f backend             # 跟踪后端日志
docker compose logs -f frontend            # 跟踪 Nginx 日志
docker compose restart backend             # 重启单个服务
docker compose down                        # 停止（保留数据卷）
docker compose down -v                     # 停止并删除数据（慎用）
docker compose up -d --build backend       # 只重建后端
docker compose build --no-cache frontend   # 前端完全重建（换 npm 源后可用）
```

## 附带 GMSSH（浏览器里连服务器）

[GMSSH](https://github.com/GMSSH/GMSSH) 是官方开源的 SSH 桌面：在浏览器里就能连服务器做终端、文件管理、资源监控、AI 运维，相当于一个「Web 版 Xshell + WinSCP + 监控面板」。

本项目的做法是：**把它当成独立容器跑起来，然后在主界面留一个跳转入口**。

### 为什么不合并成一个端口

试过把它反代到主前端 Nginx 的 `/gmssh/` 子路径，但 GMSSH 的 `www/index.html` 里资源全是 `/assets/`、`/appcenter/` 这类**绝对路径**，挂到子路径下整站 404，而它没有可配置的 base 路径。所以只能同源不同端口，用按钮整页跳转。

### 启动

```bash
# 只启主应用（不装 GMSSH，行为和以前完全一样）
docker compose up -d --build

# 带上 GMSSH 一起
docker compose --profile gmssh up -d --build
```

GMSSH 默认映射到宿主机 `8081`。启动后**两个地方会出现入口**：

- 对话页顶栏的服务器图标按钮
- 「设置 → 服务器」里的「GMSSH 服务器桌面」卡片

### 让按钮显示出来

入口是否显示由 `.env` 里的 `HARNESS_GMSSH_URL` 决定，**留空就不显示**（避免给出一个点了必然打不开的按钮）：

```ini
# 本机访问
HARNESS_GMSSH_URL=http://127.0.0.1:8081
# 从别的机器访问（换成服务器实际 IP 或域名）
# HARNESS_GMSSH_URL=http://192.168.1.10:8081
```

改完重建后端让它生效：

```bash
docker compose up -d --force-recreate backend
```

### 相关变量

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `GMSSH_PORT` | `8081` | 宿主机映射端口 |
| `GMSSH_VERSION` | `0.0.22` | 离线包版本，也是镜像 tag |
| `GMSSH_PKG_URL` | 官方 GitHub x86 包 | ARM 机器改成 `.../arm/gm_arm.0.0.22.tar.gz` |
| `GMSSH_PKG_PROXY` | 空 | 下载加速前缀，如 `https://ghfast.top/` |
| `GMSSH_AUTH_CODE` | 空 | 官方 `authCode` 授权码，留空不启用 |
| `HARNESS_GMSSH_URL` | 空 | 主界面跳转地址；空 = 不显示入口 |

### 安全提醒

GMSSH 能登录服务器，暴露面比主前端更大：

- 默认只绑定 `127.0.0.1`，和主前端同一个 `HOST_BIND_IP`
- 要对局域网/公网开放时，先在 GMSSH 里设强口令，并考虑在它前面加一层 HTTPS
- 它与本项目的「AI 远程命令」是**两条独立通道**：AI 的命令仍受「命令执行策略」审批，你在 GMSSH 里的操作则完全自主

### 常见问题

**构建时报 `Connection refused` / `download timed out`**

现象（`docker compose --profile gmssh up -d --build` 的输出）：

```
Connecting to raw.githubusercontent.com (185.199.111.133:443)
wget: can't connect to remote host (185.199.111.133): Connection refused
```

这是**构建容器出网**的问题，不是包地址写错了。有两个独立原因，都已被 Dockerfile 处理：

1. **容器没有 IPv6 出口**。容器内 DNS 会优先解析出 GitHub 的 IPv6 地址（`2606:50c0:8001::154`），
   而 Docker 默认 bridge 网络不通 IPv6，于是直接拒连——**哪怕宿主机自己能上 IPv6**。
   现在用 `curl -4` 强制 IPv4。
2. **raw 直连太慢**。实测容器内直连 `raw.githubusercontent.com` 只有 ~200KB/s，
   40MB 的包 60 秒只下到 13MB 就断。现在默认走 `https://ghfast.top/` 前缀（实测 5.4MB/s、7 秒完成）。

**不需要改 `.env`**：`GMSSH_PKG_PROXY` 留空或写成空值都会自动回落到加速源。
想换源就在 `.env` 里指定，例如：

```ini
GMSSH_PKG_PROXY=https://ghfast.top/
# 或直接给完整地址
GMSSH_PKG_URL=https://your-mirror.example.com/gm_x86.0.0.22.tar.gz
```

验证容器内到该源的连通性（把 URL 换成你要用的）：

```bash
docker run --rm docker.m.daocloud.io/library/alpine:3.20 sh -c \
  "apk add --no-cache curl ca-certificates >/dev/null; \
   curl -4 -sI -o /dev/null -w '%{http_code} %{time_total}s\n' https://ghfast.top/https://raw.githubusercontent.com/GMSSH/GMSSH/main/README.md"
```

**ARM 机器（如 Oracle ARM、树莓派）**：默认包是 x86 的，会报 `exec format error`。最简单是在 `.env` 里改架构：

```ini
GMSSH_ARCH=arm
```

也可以直接指定完整地址（自己换了镜像时用这种）：

```ini
GMSSH_PKG_URL=https://raw.githubusercontent.com/GMSSH/GMSSH/main/private-release/0.0.22/arm/gm_arm.0.0.22.tar.gz
```

**按钮不显示**：确认 `HARNESS_GMSSH_URL` 有值，并且重建过 backend。

**端口通但页面 404（最常见的坑）**

`8081` 能连上、容器也 `Up`，但打开就是 404 ——这**不是**端口、反代或防火墙问题，而是前端资源目录缺失。

GMSSH 官方包顶层有**两套**完整前端，靠 `config.json` 的 `versionType` 选择：

| 目录 | index.html 里的资源前缀 | 访问路径 |
| --- | --- | --- |
| `www/` | `/web/assets/...` | `/web/` |
| `new_www/` | `/newweb/assets/...` | `/newweb/` |

`versionType=2` 用的是新版，所以 `GET /` 会 **无条件 301 跳到 `/newweb`**。这个跳转与目录是否存在无关：`new_www/` 一旦缺失，浏览器跟随后就落在 404（此时 `/web/` 仍是 200，容易误判成“只有根路径坏了”）。

> 本项目的 `Dockerfile.gmssh` 早期版本曾为省体积删掉 `new_www/`，正好踩中这个坑，现已修正并在构建时加了目录存在性断言。

自查命令：

```bash
# 容器内两套目录是否都在
docker compose exec gmssh ls /app/gs

# 期望：/ -> 301、/newweb/ -> 200、/web/ -> 200
docker compose exec gmssh wget -S -O /dev/null http://127.0.0.1/newweb/ 2>&1 | head -5
```

若 `/newweb/` 是 404，重建镜像即可（不要自己删包内目录）：

```bash
docker compose --profile gmssh build --no-cache gmssh
docker compose --profile gmssh up -d --force-recreate gmssh
```

**没有 Docker 的 Linux 服务器**：用 `sudo bash bash/install_gmssh.sh -p 8081` 直接装成 systemd 服务。

**Windows**：官方只有桌面客户端和在线 Web 版，没有服务端二进制。用 `.\scripts\install-gmssh.ps1` 选择下载客户端，或用 Docker Desktop 跑容器版。

## 访问控制与安全

项目后端自带三层校验（见 `LocalAccessFilter`）：

1. `HARNESS_TOKEN` —— 设置后所有请求须带 `X-Harness-Token`
2. Host 白名单 —— 防 DNS Rebinding
3. Origin 白名单 —— 防 CSRF

Docker 方案里：**令牌由 Nginx 统一注入**，浏览器端无感知，前端代码零改动。

### 关于 403 与 CORS（重要）

Nginx 转发时必须保留**含端口的原始 Host**，模板里用的是：

```nginx
map $http_host $forward_host {
    ""      $host;
    default $http_host;
}
proxy_set_header Host $forward_host;
```

不能用 `$host`：`$host` 会丢掉端口。浏览器访问 `http://127.0.0.1:8080` 时带的是
`Origin: http://127.0.0.1:8080`，后端若收到 `Host: 127.0.0.1`（无端口），Spring 的同源判定会
认为两者不一致，转而查 CORS 白名单，白名单里没有 8080 就返回 `403 Invalid CORS request`。

同时后端 `harness.cors-allowed-origins` 也补了 8080 兜底（端口可用 `HARNESS_HTTP_PORT` 覆盖，
compose 已让它跟随 `FRONTEND_PORT`）。两者是「主修复 + 兜底」关系，改任意一边都不会再 403。

### 只在本机用（默认）

`HOST_BIND_IP=127.0.0.1`，安全。`HARNESS_TOKEN` 可留空。

### 要让局域网或公网访问

```ini
HOST_BIND_IP=0.0.0.0
HARNESS_TOKEN=<openssl rand -hex 32 生成的随机串>
```

**`HARNESS_TOKEN` 必须设置**：不设等于把「文件读写 + 命令执行」接口对外开放。后端启动时也会在日志里打醒目告警。

## H2 兜底模式（没有 MySQL 时）

有些环境里 MySQL 就是装不上（内网镜像缺失、机器资源不够、客户不允许装数据库）。
H2 是内嵌文件数据库：不需要 mysql 容器，数据落在后端自己目录下的一个文件里。

### 启动

```bash
# 默认形态（MySQL）
docker compose up -d --build

# H2 兜底形态（不启动 mysql 容器）
docker compose -f docker-compose.yml -f docker-compose.h2.yml up -d --build
```

停止时用同一组 `-f` 参数，否则 compose 会认为是另一套工程：

```bash
docker compose -f docker-compose.yml -f docker-compose.h2.yml down
```

### 它到底改了什么

| 文件 | 作用 |
| --- | --- |
| `docker-compose.h2.yml` | 把 `mysql` 收进一个不启用的 profile，并覆盖后端的数据源与建表脚本 |
| `docker-compose.yml` | 给 `backend.depends_on.mysql` 标了 `required: false`，否则 H2 模式下 compose 会以「依赖的服务未启用」拒绝启动 |

后端会因此拿到 `HARNESS_DB_TYPE=h2`，从而：

- 激活 `application-h2.yml`（数据源 + `schema-h2.sql`）；
- 分页插件切到 H2 方言；
- 启动日志明确打印 `当前为 H2 兜底模式` 与库文件路径。

### 数据在哪、怎么备份

H2 文件位于 `backend-data` 卷内的 `/data/db/harness.mv.db`，与 MySQL 模式共用同一个卷名。

```bash
# 备份（把库文件拷出来）
docker compose -f docker-compose.yml -f docker-compose.h2.yml cp \
  backend:/data/db/harness.mv.db ./h2-backup-$(date +%Y%m%d).mv.db

# 彻底重来（会连卷一起删，数据不可恢复）
docker compose -f docker-compose.yml -f docker-compose.h2.yml down -v
```

### 使用限制（重要）

- **数据与 MySQL 不互通**：H2 里建的账号、聊出来的会话，切回 MySQL 后都不会带过去。
  这是刻意的——H2 是应急通路，不该有机会污染正式库；
- **单进程独占**：同一个 `.mv.db` 文件同一时刻只能被一个进程打开。
  H2 模式下不要再另开一个后端指向同一个卷；
- **Redis 仍需要**：登录会话与限流默认依赖 Redis，因此本模式**仍需 redis 容器**。
  如果连 Redis 也装不了，见下一节的「完全无中间件」组合。
- **适合单机/小规模**：H2 不是为多副本并发写的，请不要在这种模式下横向扩容后端。

### 常见问题

**启动后日志里出现 `UnknownHostException: mysql`**
说明只设了 `HARNESS_DB_TYPE=h2`，但没带上覆盖文件——`SPRING_DATASOURCE_URL` 仍指向 mysql 容器名。
必须用 `-f docker-compose.yml -f docker-compose.h2.yml` 两个文件一起启动。

**`docker compose down` 之后 mysql 容器又出现了**
`down` 没带 `-f` 参数，compose 按默认文件解析，自然认为 mysql 该在。用同一组 `-f` 关闭。



### 连 Redis 也不要（完全无中间件）

如果目标机器既装不上 MySQL、也装不上 Redis，可以再加一个环境变量：

```bash
# 在 .env 里加一行（或直接 export）
HARNESS_CACHE_TYPE=memory

# 然后仍然用 H2 覆盖文件启动
docker compose -f docker-compose.yml -f docker-compose.h2.yml up -d --build
```

此时限流令牌桶与登录会话都改在**进程内**，不再需要 redis 容器。

| | 默认 | H2 | H2 + memory |
| --- | --- | --- | --- |
| MySQL 容器 | 需要 | 不需要 | 不需要 |
| Redis 容器 | 需要 | 需要 | **不需要** |
| 重启后登录态 | 保留 | 保留 | **丢失，需重新登录** |
| 重启后限流计数 | 保留 | 保留 | **清零** |
| 多副本部署 | 支持 | 支持 | **不支持** |

⚠️ 最后两种模式的代价都是真实存在的，启动日志会打 WARN/ERROR 提醒。
这套组合只适合**单机、自用、或临时把系统跑起来**；要对外提供服务时，
请把 `HARNESS_CACHE_TYPE` 设回 `redis` 并部署 Redis。

> 说明：`HARNESS_CACHE_TYPE` 是后端读取的环境变量，直接写在 `docker-compose.yml`
> 的 backend 环境里，因此不需要新增覆盖文件，用 `.env` 或宿主机环境变量即可。

## 数据持久化

| 卷 | 挂载点 | 内容 |
| --- | --- | --- |
| `deepseek-harness-mysql-data` | `/var/lib/mysql` | 数据库全部数据 |
| `deepseek-harness-backend-data` | `/data` | 凭证加密主密钥 `.secret.key`、临时会话目录 |
| `deepseek-harness-gmssh-data` | `/app/config` | GMSSH 配置与已保存的服务器连接凭据 |
| 宿主机 `WORKSPACE_HOST_DIR` | `/workspace` | 模型读写文件、执行命令的范围 |

> `backend-data` 卷很关键：里面是服务器密码的加密主密钥。**不挂卷时容器重建，已保存的 SSH 服务器密码全部无法解密。**
>
> `gmssh-data` 同理：删掉它等于把 GMSSH 里配置过的服务器与凭据全部清空。

备份：

```bash
docker compose exec mysql mysqldump -uroot -p"$MYSQL_ROOT_PASSWORD" deepseek_harness > backup.sql
docker run --rm -v deepseek-harness-backend-data:/data -v "$PWD":/backup alpine tar czf /backup/backend-data.tgz -C /data .
```

## 工作区目录

模型的文件读写与命令执行都限定在会话工作区内。容器里只能看到挂载进去的目录：

```ini
# 让容器操作你的项目目录
WORKSPACE_HOST_DIR=/home/you/projects/my-app
```

新建会话时在目录选择器里填 `/workspace`（或它的子目录）。

> 容器内**没有**宿主机的 JDK / Node / Maven，所以 `run_command` 里执行 `npm test`、`mvn compile` 这类命令会失败。需要这些能力时，要么换用 `bash/` 的传统部署方式，要么在 `Dockerfile.backend` 里追加对应的运行时（会增加镜像体积）。

## 常见问题

### 构建时基础镜像拉取超时

```
failed to fetch oauth token ... dial tcp ... connectex
```

换一个国内镜像源：

```bash
docker compose build --build-arg DOCKERHUB_MIRROR=docker.1ms.run/library backend
```

或写进 `.env` 后重新 build。确认镜像源是否可达：

```bash
docker pull docker.m.daocloud.io/library/mysql:8.0
```

### npm install 卡住

确认 `NPM_REGISTRY=https://registry.npmmirror.com`，然后 `docker compose build --no-cache frontend`。

### 后端启动失败，日志报连不上数据库

```bash
docker compose logs backend | grep -i -E "access denied|communications link"
```

常见原因：`.env` 里的 `MYSQL_ROOT_PASSWORD` 改过，但数据卷里还是旧口令初始化出来的数据。开发阶段可 `docker compose down -v` 重来；生产环境请用 `ALTER USER` 改口令，不要删卷。

### 页面能打开，但接口 401

`.env` 里设了 `HARNESS_TOKEN`，但 `frontend` 容器没拿到同一个值。两个服务必须用同一个 `.env`，改完执行：

```bash
docker compose up -d --force-recreate frontend backend
```

### 接口返回 403 Invalid CORS request

浏览器访问时带了 `Origin`，但后端判定为跨域且该 Origin 不在白名单里。本方案的 Nginx 模板已保留
含端口的 Host（见「关于 403 与 CORS」一节），正常部署不会出现。

若你自行改过 Nginx 配置或换了对外端口，检查两点：

```bash
# 1) 确认转发的是含端口的原始 Host，而不是 $host
docker compose exec frontend grep -n "proxy_set_header Host" /etc/nginx/conf.d/default.conf

# 2) 换了对外端口时，确认后端拿到了同一个端口号（CORS 白名单据此拼出）
docker compose exec backend printenv HARNESS_HTTP_PORT
```

改了 `FRONTEND_PORT` 后，`HARNESS_HTTP_PORT` 会自动跟随，重建即可：

```bash
docker compose up -d --force-recreate frontend backend
```

### 流式对话卡顿、一段一段地出

Nginx 的 SSE 配置被改坏了。`docker/nginx/default.conf.template` 里这几项不能删：

```nginx
proxy_buffering off;
gzip off;
proxy_read_timeout 3600s;
```

### 中文乱码

确认 `.env` 里 `TZ=Asia/Shanghai`，且 MySQL 用 `utf8mb4`（compose 已通过 `--character-set-server=utf8mb4` 指定）。

### 想改端口

`.env` 里改 `FRONTEND_PORT`，然后 `docker compose up -d frontend`。

## 目录说明

```
docker/
├── Dockerfile.backend           后端两阶段构建（maven → JRE）
├── Dockerfile.frontend          前端两阶段构建（node → nginx）
├── Dockerfile.gmssh             GMSSH 镜像（官方离线包 → alpine 运行）
├── gmssh-entrypoint.sh          GMSSH 容器入口：改端口后前台起服务
└── nginx/
    └── default.conf.template    站点 + 反代 + SSE 配置模板
docker-compose.yml               三服务编排（可加 --profile gmssh 启用第四个）
docker-compose.h2.yml            H2 兜底模式覆盖文件（不启动 mysql 容器）
.env.example                     环境变量模板
bash/install_gmssh.sh            无 Docker 的 Linux：装成 systemd 服务
scripts/install-gmssh.ps1        Windows：桌面客户端 / Docker 两种方式引导
```

镜像里的配置与项目原有实现保持一致，几个容易踩的点已经在 `Dockerfile` 注释里写明：

- `HARNESS_ADDRESS=0.0.0.0` —— 项目默认只监听回环地址，容器内必须放开
- `DEEPSEEK_HARNESS_DATA_DIR=/data` —— 主密钥落卷的位置
- `-Djdk.httpclient.keepalive.timeout=15` —— `pom.xml` 里只配在 `mvn spring-boot:run` 上，直接跑 jar 要补
- `-Dspotless.check.skip=true` —— 容器内不校验格式，避免宿主机换行符差异导致构建失败
