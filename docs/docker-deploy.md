# Docker 部署

用 Docker Compose 一条命令拉起整套服务（MySQL + 后端 + 前端/网关），不需要在宿主机装 JDK、Maven、Node、Nginx。

## 为什么用这套方案

| 传统方式（`bash/*.sh`） | Docker 方式（本目录） |
| --- | --- |
| 宿主机装 MySQL、JDK 17、Maven、Node、Nginx | 只装 Docker |
| 多脚本按顺序执行（install → start_backend → start_front → sync_nginx → nginx_mod） | `docker compose up -d --build` |
| Maven / npm 依赖装在宿主机 | 依赖都在镜像层，互不污染 |
| 升级要重新装环境 | 重新 build 即可，数据在卷里 |
| 手写 Nginx 配置覆盖 `/etc/nginx/nginx.conf` | 配置随镜像走，可版本化 |

原有的 `bash/` 脚本、`scripts/` 脚本、桌面版打包**都保留不动**，Docker 是新增的一种部署方式，不影响现有功能。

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

## 数据持久化

| 卷 | 挂载点 | 内容 |
| --- | --- | --- |
| `deepseek-harness-mysql-data` | `/var/lib/mysql` | 数据库全部数据 |
| `deepseek-harness-backend-data` | `/data` | 凭证加密主密钥 `.secret.key`、临时会话目录 |
| 宿主机 `WORKSPACE_HOST_DIR` | `/workspace` | 模型读写文件、执行命令的范围 |

> `backend-data` 卷很关键：里面是服务器密码的加密主密钥。**不挂卷时容器重建，已保存的 SSH 服务器密码全部无法解密。**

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
└── nginx/
    └── default.conf.template    站点 + 反代 + SSE 配置模板
docker-compose.yml               三服务编排
.env.example                     环境变量模板
```

镜像里的配置与项目原有实现保持一致，几个容易踩的点已经在 `Dockerfile` 注释里写明：

- `HARNESS_ADDRESS=0.0.0.0` —— 项目默认只监听回环地址，容器内必须放开
- `DEEPSEEK_HARNESS_DATA_DIR=/data` —— 主密钥落卷的位置
- `-Djdk.httpclient.keepalive.timeout=15` —— `pom.xml` 里只配在 `mvn spring-boot:run` 上，直接跑 jar 要补
- `-Dspotless.check.skip=true` —— 容器内不校验格式，避免宿主机换行符差异导致构建失败