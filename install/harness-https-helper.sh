#!/usr/bin/env bash
# ============================================================================
# harness-https-helper.sh —— Harness 的 HTTPS / CORS 配置助手（独立脚本）
#
# 【为什么单独一个文件，而不是塞进 auto_install.sh】
#   auto_install.sh 已经 2500+ 行，用行替换的方式改动很容易写坏
#   （实测发生过一次：整体结构被破坏、函数定义丢失）。
#   把这块能力独立出来，主安装脚本只需要「调用一行」即可，
#   既降低改坏主脚本的风险，也方便单独调试、单独升级。
#
# 【设计铁律：绝不破坏机器上已有的服务】
#   客户的生产服务器上很可能已经跑着宝塔面板、网站、数据库等。
#   本脚本因此承诺：
#     1. 只新增 /etc/nginx/conf.d/deepseek-harness.conf 一个文件，
#        不修改、不重命名、不删除任何已有的 nginx 配置；
#     2. 不用 server_name _（那会兜底抢走所有未匹配域名的流量），
#        只用真实 IP / 域名做精确匹配；
#     3. 只 reload 不 restart（reload 平滑生效，不断开已有连接）；
#     4. 若端口被别的程序占用，直接停下并给出明确指引，不强抢；
#     5. nginx -t 校验失败时自动回滚本站配置，避免把整台机器的 nginx 弄挂；
#     6. 不写任何全局环境变量、不改 PATH、不装 nginx 之外的任何东西。
#
# 用法（由 auto_install.sh 调用，也可单独执行）：
#   bash harness-https-helper.sh cert  [--cn NAME] [--cert-dir DIR]
#   bash harness-https-helper.sh gateway --dist DIR --backend-port N \
#        --https-port N --cert FILE --key FILE --hosts "a,b,c"
#   bash harness-https-helper.sh preflight --https-port N --http-port N [--backend-port N]
#   bash harness-https-helper.sh cleanup
# ============================================================================
set -uo pipefail

C_RESET=''; C_RED=''; C_GREEN=''; C_YELLOW=''; C_CYAN=''; C_GRAY=''
if [ -t 1 ]; then
    C_RESET=$'\033[0m'; C_RED=$'\033[31m'; C_GREEN=$'\033[32m'
    C_YELLOW=$'\033[33m'; C_CYAN=$'\033[36m'; C_GRAY=$'\033[90m'
fi
info() { printf '  %s[信息]%s %s\n' "$C_GRAY" "$C_RESET" "$1" >&2; }
ok()   { printf '  %s[OK]%s   %s\n' "$C_GREEN" "$C_RESET" "$1" >&2; }
warn() { printf '  %s[注意]%s %s\n' "$C_YELLOW" "$C_RESET" "$1" >&2; }
err()  { printf '  %s[失败]%s %s\n' "$C_RED" "$C_RESET" "$1" >&2; }
die()  {
    err "$1"
    [ -n "${2:-}" ] && printf '%s\n' "$2" | while IFS= read -r l; do
        printf '        %s\n' "$l" >&2
    done
    exit 1
}

SITE_NAME='deepseek-harness'
CONF_DIR='/etc/nginx/conf.d'
DEFAULT_CERT_DIR='/etc/deepseek-harness/ssl'

# 探测本机第一个非回环 IPv4
detect_local_ip() {
    local ip=''
    if command -v ip >/dev/null 2>&1; then
        ip="$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i=="src") print $(i+1); exit}')"
    fi
    if [ -z "$ip" ] && command -v hostname >/dev/null 2>&1; then
        ip="$(hostname -I 2>/dev/null | awk '{print $1}')"
    fi
    printf '%s' "${ip:-127.0.0.1}"
}

# 端口占用探测，输出占用者描述（空 = 空闲）
port_owner() {
    local port="$1"
    command -v ss >/dev/null 2>&1 || { printf ''; return; }
    ss -lntp 2>/dev/null | awk -v p=":$port" '$4 ~ p"$" {print $6; exit}'
}

# ---------------------------------------------------------------------------
# 子命令：preflight —— 安装前的冲突预检（只读，绝不修改任何东西）
# ---------------------------------------------------------------------------
cmd_preflight() {
    local https_port='' http_port='' backend_port=''
    while [ $# -gt 0 ]; do
        case "$1" in
            --https-port)   https_port="$2"; shift 2 ;;
            --http-port)    http_port="$2"; shift 2 ;;
            --backend-port) backend_port="$2"; shift 2 ;;
            *) shift ;;
        esac
    done

    local conflict=0

    printf '\n'
    info '检查与已有服务的冲突…'

    # 1) 已有 Nginx 站点
    if command -v nginx >/dev/null 2>&1; then
        local others
        others="$(ls -1 "$CONF_DIR"/*.conf /etc/nginx/sites-enabled/* 2>/dev/null \
                  | grep -v "$SITE_NAME" | head -n 10)"
        if [ -n "$others" ]; then
            warn '本机已有 Nginx 站点（本站不会改动它们）：'
            printf '%s\n' "$others" | while IFS= read -r s; do
                printf '          %s\n' "$s" >&2
            done
            info '本站只新增一个 conf 文件、只做 reload，已有站点不受影响。'
        fi
    fi

    # 2) 端口占用
    local p owner
    for p in "$https_port" "$http_port" "$backend_port"; do
        [ -z "$p" ] && continue
        owner="$(port_owner "$p")"
        [ -z "$owner" ] && continue
        case "$owner" in
            *nginx*)
                info "端口 $p 由已有 Nginx 占用（本站将复用该 Nginx，不冲突）" ;;
            *java*)
                info "端口 $p 由 java 占用（可能是上次安装的 Harness）" ;;
            *)
                warn "端口 $p 已被其他程序占用：$owner"
                printf '          %s继续安装会导致本站无法在该端口启动，请换端口：\n' "$C_YELLOW" >&2
                printf '          --port 9080 --https-port 9443%s\n' "$C_RESET" >&2
                conflict=1 ;;
        esac
    done

    # 3) 已有中间件（属于「可复用」，不是冲突）
    if systemctl is-active --quiet mysqld 2>/dev/null || systemctl is-active --quiet mysql 2>/dev/null; then
        info '检测到已有 MySQL 在运行（安装时会提示复用，不会覆盖数据）'
    fi
    if systemctl is-active --quiet redis 2>/dev/null || systemctl is-active --quiet redis-server 2>/dev/null; then
        info '检测到已有 Redis 在运行（安装时会提示复用）'
    fi

    if [ "$conflict" -eq 1 ]; then
        warn '★ 上面标注「已被占用」的端口会导致本站启动失败，其余情况均安全。'
        return 1
    fi
    ok '未发现会阻断安装的冲突'
    return 0
}

# ---------------------------------------------------------------------------
# 子命令：cert —— 生成自签名证书（幂等）
# ---------------------------------------------------------------------------
cmd_cert() {
    local cn='' cert_dir="$DEFAULT_CERT_DIR"
    while [ $# -gt 0 ]; do
        case "$1" in
            --cn)       cn="$2"; shift 2 ;;
            --cert-dir) cert_dir="$2"; shift 2 ;;
            *) shift ;;
        esac
    done

    [ "$(id -u)" -eq 0 ] || die '生成证书需要 root 权限' '请用 sudo 重新执行'

    local cert="$cert_dir/harness.crt"
    local key="$cert_dir/harness.key"

    # 已存在且 30 天内不过期就复用：
    # 换证书会让浏览器已保存的「继续前往」例外失效，用户要再点一次。
    if [ -f "$cert" ] && [ -f "$key" ] && command -v openssl >/dev/null 2>&1; then
        if openssl x509 -checkend 2592000 -noout -in "$cert" >/dev/null 2>&1; then
            ok "复用已有自签名证书：$cert"
            printf '%s\n%s\n' "$cert" "$key"
            return 0
        fi
        warn '已有证书即将过期，将重新生成'
    fi

    command -v openssl >/dev/null 2>&1 || die '缺少 openssl' \
        '请先安装：apt install openssl / yum install openssl'

    mkdir -p "$cert_dir" || die "无法创建目录 $cert_dir"

    local local_ip
    local_ip="$(detect_local_ip)"
    [ -z "$cn" ] && cn="$local_ip"

    # SAN 必须包含 IP 与 localhost：现代浏览器完全不看 CN，只认 subjectAltName
    local san="DNS:localhost,IP:127.0.0.1,IP:${local_ip}"
    case "$cn" in
        *[0-9].[0-9]*) [ "$cn" != "$local_ip" ] && san="$san,IP:$cn" ;;
        localhost) ;;
        *) [ "$cn" != "$local_ip" ] && san="$san,DNS:$cn" ;;
    esac

    info "生成自签名证书（CN=$cn）…"
    if ! openssl req -x509 -nodes -newkey rsa:2048 -days 3650 \
            -keyout "$key" -out "$cert" \
            -subj "/C=CN/O=DeepSeek Harness/CN=$cn" \
            -addext "subjectAltName=$san" >/dev/null 2>&1; then
        # 老版本 openssl 没有 -addext，退回配置文件写法
        local cnf
        cnf="$(mktemp /tmp/harness-cert-XXXXXX.cnf)"
        cat > "$cnf" <<EOF
[req]
distinguished_name=dn
x509_extensions=v3
prompt=no
[dn]
CN=$cn
O=DeepSeek Harness
C=CN
[v3]
subjectAltName=$san
basicConstraints=CA:FALSE
keyUsage=digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
EOF
        openssl req -x509 -nodes -newkey rsa:2048 -days 3650 \
            -keyout "$key" -out "$cert" -config "$cnf" >/dev/null 2>&1 \
            || { rm -f "$cnf"; die '生成自签名证书失败'; }
        rm -f "$cnf"
    fi

    chmod 600 "$key" 2>/dev/null || true
    chmod 644 "$cert" 2>/dev/null || true
    ok "证书已生成：$cert（10 年有效，SAN=$san）"
    printf '%s\n%s\n' "$cert" "$key"
}

# ---------------------------------------------------------------------------
# 子命令：gateway —— 配置 Nginx 站点（只增不改）
# ---------------------------------------------------------------------------
cmd_gateway() {
    local dist='' backend_port='' https_port='8443' cert='' key='' hosts=''
    while [ $# -gt 0 ]; do
        case "$1" in
            --dist)         dist="$2"; shift 2 ;;
            --backend-port) backend_port="$2"; shift 2 ;;
            --https-port)   https_port="$2"; shift 2 ;;
            --cert)         cert="$2"; shift 2 ;;
            --key)          key="$2"; shift 2 ;;
            --hosts)        hosts="$2"; shift 2 ;;
            *) shift ;;
        esac
    done

    [ "$(id -u)" -eq 0 ] || die '配置 Nginx 需要 root 权限' '请用 sudo 重新执行'
    [ -n "$dist" ] || die '缺少 --dist（前端产物目录）'
    [ -n "$backend_port" ] || die '缺少 --backend-port'
    [ -f "$cert" ] || die "证书不存在：$cert"
    [ -f "$key" ] || die "私钥不存在：$key"
    command -v nginx >/dev/null 2>&1 || die '未安装 nginx' \
        '请先安装：apt install nginx / yum install nginx'

    # ---- 端口占用检查：被别人占了就停，绝不强抢 ----
    local owner
    owner="$(port_owner "$https_port")"
    if [ -n "$owner" ]; then
        case "$owner" in
            *nginx*) info "端口 $https_port 由已有 Nginx 占用，将复用（不重启进程）" ;;
            *) die "HTTPS 端口 $https_port 已被其他程序占用" \
"占用者：$owner
请任选一种：
  a) 换端口：--https-port 8443
  b) 停掉占用程序后重试
  c) 查看详情：ss -lntp | grep $https_port" ;;
        esac
    fi

    # ---- server_name 精确匹配，绝不用 _ ----
    # 用 _ 会变成「兜底 server」，把别人未匹配域名的流量全抢过来。
    local server_names
    server_names="$(printf '%s' "$hosts" | tr ',' ' ' | xargs 2>/dev/null)"
    [ -z "$server_names" ] && server_names="$(detect_local_ip) localhost 127.0.0.1"
    info "本站接管的 server_name：$server_names"

    mkdir -p "$CONF_DIR"
    local site="$CONF_DIR/$SITE_NAME.conf"

    # 首次生成时留一份原始备份，便于人工回溯
    if [ -f "$site" ] && [ ! -f "$site.orig" ]; then
        cp "$site" "$site.orig" 2>/dev/null || true
    fi

    info "写入站点配置：$site（HTTPS 端口 $https_port）…"
    cat > "$site" <<EOF
# 由 harness-https-helper.sh 生成，重跑会覆盖本文件。
# 只声明属于 Harness 自己的 server 块，不影响本机其它站点。
server {
    listen ${https_port} ssl;
    server_name ${server_names};

    ssl_certificate     ${cert};
    ssl_certificate_key ${key};
    ssl_protocols       TLSv1.2 TLSv1.3;
    ssl_session_cache   shared:HarnessSSL:10m;
    ssl_session_timeout 10m;

    root  ${dist};
    index index.html;

    # 识图/附件上传带 base64 图片，默认 1m 不够
    client_max_body_size 64m;

    location / {
        try_files \$uri \$uri/ /index.html;
    }

    # ---- 管理后台（/admin/ 子路径）----
    # 管理后台是独立构建的前端（base: '/admin/'），产物在 dist/admin/。
    # 必须单独声明，原因有两个：
    #   1) /admin（不带斜杠）不会自动映射到 /admin/index.html，
    #      落到上面的 location / 会被 SPA 回退成用户端 index.html，
    #      表现为「打开管理后台却看到用户端界面」；
    #   2) 管理后台自身是前端路由，刷新子路径要回退到 /admin/index.html，
    #      而不是主站的 /index.html。
    location = /admin {
        return 301 /admin/;
    }

    location /admin/ {
        try_files \$uri \$uri/ /admin/index.html;
    }

    # 管理后台的静态资源也带 hash，可长缓存
    location /admin/assets/ {
        expires 1y;
        add_header Cache-Control "public, immutable";
    }

    location /assets/ {
        expires 1y;
        add_header Cache-Control "public, immutable";
    }

    location /api/ {
        proxy_pass http://127.0.0.1:${backend_port};
        proxy_http_version 1.1;
        proxy_set_header Host              \$host;
        proxy_set_header X-Real-IP         \$remote_addr;
        proxy_set_header X-Forwarded-For   \$proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto \$scheme;
        proxy_set_header Connection        "";

        # SSE 必须关缓冲，否则前端会「一直转圈、最后一次性刷出」
        proxy_buffering    off;
        proxy_cache        off;
        proxy_read_timeout 3600s;
        proxy_send_timeout 3600s;
        chunked_transfer_encoding on;
    }
}
EOF

    # ---- 语法校验：失败则回滚本站配置 ----
    if ! nginx -t >/tmp/harness-nginx-t.log 2>&1; then
        warn 'Nginx 配置校验失败：'
        tail -8 /tmp/harness-nginx-t.log | sed 's/^/        /' >&2
        mv "$site" "$site.broken" 2>/dev/null || true
        die '已回滚本站配置，你的其它站点未受影响' \
"问题文件已保留为：$site.broken
修正后执行：mv $site.broken $site && nginx -t && nginx -s reload"
    fi
    ok '配置语法校验通过'

    # ---- 平滑生效：只 reload，不 restart ----
    systemctl enable nginx >/dev/null 2>&1 || true
    if systemctl is-active --quiet nginx 2>/dev/null; then
        systemctl reload nginx >/dev/null 2>&1 \
            || die 'nginx reload 失败' '请查看 journalctl -u nginx -n 30'
        ok 'Nginx 已平滑重载（已有站点的连接未中断）'
    else
        systemctl start nginx >/dev/null 2>&1 \
            || die 'nginx 启动失败' '请查看 journalctl -u nginx -n 30'
        ok 'Nginx 已启动'
    fi
}

# ---------------------------------------------------------------------------
# 子命令：cleanup —— 卸载本站的 nginx 配置（不影响其它站点）
# ---------------------------------------------------------------------------
cmd_cleanup() {
    [ "$(id -u)" -eq 0 ] || die '需要 root 权限'
    local site="$CONF_DIR/$SITE_NAME.conf"
    if [ -f "$site" ]; then
        rm -f "$site"
        if command -v nginx >/dev/null 2>&1; then
            nginx -t >/dev/null 2>&1 && systemctl reload nginx >/dev/null 2>&1 || true
        fi
        ok '已移除本站的 Nginx 配置（其它站点未受影响）'
    else
        info '未找到本站的 Nginx 配置，无需清理'
    fi
}

# ---------------------------------------------------------------------------
# 入口
# ---------------------------------------------------------------------------
case "${1:-}" in
    preflight) shift; cmd_preflight "$@" ;;
    cert)      shift; cmd_cert "$@" ;;
    gateway)   shift; cmd_gateway "$@" ;;
    cleanup)   shift; cmd_cleanup "$@" ;;
    # 输出本机 IPv4，供主安装脚本拼 CORS 白名单用
    ip)        detect_local_ip; printf '\n' ;;
    # 计算白名单：输出 "origins<TAB>hosts"，供主脚本读取
    lists)
        shift
        _scheme='http'; _port='8080'; _http_port=''
        while [ $# -gt 0 ]; do
            case "$1" in
                --https)      _scheme='https'; shift ;;
                # --port 是前端 HTTP 端口：既用于生成 http:// 排障入口，
                # 也在未启用 HTTPS 时作为对外端口。
                # 注意：不要用「是否已设置过 _port」来判断 scheme——
                # 脚本开了 set -u，引用未定义变量会直接报 unbound variable 退出，
                # 之前的 _scheme_set 就是这么炸的。
                --port)       _http_port="$2"; [ "$_scheme" = 'http' ] && _port="$2"; shift 2 ;;
                --https-port) _port="$2"; _scheme='https'; shift 2 ;;
                --domains)    _domains="$2"; shift 2 ;;
                *) shift ;;
            esac
        done
        # 启用 HTTPS 但没单独给 HTTP 端口时，用已有的 _port 兜底不合适（那是 https 端口），
        # 退回到默认 8080——反正它只是排障入口，不参与正常访问。
        [ -z "$_http_port" ] && _http_port='8080'
        _domains="${_domains:-}"
        _ip="$(detect_local_ip)"
        _o=''; _h=''
        if [ -n "$_domains" ]; then
            _oldifs="$IFS"; IFS=','
            for _e in $_domains; do
                [ -z "$_e" ] && continue
                case "$_e" in
                    http://*|https://*)
                        _o="${_o:+$_o,}$_e"
                        _t="${_e#*://}"; _t="${_t%%/*}"; _t="${_t%%:*}"
                        _h="${_h:+$_h,}$_t" ;;
                    *)
                        _h="${_h:+$_h,}$_e"
                        if [ "$_port" = '443' ] || [ "$_port" = '80' ]; then
                            _o="${_o:+$_o,}${_scheme}://${_e}"
                        else
                            _o="${_o:+$_o,}${_scheme}://${_e}:${_port}"
                        fi ;;
                esac
            done
            IFS="$_oldifs"
        fi
        for _t in "$_ip" '127.0.0.1' 'localhost'; do
            _h="${_h:+$_h,}$_t"
            if [ "$_port" = '443' ] || [ "$_port" = '80' ]; then
                _o="${_o:+$_o,}${_scheme}://${_t}"
            else
                _o="${_o:+$_o,}${_scheme}://${_t}:${_port}"
            fi
        done
        # 【HTTP 排障入口要用 HTTP 端口，不能用 HTTPS 端口】
        # 早期写法直接复用 _port，导致启用 443 时生成 http://ip:443 这种
        # 无意义条目（http 和 443 不搭），既混淆用户、也白占白名单位置。
        # 正确做法：_http_port 由 --port 单独给出（主脚本会同时传 --port 与 --https-port）。
        if [ "$_scheme" = 'https' ] && [ -n "$_http_port" ] && [ "$_http_port" != '80' ]; then
            for _t in "$_ip" '127.0.0.1'; do
                _o="${_o:+$_o,}http://${_t}:${_http_port}"
            done
        fi
        _o="$(printf '%s' "$_o" | tr ',' '\n' | awk 'NF && !seen[$0]++' | paste -sd, -)"
        _h="$(printf '%s' "$_h" | tr ',' '\n' | awk 'NF && !seen[$0]++' | paste -sd, -)"
        printf '%s\t%s\n' "$_o" "$_h"
        ;;
    *)
        cat <<'USAGE'
harness-https-helper.sh —— Harness 的 HTTPS / CORS 配置助手

子命令：
  preflight  安装前检查端口与已有服务的冲突（只读，不修改任何东西）
  cert       生成自签名证书（幂等，已有且未过期则复用）
  gateway    配置 Nginx 站点（只新增一个 conf，不碰已有站点）
  cleanup    移除本站的 Nginx 配置

示例：
  bash harness-https-helper.sh preflight --https-port 8443 --http-port 8080
  bash harness-https-helper.sh cert --cn 192.168.1.10
  bash harness-https-helper.sh gateway --dist /opt/harness/frontend/dist \
       --backend-port 8081 --https-port 8443 \
       --cert /etc/deepseek-harness/ssl/harness.crt \
       --key  /etc/deepseek-harness/ssl/harness.key \
       --hosts "192.168.1.10,localhost,127.0.0.1"
USAGE
        exit 1 ;;
esac