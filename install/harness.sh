#!/usr/bin/env bash
# =============================================================================
# harness.sh —— DeepSeek Harness 服务管理脚本
#
# 解决的痛点：一键安装完成后，用户不知道该怎么停、怎么重启，
# 总不能再跑一遍安装脚本（那会重新下载、重新构建，几分钟起步）。
# 本脚本把日常运维动作收敛成几条命令。
#
# 用法：
#   ./harness.sh start      启动服务
#   ./harness.sh stop       停止服务
#   ./harness.sh restart    重启服务
#   ./harness.sh status     查看运行状态（含端口、PID、访问地址）
#   ./harness.sh logs       实时查看后端日志（Ctrl+C 退出）
#   ./harness.sh log-app    查看前端/Nginx 日志
#
# 设计要点：
#   1) 只依赖安装目录里已有的信息（pid 文件、.runtime 配置），不需要重新打包；
#   2) 兼容两种形态：启用 HTTPS（Nginx + 后端）与纯 HTTP（vite preview + 后端）；
#   3) stop 是幂等的，没在跑也返回成功，方便写进 crontab / systemd；
#   4) 每一步都打印「做了什么、结果如何」，不做静默操作。
# =============================================================================
set -uo pipefail

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOG_DIR="$APP_DIR/install/logs"
DATA_DIR="$APP_DIR/install/data"
RUNTIME_FILE="$APP_DIR/install/logs/.runtime"
PID_FILE="$LOG_DIR/pids.txt"

JAR="$APP_DIR/backend/target/deepseek-harness-server-0.1.0-SNAPSHOT.jar"
DIST_DIR="$APP_DIR/frontend/dist"

C_RESET=''; C_RED=''; C_GREEN=''; C_YELLOW=''; C_CYAN=''; C_GRAY=''
if [ -t 1 ]; then
    C_RESET=$'\033[0m'; C_RED=$'\033[31m'; C_GREEN=$'\033[32m'
    C_YELLOW=$'\033[33m'; C_CYAN=$'\033[36m'; C_GRAY=$'\033[90m'
fi
info() { printf '  %s[信息]%s %s\n' "$C_GRAY" "$C_RESET" "$1"; }
ok()   { printf '  %s[OK]%s   %s\n' "$C_GREEN" "$C_RESET" "$1"; }
warn() { printf '  %s[注意]%s %s\n' "$C_YELLOW" "$C_RESET" "$1"; }
err()  { printf '  %s[失败]%s %s\n' "$C_RED" "$C_RESET" "$1"; }

# ---------------------------------------------------------------------------
# 读取安装时写下的运行时配置（端口、是否启用 HTTPS 等）
# ---------------------------------------------------------------------------
HTTPS_ENABLED=0
HTTPS_PORT=8443
BACKEND_PORT=8081
FRONTEND_PORT=8080

load_runtime() {
    if [ -f "$RUNTIME_FILE" ]; then
        # 用 grep 逐项读取，避免 source 一个未知文件带来的副作用
        local v
        v="$(grep -E '^HTTPS_ENABLED=' "$RUNTIME_FILE" 2>/dev/null | cut -d= -f2)"
        [ -n "$v" ] && HTTPS_ENABLED="$v"
        v="$(grep -E '^HTTPS_PORT=' "$RUNTIME_FILE" 2>/dev/null | cut -d= -f2)"
        [ -n "$v" ] && HTTPS_PORT="$v"
        v="$(grep -E '^BACKEND_PORT=' "$RUNTIME_FILE" 2>/dev/null | cut -d= -f2)"
        [ -n "$v" ] && BACKEND_PORT="$v"
        v="$(grep -E '^FRONTEND_PORT=' "$RUNTIME_FILE" 2>/dev/null | cut -d= -f2)"
        [ -n "$v" ] && FRONTEND_PORT="$v"
    else
        # 没有运行时文件时做保守推断：
        #   有本站 nginx 配置 => 走 HTTPS；否则按 HTTP 处理
        if [ -f /etc/nginx/conf.d/deepseek-harness.conf ]; then
            HTTPS_ENABLED=1
        fi
    fi
}

pid_alive() {
    local pid="${1:-}"
    [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null
}

# 从 pids.txt 取某个键的 PID
pid_of() {
    local key="$1"
    [ -f "$PID_FILE" ] || { printf ''; return; }
    grep -E "^${key}=" "$PID_FILE" 2>/dev/null | head -n1 | cut -d= -f2
}

# 写回 PID 文件（保留另一项）
save_pid() {
    local backend="$1" frontend="$2"
    mkdir -p "$LOG_DIR"
    printf 'backend_pid=%s\nfrontend_pid=%s\n' "$backend" "$frontend" > "$PID_FILE"
}

# ---------------------------------------------------------------------------
# 启动后端
# ---------------------------------------------------------------------------
start_backend() {
    local cur
    cur="$(pid_of backend_pid)"
    if pid_alive "$cur"; then
        ok "后端已在运行（PID $cur）"
        return 0
    fi
    if [ ! -f "$JAR" ]; then
        err "找不到后端 jar：$JAR"
        info '请先执行一次安装脚本，或确认安装目录是否正确'
        return 1
    fi

    mkdir -p "$LOG_DIR" "$DATA_DIR"
    info "启动后端（端口 $BACKEND_PORT）…"

    # 后端需要的环境变量在安装时已写进 .env.native（旧版可能叫 .env）；
    # 两个名字都尝试载入，避免因文件名不一致导致重启后配置丢失。
    local had_allexport=0
    case "$-" in *a*) had_allexport=1 ;; esac
    set -a
    # shellcheck disable=SC1090
    [ -f "$APP_DIR/install/.env.native" ] && . "$APP_DIR/install/.env.native" 2>/dev/null || true
    # shellcheck disable=SC1090
    [ -f "$APP_DIR/install/.env" ] && . "$APP_DIR/install/.env" 2>/dev/null || true
    set +a
    [ "$had_allexport" -eq 1 ] && set -a

    # 【白名单兜底：老版本安装漏写了 .env】
    # 早期安装脚本没把 HARNESS_CORS_ALLOWED_ORIGINS 落盘，只在首次启动时以
    # 环境变量形式存在。于是重启用本脚本拉起后端时，白名单丢回默认值，
    # 浏览器访问 https://<IP>:<port> 一律 403「非法的 Origin 来源」。
    # 这里做一次兜底推导：按当前 HTTPS 端口与本机 IP 重新拼一份，
    # 让老安装也能正常重启（新版安装会写进 .env，走不到这个分支）。
    if [ -z "${HARNESS_CORS_ALLOWED_ORIGINS:-}" ]; then
        local _ip _scheme _port _origins='' _hosts=''
        _ip="$(hostname -I 2>/dev/null | awk '{print $1}')"
        [ -z "$_ip" ] && _ip='127.0.0.1'
        if [ "$HTTPS_ENABLED" -eq 1 ]; then
            _scheme='https'; _port="$HTTPS_PORT"
        else
            _scheme='http'; _port="$FRONTEND_PORT"
        fi
        local _h
        for _h in "$_ip" '127.0.0.1' 'localhost'; do
            _hosts="${_hosts:+$_hosts,}$_h"
            _origins="${_origins:+$_origins,}${_scheme}://${_h}:${_port}"
        done
        # 公网 IP 往往与内网 IP 不同，尝试探测一次；失败也不影响
        local _pub=''
        for _u in 'https://ifconfig.me/ip' 'https://ipinfo.io/ip'; do
            _pub="$(curl -fsS --connect-timeout 4 --max-time 6 "$_u" 2>/dev/null \
                    | tr -d '[:space:]' | grep -oE '^[0-9]{1,3}(\.[0-9]{1,3}){3}' | head -n1)"
            [ -n "$_pub" ] && break
        done
        if [ -n "$_pub" ]; then
            _hosts="$_pub,$_hosts"
            _origins="${_scheme}://${_pub}:${_port},${_origins}"
        fi
        export HARNESS_CORS_ALLOWED_ORIGINS="$_origins"
        export HARNESS_ALLOWED_HOSTS="$_hosts"
        warn '未在 .env 找到跨域白名单，已按当前地址临时推导（建议重跑安装脚本写入）'
    fi

    export HARNESS_DATA_DIR="$DATA_DIR"
    export DEEPSEEK_HARNESS_DATA_DIR="$DATA_DIR"
    export HARNESS_ADDRESS='127.0.0.1'
    export HARNESS_HTTP_PORT="$BACKEND_PORT"

    # 与安装脚本保持一致：选了 H2 必须用环境变量钉死数据源，
    # 否则外置 config/backend/application.yml 会把数据源改回 MySQL。
    if [ "${HARNESS_DB_TYPE:-}" = 'h2' ] || [ "${DB_TYPE:-}" = 'h2' ]; then
        export SPRING_DATASOURCE_URL="jdbc:h2:file:$DATA_DIR/db/harness;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;NON_KEYWORDS=DAY;DB_CLOSE_ON_EXIT=FALSE"
        export SPRING_DATASOURCE_DRIVER_CLASS_NAME='org.h2.Driver'
        export SPRING_DATASOURCE_USERNAME='sa'
        export SPRING_DATASOURCE_PASSWORD=''
        export SPRING_SQL_INIT_MODE='always'
        export SPRING_SQL_INIT_SCHEMA_LOCATIONS='classpath:schema-h2.sql'
        mkdir -p "$DATA_DIR/db"
    fi

    # 工作目录必须是干净目录：项目根下有 config/，会被 Spring 当成外置配置优先加载。
    # 【PID 取法】先 cd 再在当前 shell 后台起 java 并立刻捕获 $!；
    # 不要写成 ( cd … && java … & echo $! )——那样拿到的是子 shell 的 PID，
    # 与真实 java 相差 1~2，会导致 stop/status 全部判断错误（实测踩过）。
    local _prev="$PWD"
    cd "$DATA_DIR" || true
    nohup java -Xms256m -Xmx1024m -jar "$JAR" "--server.port=$BACKEND_PORT" \
        >>"$LOG_DIR/backend.log" 2>&1 &
    local pid=$!
    cd "$_prev" 2>/dev/null || true
    echo "$pid" > "$LOG_DIR/backend.pid"

    local pid
    pid="$(cat "$LOG_DIR/backend.pid" 2>/dev/null)"
    [ -z "$pid" ] && { err '后端启动失败（拿不到进程号）'; return 1; }

    # 等它就绪：后端启动约 8 秒，这里最多等 60 秒
    local waited=0
    while [ "$waited" -lt 60 ]; do
        if curl -fsS -o /dev/null --max-time 2 "http://127.0.0.1:$BACKEND_PORT/api/v1/auth/health" 2>/dev/null; then
            save_pid "$pid" "$(pid_of frontend_pid)"
            ok "后端已就绪（PID $pid）"
            return 0
        fi
        if ! pid_alive "$pid"; then
            err '后端启动后立即退出，日志末尾：'
            tail -n 15 "$LOG_DIR/backend.log" 2>/dev/null | sed 's/^/      /'
            return 1
        fi
        sleep 2
        waited=$((waited + 2))
    done

    warn "后端 60 秒内未就绪，仍记录 PID $pid（可稍后用 logs 查看）"
    save_pid "$pid" "$(pid_of frontend_pid)"
    return 0
}

# ---------------------------------------------------------------------------
# 启动前端
# ---------------------------------------------------------------------------
# 两种形态：
#   HTTPS：由 Nginx 直接托管 dist 静态文件 + 反代 /api，不需要 vite preview
#   纯HTTP：用 vite preview 托管 dist 并反代 /api
start_frontend() {
    if [ "$HTTPS_ENABLED" -eq 1 ]; then
        start_nginx
        return $?
    fi

    local cur
    cur="$(pid_of frontend_pid)"
    if pid_alive "$cur"; then
        ok "前端已在运行（PID $cur）"
        return 0
    fi
    if [ ! -d "$DIST_DIR" ]; then
        err "找不到前端产物：$DIST_DIR"
        return 1
    fi

    info "启动前端（vite preview，端口 $FRONTEND_PORT）…"
    local preview_config="$APP_DIR/frontend/vite.preview.config.mjs"
    if [ -f "$preview_config" ]; then
        ( cd "$APP_DIR/frontend" && nohup npx vite preview --config "$preview_config" \
              >>"$LOG_DIR/frontend.log" 2>&1 & echo $! > "$LOG_DIR/frontend.pid" )
        local pid
        pid="$(cat "$LOG_DIR/frontend.pid" 2>/dev/null)"
        save_pid "$(pid_of backend_pid)" "$pid"
        ok "前端已启动（PID ${pid:-未知}）"
        return 0
    fi
    err "缺少 vite.preview.config.mjs，无法启动前端"
    return 1
}

start_nginx() {
    if ! command -v nginx >/dev/null 2>&1; then
        err '未安装 Nginx，但当前是 HTTPS 模式'
        info '请安装 nginx，或用 --no-https 重新安装为纯 HTTP 模式'
        return 1
    fi
    if systemctl is-active --quiet nginx 2>/dev/null; then
        ok "Nginx 已在运行（HTTPS 端口 $HTTPS_PORT）"
        return 0
    fi
    info '启动 Nginx…'
    if systemctl start nginx 2>/dev/null; then
        ok "Nginx 已启动（HTTPS 端口 $HTTPS_PORT）"
        return 0
    fi
    err 'Nginx 启动失败'
    info '排查：journalctl -u nginx -n 30'
    return 1
}

# ---------------------------------------------------------------------------
# 停止
# ---------------------------------------------------------------------------
stop_one() {
    local name="$1" pid="$2"
    if ! pid_alive "$pid"; then
        return 1
    fi
    info "停止$name（PID $pid）…"
    kill "$pid" 2>/dev/null
    local waited=0
    while [ "$waited" -lt 20 ]; do
        pid_alive "$pid" || break
        sleep 1
        waited=$((waited + 1))
    done
    if pid_alive "$pid"; then
        warn "$name未在 20 秒内退出，强制结束"
        kill -9 "$pid" 2>/dev/null
        sleep 1
    fi
    ok "$name已停止"
    return 0
}

stop_all() {
    local stopped=0
    local bpid fpid
    bpid="$(pid_of backend_pid)"
    fpid="$(pid_of frontend_pid)"

    if stop_one '后端' "$bpid"; then stopped=1; fi
    if stop_one '前端' "$fpid"; then stopped=1; fi

    # HTTPS 模式下还要停 Nginx（它是本站的对外入口）
    if [ "$HTTPS_ENABLED" -eq 1 ]; then
        if systemctl is-active --quiet nginx 2>/dev/null; then
            info '停止 Nginx…'
            systemctl stop nginx 2>/dev/null
            ok 'Nginx 已停止'
            stopped=1
        fi
    fi

    save_pid '' ''
    if [ "$stopped" -eq 0 ]; then
        info '服务本来就没有在运行'
    fi
    return 0
}

# ---------------------------------------------------------------------------
# 状态
# ---------------------------------------------------------------------------
show_status() {
    local bpid fpid
    bpid="$(pid_of backend_pid)"
    fpid="$(pid_of frontend_pid)"

    printf '\n'
    printf '  %sDeepSeek Harness 运行状态%s\n' "$C_CYAN" "$C_RESET"
    printf '  %s\n' "$(printf -- '-%.0s' $(seq 1 50))"

    if pid_alive "$bpid"; then
        printf '    后端      : %s运行中%s（PID %s，端口 %s）\n' \
            "$C_GREEN" "$C_RESET" "$bpid" "$BACKEND_PORT"
    else
        printf '    后端      : %s未运行%s\n' "$C_RED" "$C_RESET"
    fi

    if [ "$HTTPS_ENABLED" -eq 1 ]; then
        if systemctl is-active --quiet nginx 2>/dev/null; then
            printf '    Nginx     : %s运行中%s（HTTPS 端口 %s）\n' "$C_GREEN" "$C_RESET" "$HTTPS_PORT"
        else
            printf '    Nginx     : %s未运行%s\n' "$C_RED" "$C_RESET"
        fi
    else
        if pid_alive "$fpid"; then
            printf '    前端      : %s运行中%s（PID %s，端口 %s）\n' \
                "$C_GREEN" "$C_RESET" "$fpid" "$FRONTEND_PORT"
        else
            printf '    前端      : %s未运行%s\n' "$C_RED" "$C_RESET"
        fi
    fi

    printf '    数据库    : %s\n' "${HARNESS_DB_TYPE:-h2}（${DATA_DIR}/db）"
    printf '    安装目录  : %s\n' "$APP_DIR"

    # 实际探测一次可用性，比只看进程更可信
    local url code=''
    if [ "$HTTPS_ENABLED" -eq 1 ]; then
        url="https://127.0.0.1:${HTTPS_PORT}/"
        code="$(curl -sk -o /dev/null -w '%{http_code}' --max-time 5 "$url" 2>/dev/null)"
    else
        url="http://127.0.0.1:${FRONTEND_PORT}/"
        code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "$url" 2>/dev/null)"
    fi
    printf '    页面探测  : %s（%s）\n' "${code:-无响应}" "$url"

    printf '\n'
    if [ "$code" = '200' ]; then
        printf '  %s访问地址：%s%s\n' "$C_GREEN" "$url" "$C_RESET"
        printf '  %s（自签名证书首次访问请点「高级 → 继续前往」）%s\n' "$C_GRAY" "$C_RESET"
    else
        printf '  %s服务未正常响应，可执行：%s ./harness.sh logs 查看原因%s\n' \
            "$C_YELLOW" "$C_RESET" "$C_RESET"
    fi
    printf '\n'
}

case "${1:-}" in
    start)
        load_runtime
        start_backend
        start_frontend
        show_status
        ;;
    stop)
        load_runtime
        stop_all
        ;;
    restart)
        load_runtime
        stop_all
        sleep 2
        start_backend
        start_frontend
        show_status
        ;;
    status)
        load_runtime
        show_status
        ;;
    logs)
        tail -f "$LOG_DIR/backend.log"
        ;;
    log-app)
        if [ "$HTTPS_ENABLED" -eq 1 ]; then
            tail -f /var/log/nginx/error.log 2>/dev/null || journalctl -u nginx -f
        else
            tail -f "$LOG_DIR/frontend.log"
        fi
        ;;
    *)
        cat <<'USAGE'
DeepSeek Harness 服务管理

用法：./harness.sh <命令>

命令：
  start      启动服务
  stop       停止服务（幂等，没在跑也不报错）
  restart    重启服务
  status     查看状态、端口与访问地址
  logs       实时查看后端日志（Ctrl+C 退出）
  log-app    查看前端 / Nginx 日志

示例：
  ./harness.sh status      # 先看当前状态
  ./harness.sh restart     # 改完配置后重启
  ./harness.sh stop        # 停服维护
USAGE
        exit 1
        ;;
esac