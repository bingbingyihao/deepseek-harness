#!/usr/bin/env bash
# ============================================================================
# DeepSeek Harness —— 自动安装与启动脚本（Linux / Bash）
#
# 用法：
#   sudo bash install/auto_install.sh
#
# 或者一条命令直接从远端拉取执行（无需先克隆仓库）：
#   curl -fsSL https://gitee.com/bingbingyihao/deepseek-harness/raw/master/install/auto_install.sh | sudo bash
#
# 支持两种部署方式：
#   1) Docker   - 自动检测/安装 Docker + Compose，再 compose 一键起
#   2) 本机直装 - 自选是否使用 MySQL / Redis，检测并安装缺失项，
#                 然后打包后端、初始化数据库、启动前后端
#
# 设计要点：
#   · 幂等：重复执行只补缺失步骤，不推翻已有环境；
#   · 可回退：任一步失败都给出明确的「接下来该做什么」；
#   · 与 auto_install.ps1 逻辑一一对应（只有命令不同），改动时请同步两个文件。
# ============================================================================

set -o pipefail

# 刻意不用 set -e：本脚本大量使用「命令失败 → 走兜底分支」的写法，
# set -e 会让这些兜底逻辑直接退出，反而更难用。

# ---------------------------------------------------------------------------
# 全局变量
# ---------------------------------------------------------------------------
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" 2>/dev/null && pwd)"
PROJECT_ROOT=""
STEP_NO=0
TOTAL_STEPS=7
LOG_FILE="/tmp/dsh-install-$(date +%Y%m%d-%H%M%S).log"

# 命令行参数（与 ps1 同名同义）
MODE=""
REPO_URL="https://gitee.com/bingbingyihao/deepseek-harness.git"
ARCHIVE_URL="https://gitee.com/bingbingyihao/deepseek-harness/repository/archive/master.zip"
BRANCH="master"
INSTALL_DIR=""
DATABASE=""
CACHE=""
DB_HOST="127.0.0.1"
DB_PORT="3306"
DB_USER="root"
DB_PASSWORD=""
DB_NAME="deepseek_harness"
REDIS_HOST="127.0.0.1"
REDIS_PORT="6379"
REDIS_PASSWORD=""
FRONTEND_PORT="8080"
BIND_IP="127.0.0.1"
API_KEY=""
MAVEN_MIRROR_URL=""
NPM_REGISTRY_URL=""
CHECK_ONLY=0
ASSUME_YES=0
NO_CLONE=0
FORCE_BUILD=0

# ---- HTTPS / 自签名证书 / 跨域白名单（由 harness-https-helper.sh 实现） ----
# 【默认开启 HTTPS】
# 这个 agent 平台上会传输模型 API Key 与对话内容，明文 HTTP 不合适，
# 所以默认就走 HTTPS（自动生成自签名证书，用户无需准备任何东西）。
#   想退回纯 HTTP（例如只在内网调试、不想装 Nginx）：--no-https
# HTTPS_MODE 取值：self=自签名（默认）｜cert=用已有证书｜off=不启用
HTTPS_MODE="self"
# 【默认 8443 而不是 443】
# 客户的生产服务器上 443 往往已被占用（宝塔面板、已有网站、控制台等）。
# 用 8443 能最大限度避免「装完把别人的站点挤掉」。
# 需要 443 时显式指定：--https-port 443
HTTPS_PORT="8443"
# 标记「用户是否显式传了 --https-port」：传了就尊重，不传才交互询问
HTTPS_PORT_SET=0
SSL_CERT_FILE=""
SSL_KEY_FILE=""
SSL_CN=""
CERT_DIR="/etc/deepseek-harness/ssl"
# 用户用 --domain 声明的对外访问地址，逗号累积
DOMAIN_LIST=""
# 自动探测到的公网 IP（安装时填，用于跨域白名单，避免用户漏配）
PUBLIC_IP=""
# 安装时计算出来、要注入给后端的白名单（逗号分隔）
CORS_ORIGINS=""
ALLOWED_HOSTS=""
# helper 脚本路径（与本文件同目录）
HELPER_SH="$(cd "$(dirname "${BASH_SOURCE[0]}")" 2>/dev/null && pwd)/harness-https-helper.sh"

# ---------------------------------------------------------------------------
# 输出
# ---------------------------------------------------------------------------
# 【必须用 $'...' 而不是 '...'】
# 单引号里的 \033 只是「反斜杠+0+3+3」四个普通字符，printf '%s' 不会解释转义，
# 于是终端上直接显示成字面量 \033[36m（服务器上看到的那堆怪字符就是它）。
# $'...' 是 bash 的 ANSI-C quoting，会把 \033 解析成真正的 ESC 字节。
# 另外只用「非空即上色」判断：即使 TERM 未设置也照常上色，
# 避免某些环境（如非交互 ssh、TERM 为空）反而退化成打印一堆字面量。
C_RESET=''; C_RED=''; C_GREEN=''; C_YELLOW=''; C_CYAN=''; C_GRAY=''; C_DCYAN=''; C_DYELLOW=''
if [ -t 1 ]; then
    C_RESET=$'\033[0m'; C_RED=$'\033[31m'; C_GREEN=$'\033[32m'; C_YELLOW=$'\033[33m'
    C_CYAN=$'\033[36m'; C_GRAY=$'\033[90m'; C_DCYAN=$'\033[36m'; C_DYELLOW=$'\033[33m'
fi

# 兜底：把「已定义成字面量 \033」的情况纠正过来。
# 上面的 $'...' 已能解决，这里再防一手（例如某些 shell 不认 $'...'），
# 用 printf '%b' 现场解析一次，保证变量里存的是真 ESC。
if [ -n "$C_CYAN" ] && [ "${C_CYAN#\\033}" != "$C_CYAN" ]; then
    C_RESET=$(printf '%b' '\033[0m')
    C_RED=$(printf '%b' '\033[31m')
    C_GREEN=$(printf '%b' '\033[32m')
    C_YELLOW=$(printf '%b' '\033[33m')
    C_CYAN=$(printf '%b' '\033[36m')
    C_GRAY=$(printf '%b' '\033[90m')
    C_DCYAN=$(printf '%b' '\033[36m')
    C_DYELLOW=$(printf '%b' '\033[33m')
fi

banner() {
    printf '\n%s%s%s\n' "$C_DCYAN" "$(printf '=%.0s' $(seq 1 74))" "$C_RESET"
    printf '  %s%s%s\n' "$C_CYAN" "$1" "$C_RESET"
    printf '%s%s%s\n' "$C_DCYAN" "$(printf '=%.0s' $(seq 1 74))" "$C_RESET"
}

step() {
    STEP_NO=$((STEP_NO + 1))
    printf '\n%s[%s/%s] %s%s\n' "$C_CYAN" "$STEP_NO" "$TOTAL_STEPS" "$1" "$C_RESET"
}

# 所有日志统一输出到 stderr。
#
# 为什么不写 stdout：这些函数可能被「命令替换」间接调用
# （历史上就踩过：x="$(some_func)" 把菜单和日志一起吞进变量，
#   终端只剩一个孤零零的光标在等输入）。日志走 stderr 后，
# stdout 就干净地留给「真正要给调用方取的值」，两者互不干扰。
ok()   { printf '  %s[OK]%s   %s\n' "$C_GREEN" "$C_RESET" "$1" >&2; }
info() { printf '  %s[信息]%s %s\n' "$C_GRAY" "$C_RESET" "$1" >&2; }
warn() { printf '  %s[注意]%s %s\n' "$C_YELLOW" "$C_RESET" "$1" >&2; }
err()  { printf '  %s[失败]%s %s\n' "$C_RED" "$C_RESET" "$1" >&2; }

# 致命错误：打印定位建议后退出
die() {
    local message="$1"
    local hint="${2:-}"
    printf '\n%s%s%s\n' "$C_RED" "$(printf -- '-%.0s' $(seq 1 74))" "$C_RESET"
    printf '  %s安装中止：%s%s\n' "$C_RED" "$message" "$C_RESET"
    if [ -n "$hint" ]; then
        printf '\n  %s建议：%s\n' "$C_YELLOW" "$C_RESET"
        printf '%s\n' "$hint" | while IFS= read -r line; do
            printf '  %s%s%s\n' "$C_YELLOW" "$line" "$C_RESET"
        done
    fi
    if [ -f "$LOG_FILE" ]; then
        printf '\n  %s完整日志：%s%s\n' "$C_GRAY" "$LOG_FILE" "$C_RESET"
    fi
    printf '%s%s%s\n\n' "$C_RED" "$(printf -- '-%.0s' $(seq 1 74))" "$C_RESET"
    exit 1
}

# 执行命令并落日志
run_logged() {
    local what="$1"; shift
    local out
    out="$("$@" 2>&1)"
    local code=$?
    {
        printf '\n### %s (exit=%s)\n' "$what" "$code"
        printf '%s\n' "$out"
    } >> "$LOG_FILE" 2>/dev/null
    printf '%s\n' "$out"
    return $code
}

cmd_exists() { command -v "$1" >/dev/null 2>&1; }

# ---------------------------------------------------------------------------
# 长任务执行：实时输出 + 空闲心跳
# ---------------------------------------------------------------------------
#
# 【为什么需要它】
# run_logged 把输出全导向日志文件，docker compose build 跑 5~15 分钟期间
# 控制台一个字都没有，用户不知道是在下载、编译，还是已经卡死。
# 本函数把子进程输出实时打到控制台（同时留一份进日志），并在
# 「一段时间没有新内容」时打印心跳（已运行时长 + 旋转指示）。
#
# 【实现方式，以及为什么不能更简单】
#   a) 直接 `docker ... | tee -a "$LOG_FILE"`：stdout 能实时，但 stderr 不行，
#      而 docker build 大量输出走 stderr；两路混排还会乱序。
#   b) 把 stdout/stderr 重定向到文件再 tail -f：tail 会一直等到文件 EOF，
#      无法与「进程是否已退出」联动，退出码也不好拿。
# 这里用：两个管道分别喂给后台 cat（各自追写日志），主进程自身用 $! 拿 PID，
# 循环里 kill -0 判活并统计空闲时间。输出经 tee 到控制台，天然实时。
#
# 用法：run_stream "描述" cmd args...
# 返回：子进程的退出码
run_stream() {
    local what="$1"; shift

    local start_ts
    start_ts=$(date +%s)

    # 用 FIFO 汇聚两路输出：一个管道串行化，避免 stdout/stderr 交错把行切碎
    local fifo
    fifo="$(mktemp -u /tmp/dsh-stream-XXXXXX)"
    mkfifo "$fifo" 2>/dev/null || { fifo=""; }

    if [ -z "$fifo" ]; then
        # 没有 mkfifo（极简环境）：退化成「直接跑、输出全进控制台」
        "$@" 2>&1 | tee -a "$LOG_FILE"
        return "${PIPESTATUS[0]}"
    fi

    # cat 负责把 FIFO 内容同时送控制台与日志
    cat "$fifo" | tee -a "$LOG_FILE" &
    local cat_pid=$!

    ( "$@" >"$fifo" 2>&1 ) &
    local cmd_pid=$!

    local spin='|/-\\'
    local i=0
    local last_mark
    last_mark=$(date +%s)
    local beat_shown=0

    while kill -0 "$cmd_pid" 2>/dev/null; do
        local now
        now=$(date +%s)
        if [ $((now - last_mark)) -ge 5 ]; then
            local elapsed=$((now - start_ts))
            local mm=$((elapsed / 60))
            local ss=$((elapsed % 60))
            local ch
            ch=$(printf '%s' "$spin" | cut -c$((i % 4 + 1)))
            # 心跳走 stderr（与其它日志一致），并带颜色以便一眼看到
            printf '\r  %s正在%s … 已运行 %02d:%02d  %s%s' \
                "$C_GRAY" "$what" "$mm" "$ss" "$ch" "$C_RESET" >&2
            i=$((i + 1))
            beat_shown=1
            last_mark=$now
        fi
        sleep 0.25
    done

    wait "$cmd_pid"
    local code=$?
    wait "$cat_pid" 2>/dev/null

    if [ "$beat_shown" -eq 1 ]; then
        printf '\r%*s\r' 78 ''
    fi

    rm -f "$fifo"
    printf '\n' >> "$LOG_FILE"
    printf '### %s (exit=%s)\n\n' "$what" "$code" >> "$LOG_FILE"

    return "$code"
}

# ---------------------------------------------------------------------------
# 交互函数的两条铁律（这里踩过坑，务必遵守）
# ---------------------------------------------------------------------------
# 这类函数是配合 `x="$(read_choice ...)"` 这种「命令替换」调用的。
# 命令替换只捕获 **stdout**，而 stdout 会被赋给变量、不会显示在终端上。
# 于是如果菜单/提示符用 printf 写到 stdout：
#     用户看不到任何选项，屏幕上却已经停在等待输入的状态
# —— 这就是「没输出待选项就让我输入」的真实原因（实测可复现）。
#
# 所以：
#   1) 所有给人看的内容（菜单、提示符、警告）一律 >&2 走 stderr；
#   2) stdout 只输出「结果值」这一行，供调用方捕获；
#   3) 不用 echo 返回值，改用全局变量 + 函数返回码，进一步避免被污染。

# 读取选择。结果写入全局变量 $REPLY_CHOICE（1-based 序号）。
read_choice() {
    local prompt="$1"; shift
    local default="$1"; shift
    local -a options=("$@")

    REPLY_CHOICE=""

    if [ "$ASSUME_YES" -eq 1 ]; then
        printf '  %s[信息]%s 非交互模式，自动选择：%s\n' "$C_GRAY" "$C_RESET" "${options[$((default - 1))]}" >&2
        REPLY_CHOICE="$default"
        return 0
    fi

    local i raw
    while true; do
        printf '\n' >&2
        for i in "${!options[@]}"; do
            printf '    %s) %s\n' "$((i + 1))" "${options[$i]}" >&2
        done
        printf '  %s [默认 %s] : ' "$prompt" "$default" >&2
        read -r raw </dev/tty || raw=""
        if [ -z "${raw// /}" ]; then
            REPLY_CHOICE="$default"
            return 0
        fi
        if [[ "$raw" =~ ^[0-9]+$ ]] && [ "$raw" -ge 1 ] && [ "$raw" -le "${#options[@]}" ]; then
            REPLY_CHOICE="$raw"
            return 0
        fi
        printf '  %s[注意]%s 请输入 1-%s 之间的序号\n' "$C_YELLOW" "$C_RESET" "${#options[@]}" >&2
    done
}

# 读取一个值。结果写入全局变量 $REPLY_VALUE。
read_value() {
    local prompt="$1"
    local default="${2:-}"
    local secret="${3:-0}"
    local allow_empty="${4:-0}"

    REPLY_VALUE=""

    if [ "$ASSUME_YES" -eq 1 ] && { [ -n "$default" ] || [ "$allow_empty" -eq 1 ]; }; then
        REPLY_VALUE="$default"
        return 0
    fi

    local hint=""
    [ -n "$default" ] && hint=" [默认 $default]"

    local raw=""
    while true; do
        if [ "$secret" -eq 1 ]; then
            printf '  %s%s (输入不回显) : ' "$prompt" "$hint" >&2
            read -rs raw </dev/tty || raw=""
            printf '\n' >&2
        else
            printf '  %s%s : ' "$prompt" "$hint" >&2
            read -r raw </dev/tty || raw=""
        fi

        if [ -z "$raw" ]; then
            if [ -n "$default" ]; then REPLY_VALUE="$default"; return 0; fi
            if [ "$allow_empty" -eq 1 ]; then REPLY_VALUE=""; return 0; fi
            printf '  %s[注意]%s 此项不能为空，请重新输入\n' "$C_YELLOW" "$C_RESET" >&2
            continue
        fi
        REPLY_VALUE="$raw"
        return 0
    done
}

# 端口探测（TCP 连通性）
port_open() {
    local host="$1"
    local port="$2"
    if cmd_exists nc; then
        nc -z -w 2 "$host" "$port" >/dev/null 2>&1 && return 0 || return 1
    elif cmd_exists timeout; then
        timeout 2 bash -c "cat < /dev/null > /dev/tcp/$host/$port" 2>/dev/null && return 0 || return 1
    else
        (exec 3<>"/dev/tcp/$host/$port") 2>/dev/null && { exec 3<&-; return 0; } || return 1
    fi
}

http_ok() {
    local url="$1"
    local timeout="${2:-5}"
    if cmd_exists curl; then
        curl -fsS -o /dev/null --max-time "$timeout" "$url" 2>/dev/null && return 0 || return 1
    elif cmd_exists wget; then
        wget -q -T "$timeout" -O /dev/null "$url" 2>/dev/null && return 0 || return 1
    fi
    return 1
}

# 生成随机串
random_secret() {
    local bytes="${1:-16}"
    if cmd_exists openssl; then
        openssl rand -hex "$bytes"
    else
        head -c "$bytes" /dev/urandom | od -An -tx1 | tr -d ' \n'
    fi
}
# ---------------------------------------------------------------------------
# 命令行参数解析
# ---------------------------------------------------------------------------
usage() {
    cat <<'EOF'
DeepSeek Harness 自动安装脚本

用法：
  sudo bash install/auto_install.sh [选项]

选项：
  --mode docker|native     部署方式（不填则交互选择）
  --database mysql|h2      本机直装时的数据库（不填则交互选择）
  --cache redis|memory     本机直装时的缓存（不填则交互选择）
  --db-host HOST           MySQL 地址（默认 127.0.0.1）
  --db-port PORT           MySQL 端口（默认 3306）
  --db-user USER           MySQL 用户（默认 root）
  --db-password PASS       MySQL 口令
  --db-name NAME           数据库名（默认 deepseek_harness）
  --redis-host HOST        Redis 地址（默认 127.0.0.1）
  --redis-port PORT        Redis 端口（默认 6379）
  --redis-password PASS    Redis 口令
  --port PORT              对外访问端口（默认 8080）
  --bind IP                监听地址（默认 127.0.0.1）
  --https                  启用 HTTPS（默认已开启，此参数可省略）
  --no-https               关闭 HTTPS，只跑纯 HTTP（内网调试用）
  --https-port PORT        HTTPS 端口（默认 8443；交互模式下会列出占用情况供选择）
  --ssl-cert FILE          使用已有证书（与 --ssl-key 同时给）
  --ssl-key FILE           使用已有私钥
  --ssl-cn NAME            自签名证书的 CN/SAN（默认取 --domain 或本机 IP）
  --domain ORIGIN          声明对外访问地址，自动加入跨域白名单
                           可重复：--domain 1.2.3.4 --domain agent.example.com
                           也接受完整 Origin：--domain https://1.2.3.4:8443
                           不填时会自动探测本机公网 IP 并加入白名单
  --api-key KEY            模型 API Key（可随后在设置中心配置）
  --maven-mirror URL       Maven 镜像地址（默认阿里云公共仓库）
  --npm-registry URL       npm 镜像地址（默认 npmmirror）
  --install-dir DIR        安装目录（默认 /opt/deepseek-harness）
  --repo URL               Git 仓库地址
  --branch NAME            分支（默认 master）
  --check-only             只做环境检查，不安装、不启动
  --yes                    非交互模式，全部取默认值
  --no-clone               不下载源码，使用当前目录/安装目录已有代码
  --force-build            强制重新构建镜像（Docker 模式）
  -h, --help               显示本帮助

示例：
  # 交互式安装（推荐首次使用）
  sudo bash install/auto_install.sh

  # 全自动 Docker 部署
  sudo bash install/auto_install.sh --mode docker --yes --bind 0.0.0.0

  # 本机直装 + 内置 H2 + 进程内缓存（零外部依赖）
  sudo bash install/auto_install.sh --mode native --database h2 --cache memory --yes

  # 同上 + 自签名 HTTPS（用非 443 端口，避免与已有服务抢端口）
  sudo bash install/auto_install.sh --mode native --database h2 --cache memory --yes \\
       --https --https-port 8443 --domain 192.168.1.10

  # 用自己签发的证书 + 自定义端口
  sudo bash install/auto_install.sh --mode native --database h2 --cache memory --yes \\
       --ssl-cert /path/fullchain.pem --ssl-key /path/privkey.pem \\
       --https-port 8443 --domain agent.example.com

关于端口冲突：
  默认 --port 8080（前端）、后端自动用 8081、HTTPS 用 443。
  若这些端口在这台机器上已被占用，脚本会在安装前提示，不会强抢。
  换端口即可：--port 9080 --https-port 9443

关于已有服务：
  脚本只新增 /etc/nginx/conf.d/deepseek-harness.conf 一个文件，
  不修改/不删除任何已有 nginx 配置，只做 reload（不断开已有连接），
  也不会改动机器上已有的 MySQL / Redis（会提示复用）。
EOF
}

parse_args() {
    while [ $# -gt 0 ]; do
        case "$1" in
            --mode)            MODE="$2"; shift 2 ;;
            --database)        DATABASE="$2"; shift 2 ;;
            --cache)           CACHE="$2"; shift 2 ;;
            --db-host)         DB_HOST="$2"; shift 2 ;;
            --db-port)         DB_PORT="$2"; shift 2 ;;
            --db-user)         DB_USER="$2"; shift 2 ;;
            --db-password)     DB_PASSWORD="$2"; shift 2 ;;
            --db-name)         DB_NAME="$2"; shift 2 ;;
            --redis-host)      REDIS_HOST="$2"; shift 2 ;;
            --redis-port)      REDIS_PORT="$2"; shift 2 ;;
            --redis-password)  REDIS_PASSWORD="$2"; shift 2 ;;
            --port)            FRONTEND_PORT="$2"; shift 2 ;;
            --bind)            BIND_IP="$2"; shift 2 ;;
            --https)           HTTPS_MODE="self"; shift ;;
            --no-https)        HTTPS_MODE="off"; shift ;;
            --https-port)      HTTPS_PORT="$2"; HTTPS_PORT_SET=1; shift 2 ;;
            --ssl-cert)        SSL_CERT_FILE="$2"; HTTPS_MODE="cert"; shift 2 ;;
            --ssl-key)         SSL_KEY_FILE="$2"; HTTPS_MODE="cert"; shift 2 ;;
            --ssl-cn)          SSL_CN="$2"; shift 2 ;;
            --domain)          DOMAIN_LIST="${DOMAIN_LIST:+$DOMAIN_LIST,}$2"; shift 2 ;;
            --api-key)         API_KEY="$2"; shift 2 ;;
            --maven-mirror)    MAVEN_MIRROR_URL="$2"; shift 2 ;;
            --npm-registry)    NPM_REGISTRY_URL="$2"; shift 2 ;;
            --install-dir)     INSTALL_DIR="$2"; shift 2 ;;
            --repo)            REPO_URL="$2"; shift 2 ;;
            --archive)         ARCHIVE_URL="$2"; shift 2 ;;
            --branch)          BRANCH="$2"; shift 2 ;;
            --check-only)      CHECK_ONLY=1; shift ;;
            --yes|-y)          ASSUME_YES=1; shift ;;
            --no-clone)        NO_CLONE=1; shift ;;
            --force-build)     FORCE_BUILD=1; shift ;;
            -h|--help)         usage; exit 0 ;;
            *)
                err "未知参数：$1"
                usage
                exit 1
                ;;
        esac
    done
}

# ---------------------------------------------------------------------------
# 系统与包管理器检测
# ---------------------------------------------------------------------------
PKG_MANAGER=""
PKG_INSTALL=""
PKG_UPDATE=""
OS_NAME=""
OS_VERSION=""
OS_ARCH=""
OS_ID=""

detect_package_manager() {
    if cmd_exists apt-get; then
        PKG_MANAGER="apt"
        PKG_INSTALL="apt-get install -y"
        PKG_UPDATE="apt-get update"
    elif cmd_exists dnf; then
        PKG_MANAGER="dnf"
        PKG_INSTALL="dnf install -y"
        PKG_UPDATE="dnf makecache"
    elif cmd_exists yum; then
        PKG_MANAGER="yum"
        PKG_INSTALL="yum install -y"
        PKG_UPDATE="yum makecache"
    elif cmd_exists zypper; then
        PKG_MANAGER="zypper"
        PKG_INSTALL="zypper install -y"
        PKG_UPDATE="zypper refresh"
    elif cmd_exists pacman; then
        PKG_MANAGER="pacman"
        PKG_INSTALL="pacman -S --noconfirm"
        PKG_UPDATE="pacman -Sy"
    else
        PKG_MANAGER=""
    fi
}

is_root() { [ "$(id -u)" -eq 0 ]; }

# 需要 root 的操作统一走这里：非 root 时提示用 sudo 重跑，而不是静默失败
require_root() {
    if ! is_root; then
        die "$1 需要 root 权限" "请用 sudo 重新执行：
  sudo bash $0 ${ORIGINAL_ARGS:-}"
    fi
}

show_system_info() {
    OS_ID="unknown"
    OS_NAME="$(uname -s)"
    OS_ARCH="$(uname -m)"
    OS_VERSION="$(uname -r)"

    if [ -f /etc/os-release ]; then
        # shellcheck disable=SC1091
        . /etc/os-release 2>/dev/null || true
        OS_ID="${ID:-unknown}"
        OS_NAME="${PRETTY_NAME:-$OS_NAME}"
        OS_VERSION="${VERSION_ID:-$OS_VERSION}"
    fi

    detect_package_manager

    info "操作系统  : $OS_NAME"
    info "内核      : $OS_VERSION  ($OS_ARCH)"
    info "包管理器  : ${PKG_MANAGER:-未识别}"
    if is_root; then
        info "当前权限  : root（可自动安装系统组件）"
    else
        warn "当前权限  : 非 root。自动安装 Docker / MySQL 需要 root，请用 sudo 运行"
    fi

    printf '\n'
    info '已安装的工具与服务：'
    local item label state color
    for item in "git:Git" "docker:Docker" "java:JDK" "node:Node.js" "mvn:Maven"; do
        label="${item#*:}"
        if cmd_exists "${item%%:*}"; then
            printf '    \033[32m%-12s 已安装\033[0m\n' "$label"
        else
            printf '    \033[90m%-12s 未安装\033[0m\n' "$label"
        fi
    done
    # MySQL / Redis 用「进程 or 服务 or 命令」三重判断：
    # 只查命令会把「装好并且正在跑，但不在 PATH」的情况误判成未安装。
    if cmd_exists mysqld || cmd_exists mysql || systemctl is-active --quiet mysqld 2>/dev/null \
       || systemctl is-active --quiet mysql 2>/dev/null || pgrep -x mysqld >/dev/null 2>&1; then
        printf '    \033[32m%-12s 已安装\033[0m\n' 'MySQL'
    else
        printf '    \033[90m%-12s 未安装\033[0m\n' 'MySQL'
    fi
    if cmd_exists redis-server || systemctl is-active --quiet redis 2>/dev/null \
       || systemctl is-active --quiet redis-server 2>/dev/null || pgrep -x redis-server >/dev/null 2>&1; then
        printf '    \033[32m%-12s 已安装\033[0m\n' 'Redis'
    else
        printf '    \033[90m%-12s 未安装\033[0m\n' 'Redis'
    fi
}

# ---------------------------------------------------------------------------
# 源码获取
# ---------------------------------------------------------------------------
is_project_root() {
    local dir="$1"
    [ -n "$dir" ] && [ -d "$dir" ] \
        && [ -f "$dir/docker-compose.yml" ] \
        && [ -d "$dir/backend" ] \
        && [ -d "$dir/frontend" ]
}

default_install_dir() {
    echo "/opt/deepseek-harness"
}

fetch_source() {
    local target="$1"

    local here
    here="$(pwd)"
    if [ "$NO_CLONE" -eq 1 ] || is_project_root "$here"; then
        if is_project_root "$here"; then
            PROJECT_ROOT="$here"
            ok "使用当前目录的项目代码：$here"
            return 0
        fi
        warn '--no-clone 已指定，但当前目录不是项目根，改为按安装目录查找'
    fi

    [ -z "$target" ] && target="$(default_install_dir)"

    if is_project_root "$target"; then
        PROJECT_ROOT="$target"
        ok "安装目录已有项目，直接复用：$target"
        return 0
    fi

    require_root "创建安装目录 $target"

    if [ ! -d "$target" ]; then
        mkdir -p "$target" || die "无法创建安装目录：$target" '请确认路径可写，或换用 --install-dir。'
        info "已创建安装目录：$target"
    else
        info "安装目录已存在，将下载到其中：$target"
    fi

    # ---- 方式 A：压缩包（优先，因为不需要本地有 git）----
    local zip_path="/tmp/dsh-$(date +%Y%m%d%H%M%S).zip"
    info '正在下载项目源码包（约 11MB）…'
    info "  来源：$ARCHIVE_URL"

    local downloaded=0
    if cmd_exists curl; then
        # 显式带 UA：Gitee 对某些默认 UA 会回 HTML 提示页而不是压缩包
        curl -fL --connect-timeout 30 --max-time 300 \
            -A 'curl/8.5.0' -H 'Accept: */*' \
            -o "$zip_path" "$ARCHIVE_URL" 2>>"$LOG_FILE" && downloaded=1
    elif cmd_exists wget; then
        wget -q -T 300 -O "$zip_path" "$ARCHIVE_URL" 2>>"$LOG_FILE" && downloaded=1
    fi

    # 校验是不是真的 zip（魔数 PK）。
    # Gitee 的 archive 接口会按 User-Agent 返回不同内容：拿到的可能是
    # 一个几十 KB 的 HTML 提示页（HTTP 200，看不出异常）。只看文件大小会漏判，
    # 校验魔数才能确保「不是包就落到 git clone 兜底」，而不是拿 HTML 去解压。
    if [ "$downloaded" -eq 1 ] && [ -f "$zip_path" ]; then
        local magic
        magic="$(head -c 2 "$zip_path" 2>/dev/null | od -An -tx1 2>/dev/null | tr -d ' \n')"
        if [ "$magic" != "504b" ]; then
            warn "下载到的不是压缩包（$(wc -c < "$zip_path" 2>/dev/null | tr -d ' ') 字节，可能被重定向到了提示页）"
            downloaded=0
        else
            info "下载完成（$(($(wc -c < "$zip_path") / 1024 / 1024)) MB）"
        fi
    fi

    if [ "$downloaded" -eq 1 ] && [ -s "$zip_path" ]; then
        info '正在解压…'
        local tmp_extract="/tmp/dsh-extract-$(date +%Y%m%d%H%M%S)"
        mkdir -p "$tmp_extract"
        if cmd_exists unzip; then
            unzip -q "$zip_path" -d "$tmp_extract" 2>>"$LOG_FILE"
        else
            # 没装 unzip 时先装：这是后面必须用到的工具
            if [ -n "$PKG_MANAGER" ]; then
                info '需要 unzip，正在安装…'
                $PKG_INSTALL unzip >>"$LOG_FILE" 2>&1
            fi
            unzip -q "$zip_path" -d "$tmp_extract" 2>>"$LOG_FILE"
        fi

        local inner
        inner="$(find "$tmp_extract" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
        if [ -n "$inner" ]; then
            # 剥掉压缩包自带的那层 <repo>-<branch>/ 目录
            (shopt -s dotglob; mv "$inner"/* "$target"/ 2>/dev/null)
        fi
        rm -rf "$tmp_extract" "$zip_path"

        if is_project_root "$target"; then
            PROJECT_ROOT="$target"
            ok "源码已就位：$target"
            return 0
        fi
        warn '解压后目录结构不符合预期'
    fi
    rm -f "$zip_path"

    # ---- 方式 B：git clone 兜底 ----
    if cmd_exists git; then
        info "改用 git clone（分支 $BRANCH）…"
        local clone_target="$target/src"
        rm -rf "$clone_target"
        if git clone --depth 1 --branch "$BRANCH" "$REPO_URL" "$clone_target" >>"$LOG_FILE" 2>&1; then
            if is_project_root "$clone_target"; then
                PROJECT_ROOT="$clone_target"
                ok "源码已克隆到：$clone_target"
                return 0
            fi
        fi
        warn 'git clone 同样失败'
    fi

    die '无法获取项目源码' "请手动把仓库克隆或解压到指定目录，然后带 --no-clone 重新执行：
  git clone $REPO_URL \"$target\"
  sudo bash $0 --no-clone --install-dir \"$target\"
如果本机无法访问代码托管站，可先在能联网的机器上下载源码包再拷过来。"
}
# ---------------------------------------------------------------------------
# Docker 模式
# ---------------------------------------------------------------------------

# Docker 可用性分三层判断：CLI 存在 / daemon 在跑 / compose 可用。
# 三层要分开报错：只说「docker 不可用」用户不知道该装哪个、还是该启动它。
DOCKER_CLI=0
DOCKER_DAEMON=0
DOCKER_COMPOSE=0
DOCKER_COMPOSE_CMD=""

# 判断当前 `docker` 是不是「真 Docker」而不是 podman 的 CLI 模拟器。
#
# 为什么必须查：RHEL/CentOS/Alibaba Cloud Linux 的仓库里，`dnf install docker`
# 装的常常是 podman-docker —— 它提供一个叫 docker 的壳，把命令转给 podman。
# 实测（阿里云 Linux 3）：
#   $ docker --version
#   Emulate Docker CLI using podman. Create /etc/containers/nodocker to quiet msg.
#   podman version 4.9.4-rhel
# 更坑的是 `docker info` 在 podman 下也会成功返回，于是「daemon 已在运行」
# 被误判为真，接着 docker compose 必然失败，报错完全指不到根因。
#
# 返回 0 = 真 Docker；1 = 是 podman 模拟；2 = 没有 docker 命令
docker_is_real() {
    cmd_exists docker || return 2
    local out
    out="$(docker --version 2>&1)"
    case "$out" in
        *[Pp]odman*) return 1 ;;
    esac
    # podman-docker 还会在其它命令输出里带 emulation 提示，再兜一层
    if docker info 2>&1 | grep -qi 'podman'; then
        return 1
    fi
    return 0
}

detect_docker() {
    DOCKER_CLI=0; DOCKER_DAEMON=0; DOCKER_COMPOSE=0; DOCKER_COMPOSE_CMD=""
    cmd_exists docker || return 0

    # 是 podman 模拟出来的 docker 就当作「不可用」，让 install_docker 去装真的
    if ! docker_is_real; then
        return 0
    fi

    DOCKER_CLI=1

    if docker info >/dev/null 2>&1; then
        DOCKER_DAEMON=1
    else
        return 0
    fi

    if docker compose version >/dev/null 2>&1; then
        DOCKER_COMPOSE=1
        DOCKER_COMPOSE_CMD="docker compose"
    elif cmd_exists docker-compose; then
        if docker-compose version >/dev/null 2>&1; then
            DOCKER_COMPOSE=1
            DOCKER_COMPOSE_CMD="docker-compose"
        fi
    fi
}

install_docker() {
    info '准备安装 Docker…'
    require_root '安装 Docker'

    if [ -z "$PKG_MANAGER" ]; then
        die '无法识别包管理器，不能自动安装 Docker' \
'请参考官方文档手动安装 Docker 后重新运行：
  https://docs.docker.com/engine/install/'
    fi

    # 先清掉 podman-docker：它与真 Docker 抢同一个 /usr/bin/docker，
    # 留着会让后续所有 docker 命令都转到 podman 上，而 podman 不支持 compose 插件。
    if rpm -q podman-docker >/dev/null 2>&1; then
        warn '检测到 podman-docker（podman 的 docker 模拟器），先移除以免与真 Docker 冲突'
        rpm -e podman-docker >>"$LOG_FILE" 2>&1 || true
    fi

    # 安装顺序（从「最可能装到真 Docker」到「兜底」）：
    #   1) 官方安装脚本（能联网时最省事，自带 compose 插件）
    #   2) 官方 apt/yum 源装 docker-ce（国内网络下比 get.docker.com 更通）
    #   3) 发行版仓库（可能只有 podman-docker，所以放最后）
    local installed=0

    info '尝试 1/3：官方安装脚本（get.docker.com）…'
    if cmd_exists curl && curl -fsSL --connect-timeout 15 --max-time 90 \
            https://get.docker.com -o /tmp/get-docker.sh 2>>"$LOG_FILE"; then
        if sh /tmp/get-docker.sh >>"$LOG_FILE" 2>&1; then
            ok '官方脚本安装完成'
            installed=1
        else
            warn '官方脚本执行失败'
        fi
        rm -f /tmp/get-docker.sh
    else
        warn '下载不了官方脚本（网络受限，国内机器常见）'
    fi

    if [ "$installed" -eq 0 ]; then
        info '尝试 2/3：使用官方软件源安装 docker-ce…'
        install_docker_ce_from_official_repo && installed=1
    fi

    if [ "$installed" -eq 0 ]; then
        info '尝试 3/3：使用发行版自带仓库…'
        $PKG_UPDATE >>"$LOG_FILE" 2>&1
        case "$PKG_MANAGER" in
            apt)
                # Debian/Ubuntu 上 docker.io 就是真 Docker
                $PKG_INSTALL docker.io >>"$LOG_FILE" 2>&1 && installed=1
                $PKG_INSTALL docker-compose-plugin >>"$LOG_FILE" 2>&1 || true
                ;;
            dnf|yum)
                # 注意：RHEL 系这里是 podman-docker，装完还要靠下面的检查兜底
                $PKG_INSTALL docker >>"$LOG_FILE" 2>&1 && installed=1
                ;;
            zypper|pacman)
                $PKG_INSTALL docker >>"$LOG_FILE" 2>&1 && installed=1
                ;;
        esac
    fi

    start_docker_daemon
    detect_docker

    # 判断「装成功」的标准是真 Docker 可用，而不是命令存在
    if ! docker_is_real; then
        die 'Docker 安装失败（当前 docker 命令不是真正的 Docker Engine）' \
"这台机器的软件源里 \"docker\" 指向 podman 的模拟器，不能用于本项目的 compose 部署。
请手动安装 Docker Engine 后重新运行：
  https://docs.docker.com/engine/install/
或改用本机直装模式（不需要 Docker）：
  sudo bash $0 --mode native --yes"
    fi

    if [ "$DOCKER_COMPOSE" -ne 1 ]; then
        info 'compose 插件缺失，尝试单独安装…'
        install_compose_standalone || true
        detect_docker
    fi
}

# 用 Docker 官方软件源安装 docker-ce。
#
# 为什么值得单独写：阿里云等国内机器访问 get.docker.com 常超时，
# 但访问 mirrors.aliyun.com 很快。官方源的包名是 docker-ce（不是 docker），
# 这样才能避开发行版仓库里的 podman-docker。
install_docker_ce_from_official_repo() {
    case "$PKG_MANAGER" in
        apt)
            $PKG_UPDATE >>"$LOG_FILE" 2>&1
            $PKG_INSTALL ca-certificates curl gnupg >>"$LOG_FILE" 2>&1
            install -m 0755 -d /etc/apt/keyrings 2>/dev/null
            if ! curl -fsSL --connect-timeout 15 --max-time 60 \
                    https://mirrors.aliyun.com/docker-ce/linux/ubuntu/gpg \
                    -o /etc/apt/keyrings/docker.asc 2>>"$LOG_FILE"; then
                return 1
            fi
            chmod a+r /etc/apt/keyrings/docker.asc
            local codename
            codename="$(. /etc/os-release && echo "${VERSION_CODENAME:-jammy}")"
            printf 'deb [arch=%s signed-by=/etc/apt/keyrings/docker.asc] https://mirrors.aliyun.com/docker-ce/linux/ubuntu %s stable\n' \
                "$(dpkg --print-architecture)" "$codename" > /etc/apt/sources.list.d/docker.list
            $PKG_UPDATE >>"$LOG_FILE" 2>&1
            $PKG_INSTALL docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin \
                >>"$LOG_FILE" 2>&1
            ;;
        dnf|yum)
            $PKG_INSTALL dnf-plugins-core >>"$LOG_FILE" 2>&1 || $PKG_INSTALL yum-utils >>"$LOG_FILE" 2>&1
            # 优先用阿里云镜像的 docker-ce 源
            local repo_ok=0
            if cmd_exists dnf; then
                dnf config-manager --add-repo https://mirrors.aliyun.com/docker-ce/linux/centos/docker-ce.repo \
                    >>"$LOG_FILE" 2>&1 && repo_ok=1
            else
                yum-config-manager --add-repo https://mirrors.aliyun.com/docker-ce/linux/centos/docker-ce.repo \
                    >>"$LOG_FILE" 2>&1 && repo_ok=1
            fi
            [ "$repo_ok" -ne 1 ] && return 1

            # 【必须带 --allowerasing】
            # RHEL 系（含 Alibaba Cloud Linux 3）的系统预装了 runc/containers-common，
            # 而 containerd.io 要求独占 runc，两者冲突时 dnf 会直接拒绝安装：
            #   package containerd.io-1.6.x obsoletes runc provided by runc-4:1.2.9
            #   package docker-ce requires containerd.io >= 1.6.24, but none of
            #   the providers can be installed
            # --allowerasing 允许 dnf 用 containerd 自带的 runc 替换系统包；
            # 这同时会卸掉 podman（它们共用 runc/containers-common），正是我们想要的。
            # 实测阿里云 Linux 3 上此参数可一次装成：docker-ce 26.1.3 + compose v2.27.0。
            local pkgs='docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin'
            if cmd_exists dnf; then
                dnf install -y --allowerasing --nobest $pkgs >>"$LOG_FILE" 2>&1
            else
                yum install -y --allowerasing --nobest $pkgs >>"$LOG_FILE" 2>&1
            fi

            # 再补一次：有些镜像源的 compose 插件同步不全，单独装一遍
            if ! docker compose version >/dev/null 2>&1; then
                if cmd_exists dnf; then
                    dnf install -y --allowerasing docker-compose-plugin >>"$LOG_FILE" 2>&1 || true
                else
                    yum install -y --allowerasing docker-compose-plugin >>"$LOG_FILE" 2>&1 || true
                fi
            fi
            ;;
        *)
            return 1
            ;;
    esac

    detect_docker
    [ "$DOCKER_CLI" -eq 1 ] && return 0

    # 有时包装上了但 daemon 还没起，给一次机会
    start_docker_daemon >/dev/null 2>&1
    detect_docker
    [ "$DOCKER_CLI" -eq 1 ]
}

# 兜底：直接下载 compose 单文件二进制放到 /usr/local/bin。
#
# 适用场景：Docker Engine 有了，但源里没有 docker-compose-plugin
# （国内镜像源同步不全时很常见）。放 /usr/local/bin 是因为它在 PATH 里
# 且优先级高于 /usr/bin，不会与包管理的文件冲突。
install_compose_standalone() {
    local arch ver url
    arch="$(uname -m)"
    case "$arch" in
        x86_64|amd64) arch='x86_64' ;;
        aarch64|arm64) arch='aarch64' ;;
        *) warn "compose 单文件包暂不支持该架构：$arch"; return 1 ;;
    esac

    ver='v2.29.7'
    # 先用国内加速地址，失败再回落到 GitHub 直连
    for base in \
        "https://ghfast.top/https://github.com/docker/compose/releases/download" \
        "https://github.com/docker/compose/releases/download"; do
        url="$base/$ver/docker-compose-linux-$arch"
        info "下载 docker compose（$base）…"
        if curl -fL --connect-timeout 15 --max-time 180 -o /usr/local/bin/docker-compose "$url" 2>>"$LOG_FILE"; then
            chmod +x /usr/local/bin/docker-compose
            if /usr/local/bin/docker-compose version >>"$LOG_FILE" 2>&1; then
                ok 'docker compose（单文件版）安装完成'
                return 0
            fi
        fi
    done

    warn 'compose 单文件版下载失败'
    return 1
}

# 启动 daemon 并等它就绪。
# 只 systemctl start 不够：进程起来到 daemon 能响应通常需要几秒，
# 期间任何 docker 命令都会失败，直接往下走会在 compose up 时莫名报错。
start_docker_daemon() {
    if docker info >/dev/null 2>&1; then
        ok 'Docker daemon 已在运行'
        return 0
    fi

    info '正在启动 Docker daemon…'
    if cmd_exists systemctl; then
        systemctl enable docker >>"$LOG_FILE" 2>&1
        systemctl start docker >>"$LOG_FILE" 2>&1
    elif cmd_exists service; then
        service docker start >>"$LOG_FILE" 2>&1
    fi

    local waited=0
    while [ "$waited" -lt 60 ]; do
        if docker info >/dev/null 2>&1; then
            ok 'Docker daemon 已就绪'
            return 0
        fi
        sleep 2
        waited=$((waited + 2))
        printf '.'
    done
    printf '\n'
    warn '等待 60 秒后 Docker 仍未就绪'
    return 1
}

assert_docker_ready() {
    detect_docker

    if [ "$DOCKER_CLI" -ne 1 ]; then
        warn '未检测到 Docker，开始安装'
        install_docker
    fi

    if [ "$DOCKER_DAEMON" -ne 1 ]; then
        warn 'Docker 已安装但 daemon 未运行，尝试启动'
        if ! start_docker_daemon; then
            die 'Docker daemon 无法启动' \
'请手动启动并确认可用后重新执行：
  systemctl start docker
  systemctl status docker
常见原因：当前系统不支持 cgroups v2，或需要重启机器。'
        fi
        detect_docker
    fi

    if [ "$DOCKER_COMPOSE" -ne 1 ]; then
        warn '未检测到 compose，依次尝试三种安装方式'
        require_root '安装 docker compose'

        # 1) 包管理器的 compose 插件（国内源经常没有这个包）
        if [ -z "$(docker compose version 2>/dev/null)" ]; then
            case "$PKG_MANAGER" in
                apt)     $PKG_INSTALL docker-compose-plugin >>"$LOG_FILE" 2>&1 ;;
                dnf|yum) $PKG_INSTALL docker-compose-plugin >>"$LOG_FILE" 2>&1 ;;
                zypper)  $PKG_INSTALL docker-compose >>"$LOG_FILE" 2>&1 ;;
                pacman)  $PKG_INSTALL docker-compose >>"$LOG_FILE" 2>&1 ;;
            esac
        fi
        detect_docker

        # 2) 单文件二进制（插件装不上时最可靠）
        if [ "$DOCKER_COMPOSE" -ne 1 ]; then
            install_compose_standalone || true
            detect_docker
        fi

        if [ "$DOCKER_COMPOSE" -ne 1 ]; then
            die '缺少 docker compose' \
'请手动安装 compose 后重新运行，任选一种：
  a) 插件：https://docs.docker.com/compose/install/linux/
  b) 单文件：
     curl -fL https://ghfast.top/https://github.com/docker/compose/releases/download/v2.29.7/docker-compose-linux-x86_64 \
       -o /usr/local/bin/docker-compose && chmod +x /usr/local/bin/docker-compose
或改用本机直装模式（不需要 Docker）：
  sudo bash install/auto_install.sh --mode native --yes'
        fi
    fi

    ok "Docker 就绪（$DOCKER_COMPOSE_CMD）"
}

# ---------------------------------------------------------------------------
# .env 读写
# ---------------------------------------------------------------------------
env_get() {
    local file="$1"
    local key="$2"
    [ -f "$file" ] || { echo ""; return; }
    local line
    line="$(grep -E "^${key}=" "$file" 2>/dev/null | head -n 1)"
    [ -z "$line" ] && { echo ""; return; }
    echo "${line#*=}" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//'
}

env_set() {
    local file="$1"
    local key="$2"
    local value="$3"
    if grep -qE "^${key}=" "$file" 2>/dev/null; then
        # 用 | 作分隔符，避免口令里出现 / 时破坏 sed 表达式
        sed -i "s|^${key}=.*|${key}=${value}|" "$file"
    else
        printf '%s=%s\n' "$key" "$value" >> "$file"
    fi
}

# 镜像源探测。
# 为什么必须探测：.env 里的 DOCKERHUB_MIRROR 一旦指向已失效的镜像站
# （如 docker.m.daocloud.io 曾开始返回 denied），后续每次 pull 都报
# 一个看不懂的 registry 错误。这里主动试拉并自动改回可用源。
test_mirror() {
    local mirror="$1"
    local timeout="${2:-60}"
    if cmd_exists timeout; then
        timeout "$timeout" docker pull "$mirror/redis:7-alpine" >/dev/null 2>&1
        return $?
    fi
    docker pull "$mirror/redis:7-alpine" >/dev/null 2>&1
}

# 判断 docker daemon 是否配了 registry-mirrors 加速器。
#
# 【这里有个很容易写错的点，值得记下来】
# 云厂商的专属加速器（如 https://xxxx.mirror.aliyuncs.com）**只能通过 daemon
# 的 registry-mirrors 机制生效**，不能当作仓库地址前缀直接 pull。实测：
#   docker pull qey1c4zz.mirror.aliyuncs.com/library/redis:7-alpine
#     → manifest not found
#   docker pull qey1c4zz.mirror.aliyuncs.com/redis:7-alpine
#     → manifest not found
#   docker pull redis:7-alpine            （走 daemon 加速器）
#     → 正常
# 所以「探测加速器是否可用」的正确方式，不是拿它的 URL 去 pull，
# 而是配好 daemon 后直接 pull 官方名 docker.io/library/xxx —— 只要成功，
# 就说明加速器在起作用。对应到本脚本：一旦发现 daemon 配了加速器，
# 就把 docker.io/library 提到候选首位，而不是去试那些加速器 URL。
has_daemon_mirror() {
    local f=/etc/docker/daemon.json
    [ -f "$f" ] || return 1
    # 不依赖 jq：只要 registry-mirrors 段里出现了 http(s) 地址就算配了
    sed -n '/registry-mirrors/,/]/p' "$f" 2>/dev/null \
        | grep -qE 'https?://' 2>/dev/null
}

resolve_image_mirror() {
    local env_file="$1"
    local -a candidates=()
    local cur
    cur="$(env_get "$env_file" 'DOCKERHUB_MIRROR')"

    # 顺序很重要：
    #   1) 配了 daemon 加速器 → 用 docker.io/library（官方名，由 daemon 走加速器）
    #   2) .env 里已有的值（尊重上次的选择）
    #   3) 脚本内置的公共源（兜底）
    local m
    if has_daemon_mirror; then
        info '检测到 daemon 已配置 registry-mirrors 加速器，优先走官方名（由 daemon 代理）'
        candidates+=('docker.io/library')
    fi

    [ -n "$cur" ] && candidates+=("$cur")
    candidates+=('docker.1ms.run/library' 'docker.m.daocloud.io/library' 'dockerproxy.net/library' 'docker.io/library')

    # 去重（daemon 判断与 .env 里的值可能落到同一个）
    local -a uniq=()
    local c dup
    for c in "${candidates[@]}"; do
        dup=0
        for m in "${uniq[@]}"; do
            [ "$m" = "$c" ] && dup=1 && break
        done
        [ "$dup" -eq 0 ] && uniq+=("$c")
    done
    candidates=("${uniq[@]}")

    local chosen=""
    for m in "${candidates[@]}"; do
        printf '  探测镜像源 %s ... ' "$m"
        if test_mirror "$m"; then
            printf '\033[32m可用\033[0m\n'
            chosen="$m"
            break
        fi
        printf '\033[33m不可用\033[0m\n'
    done

    if [ -z "$chosen" ]; then
        die '所有镜像源都不可达' \
'请检查本机网络 / 代理设置，或手动在 .env 里把 DOCKERHUB_MIRROR 改成你能访问的镜像站。
可选项：docker.1ms.run/library 、dockerproxy.net/library 、docker.io/library（能直连 Docker Hub 时）
若你有云厂商给的专属加速器（如 https://xxxx.mirror.aliyuncs.com），
建议写进 /etc/docker/daemon.json 的 registry-mirrors —— 脚本会优先使用它。'
    fi

    if [ "$cur" != "$chosen" ]; then
        warn "更新 .env 中的 DOCKERHUB_MIRROR：'$cur' -> '$chosen'"
        env_set "$env_file" 'DOCKERHUB_MIRROR' "$chosen"
    fi
    export DOCKERHUB_MIRROR="$chosen"
}

# 首次运行准备 .env：模板拷贝 + 补齐必填项
init_env_file() {
    local root="$1"
    local env_file="$root/.env"
    local example="$root/.env.example"

    if [ ! -f "$env_file" ]; then
        if [ ! -f "$example" ]; then
            die '找不到 .env.example，无法生成配置文件' \
'项目目录可能不完整（下载中断或被清理）。请删掉目录后重新运行本脚本。'
        fi
        cp "$example" "$env_file"
        ok '已根据模板生成 .env'
    else
        info '.env 已存在，保留原有配置'
    fi

    # MYSQL_ROOT_PASSWORD 是 compose 的硬性要求（:? 语法），空值直接拒绝启动
    local pwd_val
    pwd_val="$(env_get "$env_file" 'MYSQL_ROOT_PASSWORD')"
    if [ -z "$pwd_val" ] || [ "$pwd_val" = 'change-me-please' ]; then
        if [ "$ASSUME_YES" -eq 1 ]; then
            pwd_val="$(random_secret 12)"
        else
            printf '\n'
            info '数据库 root 口令（首次初始化时写入数据库，之后改动不会同步到库里）'
            read_value '请输入 MySQL root 口令' "$(random_secret 12)" 1
            pwd_val="$REPLY_VALUE"
        fi
        env_set "$env_file" 'MYSQL_ROOT_PASSWORD' "$pwd_val"
        ok '已写入 MYSQL_ROOT_PASSWORD'
    fi

    [ -n "$FRONTEND_PORT" ] && env_set "$env_file" 'FRONTEND_PORT' "$FRONTEND_PORT"
    [ -n "$BIND_IP" ] && env_set "$env_file" 'HOST_BIND_IP' "$BIND_IP"

    # 对外暴露时必须有访问令牌，否则等于把文件读写与命令执行接口公开
    case "$BIND_IP" in
        0.0.0.0|'')
            local token
            token="$(env_get "$env_file" 'HARNESS_TOKEN')"
            if [ -z "$token" ]; then
                env_set "$env_file" 'HARNESS_TOKEN' "$(random_secret 32)"
                warn '已监听非本机地址，自动生成访问令牌 HARNESS_TOKEN（Nginx 会代为注入，浏览器端无感）'
            fi
            ;;
    esac

    if [ -n "$API_KEY" ]; then
        env_set "$env_file" 'DEEPSEEK_API_KEY' "$API_KEY"
        ok '已写入 DEEPSEEK_API_KEY'
    else
        local existing
        existing="$(env_get "$env_file" 'DEEPSEEK_API_KEY')"
        if [ -z "$existing" ] && [ "$ASSUME_YES" -ne 1 ]; then
            printf '\n'
            info '模型 API Key 可以现在填，也可以稍后在页面「设置中心 → 模型提供商」里配'
            read_value '请输入 DeepSeek API Key（直接回车跳过）' '' 0 1
            [ -n "$REPLY_VALUE" ] && env_set "$env_file" 'DEEPSEEK_API_KEY' "$REPLY_VALUE"
        fi
    fi
}
# ---------------------------------------------------------------------------
# 等待应用就绪 / 输出部署结果
# ---------------------------------------------------------------------------

# 轮询页面可用性。
# 为什么值得等：compose up -d 一返回容器就是 Up，但 Spring Boot 还要
# 初始化数据源、跑 schema、建管理员账号，这段时间页面是 502。
# 直接报「部署完成」会让用户点开一个打不开的页面，以为装坏了。
wait_app_ready() {
    local url="$1"
    local timeout="${2:-180}"
    local waited=0
    local dots=0

    while [ "$waited" -lt "$timeout" ]; do
        if http_ok "$url" 5; then
            printf '\n'
            return 0
        fi
        printf '.'
        dots=$((dots + 1))
        if [ $((dots % 20)) -eq 0 ]; then
            printf '\n'
            info '仍在等待（后端首次启动要初始化数据库，可能需要 1~2 分钟）'
        fi
        sleep 3
        waited=$((waited + 3))
    done
    printf '\n'
    return 1
}

show_deploy_result() {
    local url="$1"
    local ready="$2"
    local mode="$3"
    local compose_str="$4"

    printf '\n'
    if [ "$ready" -eq 1 ]; then
        printf '%s%s%s\n' "$C_GREEN" "$(printf '=%.0s' $(seq 1 74))" "$C_RESET"
        printf '  %s部署完成，服务已可访问%s\n' "$C_GREEN" "$C_RESET"
        printf '%s%s%s\n' "$C_GREEN" "$(printf '=%.0s' $(seq 1 74))" "$C_RESET"
    else
        printf '%s%s%s\n' "$C_YELLOW" "$(printf '=%.0s' $(seq 1 74))" "$C_RESET"
        printf '  %s容器已启动，但页面暂时还没响应%s\n' "$C_YELLOW" "$C_RESET"
        printf '%s%s%s\n' "$C_YELLOW" "$(printf '=%.0s' $(seq 1 74))" "$C_RESET"
        printf '\n'
        printf '  首次启动后端要初始化数据库，通常再等 1~2 分钟即可。\n'
        printf '  如果一直打不开，用下面的命令看后端日志。\n'
    fi

    printf '\n'
    printf '  %s访问地址：%s%s\n' "$C_CYAN" "$url" "$C_RESET"
    printf '\n'
    printf '  %s初始管理员：admin / admin123%s\n' "$C_YELLOW" "$C_RESET"
    printf '  %s（首次登录后请立即在「个人中心 → 修改口令」里改掉）%s\n' "$C_DYELLOW" "$C_RESET"

    printf '\n  常用命令：\n'
    if [ "$mode" = 'docker' ]; then
        printf '    %s查看日志  %s %s logs -f%s\n' "$C_GRAY" "$DOCKER_COMPOSE_CMD" "$compose_str" "$C_RESET"
        printf '    %s停止服务  %s %s down%s\n' "$C_GRAY" "$DOCKER_COMPOSE_CMD" "$compose_str" "$C_RESET"
        printf '    %s重启服务  %s %s restart%s\n' "$C_GRAY" "$DOCKER_COMPOSE_CMD" "$compose_str" "$C_RESET"
        printf '    %s彻底重置  %s %s down -v   (会删除数据库数据)%s\n' "$C_GRAY" "$DOCKER_COMPOSE_CMD" "$compose_str" "$C_RESET"
    else
        printf '    %s查看日志  见安装目录下的 logs/ 文件夹%s\n' "$C_GRAY" "$C_RESET"
        printf '    %s停止服务  bash install/stop.sh（若存在），或 kill 日志里记录的 PID%s\n' "$C_GRAY" "$C_RESET"
    fi
    printf '\n'
}

# ---------------------------------------------------------------------------
# Docker 部署
# ---------------------------------------------------------------------------
deploy_docker() {
    local root="$1"

    # 记下进入前的目录，函数结束再切回。
    # 为什么需要：compose 必须在项目目录下执行（它按当前目录找
    # docker-compose.yml 与 .env），而 run_stream 的子进程继承当前目录。
    # 但一直留在项目目录里会影响调用方后续的相对路径操作，所以进出要配对，
    # 与 ps1 里的 Push-Location / Pop-Location 保持一致。
    local _prev_dir
    _prev_dir="$(pwd)"
    cd "$root" || die "无法进入项目目录：$root" ''

    _deploy_docker_body "$@"
    local _rc=$?
    cd "$_prev_dir" 2>/dev/null || true
    return $_rc
}

_deploy_docker_body() {
    local root="$1"

    local files="docker-compose.yml"
    info '部署方式：Docker（MySQL + Redis）'
    info "编排文件：$files"

    assert_docker_ready

    if [ "$CHECK_ONLY" -eq 1 ]; then
        ok 'Docker 环境检查通过（--check-only 模式，未实际启动）'
        return 0
    fi

    init_env_file "$root"
    resolve_image_mirror "$root/.env"

    info '正在启动容器（首次构建需要下载依赖，通常 5~15 分钟）…'
    info '构建过程可能长时间无输出，属正常现象'

    local compose_file_args="-f $files"
    # 流式执行：构建输出实时显示 + 空闲心跳，避免白屏 5~15 分钟
    run_stream '构建镜像并启动容器' $DOCKER_COMPOSE_CMD $compose_file_args up -d --build
    local code=$?

    if [ "$code" -ne 0 ]; then
        printf '\n'
        printf '  %s---- 最近 30 行输出 ----%s\n' "$C_GRAY" "$C_RESET"
        tail -n 30 "$LOG_FILE" | sed 's/^/  /'
        die 'docker compose up 失败' \
"常见原因与处理：
  1) 端口被占用：改 .env 里的 FRONTEND_PORT（当前 $FRONTEND_PORT）后重试；
  2) 镜像拉取失败：脚本会自动换源，若仍失败请检查网络/代理；
  3) 内存不足：建议至少 4GB 可用内存。
只需重跑本脚本即可，已构建的层会被复用。"
    fi

    # 等页面真正可用再报成功：容器 Up 不等于应用起来了
    local bind_host="$BIND_IP"
    [ "$bind_host" = '0.0.0.0' ] || [ -z "$bind_host" ] && bind_host='127.0.0.1'
    local url="http://${bind_host}:${FRONTEND_PORT}"

    info '容器已启动，正在等待应用就绪…'
    local ready=0
    wait_app_ready "$url" 180 && ready=1

    show_deploy_result "$url" "$ready" 'docker' "$compose_file_args"
}

# ---------------------------------------------------------------------------
# 本机直装：中间件检测与安装
# ---------------------------------------------------------------------------

mysql_available() { port_open "$DB_HOST" "$DB_PORT"; }
redis_available() { port_open "$REDIS_HOST" "$REDIS_PORT"; }

install_mysql() {
    # 已装过就不要再装一遍：端口没通更可能是服务没起来，
    # 重复安装会失败或装出第二份实例。
    if cmd_exists mysqld || systemctl list-unit-files 2>/dev/null | grep -qE '^(mysql|mysqld)\.service'; then
        info '检测到 MySQL 已安装，尝试启动服务而不是重新安装'
        if cmd_exists systemctl; then
            systemctl enable mysqld >>"$LOG_FILE" 2>&1
            systemctl start mysqld >>"$LOG_FILE" 2>&1
            systemctl enable mysql >>"$LOG_FILE" 2>&1
            systemctl start mysql >>"$LOG_FILE" 2>&1
        elif cmd_exists service; then
            service mysqld start >>"$LOG_FILE" 2>&1
            service mysql start >>"$LOG_FILE" 2>&1
        fi
        sleep 5
        mysql_available && return 0
    fi

    info '准备安装 MySQL Server…'
    require_root '安装 MySQL'
    if [ -z "$PKG_MANAGER" ]; then
        die '无法识别包管理器，不能自动安装 MySQL' \
'请任选其一：
  a) 手动安装 MySQL 8；
  b) 改用内置 H2 数据库（无需安装任何数据库）：
     sudo bash install/auto_install.sh --mode native --database h2'
    fi

    $PKG_UPDATE >>"$LOG_FILE" 2>&1
    case "$PKG_MANAGER" in
        apt)     $PKG_INSTALL mysql-server >>"$LOG_FILE" 2>&1 ;;
        dnf)     $PKG_INSTALL mysql-server >>"$LOG_FILE" 2>&1 ;;
        yum)     $PKG_INSTALL mysql-server >>"$LOG_FILE" 2>&1 ;;
        zypper)  $PKG_INSTALL mysql >>"$LOG_FILE" 2>&1 ;;
        pacman)  $PKG_INSTALL mariadb-server >>"$LOG_FILE" 2>&1 ;;
    esac

    if cmd_exists systemctl; then
        systemctl enable mysqld >>"$LOG_FILE" 2>&1 || systemctl enable mysql >>"$LOG_FILE" 2>&1
        systemctl start mysqld >>"$LOG_FILE" 2>&1 || systemctl start mysql >>"$LOG_FILE" 2>&1
    fi

    # 等端口真正可连：服务刚启动时 mysqld 有一段初始化窗口，
    # 立刻探测会失败，误判成「装失败」。
    local waited=0
    while [ "$waited" -lt 60 ]; do
        mysql_available && return 0
        sleep 3
        waited=$((waited + 3))
        printf '.'
    done
    printf '\n'
    return 1
}

install_redis() {
    if cmd_exists redis-server || systemctl list-unit-files 2>/dev/null | grep -qE '^redis(-server)?\.service'; then
        info '检测到 Redis 已安装，尝试启动服务而不是重新安装'
        if cmd_exists systemctl; then
            systemctl enable redis >>"$LOG_FILE" 2>&1 || systemctl enable redis-server >>"$LOG_FILE" 2>&1
            systemctl start redis >>"$LOG_FILE" 2>&1 || systemctl start redis-server >>"$LOG_FILE" 2>&1
        fi
        sleep 2
        redis_available && return 0
    fi

    info '准备安装 Redis…'
    require_root '安装 Redis'
    if [ -z "$PKG_MANAGER" ]; then
        warn '无法识别包管理器，不能自动安装 Redis'
        return 1
    fi

    $PKG_UPDATE >>"$LOG_FILE" 2>&1
    $PKG_INSTALL redis >>"$LOG_FILE" 2>&1 || $PKG_INSTALL redis-server >>"$LOG_FILE" 2>&1

    if cmd_exists systemctl; then
        systemctl enable redis >>"$LOG_FILE" 2>&1 || systemctl enable redis-server >>"$LOG_FILE" 2>&1
        systemctl start redis >>"$LOG_FILE" 2>&1 || systemctl start redis-server >>"$LOG_FILE" 2>&1
    fi

    local waited=0
    while [ "$waited" -lt 30 ]; do
        redis_available && return 0
        sleep 2
        waited=$((waited + 2))
    done
    return 1
}

# 确保 JDK 17+
java_major() {
    cmd_exists java || { echo 0; return; }
    local out
    out="$(java -version 2>&1 | head -n 1)"
    local v
    v="$(printf '%s' "$out" | sed -n 's/.*version "\([0-9]*\)\(\.[0-9]*\)*.*/\1/p')"
    [ -z "$v" ] && { echo 0; return; }
    [ "$v" = "1" ] && echo 8 || echo "$v"
}

# 找到一个 JDK 17+ 的安装目录（用于设置 JAVA_HOME）。
#
# 为什么需要：系统里可能同时装了多个 JDK（阿里云 Linux 3 就预装 JDK 11），
# 而 `java` 命令走 PATH 是 17、`mvn` 却可能因为 JAVA_HOME 未设置而用了 11
# （详见 ensure_maven_uses_jdk17 的注释）。这里只负责把 17 的路径找出来。
find_jdk17_home() {
    local d v
    # 常见安装位置逐个探；找到第一个 >=17 的就用
    for d in /usr/lib/jvm/*/ /usr/java/*/ /opt/java/*/ /opt/jdk*/; do
        [ -x "${d}bin/java" ] || continue
        v="$("${d}bin/java" -version 2>&1 | head -n 1 \
             | sed -n 's/.*version "\([0-9]*\)\(\.[0-9]*\)*.*/\1/p')"
        [ -z "$v" ] && continue
        if [ "$v" -ge 17 ] 2>/dev/null; then
            # 去掉末尾斜杠后返回
            printf '%s\n' "${d%/}"
            return 0
        fi
    done
    return 1
}

# 确保 Maven 用的是 JDK 17+，而不只是「java 命令是 17」。
#
# 【这里踩过一个很隐蔽的错，务必保留这段逻辑】
# 测试机（Alibaba Cloud Linux 3）现象：
#   java -version          → 17.0.21        ✅
#   mvn -version           → Java 11.0.25   ❌
#   echo $JAVA_HOME        → (空)
# 原因：该发行版预装了 JDK 11，并把 /etc/java/maven.conf 写成
#   JAVA_HOME=/usr/lib/jvm/jre-11-openjdk
# 而 maven 启动脚本在 JAVA_HOME 为空时会 source 这个文件（/usr/share/maven/bin/mvn 第 38 行），
# 于是 Maven 用 JDK 11 编译 —— JDK 11 不认识 Java 15+ 的文本块（"""），
# spotless 直接报 "unclosed string literal"，报错信息完全指不到「JDK 版本不对」。
#
# 修法：显式 export JAVA_HOME 指向 JDK 17+，并传下去。
ensure_maven_uses_jdk17() {
    local mvn_java
    mvn_java="$(mvn -version 2>&1 | sed -n 's/^Java version: \([0-9]*\).*/\1/p' | head -n 1)"

    # Maven 用的已经是 17+ 就不用管
    if [ -n "$mvn_java" ] && [ "$mvn_java" -ge 17 ] 2>/dev/null; then
        return 0
    fi

    local jdk_home
    if ! jdk_home="$(find_jdk17_home)"; then
        warn "未找到 JDK 17 的安装目录，Maven 可能仍使用低版本 JDK（当前：${mvn_java:-未知}）"
        return 0
    fi

    export JAVA_HOME="$jdk_home"
    info "已把 JAVA_HOME 指向 JDK 17：$JAVA_HOME（原先 Maven 用的是 Java ${mvn_java:-未知}）"

    # 校验一次，仍然不对就明确告警（不静默放过）
    mvn_java="$(mvn -version 2>&1 | sed -n 's/^Java version: \([0-9]*\).*/\1/p' | head -n 1)"
    if [ -n "$mvn_java" ] && [ "$mvn_java" -ge 17 ] 2>/dev/null; then
        ok "Maven 现在使用 Java $mvn_java"
    else
        warn "设置 JAVA_HOME 后 Maven 仍是 Java ${mvn_java:-未知}，构建可能失败"
        warn "可手动检查：/etc/java/maven.conf 与 ~/.mavenrc 是否固定了旧 JDK"
    fi
}

assert_jdk17() {
    local major
    major="$(java_major)"
    if [ "$major" -ge 17 ] 2>/dev/null; then
        ok "JDK 版本满足要求（Java $major）"
        return 0
    fi

    warn '未检测到 JDK 17+，准备安装'
    require_root '安装 JDK 17'
    if [ -n "$PKG_MANAGER" ]; then
        case "$PKG_MANAGER" in
            apt)     $PKG_UPDATE >>"$LOG_FILE" 2>&1; $PKG_INSTALL openjdk-17-jdk >>"$LOG_FILE" 2>&1 ;;
            dnf|yum) $PKG_INSTALL java-17-openjdk-devel >>"$LOG_FILE" 2>&1 ;;
            zypper)  $PKG_INSTALL java-17-openjdk-devel >>"$LOG_FILE" 2>&1 ;;
            pacman)  $PKG_INSTALL jdk17-openjdk >>"$LOG_FILE" 2>&1 ;;
        esac
    fi

    major="$(java_major)"
    if [ "$major" -ge 17 ] 2>/dev/null; then
        ok "JDK 安装完成（Java $major）"
        return 0
    fi
    die '本项目需要 JDK 17 或更高版本' \
'请安装 JDK 17+ 后重新运行：
  Debian/Ubuntu : apt-get install -y openjdk-17-jdk
  RHEL/CentOS   : yum install -y java-17-openjdk-devel'
}

assert_node() {
    if ! cmd_exists node; then
        warn '未检测到 Node.js，准备安装'
        require_root '安装 Node.js'
        if [ -n "$PKG_MANAGER" ]; then
            case "$PKG_MANAGER" in
                apt)     $PKG_INSTALL nodejs npm >>"$LOG_FILE" 2>&1 ;;
                dnf|yum) $PKG_INSTALL nodejs npm >>"$LOG_FILE" 2>&1 ;;
                zypper)  $PKG_INSTALL nodejs npm >>"$LOG_FILE" 2>&1 ;;
                pacman)  $PKG_INSTALL nodejs npm >>"$LOG_FILE" 2>&1 ;;
            esac
        fi
        if ! cmd_exists node; then
            die '本项目前端构建需要 Node.js 18+' \
'请安装 Node.js 后重新运行：
  https://nodejs.org/ （推荐 LTS）
或使用 nvm：curl -o- https://raw.githubusercontent.com/nvm-sh/nvm/v0.39.7/install.sh | bash'
        fi
    fi
    ok "Node.js $(node --version 2>&1)"
    # 装完立刻把 npm 源指向国内，避免后面 npm install 慢到超时
    configure_npm_mirror
}

# ---------------------------------------------------------------------------
# 配置国内镜像源（Maven / npm）
# ---------------------------------------------------------------------------
#
# 为什么必须做：国内直连 Maven 中央仓库与 npm 官方源都很慢，
# 首次构建光是下依赖就要十几分钟甚至超时失败。
# 项目里 Docker 那条路早就配了（见 docker/Dockerfile.backend 的 MAVEN_MIRROR
# 与 Dockerfile.frontend 的 NPM_REGISTRY），但本机直装这条路之前漏了 ——
# 这就是「装了 maven/node 却还是慢」的原因。

# Maven 加速：写 ~/.m2/settings.xml 的 <mirrors>。
#
# 两个关键决定：
#   1) 只写用户级 settings.xml，不动项目 pom —— pom 是仓库共享文件，
#      不该被安装脚本改；用户级配置对所有项目生效，更符合预期。
#   2) 已存在 settings.xml 时**不覆盖**：只在确认「没有配置任何 mirror」时
#      才补写，且先备份。用户可能配过私服/代理，盲覆盖会破坏他的环境。
configure_maven_mirror() {
    local m2dir="$HOME/.m2"
    local settings="$m2dir/settings.xml"
    local mirror_url="${MAVEN_MIRROR_URL:-https://maven.aliyun.com/repository/public}"

    cmd_exists mvn || return 0

    if [ -f "$settings" ]; then
        # 已有 mirror 配置就尊重它，不再改动
        if grep -q '<mirror>' "$settings" 2>/dev/null; then
            info "Maven 已配置镜像，保持不变：$settings"
            return 0
        fi
        # 文件存在但没有 mirror：备份后补写
        cp "$settings" "$settings.bak.$(date +%Y%m%d%H%M%S)" 2>/dev/null
        info '已有 settings.xml 但未配置镜像，备份后补充阿里云镜像'
        if grep -q '</mirrors>' "$settings" 2>/dev/null; then
            local tmp
            tmp="$(mktemp)"
            # 在 </mirrors> 之前插入 mirror 块
            awk -v url="$mirror_url" '
                /<\/mirrors>/ && !done {
                    print "    <mirror>"
                    print "      <id>aliyun-public</id>"
                    print "      <name>Aliyun Public</name>"
                    print "      <url>" url "</url>"
                    print "      <mirrorOf>*</mirrorOf>"
                    print "    </mirror>"
                    done = 1
                }
                { print }
            ' "$settings" > "$tmp" && mv "$tmp" "$settings"
            ok '已为 Maven 补充阿里云镜像'
            return 0
        fi
        # 没有 <mirrors> 段，走下面的重建逻辑
    else
        mkdir -p "$m2dir" 2>/dev/null
    fi

    cat > "$settings" <<EOF_SETTINGS
<?xml version="1.0" encoding="UTF-8"?>
<!-- 由 auto_install.sh 生成：把 Maven 中央仓库指向国内镜像。
     如需改回官方仓库，删掉本文件或把 url 换成 https://repo.maven.apache.org/maven2 -->
<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
  <mirrors>
    <mirror>
      <id>aliyun-public</id>
      <name>Aliyun Public</name>
      <url>$mirror_url</url>
      <mirrorOf>*</mirrorOf>
    </mirror>
  </mirrors>
</settings>
EOF_SETTINGS

    ok "已配置 Maven 国内镜像：$mirror_url"
}

# npm 加速：写用户级 ~/.npmrc 的 registry。
#
# 为什么不用 --registry 传参（原来只在 npm install 那一条命令上带）：
# 构建流程里还会跑 npm ci / npx vite preview / npm run build 等多条命令，
# 逐条传参容易漏；写进 .npmrc 后对所有 npm/npx 命令一律生效。
# 同样遵循「已有 registry 配置就不动」的原则。
configure_npm_mirror() {
    local npmrc="$HOME/.npmrc"
    local registry_url="${NPM_REGISTRY_URL:-https://registry.npmmirror.com}"

    cmd_exists npm || return 0

    if [ -f "$npmrc" ] && grep -qE '^[[:space:]]*registry[[:space:]]*=' "$npmrc" 2>/dev/null; then
        local cur
        cur="$(grep -E '^[[:space:]]*registry[[:space:]]*=' "$npmrc" | head -n 1 | sed 's/.*=[[:space:]]*//')"
        info "npm 已配置 registry=${cur}，保持不变"
        return 0
    fi

    printf 'registry=%s\n' "$registry_url" >> "$npmrc" 2>/dev/null
    ok "已配置 npm 国内镜像：$registry_url"
}

# 取 Maven 的版本号（只要 x.y.z 里的大版本+中版本用于比较，如 3.6 / 3.9）。
maven_version() {
    cmd_exists mvn || { echo "0.0"; return; }
    local out v
    # mvn -version 在 JAVA_HOME 配错时会整段失败（只往 stderr 吐错误），
    # 这时 grep 不到版本号。必须兜底成 0.0，否则后续 version_ge 拿到空串
    # 会做出莫名其妙的比较结果，把「环境坏了」误判成「版本够用/不够用」。
    out="$(mvn -version 2>&1 | head -n 1)"
    # 必须保留三段版本号：maven-compiler-plugin:3.13.0 要求 Maven >= 3.6.3，
    # 而发行版仓库常见的是 3.6.2 —— 只取前两段会把两者都当成 "3.6" 判为合格，
    # 于是跳过升级，构建时才报 "requires Maven version 3.6.3"（错在很远的地方）。
    v="$(printf '%s' "$out" | sed -n 's/^Apache Maven \([0-9][0-9.]*\).*/\1/p')"
    [ -z "$v" ] && v='0.0.0'
    printf '%s\n' "$v"
}

# 版本比较：$1 >= $2 返回 0。入参形如 "3.6.2" "3.9.3"（不足三段的按 0 补齐）。
version_ge() {
    local a="${1:-0.0.0}" b="${2:-0.0.0}"
    # 用 IFS 拆成三段；缺的段补 0，保证 3.6 与 3.6.0 等价
    local a1 a2 a3 b1 b2 b3
    IFS=. read -r a1 a2 a3 <<EOF
$a
EOF
    IFS=. read -r b1 b2 b3 <<EOF
$b
EOF
    # 非数字一律当 0，避免 [ -gt ] 报错后走入意外分支
    case "$a1" in ''|*[!0-9]*) a1=0 ;; esac
    case "$a2" in ''|*[!0-9]*) a2=0 ;; esac
    case "$a3" in ''|*[!0-9]*) a3=0 ;; esac
    case "$b1" in ''|*[!0-9]*) b1=0 ;; esac
    case "$b2" in ''|*[!0-9]*) b2=0 ;; esac
    case "$b3" in ''|*[!0-9]*) b3=0 ;; esac

    [ "$a1" -gt "$b1" ] && return 0
    [ "$a1" -lt "$b1" ] && return 1
    [ "$a2" -gt "$b2" ] && return 0
    [ "$a2" -lt "$b2" ] && return 1
    [ "$a3" -ge "$b3" ]
}

# 从 Apache 镜像装一份新版 Maven 到 /opt/maven，并链到 /usr/local/bin/mvn。
#
# 为什么需要：项目用的 maven-compiler-plugin:3.13.0 要求 Maven >= 3.6.3，
# 而 Alibaba Cloud Linux 3 的 dnf 源里 maven 只到 3.6.2（且没有更新版本），
# 于是构建报：
#   The plugin maven-compiler-plugin:3.13.0 requires Maven version 3.6.3
# 这类「差一个小版本」的报错同样很有误导性（看起来像插件问题）。
# 发行版仓库指望不上时，直接从 Apache 镜像取官方二进制最省事。
install_maven_binary() {
    local ver="${MAVEN_VERSION:-3.9.16}"
    local tarball="apache-maven-${ver}-bin.tar.gz"
    local dest="/opt/maven"
    local url base

    require_root '安装新版本 Maven'

    local -a bases=(
        'https://mirrors.aliyun.com/apache/maven/maven-3'
        'https://mirrors.tuna.tsinghua.edu.cn/apache/maven/maven-3'
        'https://archive.apache.org/dist/maven/maven-3'
    )

    info "从 Apache 镜像下载 Maven ${ver}…"
    local tmp="/tmp/${tarball}"
    local got=0
    for base in "${bases[@]}"; do
        url="${base}/${ver}/binaries/${tarball}"
        if curl -fL --connect-timeout 15 --max-time 300 -o "$tmp" "$url" 2>>"$LOG_FILE"; then
            got=1
            break
        fi
    done
    if [ "$got" -ne 1 ]; then
        warn '下载 Maven 二进制包失败'
        rm -f "$tmp"
        return 1
    fi

    rm -rf "$dest"
    if ! tar -xzf "$tmp" -C /opt 2>>"$LOG_FILE"; then
        warn '解压 Maven 失败'
        rm -f "$tmp"
        return 1
    fi
    mv "/opt/apache-maven-${ver}" "$dest" 2>/dev/null
    rm -f "$tmp"

    [ -x "$dest/bin/mvn" ] || { warn 'Maven 解压后找不到可执行文件'; return 1; }

    # 链到 /usr/local/bin（优先于 /usr/bin），不动发行版自带的那个
    ln -sf "$dest/bin/mvn" /usr/local/bin/mvn 2>/dev/null

    # 清掉 shell 的命令路径缓存，否则本进程里可能还命中旧的 /usr/bin/mvn
    hash -r 2>/dev/null || true

    ok "Maven ${ver} 已安装到 $dest（/usr/local/bin/mvn）"
    return 0
}

# 项目构建要求的最低 Maven 版本
# maven-compiler-plugin:3.13.0 硬要求 >= 3.6.3，
# 而 Alibaba Cloud Linux 3 / RHEL 系仓库里常见的是 3.6.2（差一个补丁号也不行）。
MAVEN_MIN_VERSION='3.6.3'

assert_maven() {
    if cmd_exists mvn; then
        local mv
        mv="$(maven_version)"
        if version_ge "$mv" "$MAVEN_MIN_VERSION"; then
            # 先确保 Maven 用的是 JDK 17+（系统里可能同时装了 11 和 17，
            # 且 /etc/java/maven.conf 可能把 JAVA_HOME 固定成 11）
            ensure_maven_uses_jdk17
            ok "Maven 就绪：$(mvn -version 2>&1 | head -n 1)"
            # 已装好的 Maven 也要检查镜像：用户机器上可能从没配过，
            # 那样第一次 mvn package 会去官方中央仓库慢慢下
            configure_maven_mirror
            return 0
        fi
        # 版本太低：发行版仓库常见（如 Alibaba Cloud Linux 3 只有 3.6.2），
        # 而插件要求 >= 3.6.3。先试包管理器升级，不行再装官方二进制。
        warn "当前 Maven $mv 低于项目要求（>= $MAVEN_MIN_VERSION），尝试升级"
        require_root '升级 Maven'
        if [ -n "$PKG_MANAGER" ]; then
            $PKG_UPDATE >>"$LOG_FILE" 2>&1
            case "$PKG_MANAGER" in
                apt)     $PKG_INSTALL --only-upgrade maven >>"$LOG_FILE" 2>&1 || true ;;
                dnf|yum) $PKG_INSTALL --best maven >>"$LOG_FILE" 2>&1 || true ;;
                *)       ;; # 其它发行版不做包升级尝试
            esac
            hash -r 2>/dev/null || true
        fi
        mv="$(maven_version)"
        if version_ge "$mv" "$MAVEN_MIN_VERSION"; then
            ok "Maven 已升级到 $mv"
        else
            warn "包管理器里的 Maven 仍是 $mv（发行版仓库通常不提供更新版本）"
            install_maven_binary || die 'Maven 版本过低且升级失败' \
"当前 Maven $mv，项目要求 >= $MAVEN_MIN_VERSION。
请手动安装新版 Maven 后重新运行，任选一种：
  a) 从 Apache 镜像下载二进制解压到 /opt/maven，并把 bin 加入 PATH
     https://mirrors.aliyun.com/apache/maven/maven-3/
  b) 用 sdkman：curl -s https://get.sdkman.io | bash && sdk install maven"
        fi
        ensure_maven_uses_jdk17
        configure_maven_mirror
        return 0
    fi
    warn '未检测到 Maven，准备安装'
    require_root '安装 Maven'
    if [ -n "$PKG_MANAGER" ]; then
        case "$PKG_MANAGER" in
            apt)     $PKG_INSTALL maven >>"$LOG_FILE" 2>&1 ;;
            dnf|yum) $PKG_INSTALL maven >>"$LOG_FILE" 2>&1 ;;
            zypper)  $PKG_INSTALL maven >>"$LOG_FILE" 2>&1 ;;
            pacman)  $PKG_INSTALL maven >>"$LOG_FILE" 2>&1 ;;
        esac
    fi
    if ! cmd_exists mvn; then
        die '未安装 Maven，且自动安装失败' \
'请安装 Maven 后重新运行：
  Debian/Ubuntu : apt-get install -y maven
  RHEL/CentOS   : yum install -y maven'
    fi
    ok 'Maven 安装完成'
    # 包管理器装出来的版本可能仍低于要求，再校验一次
    local mv2
    mv2="$(maven_version)"
    if ! version_ge "$mv2" "$MAVEN_MIN_VERSION"; then
        warn "包管理器安装的 Maven $mv2 低于项目要求（>= $MAVEN_MIN_VERSION），改装官方二进制"
        install_maven_binary || die 'Maven 版本过低且自动升级失败' \
"当前 Maven $mv2，项目要求 >= $MAVEN_MIN_VERSION。
请手动安装新版 Maven（https://mirrors.aliyun.com/apache/maven/maven-3/）"
    fi
    # 新装的 maven 同样可能存在「默认 JDK 版本不对」的问题
    ensure_maven_uses_jdk17
    configure_maven_mirror
}
# ---------------------------------------------------------------------------
# 本机直装：中间件选择与配置
# ---------------------------------------------------------------------------

# 结果写入 $DB_TYPE
resolve_database_choice() {
    if [ -n "$DATABASE" ]; then
        info "数据库：$DATABASE（来自命令行参数）"
        DB_TYPE="$DATABASE"
        return 0
    fi
    read_choice '数据库选择' 1 \
        'MySQL（数据持久化到 MySQL，适合长期使用；未安装会自动装）' \
        'H2 内置数据库（零依赖，数据存本地文件，适合快速试用）'
    if [ "$REPLY_CHOICE" -eq 1 ]; then DB_TYPE='mysql'; else DB_TYPE='h2'; fi
}

# 结果写入 $CACHE_TYPE
resolve_cache_choice() {
    if [ -n "$CACHE" ]; then
        info "缓存：$CACHE（来自命令行参数）"
        CACHE_TYPE="$CACHE"
        return 0
    fi
    read_choice '缓存选择' 1 \
        'Redis（限流与会话走 Redis，支持重启后不掉登录；未安装会自动装）' \
        '进程内缓存（零依赖，重启后需重新登录，仅适合单实例试用）'
    if [ "$REPLY_CHOICE" -eq 1 ]; then CACHE_TYPE='redis'; else CACHE_TYPE='memory'; fi
}

# 配置 MySQL：优先复用已有实例，没有才提议安装。
#
# 交互顺序很关键：先探测端口，通了就问账号密码（复用），不通才提议装。
# 反过来会让「本来就有库」的用户白装一遍。
resolve_mysql_config() {
    printf '\n'
    info "正在检测 MySQL（$DB_HOST:$DB_PORT）…"

    if ! mysql_available; then
        warn "未检测到可用的 MySQL（$DB_HOST:$DB_PORT）"
        read_choice '如何处理' 1 \
            '自动安装 MySQL Server（需要 root 权限，耗时几分钟）' \
            '改用 H2 内置数据库（跳过 MySQL，零依赖）' \
            '稍后手动安装，现在退出'

        case "$REPLY_CHOICE" in
            1)
                if ! install_mysql; then
                    die 'MySQL 安装后仍无法连接' \
"请确认：
  1) 服务已启动：systemctl status mysqld
  2) 端口可连通：ss -lntp | grep $DB_PORT
仍不行可改用 H2（无需任何数据库）：
  sudo bash install/auto_install.sh --mode native --database h2"
                fi
                ok 'MySQL 已可用'
                ;;
            2)
                info '改用 H2 内置数据库'
                DB_TYPE='h2'
                return 0
                ;;
            *)
                die '用户选择退出' '已完成的步骤不会回滚，可随时重新运行本脚本继续。'
                ;;
        esac
    else
        ok "检测到 MySQL 已在 $DB_HOST:$DB_PORT 运行"
        info '将复用这个已有实例（不需要重新安装）'
    fi

    # 复用已有实例：账号信息让用户确认，不猜默认值
    if [ -z "$DB_PASSWORD" ] && [ "$ASSUME_YES" -ne 1 ]; then
        printf '\n' >&2
        info '请提供连接这个 MySQL 的账号信息（脚本会用它在库里建表）'
        read_value 'MySQL 用户名' "$DB_USER";            DB_USER="$REPLY_VALUE"
        read_value 'MySQL 口令' '' 1;                     DB_PASSWORD="$REPLY_VALUE"
        read_value '数据库名（不存在会自动创建）' "$DB_NAME"; DB_NAME="$REPLY_VALUE"
    fi

    # 真正验一次登录：口令错了要在这里就说清楚，
    # 而不是等打包完、启动后端时才在日志里报 Access denied。
    if cmd_exists mysql; then
        info '正在验证数据库账号…'
        if mysql -h "$DB_HOST" -P "$DB_PORT" -u "$DB_USER" -p"$DB_PASSWORD" -e 'SELECT 1;' >>"$LOG_FILE" 2>&1; then
            ok '数据库账号验证通过'
        else
            warn '用该账号登录 MySQL 失败'
            if [ "$ASSUME_YES" -eq 1 ]; then
                die '数据库账号验证失败' \
"请确认参数里的 MySQL 账号口令正确，或先启动 MySQL 服务：
  systemctl start mysqld"
            fi
            info '请重新输入（也可以先确认 MySQL 已启动、口令正确）'
            read_value 'MySQL 用户名' "$DB_USER";  DB_USER="$REPLY_VALUE"
            read_value 'MySQL 口令' '' 1;           DB_PASSWORD="$REPLY_VALUE"
            if mysql -h "$DB_HOST" -P "$DB_PORT" -u "$DB_USER" -p"$DB_PASSWORD" -e 'SELECT 1;' >>"$LOG_FILE" 2>&1; then
                ok '数据库账号验证通过'
            else
                warn '仍然验证失败，将在后端启动时再次校验'
            fi
        fi
    else
        info '未安装 mysql 客户端，跳过登录验证（构建后由后端连接时再校验）'
    fi

    DB_TYPE='mysql'
}

resolve_redis_config() {
    printf '\n'
    info "正在检测 Redis（$REDIS_HOST:$REDIS_PORT）…"

    if ! redis_available; then
        warn "未检测到可用的 Redis（$REDIS_HOST:$REDIS_PORT）"
        read_choice '如何处理' 1 \
            '自动安装 Redis（需要 root 权限）' \
            '改用进程内缓存（跳过 Redis，重启后需重新登录）' \
            '稍后手动安装，现在退出'

        case "$REPLY_CHOICE" in
            1)
                if install_redis && redis_available; then
                    ok 'Redis 已可用'
                else
                    warn 'Redis 未能自动就绪'
                    read_choice '要改用进程内缓存吗' 1 \
                        '是，改用进程内缓存（无需 Redis）' \
                        '否，我自己装好 Redis 后再重新运行脚本'
                    if [ "$REPLY_CHOICE" -eq 1 ]; then
                        CACHE_TYPE='memory'
                        return 0
                    fi
                    die 'Redis 不可用' '安装好 Redis 并启动后重新运行本脚本即可。'
                fi
                ;;
            2)
                CACHE_TYPE='memory'
                return 0
                ;;
            *)
                die '用户选择退出' '可随时重新运行本脚本继续。'
                ;;
        esac
    else
        ok "检测到 Redis 已在 $REDIS_HOST:$REDIS_PORT 运行"
    fi

    if [ -z "$REDIS_PASSWORD" ] && [ "$ASSUME_YES" -ne 1 ]; then
        printf '\n'
        info '如果这个 Redis 设置了访问口令请填写，没有就直接回车'
        read_value 'Redis 口令（无则回车跳过）' '' 0 1
        REDIS_PASSWORD="$REPLY_VALUE"
    fi

    CACHE_TYPE='redis'
}

# ---------------------------------------------------------------------------
# 本机直装：配置、打包、初始化、启动
# ---------------------------------------------------------------------------

# 结果写入 $NATIVE_ENV_FILE
write_native_env() {
    local root="$1"
    local db_type="$2"
    local cache_type="$3"
    local env_file="$root/install/.env.native"

    mkdir -p "$root/install" 2>/dev/null

    {
        printf '# 由 auto_install.sh 生成：本机直装模式的运行配置\n'
        printf '# 想改端口/数据库，重跑脚本并带上对应参数即可\n'
        printf '\n'
        printf 'HARNESS_DB_TYPE=%s\n' "$db_type"
        printf 'HARNESS_CACHE_TYPE=%s\n' "$cache_type"
        printf 'HARNESS_HTTP_PORT=%s\n' "$FRONTEND_PORT"
        printf 'HARNESS_ADDRESS=127.0.0.1\n'
        printf '\n'
        if [ "$db_type" = 'mysql' ]; then
            printf 'DB_HOST=%s\n' "$DB_HOST"
            printf 'DB_PORT=%s\n' "$DB_PORT"
            printf 'DB_USERNAME=%s\n' "$DB_USER"
            printf 'DB_PASSWORD=%s\n' "$DB_PASSWORD"
            printf 'DB_NAME=%s\n' "$DB_NAME"
        fi
        printf '\n'
        if [ "$cache_type" = 'redis' ]; then
            printf 'REDIS_HOST=%s\n' "$REDIS_HOST"
            printf 'REDIS_PORT=%s\n' "$REDIS_PORT"
            printf 'REDIS_PASSWORD=%s\n' "$REDIS_PASSWORD"
        fi
        printf '\n'
        [ -n "$API_KEY" ] && printf 'DEEPSEEK_API_KEY=%s\n' "$API_KEY"
    } > "$env_file"

    chmod 600 "$env_file" 2>/dev/null
    ok "已写入运行配置：$env_file"
    NATIVE_ENV_FILE="$env_file"
}

# 构建后端 jar。结果写入 $BUILT_JAR
build_backend() {
    local root="$1"
    local backend_dir="$root/backend"
    [ -d "$backend_dir" ] || die "找不到后端目录：$backend_dir" '项目源码可能不完整，请删掉安装目录后重新运行本脚本。'

    info '正在构建后端（mvn package，首次需要下载依赖，约 3~8 分钟）…'
    # ---- 先格式化，再打包 ----
    #
    # 为什么必须先跑 spotless:apply：pom 把 spotless:check 绑在 validate 阶段，
    # check 不通过就直接 BUILD FAILURE，根本走不到 compile。
    # spotless 的 Java 格式包含「行尾符」判定：Windows 上要求 CRLF，
    # 而从 Gitee 下的 zip 包是 LF —— 于是一份代码没动也会整片判为违规。
    #
    # 两种做法项目里都有先例：
    #   · Docker 镜像构建用 -Dspotless.check.skip=true（容器内不改源码）；
    #   · 本机跑（bash/start_backend.sh）用 mvn spotless:apply 先格式化。
    # 直装模式用的是本机源码，按后者更合适。
    info '正在格式化后端源码（spotless:apply，首次约 1~2 分钟）…'
    info '这一步必须做：pom 在 validate 阶段就跑格式校验，不通过会直接构建失败。'
    if ! (cd "$backend_dir" && run_stream '格式化后端源码' mvn -B spotless:apply); then
        die '后端源码格式化失败' \
"常见原因：
  1) JDK 版本不足 17 —— spotless 用运行 Maven 的那个 JDK 解析源码，
     低于 17 时 Java 14+ 的新语法会被判成语法错误；确认 java -version。
  2) 源码不完整 —— 删掉安装目录重新下载源码后再试。
完整日志见上面的日志文件路径。"
    fi

    # 去掉 -q：静默模式下 Maven 只输出错误，看不到任何进展
    info '正在构建后端（mvn package，首次需要下载依赖，约 3~8 分钟）…'
    info '下面会实时显示 Maven 输出；长时间没有新内容时会显示已运行时长。'
    if ! (cd "$backend_dir" && run_stream '编译打包后端' mvn -B package -DskipTests); then
        printf '\n'
        printf '  %s---- 最近 30 行日志 ----%s\n' "$C_GRAY" "$C_RESET"
        tail -n 30 "$LOG_FILE" | sed 's/^/  /'
        die '后端构建失败' \
"常见原因：
  1) JDK 版本不足 17（java -version 确认一下）；
  2) 依赖下载失败：检查网络，或配置 Maven 镜像；
  3) 内存不足：可设 MAVEN_OPTS=-Xmx1g。
错误原因通常就在上方输出的最后几行；完整日志见上面的日志文件路径。"
    fi

    local jar
    jar="$(find "$backend_dir/target" -maxdepth 1 -name '*.jar' ! -name '*.original' -printf '%T@ %p\n' 2>/dev/null \
           | sort -rn | head -n 1 | cut -d' ' -f2-)"
    [ -z "$jar" ] && jar="$(ls -t "$backend_dir"/target/*.jar 2>/dev/null | grep -v original | head -n 1)"
    [ -z "$jar" ] && die '后端构建完成但找不到 jar 包' "请检查 $backend_dir/target 目录。"

    ok "后端构建完成：$(basename "$jar")"
    BUILT_JAR="$jar"
}

# 构建前端 dist
# 构建管理后台，并同步到 frontend/public/admin。
#
# 为什么需要单独一个函数：
#   admin/ 是独立的前端工程（自己的 package.json、vite 配置、dist），
#   它的产物要求放在 /admin/ 子路径下（base: '/admin/'），
#   所以不能和主前端合并构建。
#   其 package.json 的 build 脚本已包含两步：
#     vite build && node scripts/sync-to-frontend.mjs
#   后者负责把 admin/dist 复制到 frontend/public/admin，
#   主前端构建时 Vite 会再把 public/ 整个复制进 dist。
#
# 失败策略：管理后台失败不应阻断整站安装（用户端仍可用），
#   但要明确告警，并告知如何单独补构建。
build_admin() {
    local root="$1"
    local admin_dir="$root/admin"

    if [ ! -d "$admin_dir" ]; then
        warn '未找到 admin 目录，跳过管理后台构建（仅部署用户端）'
        return 0
    fi
    [ -f "$admin_dir/package.json" ] || {
        warn 'admin 目录缺少 package.json，跳过管理后台构建'
        return 0
    }

    info '构建管理后台（/admin/）…'

    if [ ! -d "$admin_dir/node_modules" ]; then
        info '  安装管理后台依赖…'
        local npm_args
        if [ -f "$admin_dir/package-lock.json" ]; then
            npm_args='ci --no-audit --no-fund'
        else
            npm_args='install --no-audit --no-fund'
        fi
        if ! (cd "$admin_dir" && NODE_OPTIONS="--max-old-space-size=2048" \
                run_stream '安装管理后台依赖' npm $npm_args); then
            warn '管理后台依赖安装失败，跳过（用户端不受影响）'
            return 0
        fi
    fi

    if ! (cd "$admin_dir" && NODE_OPTIONS="--max-old-space-size=2048" \
            run_stream '构建管理后台' npm run build); then
        warn '管理后台构建失败（用户端不受影响）'
        info '  排查后可在安装目录手动补构建：'
        info "    cd $admin_dir && npm install && npm run build"
        return 0
    fi

    # 校验产物真的落地了：sync 脚本失败时 npm 仍可能返回 0
    local published="$root/frontend/public/admin"
    if [ -f "$published/index.html" ]; then
        ok "管理后台已就绪：$published（访问路径 /admin/）"
    else
        warn "管理后台构建完成但未找到 $published/index.html"
        info '  访问 /admin/ 可能不可用，请检查 admin/scripts/sync-to-frontend.mjs'
    fi
    return 0
}

# 补跑被 npm 拦截的 postinstall 脚本，确保依赖的产物文件真实存在。
#
# 背景见 build_frontend 里的调用点注释。这里只处理「已知必须靠 postinstall
# 才能用」的包，不做通用的遍历执行——那会扩大安全面，也没必要。
#
# 幂等：脚本本身是「复制覆盖」，重复执行结果一致。
ensure_postinstall_artifacts() {
    local fe_dir="$1"

    # v-code-diff：缺 dist/index.es.js 就补跑
    local vcd="$fe_dir/node_modules/v-code-diff"
    if [ -d "$vcd" ]; then
        if [ ! -f "$vcd/dist/index.es.js" ] || [ ! -f "$vcd/dist/index.cjs" ]; then
            if [ -f "$vcd/scripts/postinstall.cjs" ]; then
                info '补跑 v-code-diff 的安装脚本（npm 新版本默认拦截）…'
                if (cd "$vcd" && node scripts/postinstall.cjs >>"$LOG_FILE" 2>&1); then
                    if [ -f "$vcd/dist/index.es.js" ]; then
                        ok 'v-code-diff 入口文件已生成'
                    else
                        warn 'v-code-diff 脚本执行成功但仍未生成 dist/index.es.js'
                    fi
                else
                    warn 'v-code-diff 安装脚本执行失败，前端构建可能报找不到入口'
                fi
            else
                warn "v-code-diff 缺少 scripts/postinstall.cjs，无法自动修复"
            fi
        else
            info 'v-code-diff 入口文件已存在，跳过'
        fi
    fi

    # vue-demi：它的 postinstall 自带 try/catch，失败也不影响主流程
    local demi="$fe_dir/node_modules/vue-demi"
    if [ -d "$demi" ]; then
        if [ ! -f "$demi/lib/index.mjs" ]; then
            if [ -f "$demi/scripts/postinstall.js" ]; then
                info '补跑 vue-demi 的安装脚本（npm 新版本默认拦截）…'
                (cd "$demi" && node scripts/postinstall.js >>"$LOG_FILE" 2>&1) || true
                [ -f "$demi/lib/index.mjs" ] && ok 'vue-demi 已就绪' || warn 'vue-demi 可能未正确初始化'
            fi
        else
            info 'vue-demi 已就绪，跳过'
        fi
    fi
}

build_frontend() {
    local root="$1"
    local fe_dir="$root/frontend"
    [ -d "$fe_dir" ] || die "找不到前端目录：$fe_dir" '项目源码可能不完整，请删掉安装目录后重新运行本脚本。'

    # ---- 先构建管理后台（必须在主前端之前）----
    # 【为什么这一步不能省】
    # 管理后台（admin/）是独立的前端项目，它以 /admin/ 子路径提供，
    # 构建产物需要同步到 frontend/public/admin，再由主前端构建时
    # 一并复制进 dist（Vite 会自动复制 public/）。
    #
    # 而 .gitignore 里明确忽略 frontend/public/admin（属于构建中间产物），
    # 因此「从仓库 clone 到新机器」时这个目录根本不存在。
    # 早期安装脚本漏了这一步，后果是：
    #   dist/admin 不存在 → Nginx 的 try_files 回退到主站 index.html
    #   → 访问 /admin/ 看到的还是用户端界面（或白屏），管理后台完全不可用。
    # 这个坑只有在新机器上全新建才会暴露，本机开发时因为之前构建过而看不出来。
    build_admin "$root"

    if [ ! -d "$fe_dir/node_modules" ]; then
        info '正在安装前端依赖（约 1~3 分钟）…'
        # 镜像地址已由 assert_node 写进 ~/.npmrc，这里不用再逐条传 --registry
        # （逐条传参容易漏掉 npx / npm ci 等其它命令）。
        # 有 package-lock.json 时用 npm ci：按锁文件精确还原，也更稳。
        local npm_args
        if [ -f "$fe_dir/package-lock.json" ]; then
            npm_args='ci --no-audit --no-fund'
        else
            npm_args='install --no-audit --no-fund'
        fi
        if ! (cd "$fe_dir" && run_stream '安装前端依赖' npm $npm_args); then
            die '前端依赖安装失败' \
"常见原因：网络无法访问 npm 镜像。可手动执行看详细报错：
  cd \"$fe_dir\"
  npm config get registry        # 确认镜像地址
  npm install                     # 或 npm ci
如需更换镜像源：
  npm config set registry https://registry.npmmirror.com"
        fi
    else
        info '前端依赖已存在，跳过 npm install'
    fi

    # ---- 补跑被 npm 拦下的 postinstall 脚本 ----
    # 【为什么必须做这一步】
    # 新版 npm 出于供应链安全，默认**禁止第三方包执行 postinstall**，
    # 只打一行 npm warn 就跳过。而本项目依赖里有两个包完全依赖它：
    #
    #   v-code-diff：包里没有顶层入口文件，真正的代码在 dist/v3/。
    #     它靠 postinstall 把 dist/v3/index.es.js 复制到 dist/ 顶层，
    #     并把里面的 'vue' 替换成 Vue 实际安装路径。
    #     postinstall 没跑 → dist/index.es.js 不存在 →
    #     vite build 直接报「Failed to resolve entry for package "v-code-diff"」。
    #
    #   vue-demi：同理，靠 postinstall 按 Vue 版本切换实现文件。
    #
    # 这个问题极隐蔽：`npm install` 是成功退出的（exit=0），
    # 错误要到几十秒后的 vite build 才爆发，日志里那句 npm warn 很容易被忽略。
    # 而且本机开发时因为早就装过、文件还在，根本复现不了，只有全新机器才暴露。
    #
    # 处理方式：不依赖 npm 的放行语法（各版本配置键不一样、还会收紧），
    # 直接把这两个包的 postinstall 显式执行一遍，幂等且可控。
    ensure_postinstall_artifacts "$fe_dir"

    info '正在构建前端（vite build）…'
    # 【为什么要显式设置 Node 堆上限】
    #   vite build 打包本项目前端（含 Monaco、diff 组件等）峰值需要约 2GB 堆。
    #   Node 在 64 位机器上默认老生代上限虽接近 2GB，但那是「物理内存充裕」的假设下；
    #   在小内存机器上不设限会直接崩：
    #     FATAL ERROR: Reached heap limit Allocation failed - JavaScript heap out of memory
    #
    # 【关键教训：上限绝不能超过实际可用内存】
    #   早期版本把下限钉死为 1024MB，出现过一个自相矛盾的配置：
    #     Node 堆上限设为 1024MB（可用内存 686MB）
    #   —— 上限比可用内存还大，进程刚开始跑就被 OOM Killer 或 V8 自己终止，
    #   日志里表现为「刚 transforming 就挂」，很容易误判成代码问题。
    #
    #   现在的策略：
    #   1) 先取 MemAvailable 的 70% 作为上限（留 30% 给系统、npm、gc 等）；
    #   2) 若算出来低于 vite 所需的合理下限（约 1200MB），说明这台机器内存不够，
    #      明确报错并给出「加内存 / 加 swap」的指引，而不是硬跑然后 OOM；
    #   3) 上限不超过 4096MB，避免大机器上给得过猛反而拖慢 GC。
    local mem_avail_mb=0
    mem_avail_mb=$(awk '/MemAvailable/ {print int($2/1024)}' /proc/meminfo 2>/dev/null || echo 0)

    local node_heap_mb=2048
    if [ "${mem_avail_mb:-0}" -gt 0 ] 2>/dev/null; then
        node_heap_mb=$((mem_avail_mb * 7 / 10))
        [ "$node_heap_mb" -gt 4096 ] && node_heap_mb=4096
    fi
    info "可用内存 ${mem_avail_mb:-未知}MB，Node 堆上限设为 ${node_heap_mb}MB"

    # 内存不足时提前给出可操作的结论，而不是让它在 2 分钟后 OOM
    # 1200MB 是实测打包本项目前端的最低可行堆上限，低于此值必然失败。
    if [ "${mem_avail_mb:-0}" -gt 0 ] 2>/dev/null && [ "$node_heap_mb" -lt 1200 ]; then
        local swap_mb=0
        swap_mb=$(awk '/SwapTotal/ {print int($2/1024)}' /proc/meminfo 2>/dev/null || echo 0)
        die "内存不足，无法构建前端（可用 ${mem_avail_mb}MB，至少需要约 1800MB）" \
"本项目前端打包（Monaco 编辑器 + diff 组件）峰值需要约 2GB 内存，当前机器不够。

三种解决办法，任选其一：

  a) 临时加 swap（最快，不影响现有服务，推荐先试这个）：
       sudo fallocate -l 4G /swapfile && sudo chmod 600 /swapfile
       sudo mkswap /swapfile && sudo swapon /swapfile
       echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
     然后重新执行安装脚本。

  b) 升级服务器内存到 4GB 以上（长期最省心）。

  c) 在有足够内存的机器上构建好后，把整个 frontend/dist 目录
     复制到本机 \${fe_dir}/dist，再用 --no-clone 跳过构建。

当前 swap：${swap_mb}MB"
    fi

    if ! (cd "$fe_dir" && NODE_OPTIONS="--max-old-space-size=${node_heap_mb}" run_stream '构建前端' npm run build); then
        printf '\n'
        tail -n 30 "$LOG_FILE" | sed 's/^/  /'
        die '前端构建失败' '完整日志见上面的日志文件路径。'
    fi

    [ -f "$fe_dir/dist/index.html" ] || die '前端构建完成但找不到 dist/index.html' "请检查 $fe_dir/dist 目录。"
    ok '前端构建完成'
    BUILT_DIST="$fe_dir/dist"
}

# 初始化数据库（建库 + 导入 schema）
init_database() {
    local root="$1"
    local db_type="$2"

    if [ "$db_type" != 'mysql' ]; then
        info '使用 H2 内置数据库，无需初始化（后端首次启动会自动建表）'
        return 0
    fi

    if ! cmd_exists mysql; then
        warn '未找到 mysql 客户端，跳过手动初始化（后端启动时会自动建库建表）'
        return 0
    fi

    local schema="$root/backend/doc/schema.sql"
    if [ ! -f "$schema" ]; then
        warn "找不到 schema.sql（$schema），跳过手动初始化"
        return 0
    fi

    info "正在创建数据库 $DB_NAME（若不存在）…"
    if mysql -h "$DB_HOST" -P "$DB_PORT" -u "$DB_USER" -p"$DB_PASSWORD" \
        -e "CREATE DATABASE IF NOT EXISTS \`$DB_NAME\` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;" >>"$LOG_FILE" 2>&1; then
        ok "数据库 $DB_NAME 已就绪"
    else
        warn '创建数据库失败（后端启动时会用 createDatabaseIfNotExist 再试一次）'
    fi

    info '正在导入表结构…'
    if mysql -h "$DB_HOST" -P "$DB_PORT" -u "$DB_USER" -p"$DB_PASSWORD" "$DB_NAME" < "$schema" >>"$LOG_FILE" 2>&1; then
        ok '表结构导入完成'
    else
        warn '表结构导入未成功（若是权限问题，后端启动时仍会自动建表）'
    fi
}

# 启动后端 jar（nohup 脱离当前会话）
start_backend() {
    local root="$1"
    local jar="$2"
    local env_file="$3"
    local backend_port="$4"

    local log_dir="$root/install/logs"
    local data_dir="$root/install/data"
    mkdir -p "$log_dir" "$data_dir"

    # 数据目录必须固定：主密钥 .secret.key 与临时会话都放这里，
    # 随工作目录变化会导致重启后已保存的服务器密码解不开。
    set -a
    # shellcheck disable=SC1090
    . "$env_file" 2>/dev/null || true
    set +a
    # 数据目录要同时设这两个变量，它们服务于不同用途、名字并不统一：
    #   · HARNESS_DATA_DIR          —— application-h2.yml 用它拼 H2 库文件路径
    #   （jdbc:h2:file:${HARNESS_DATA_DIR}/db/harness）；
    #   · DEEPSEEK_HARNESS_DATA_DIR —— 应用自身用它放 .secret.key 与临时会话目录。
    # 只设后者会让 H2 库落到默认的 ~/.deepseek-harness，用户按安装目录找不到数据。
    export HARNESS_DATA_DIR="$data_dir"
    export DEEPSEEK_HARNESS_DATA_DIR="$data_dir"
    export HARNESS_ADDRESS='127.0.0.1'
    export HARNESS_HTTP_PORT="$FRONTEND_PORT"

    # 【跨域白名单必须显式注入】
    # 不注入的后果（实测踩过）：浏览器请求会带 Origin，后端 LocalAccessFilter
    # 做精确匹配，命中不了就返回「非法的 Origin 来源，已拒绝本次跨站请求」。
    # 表现极具迷惑性：页面能正常打开，但点「登录」毫无反应。
    # 白名单由 compute_access_lists 在主流程里算好（含用户 --domain、本机 IP、回环）。
    if [ -n "${CORS_ORIGINS:-}" ]; then
        export HARNESS_CORS_ALLOWED_ORIGINS="$CORS_ORIGINS"
    fi
    if [ -n "${ALLOWED_HOSTS:-}" ]; then
        export HARNESS_ALLOWED_HOSTS="$ALLOWED_HOSTS"
    fi

    # 【关键】选了 H2 就必须用环境变量把数据源钉死成 H2。
    #
    # 为什么只设 HARNESS_DB_TYPE=h2 不够：
    #   它只让 profile 变成 h2、并加载 application-h2.yml，但那份文件里的
    #   spring.datasource.* 并不会真正覆盖 MySQL 配置，实测连接池名始终是
    #   harness-pool（MySQL 版），最终去连 3306 报 connection refused。
    #   原因有两层：
    #     1) 本项目自带 config/backend/application.yml（生产用，写死 MySQL），
    #        作为外置配置优先级高于 classpath 里的 application-h2.yml；
    #     2) 即便没有外置文件，无 profile 的 application.yml 与 profile 专属文件
    #        在同名属性上也存在覆盖顺序问题。
    #   环境变量 SPRING_DATASOURCE_* 的优先级高于一切 yml，所以在这里兜底最可靠。
    if [ "${DB_TYPE:-}" = 'h2' ] || [ "${HARNESS_DB_TYPE:-}" = 'h2' ]; then
        export SPRING_DATASOURCE_URL="jdbc:h2:file:$data_dir/db/harness;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;NON_KEYWORDS=DAY;DB_CLOSE_ON_EXIT=FALSE"
        export SPRING_DATASOURCE_DRIVER_CLASS_NAME='org.h2.Driver'
        export SPRING_DATASOURCE_USERNAME='sa'
        export SPRING_DATASOURCE_PASSWORD=''
        export SPRING_SQL_INIT_MODE='always'
        export SPRING_SQL_INIT_SCHEMA_LOCATIONS='classpath:schema-h2.sql'
        mkdir -p "$data_dir/db"
    fi

    info "正在启动后端（日志：$log_dir/backend.log）…"
    # 【工作目录必须是干净目录，不能用项目根】
    # Spring Boot 会自动加载 <工作目录>/config/ 下的外置配置，且优先级高于
    # classpath 内的配置。本项目自带 config/backend/application.yml（给生产部署
    # 用的，写死了 MySQL 数据源），只要工作目录是项目根，它就会把
    # application-h2.yml 的 H2 数据源整个覆盖掉 —— 表现是「选了 H2 却连 MySQL
    # 并报 Access denied」。改用 install/data（下面没有 config/）即可避开。
    # 【$! 的取值位置很关键，这里踩过坑】
    # 旧写法是：
    #     ( cd "$data_dir" && nohup java ... & echo $! > pid文件 )
    #     local pid=$!          # ← 这里 $! 是「外层子 shell」的 PID，不是 java 的
    # 结果 java 真实 PID 是 10000、pid 文件里也写了 10000，
    # 但后面的 kill -0 检查用的是外层 shell 的 PID，它启动完就退出了，
    # 于是脚本误报「后端启动失败（进程已退出）」—— 实际上后端好好地在监听端口。
    #
    # 【PID 必须取 java 自己的，不能用子 shell 的 $!】
    # 错误写法（之前就是）：
    #     ( cd "$data_dir" && nohup java -jar ... & echo $! > pid文件 )
    # 这里的 & 作用于「整个 ( … ) 子 shell 里 cd && java 这条链」，
    # 于是 $! 拿到的是那个子 shell 的 PID，而 java 是它的子进程，
    # 两者相差 1~2（实测 pip 文件记 21403、真实 java 是 21405）。
    # 后果：kill -0 检查的是子 shell（启动完就退出）→ 误报启动失败；
    #       停止脚本也杀不到真正的 java 进程。
    #
    # 正确写法：先 cd，再在**当前** shell 里后台起 java 并立刻捕获 $!。
    # 用 pushd/popd 保证不污染调用方的当前目录（否则后续相对路径全乱）。
    local _prev="$PWD"
    cd "$data_dir" || true
    nohup java -Xms256m -Xmx1024m -jar "$jar" "--server.port=$backend_port" \
        >>"$log_dir/backend.log" 2>&1 &
    local pid=$!
    cd "$_prev" 2>/dev/null || true
    echo "$pid" > "$log_dir/backend.pid"

    if [ -z "$pid" ]; then
        tail -n 20 "$log_dir/backend.log" | sed 's/^/  /'
        die '后端启动失败（拿不到进程号）' "详见 $log_dir/backend.log"
    fi

    # 给进程一点启动时间：JVM 起来后即使随后自己退出，也要能反应过来
    sleep 3

    # 进程若已退出就要立刻报错，而不是谎报「启动成功」
    if ! kill -0 "$pid" 2>/dev/null; then
        tail -n 20 "$log_dir/backend.log" | sed 's/^/  /'
        die "后端启动失败（进程 $pid 已退出）" "详见 $log_dir/backend.log"
    fi

    ok "后端进程已启动（PID $pid）"
    STARTED_BACKEND_PID="$pid"
}

# 启动前端。
#
# 两种部署形态，必须分开处理：
#   · 纯 HTTP  ：用 vite preview 托管 dist 并把 /api 反代到后端；
#   · 启用 HTTPS：由 Nginx 直接托管 dist 静态文件 + 反代 /api，
#                 **不需要也不需要启动 vite preview**。
#
# 【为什么这里要判断 HTTPS_MODE】
#   早期调用方无条件执行 start_frontend，启用 HTTPS 后仍会拉起 vite preview，
#   但 Nginx 已经占着对外端口、前端实际由 Nginx 服务，
#   于是 vite preview 起不来（端口冲突）或起来也没人用，
#   留下的 frontend_pid 指向一个已退出的进程。
#   后果：pids.txt 里的 frontend_pid 失效，停止脚本杀不到东西、
#   用户以为「前端没停」，运维时很迷惑。
#   实测确认过：HTTPS 模式下 ps 里根本看不到 vite preview 进程。
start_frontend() {
    if [ -n "$HTTPS_MODE" ] && [ "$HTTPS_MODE" != 'off' ]; then
        # HTTPS 模式：前端静态资源由 Nginx 托管，这里不做任何事，
        # 并在 pids.txt 中把 frontend_pid 留空（表示「由 Nginx 服务」）。
        info '前端由 Nginx 托管（HTTPS 模式，无需 vite preview）'
        STARTED_FRONTEND_PID=''
        return 0
    fi
    local root="$1"
    local backend_port="$2"
    local fe_dir="$root/frontend"
    local log_dir="$root/install/logs"
    mkdir -p "$log_dir"

    # 端口必须有值，否则生成的代理地址会缺端口（见上面的注释）
    if [ -z "$backend_port" ]; then
        die '内部错误：启动前端时未拿到后端端口' '请把这条信息反馈给维护者。'
    fi

    local preview_config="$fe_dir/vite.preview.config.mjs"
    cat > "$preview_config" <<EOF
// 由 auto_install.sh 生成：vite preview 托管 dist 并把 /api 反代到后端。
// 直装模式不引入 Nginx，用这个文件替代生产网关的最小职责。
import { defineConfig } from 'vite'

export default defineConfig({
  preview: {
    host: '127.0.0.1',
    port: $FRONTEND_PORT,
    strictPort: true,
    proxy: {
      '/api': {
        target: 'http://127.0.0.1:${backend_port}',
        changeOrigin: true,
      },
    },
  },
})
EOF

    info "正在启动前端（日志：$log_dir/frontend.log）…"
    ( cd "$fe_dir" && nohup npx vite preview --config "$preview_config" \
        >>"$log_dir/frontend.log" 2>&1 & echo $! > "$log_dir/frontend.pid" )
    sleep 2

    local pid
    pid="$(cat "$log_dir/frontend.pid" 2>/dev/null)"
    ok "前端进程已启动（PID ${pid:-未知}）"
    STARTED_FRONTEND_PID="$pid"
}

# ---------------------------------------------------------------------------
# 获取 helper 脚本
# ---------------------------------------------------------------------------
# 【为什么需要这个函数】
#   最省事的使用方式是「单文件 curl 下来直接跑」：
#     curl -fsSL .../auto_install.sh -o auto_install.sh && bash auto_install.sh
#   但这样只会下载主脚本，同目录的 harness-https-helper.sh 并不存在。
#   实测确认：缺 helper 时跨域白名单会退化成默认值 → 装完「登录点不动」，
#   而且只打一条 warn，用户很容易以为装成功了。
#
#   所以这里做三级兜底：
#     1) 同目录已有（git clone / 解压安装包的正常情况）→ 直接用
#     2) 没有 → 按主脚本的仓库地址去下载对应分支的 helper
#     3) 下载也失败 → 若用户没要求 HTTPS，就优雅降级并**明确告知**；
#        若用户要求了 HTTPS，则直接报错中止（不能假装成功）
ensure_helper() {
    [ -f "$HELPER_SH" ] && return 0

    # 从主脚本自身推导仓库 raw 地址：
    # REPO_URL 形如 https://gitee.com/<owner>/<repo>.git
    local raw_base=""
    case "$REPO_URL" in
        *gitee.com/*)
            raw_base="$(printf '%s' "$REPO_URL" \
                | sed -e 's#^https\?://gitee.com/##' -e 's#\.git$##')"
            raw_base="https://gitee.com/${raw_base}/raw/${BRANCH}/install"
            ;;
    esac

    if [ -z "$raw_base" ]; then
        return 1
    fi

    local url="$raw_base/harness-https-helper.sh"
    info "正在下载辅助脚本：$url"
    if cmd_exists curl; then
        curl -fsSL --connect-timeout 20 --max-time 120 -o "$HELPER_SH" "$url" 2>>"$LOG_FILE" || true
    elif cmd_exists wget; then
        wget -q -T 120 -O "$HELPER_SH" "$url" 2>>"$LOG_FILE" || true
    fi

    if [ -f "$HELPER_SH" ] && [ -s "$HELPER_SH" ]; then
        chmod +x "$HELPER_SH" 2>/dev/null || true
        ok '辅助脚本已就绪'
        return 0
    fi
    rm -f "$HELPER_SH" 2>/dev/null || true
    return 1
}

# 需要 helper 却拿不到时的统一处理
require_helper() {
    if ensure_helper; then
        return 0
    fi
    if [ -n "$HTTPS_MODE" ] && [ "$HTTPS_MODE" != 'off' ]; then
        # 用户明确要 HTTPS，缺 helper 就不可能配好，必须中止而不是假装成功
        die '启用 HTTPS 需要 harness-https-helper.sh，但下载失败' \
"请任选一种方式后重试：
  a) 手工下载到同目录：
     curl -fsSL ${raw_hint:-https://gitee.com/bingbingyihao/deepseek-harness/raw/master/install/harness-https-helper.sh} \\
       -o harness-https-helper.sh
     sudo bash auto_install.sh --https ...
  b) 改用完整仓库安装（helper 会一起带上）：
     git clone $REPO_URL && cd deepseek-harness
     sudo bash install/auto_install.sh --https ..."
    fi
    return 1
}

# ---------------------------------------------------------------------------
# 计算跨域 / Host 白名单（委托给 harness-https-helper.sh 的 lists 子命令）
# ---------------------------------------------------------------------------
# 为什么需要：后端 Origin 校验是**精确匹配**（含 scheme + 端口），
# 差一个字符就被拒，症状是「页面能打开、登录点不动」（实测踩过）。
# 用户通常只填 IP 或只填域名，所以把常见写法都补齐，减少他们手工配错的机会。
#
# 为什么委托给 helper：这段逻辑（scheme/端口/完整Origin/裸主机 的排列组合）
# 很容易写错，放在 helper 里只有一份实现，主脚本和手工调用走同一套判断。
compute_access_lists() {
    # 把自动探测到的公网 IP 并入 DOMAIN_LIST：
    # 这是「用户不传 --domain 也能在浏览器里访问」的关键一步。
    if [ -n "$PUBLIC_IP" ]; then
        case ",${DOMAIN_LIST}," in
            *",${PUBLIC_IP},"*) : ;;  # 已存在，不重复加
            *) DOMAIN_LIST="${DOMAIN_LIST:+$DOMAIN_LIST,}$PUBLIC_IP" ;;
        esac
    fi

    if ! ensure_helper; then
        # 没 helper 也要保证「至少本机能访问」，否则装完直接不可用。
        # 这里用 bash 内联算一份最小可用集合，逻辑与 helper 对齐但只覆盖常见情况。
        warn '辅助脚本不可用，使用内置的简化版白名单计算'
        local ip
        ip="$(detect_local_ip_simple)"
        local scheme='http' port="$FRONTEND_PORT"
        if [ -n "$HTTPS_MODE" ] && [ "$HTTPS_MODE" != 'off' ]; then
            scheme='https'; port="$HTTPS_PORT"
        fi
        local o='' h='' host
        for host in "$ip" '127.0.0.1' 'localhost'; do
            h="${h:+$h,}$host"
            if [ "$port" = '443' ] || [ "$port" = '80' ]; then
                o="${o:+$o,}${scheme}://${host}"
            else
                o="${o:+$o,}${scheme}://${host}:${port}"
            fi
        done
        CORS_ORIGINS="$o"
        ALLOWED_HOSTS="$h"
        return 0
    fi

    # 【必须同时传 --port 与 --https-port】
    # 早期写法在 HTTPS 时用 args=(lists --https-port ...) 整体覆盖，
    # 把 --port 丢掉了。结果 helper 不知道 HTTP 端口，
    # 只能拿 HTTPS 端口凑出 http://ip:443 这种无意义条目。
    # 现在两个都传：--https-port 决定对外 scheme/端口，--port 用于生成 HTTP 排障入口。
    local args=(lists --port "$FRONTEND_PORT")
    if [ -n "$HTTPS_MODE" ] && [ "$HTTPS_MODE" != 'off' ]; then
        args=(lists --port "$FRONTEND_PORT" --https-port "$HTTPS_PORT")
    fi
    [ -n "$DOMAIN_LIST" ] && args+=(--domains "$DOMAIN_LIST")

    local out
    out="$(bash "$HELPER_SH" "${args[@]}" 2>/dev/null)"
    if [ -z "$out" ]; then
        warn '计算跨域白名单失败，将只放行本机回环地址'
        return 0
    fi
    CORS_ORIGINS="$(printf '%s' "$out" | cut -f1)"
    ALLOWED_HOSTS="$(printf '%s' "$out" | cut -f2)"
}

# 简易本机 IP 探测（helper 不可用时的兜底，不依赖 helper）
detect_local_ip_simple() {
    local ip=''
    if cmd_exists ip; then
        ip="$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i=="src") print $(i+1); exit}')"
    fi
    [ -z "$ip" ] && ip="$(hostname -I 2>/dev/null | awk '{print $1}')"
    printf '%s' "${ip:-127.0.0.1}"
}

# ---------------------------------------------------------------------------
# 交互式确定 HTTPS 端口
# ---------------------------------------------------------------------------
# 【为什么需要交互】
#   客户的服务器上 443 经常已被占用（宝塔面板、已有网站、监控面板…）。
#   如果脚本硬用 443，轻则装完访问不了、重则 nginx 起不来。
#   这里在安装时问一次，并且**实时检测端口是否被占用**，
#   让用户直接看到「哪个能用、哪个被谁占了」。
#
# 【什么时候问】
#   只有「启用了 HTTPS」且「用户没显式传 --https-port」时才问。
#   传了参数就尊重参数；--yes 非交互模式则直接用默认值。
#   这样既能给人工安装提供便利，也不破坏自动化脚本。
port_in_use() {
    local port="$1"
    if command -v ss >/dev/null 2>&1; then
        ss -lnt 2>/dev/null | awk -v p=":$port" '$4 ~ p"$" {found=1} END {exit !found}'
    else
        return 1
    fi
}

# 输出占用者描述（用于给用户看「是谁占着」）
port_owner_of() {
    local port="$1"
    command -v ss >/dev/null 2>&1 || { printf ''; return; }
    ss -lntp 2>/dev/null | awk -v p=":$port" '$4 ~ p"$" {print $6; exit}'
}

resolve_https_port() {
    # 用户显式指定过就不问（命令行优先级最高）
    if [ "$HTTPS_PORT_SET" -eq 1 ]; then
        info "HTTPS 端口：$HTTPS_PORT（由 --https-port 指定）"
        return 0
    fi

    # 先看默认值 8443 是否可用
    local default_port="$HTTPS_PORT"
    local default_ok=1
    if port_in_use "$default_port"; then
        default_ok=0
        local who
        who="$(port_owner_of "$default_port")"
        warn "默认端口 $default_port 已被占用：${who:-未知进程}"
    fi

    # 非交互模式：用默认值继续（被占则提示如何换）
    if [ "$ASSUME_YES" -eq 1 ]; then
        if [ "$default_ok" -eq 0 ] && port_in_use "$default_port"; then
            die "HTTPS 端口 $default_port 已被占用" \
"非交互模式下不会自动改端口。请显式指定一个空闲端口后重跑：
  --https-port 9443
查看占用情况：ss -lntp | grep $default_port"
        fi
        info "HTTPS 端口：$default_port（非交互模式）"
        return 0
    fi

    # 交互模式：给常用候选并逐一标注占用情况
    printf '\n' >&2
    printf '  %s请选择 HTTPS 端口（浏览器将通过 https://<你的地址>:<端口> 访问）%s\n' \
        "$C_CYAN" "$C_RESET" >&2
    local cands="8443 9443 443 4443"
    local p mark
    for p in $cands; do
        if port_in_use "$p"; then
            mark="已被占用（$(port_owner_of "$p")）"
        else
            mark="空闲"
        fi
        if [ "$p" = "$default_port" ]; then
            printf '      %-6s %s  %s←默认%s\n' "$p" "$mark" "$C_GREEN" "$C_RESET" >&2
        else
            printf '      %-6s %s\n' "$p" "$mark" >&2
        fi
    done
    printf '  %s提示：443 最规范，但常被已有服务占用；8443 通常最安全。%s\n' \
        "$C_GRAY" "$C_RESET" >&2
    printf '  %s端口 [默认 %s] : ' "$C_GRAY" "$default_port" >&2

    local raw=''
    read -r raw </dev/tty || raw=''
    raw="$(printf '%s' "$raw" | tr -d '[:space:]')"

    if [ -z "$raw" ]; then
        HTTPS_PORT="$default_port"
    else
        case "$raw" in
            *[!0-9]*)
                warn "「$raw」不是合法端口号，改用默认 $default_port"
                HTTPS_PORT="$default_port"
                ;;
            *)
                if [ "$raw" -lt 1 ] || [ "$raw" -gt 65535 ]; then
                    warn "端口 $raw 超出 1-65535，改用默认 $default_port"
                    HTTPS_PORT="$default_port"
                else
                    HTTPS_PORT="$raw"
                fi
                ;;
        esac
    fi

    # 最终确认一次：用户手输的端口也可能被占
    if port_in_use "$HTTPS_PORT"; then
        local who2
        who2="$(port_owner_of "$HTTPS_PORT")"
        die "端口 $HTTPS_PORT 已被占用：${who2:-未知进程}" \
"请换一个空闲端口后重跑：
  --https-port 9443
查看占用：ss -lntp | grep $HTTPS_PORT"
    fi
    ok "HTTPS 端口已确定：$HTTPS_PORT"
}

# ---------------------------------------------------------------------------
# 自动探测公网 IP
# ---------------------------------------------------------------------------
# 【为什么必须自动探测】
#   用户装完后是在自己浏览器里访问，浏览器会自动带上
#   Origin: https://<公网IP>:<端口>。如果这个 Origin 不在白名单里，
#   后端会返回「非法的 Origin 来源」，症状就是「页面能打开、点登录没反应」。
#   让用户手工 --domain 传公网 IP 太容易漏（而且很多人根本不知道自己的公网 IP），
#   所以这里自动探测并加入白名单。
#
# 【探测顺序】多个服务商互为备份，任何一个可用即可。
#   全部失败时不阻塞安装，只提示用户手工传 --domain。
detect_public_ip() {
    # 用户已显式声明过完整 Origin 时，也仍然探测——
    # 因为用户可能只写了域名，而他还会用 IP 访问。
    local ip=''
    local url
    for url in \
        'https://api.ipify.org' \
        'https://ifconfig.me/ip' \
        'https://ipinfo.io/ip' \
        'https://myip.ipip.net/s'; do
        if cmd_exists curl; then
            ip="$(curl -fsS --connect-timeout 5 --max-time 8 "$url" 2>/dev/null \
                  | tr -d '[:space:]' | grep -oE '^[0-9]{1,3}(\.[0-9]{1,3}){3}' | head -n1)"
        elif cmd_exists wget; then
            ip="$(wget -q -T 8 -O - "$url" 2>/dev/null \
                  | tr -d '[:space:]' | grep -oE '^[0-9]{1,3}(\.[0-9]{1,3}){3}' | head -n1)"
        fi
        if [ -n "$ip" ]; then
            # 简单合法性校验，避免把错误响应当成 IP
            case "$ip" in
                *.*.*.*) ;;
                *) ip=''; continue ;;
            esac
            PUBLIC_IP="$ip"
            info "自动探测到公网 IP：$ip（已加入跨域白名单）"
            return 0
        fi
    done
    warn '未能自动探测公网 IP（网络受限），如果你用公网 IP 访问，请用 --domain 指定'
    return 1
}

# 本机直装总流程
deploy_native() {
    local root="$1"
    cd "$root" || die "无法进入项目目录：$root" ''

    # ---- 0. 冲突预检（只读，不修改任何东西） ----
    # 客户的生产服务器上常常已经跑着宝塔/网站/数据库，
    # 所以在动手之前先把「会不会撞端口、会不会影响已有站点」讲清楚。
    # 这里只报警不改动；真正会写文件的是后面的 Nginx 步骤，
    # 且那些步骤委托给 helper，已保证只增不改、只 reload 不 restart。
    if [ "$CHECK_ONLY" -ne 1 ]; then
        local _bk=$((FRONTEND_PORT + 1))
        local _pf_args=(preflight --http-port "$FRONTEND_PORT" --backend-port "$_bk")
        [ -n "$HTTPS_MODE" ] && [ "$HTTPS_MODE" != 'off' ] && _pf_args+=(--https-port "$HTTPS_PORT")
        bash "$HELPER_SH" "${_pf_args[@]}" 2>/dev/null || true
    fi

    # ---- 1. 构建工具链 ----
    # check-only 时主流程已打印过结论，这里不能再去安装，
    # 否则「预检」会变成「顺手把 JDK 装上」。
    if [ "$CHECK_ONLY" -ne 1 ]; then
        info '检查构建工具链…'
        assert_jdk17
        assert_maven
        assert_node
    fi

    # ---- 2. 中间件选择与探测 ----
    # 注意：这些函数不再用 $(...) 捕获 —— 那样会把菜单与进度全部吞掉，
    # 用户既看不到选项、也看不到构建输出（这正是之前的病根）。
    # 现在统一走「函数设置全局变量」的写法。
    DB_TYPE=''; CACHE_TYPE=''
    resolve_database_choice
    resolve_cache_choice
    local db_type="$DB_TYPE" cache_type="$CACHE_TYPE"

    if [ "$CHECK_ONLY" -eq 1 ]; then
        # 预检只探测端口，绝不安装、绝不提问：
        # 用户跑 --check-only 的意图就是「先看看环境行不行」。
        printf '\n'
        if [ "$db_type" = 'mysql' ]; then
            if mysql_available; then
                ok "MySQL 可用（$DB_HOST:$DB_PORT）"
            else
                warn "MySQL 不可用（$DB_HOST:$DB_PORT 未监听）—— 实际部署时可自动安装，或改用 --database h2"
            fi
        else
            ok '数据库选择：H2 内置（零依赖）'
        fi
        if [ "$cache_type" = 'redis' ]; then
            if redis_available; then
                ok "Redis 可用（$REDIS_HOST:$REDIS_PORT）"
            else
                warn "Redis 不可用（$REDIS_HOST:$REDIS_PORT 未监听）—— 实际部署时可自动安装，或改用 --cache memory"
            fi
        else
            ok '缓存选择：进程内（无需 Redis）'
        fi
        printf '\n'
        ok "环境预检结束：数据库=$db_type，缓存=$cache_type（未做任何改动）"
        return 0
    fi

    if [ "$db_type" = 'mysql' ]; then
        resolve_mysql_config
        db_type="$DB_TYPE"
    else
        info '数据库：H2 内置（零依赖）'
    fi
    if [ "$cache_type" = 'redis' ]; then
        resolve_redis_config
        cache_type="$CACHE_TYPE"
    else
        info '缓存：进程内（无需 Redis）'
    fi

    # ---- 3. 自动探测公网 IP（必须在算白名单之前） ----
    # 用户在浏览器里访问时，Origin 带的是公网 IP；
    # 不探测就会「页面能开、登录点不动」。探测失败不阻塞安装。
    if [ "$CHECK_ONLY" -ne 1 ] && [ -z "$PUBLIC_IP" ]; then
        detect_public_ip || true
    fi

    # ---- 4. 计算跨域白名单（必须在启动后端之前） ----
    # 后端启动时读 HARNESS_CORS_ALLOWED_ORIGINS / HARNESS_ALLOWED_HOSTS，
    # 所以要赶在 start_backend 之前算好，否则注入不进去。
    compute_access_lists
    info "跨域白名单：${CORS_ORIGINS:-（空）}"
    info "Host 白名单：${ALLOWED_HOSTS:-（空）}"

    # ---- 4. 写运行配置 ----
    write_native_env "$root" "$db_type" "$cache_type"
    local env_file="$NATIVE_ENV_FILE"

    # 【必须把白名单持久化到 .env】
    # 早期只在 start_backend 那次以环境变量形式注入，没落盘。
    # 后果（实测）：用 harness.sh restart/start 重启后，
    # 白名单环境变量丢失，后端退回默认值（只含 localhost:5173 等开发端口），
    # 于是浏览器访问 https://<IP>:8443 一律 403「非法的 Origin 来源」，
    # 表现又是「页面能打开、点登录没反应」。
    # 写进 .env 后，harness.sh 的 set -a 载入即可，重启不再丢配置。
    if [ -n "${CORS_ORIGINS:-}" ] && [ -f "$env_file" ]; then
        env_set "$env_file" 'HARNESS_CORS_ALLOWED_ORIGINS' "$CORS_ORIGINS"
        env_set "$env_file" 'HARNESS_ALLOWED_HOSTS' "${ALLOWED_HOSTS:-localhost,127.0.0.1}"
        ok "跨域白名单已写入 $env_file（重启后不会丢失）"
    fi

    # ---- 4. 打包 ----
    info '开始构建项目（后端 + 前端）…'
    build_backend "$root"
    local jar="$BUILT_JAR"
    build_frontend "$root"
    local dist="$BUILT_DIST"

    # ---- 5. 初始化数据库 ----
    init_database "$root" "$db_type"

    # ---- 6. 启动 ----
    local backend_port=$((FRONTEND_PORT + 1))
    info "后端监听端口：$backend_port（前端 $FRONTEND_PORT 会把 /api 反代过去）"
    start_backend "$root" "$jar" "$env_file" "$backend_port"
    local backend_pid="$STARTED_BACKEND_PID"

    local backend_ready=0
    info '等待后端就绪…'
    wait_app_ready "http://127.0.0.1:$backend_port/api/v1/auth/health" 180 && backend_ready=1
    if [ "$backend_ready" -eq 1 ]; then
        ok '后端已就绪'
    else
        warn '后端启动较慢，继续启动前端（稍后可用）'
    fi

    start_frontend "$root" "$backend_port"
    local frontend_pid="$STARTED_FRONTEND_PID"

    # 【顺序陷阱，别调换】
    # 纯 HTTP 时才检查 vite preview 的端口；
    # 启用 HTTPS 时前端由 Nginx 托管，此时 8080 上根本没服务，
    # 如果仍去探测 http://127.0.0.1:8080 必然失败，会误报「页面不可访问」。
    # 正确做法：HTTPS 模式下把可用性检查推迟到 Nginx 配好之后（见下方）。
    local url="http://127.0.0.1:$FRONTEND_PORT"
    local ready=0
    if [ -z "$HTTPS_MODE" ] || [ "$HTTPS_MODE" = 'off' ]; then
        info '等待页面可访问…'
        wait_app_ready "$url" 120 && ready=1
    else
        info 'HTTPS 模式：跳过 vite preview 端口探测，稍后在 Nginx 就绪后统一验证'
        ready=1
    fi

    # ---- HTTPS 网关（可选，只在指定了 --https / --ssl-cert 时启用） ----
    # 直装模式默认用 vite preview（仅 HTTP）。启用 HTTPS 时叠加一层 Nginx：
    # vite preview 仍跑在内部端口，用户只访问 Nginx 暴露的 HTTPS 端口。
    #
    # 【端口在这里才最终确定】
    # 客户的生产机器上 443/8443 等端口可能已被宝塔、其它网站占用。
    # 如果用户没显式传 --https-port，就在这里交互式问一次，
    # 并实时检测端口占用情况——让用户一眼看到哪个能用。
    # 非交互模式（--yes）直接取默认 8443，保持自动化可用。
    if [ -n "$HTTPS_MODE" ] && [ "$HTTPS_MODE" != 'off' ]; then
        resolve_https_port
    fi
    # 所有 Nginx 操作都委托给 harness-https-helper.sh，它承诺不碰已有站点。
    if [ -n "$HTTPS_MODE" ] && [ "$HTTPS_MODE" != 'off' ]; then
        printf '\n'
        info '正在配置 HTTPS 网关…'

        # 0) 先确保 helper 可用：HTTPS 的证书生成与 Nginx 配置都依赖它。
        #    拿不到就中止，绝不「打条警告继续跑」——那样用户会以为装好了，
        #    实际却访问不了，是更糟的体验。
        require_helper

        # a) 证书：自签名就生成，用已有证书就校验配对
        if [ "$HTTPS_MODE" = 'cert' ]; then
            if [ -z "$SSL_CERT_FILE" ] || [ -z "$SSL_KEY_FILE" ]; then
                die '使用已有证书时必须同时提供 --ssl-cert 与 --ssl-key' ''
            fi
            [ -f "$SSL_CERT_FILE" ] || die "证书文件不存在：$SSL_CERT_FILE" ''
            [ -f "$SSL_KEY_FILE" ] || die "私钥文件不存在：$SSL_KEY_FILE" ''
            ok "使用已有证书：$SSL_CERT_FILE"
        else
            local cn="${SSL_CN:-}"
            if [ -z "$cn" ] && [ -n "$DOMAIN_LIST" ]; then
                cn="$(printf '%s' "$DOMAIN_LIST" | cut -d, -f1)"
                cn="${cn#*://}"; cn="${cn%%/*}"; cn="${cn%%:*}"
            fi
            local cert_out
            cert_out="$(bash "$HELPER_SH" cert ${cn:+--cn "$cn"} 2>/dev/null)"
            SSL_CERT_FILE="$(printf '%s' "$cert_out" | sed -n '1p')"
            SSL_KEY_FILE="$(printf '%s' "$cert_out" | sed -n '2p')"
            [ -f "$SSL_CERT_FILE" ] || die '自签名证书生成失败' "请检查 openssl 是否可用"
        fi

        # b) Nginx 是否已安装（这台机器上可能本来就有，那就直接复用）
        if ! command -v nginx >/dev/null 2>&1; then
            info '未检测到 Nginx，正在安装…'
            $PKG_UPDATE >>"$LOG_FILE" 2>&1
            $PKG_INSTALL nginx >>"$LOG_FILE" 2>&1 || die 'Nginx 安装失败' "详见日志：$LOG_FILE"
            ok 'Nginx 安装完成'
        else
            ok "复用已有的 Nginx（$(nginx -v 2>&1 | sed 's#.*/##')）"
        fi

        # c) 写入本站配置并平滑生效
        if bash "$HELPER_SH" gateway \
                --dist "$root/frontend/dist" \
                --backend-port "$backend_port" \
                --https-port "$HTTPS_PORT" \
                --cert "$SSL_CERT_FILE" \
                --key "$SSL_KEY_FILE" \
                --hosts "${ALLOWED_HOSTS:-}"; then
            local shown_ip
            shown_ip="$(bash "$HELPER_SH" ip 2>/dev/null)"
            [ -z "$shown_ip" ] && shown_ip='127.0.0.1'
            if [ "$HTTPS_PORT" = '443' ]; then
                url="https://${shown_ip}/"
            else
                url="https://${shown_ip}:${HTTPS_PORT}/"
            fi
            ok "HTTPS 已生效：$url"
            # 这里才真正能验证可用性：Nginx 已起来、静态文件与 /api 反代都通了。
            # 用 -k 是因为自签名证书，curl 默认会拒绝。
            local probe code=''
            probe="https://127.0.0.1:${HTTPS_PORT}/"
            code="$(curl -sk -o /dev/null -w '%{http_code}' --max-time 10 "$probe" 2>/dev/null)"
            if [ "$code" = '200' ]; then
                ok 'HTTPS 页面探测通过（200）'
                ready=1
            else
                warn "HTTPS 页面探测异常（返回 ${code:-无响应}），请检查 Nginx"
                ready=0
            fi
        else
            warn 'HTTPS 网关配置失败，站点仍可通过 HTTP 访问'
        fi
    fi

    local pid_file="$root/install/logs/pids.txt"
    printf 'backend_pid=%s\nfrontend_pid=%s\n' "$backend_pid" "$frontend_pid" > "$pid_file"

    # 写下运行时配置，供 install/harness.sh（启停脚本）读取。
    # 为什么要单独一个文件：启停脚本需要知道「是否启用了 HTTPS、监听哪个端口」，
    # 否则它没法判断该启动 vite preview 还是 Nginx。
    # 不把 pid 与它合并，是因为 pid 每次启停都会变、而这份配置是安装期决定的。
    local runtime_file="$root/install/logs/.runtime"
    local https_flag=0
    if [ -n "$HTTPS_MODE" ] && [ "$HTTPS_MODE" != 'off' ]; then https_flag=1; fi
    printf 'HTTPS_ENABLED=%s\nHTTPS_PORT=%s\nBACKEND_PORT=%s\nFRONTEND_PORT=%s\n' \
        "$https_flag" "$HTTPS_PORT" "$backend_port" "$FRONTEND_PORT" > "$runtime_file"
    info "运行时配置已记录：$runtime_file"
    # 管理脚本要有执行权限，否则用户 ./harness.sh 会 Permission denied（实测踩过）
    [ -f "$root/install/harness.sh" ] && chmod +x "$root/install/harness.sh" 2>/dev/null || true
    info "日常运维用：$root/install/harness.sh {start|stop|restart|status|logs}"

    show_deploy_result "$url" "$ready" 'native' ''
    printf '  %s进程号已记录：%s%s\n' "$C_GRAY" "$pid_file" "$C_RESET"
    printf '  %s停止服务：kill %s %s%s\n' "$C_GRAY" "$backend_pid" "$frontend_pid" "$C_RESET"

    # 把实际生效的跨域白名单打出来：
    # 用户遇到「页面能开、登录没反应」时，第一眼要核对的就是这张表。
    if [ -n "${CORS_ORIGINS:-}" ]; then
        printf '\n'
        printf '  %s已放行的跨域来源：%s\n' "$C_GRAY" "$C_RESET"
        printf '%s\n' "$CORS_ORIGINS" | tr ',' '\n' | while IFS= read -r o; do
            [ -n "$o" ] && printf '        %s\n' "$o"
        done
        printf '  %s换了访问地址（域名/端口）后需重跑脚本，并把新地址用 --domain 加进来。%s\n' \
            "$C_DYELLOW" "$C_RESET"
    fi

    if [ -n "$HTTPS_MODE" ] && [ "$HTTPS_MODE" != 'off' ]; then
        printf '\n'
        if [ "$HTTPS_MODE" = 'self' ]; then
            printf '  %s自签名证书：浏览器首次访问会提示「不安全」，点「高级 → 继续前往」即可。%s\n' \
                "$C_DYELLOW" "$C_RESET"
            printf '  %s正式环境建议改用自己签发的证书：--ssl-cert ... --ssl-key ...%s\n' \
                "$C_DYELLOW" "$C_RESET"
        fi
    fi

    printf '\n'
    printf '  %s提示：直装模式用的是 vite preview，适合试用与内网验证。%s\n' "$C_DYELLOW" "$C_RESET"
    printf '  %s      长期运行建议改用 Docker 部署（自带 Nginx 与进程守护）。%s\n' "$C_DYELLOW" "$C_RESET"
    printf '\n'
}
# ===========================================================================
# 主流程
# ===========================================================================
# 预检模式下的工具链报告：只判断、不安装。
# 用户跑 --check-only 的意图是「先看看环境行不行」，
# 这时候替他装 JDK 既越界又可能失败，直接把结论报出来即可。
report_toolchain_checkonly() {
    local major need_install=0
    major="$(java_major)"
    if [ "$major" -ge 17 ] 2>/dev/null; then
        ok "JDK 版本满足要求（Java $major）"
    else
        warn "JDK 未就绪（当前：${major:-未安装}，需要 17+）—— 实际部署时可自动安装"
        need_install=1
    fi
    if cmd_exists mvn; then
        ok "Maven 就绪：$(mvn -version 2>&1 | head -n 1)"
    else
        warn 'Maven 未就绪 —— 实际部署时可自动安装'
        need_install=1
    fi
    if cmd_exists node; then
        ok "Node.js $(node --version 2>&1)"
    else
        warn 'Node.js 未就绪 —— 实际部署时可自动安装'
        need_install=1
    fi
    if [ "$need_install" -eq 1 ]; then
        printf '\n'
        info '缺少的组件会在实际部署时自动安装（需要 root 权限）'
    fi
}

main() {
    ORIGINAL_ARGS="$*"
    parse_args "$@"

    banner 'DeepSeek Harness 自动安装向导'

    printf '\n  本脚本会依次完成：\n'
    printf '    1) 检测当前系统环境\n'
    printf '    2) 下载项目源码到指定目录\n'
    printf '    3) 按你选择的方式部署并启动\n'
    printf '    4) 输出访问地址\n'
    printf '\n'
    printf '  %s安装日志：%s%s\n' "$C_GRAY" "$LOG_FILE" "$C_RESET"

    # ---- 第 1 步：环境检测 ----
    step '检测系统环境'
    show_system_info

    # ---- 第 2 步：获取源码 ----
    step '获取项目源码'
    fetch_source "$INSTALL_DIR"
    [ -z "$PROJECT_ROOT" ] && die '项目源码路径为空' '请用 --install-dir 指定一个可写目录后重试。'

    # ---- 第 3 步：选择部署方式 ----
    step '选择部署方式'
    local deploy_mode="$MODE"
    if [ -z "$deploy_mode" ]; then
        read_choice '请选择部署方式' 1 \
            'Docker 部署（推荐：环境隔离、自带 Nginx、可一条命令停启）' \
            '本机直接安装（不使用 Docker：自行选择 MySQL / Redis，直接用 JDK + Node 运行）'
        if [ "$REPLY_CHOICE" -eq 1 ]; then deploy_mode='docker'; else deploy_mode='native'; fi
    fi
    if [ "$deploy_mode" = 'docker' ]; then
        ok '部署方式：Docker'
    else
        ok '部署方式：本机直装'
    fi

    # ---- 第 4~6 步：按方式分支 ----
    if [ "$deploy_mode" = 'docker' ]; then
        step '检查 Docker 环境'
        if [ "$CHECK_ONLY" -eq 1 ]; then
            detect_docker
            if [ "$DOCKER_CLI" -eq 1 ] && [ "$DOCKER_DAEMON" -eq 1 ] && [ "$DOCKER_COMPOSE" -eq 1 ]; then
                ok 'Docker 环境完好'
            else
                warn "Docker 状态：CLI=$DOCKER_CLI daemon=$DOCKER_DAEMON compose=$DOCKER_COMPOSE"
                info '实际部署时脚本会自动安装/启动缺失的部分'
            fi
            printf '\n'
            ok '环境检查结束（--check-only 模式，未做任何改动）'
            return 0
        fi
        step '部署并启动（Docker）'
        deploy_docker "$PROJECT_ROOT"
    else
        step '检查本机运行环境'
        info '检查构建工具链…'
        if [ "$CHECK_ONLY" -eq 1 ]; then
            report_toolchain_checkonly
        else
            assert_jdk17
            assert_maven
            assert_node
        fi

        step '部署并启动（本机直装）'
        deploy_native "$PROJECT_ROOT"
    fi

    # ---- 收尾 ----
    printf '\n'
    printf '%s%s%s\n' "$C_DCYAN" "$(printf '=%.0s' $(seq 1 74))" "$C_RESET"
    printf '  %s安装流程结束%s\n' "$C_CYAN" "$C_RESET"
    printf '%s%s%s\n' "$C_DCYAN" "$(printf '=%.0s' $(seq 1 74))" "$C_RESET"
    if [ -f "$LOG_FILE" ]; then
        printf '  %s完整日志：%s%s\n' "$C_GRAY" "$LOG_FILE" "$C_RESET"
    fi
    printf '\n'
}

# 入口：统一兜住未预期错误
trap 'die "执行被中断（用户按了 Ctrl+C 或进程被终止）" "已完成的步骤不会回滚，可重新运行本脚本继续。"' INT TERM
main "$@"