#!/usr/bin/env bash
# ============================================================================
# GMSSH 一键安装脚本（Linux 服务器，非 Docker 场景）
#
# 对应 README「方式二：传统脚本部署」那条路：宿主机上直接装 GMSSH，
# 与 Docker 部署（docker compose --profile gmssh）二选一即可，不要同时装。
#
# 这个脚本做的事，就是把 GMSSH 官方离线包 deploy.sh 的流程自动化：
#   下载官方离线包 → 解包到 /app → 写 systemd 服务 → 起服务 → 打印访问地址
# 之所以不完全依赖官方 deploy.sh：它的 init 会用当前目录覆盖 /app/gs，
# 且端口检测在容器/精简系统上依赖 netstat/lsof 可能失败，这里做了兼容。
#
# 用法：
#   sudo bash bash/install_gmssh.sh              # 默认装 x86 版、端口 8081
#   sudo bash bash/install_gmssh.sh -p 9000      # 指定端口
#   sudo bash bash/install_gmssh.sh -a arm       # ARM 机器
#   sudo bash bash/install_gmssh.sh -u https://.../gm_x86.0.0.22.tar.gz   # 自定义包地址
#   sudo bash bash/install_gmssh.sh -d           # 只打印将要做什么，不执行
# ============================================================================
set -euo pipefail

GMSSH_VERSION="${GMSSH_VERSION:-0.0.22}"
GMSSH_PORT="${GMSSH_PORT:-8081}"
GMSSH_ARCH="x86"
GMSSH_PKG_URL=""
DRY_RUN=0
# 国内直连 raw.githubusercontent.com 经常超时，可用环境变量给个加速前缀
PKG_PROXY="${GMSSH_PKG_PROXY:-}"

INSTALL_DIR="/app"
PROJECT_DIR="$INSTALL_DIR/gs"
PROJECT_BIN="$PROJECT_DIR/bin"
CONFIG_DIR="$INSTALL_DIR/config"
CONFIG_FILE="$CONFIG_DIR/config.json"
SERVICE_NAME="GMServer"
SERVICE_FILE="/etc/systemd/system/${SERVICE_NAME}.service"
LOG_DIR="$PROJECT_DIR/logs"

green() { printf '\033[0;32m%s\033[0m\n' "$*"; }
red() { printf '\033[0;31m%s\033[0m\n' "$*" >&2; }
step() { printf '\033[0;36m[*]\033[0m %s\n' "$*"; }

usage() {
    sed -n '2,25p' "$0" | sed 's/^# \{0,1\}//'
    exit 0
}

while getopts ":p:a:u:dh" opt; do
    case "$opt" in
        p) GMSSH_PORT="$OPTARG" ;;
        a) GMSSH_ARCH="$OPTARG" ;;
        u) GMSSH_PKG_URL="$OPTARG" ;;
        d) DRY_RUN=1 ;;
        h) usage ;;
        *) red "未知参数：-$OPTARG（用 -h 看用法）"; exit 1 ;;
    esac
done

# ---------- 前置检查 ----------
if [ "$(id -u)" -ne 0 ]; then
    red "请用 root 运行：sudo bash $0"
    exit 1
fi

if ! command -v systemctl >/dev/null 2>&1; then
    red "当前系统没有 systemd，无法按本脚本托管服务。"
    red "容器环境请改用：docker compose --profile gmssh up -d --build"
    exit 1
fi

if ! command -v curl >/dev/null 2>&1 && ! command -v wget >/dev/null 2>&1; then
    red "需要 curl 或 wget 下载离线包，请先安装其一："
    red "  CentOS/RHEL: yum install -y curl"
    red "  Ubuntu/Debian: apt-get install -y curl"
    exit 1
fi

# 端口归属校验：只允许 1-65535 的纯数字
if ! printf '%s' "$GMSSH_PORT" | grep -qE '^[0-9]+$' || [ "$GMSSH_PORT" -lt 1 ] || [ "$GMSSH_PORT" -gt 65535 ]; then
    red "端口不合法：$GMSSH_PORT（应为 1-65535）"
    exit 1
fi

if [ -z "$GMSSH_PKG_URL" ]; then
    GMSSH_PKG_URL="https://raw.githubusercontent.com/GMSSH/GMSSH/main/private-release/${GMSSH_VERSION}/${GMSSH_ARCH}/gm_${GMSSH_ARCH}.${GMSSH_VERSION}.tar.gz"
fi
FULL_URL="${PKG_PROXY}${GMSSH_PKG_URL}"

# 端口占用检查：优先 ss（iproute2，现代发行版都有），退回 netstat / lsof。
# 装了别的服务占着这个端口时直接退出，避免「装完打不开」的排查成本。
port_in_use() {
    if command -v ss >/dev/null 2>&1; then
        ss -ltn 2>/dev/null | awk '{print $4}' | grep -qE "[:.]$1\$"
    elif command -v netstat >/dev/null 2>&1; then
        netstat -ltn 2>/dev/null | awk '{print $4}' | grep -qE "[:.]$1\$"
    elif command -v lsof >/dev/null 2>&1; then
        lsof -iTCP:"$1" -sTCP:LISTEN >/dev/null 2>&1
    else
        return 1
    fi
}

if port_in_use "$GMSSH_PORT"; then
    red "端口 $GMSSH_PORT 已被占用，换一个：sudo bash $0 -p 9000"
    exit 1
fi

step "安装计划："
echo "    版本    : $GMSSH_VERSION ($GMSSH_ARCH)"
echo "    下载地址: $FULL_URL"
echo "    安装目录: $PROJECT_DIR"
echo "    监听端口: $GMSSH_PORT"
echo "    服务名  : $SERVICE_NAME"

if [ "$DRY_RUN" -eq 1 ]; then
    green "（-d 演练模式，未做任何改动）"
    exit 0
fi

# ---------- 下载并解包 ----------
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

step "下载 GMSSH 离线包（约 40MB，超时请用 -u 换镜像地址）"
if command -v curl >/dev/null 2>&1; then
    curl -fL --connect-timeout 30 --max-time 600 -o "$TMP_DIR/gm.tar.gz" "$FULL_URL"
else
    wget -T 60 -O "$TMP_DIR/gm.tar.gz" "$FULL_URL"
fi

if ! tar -tzf "$TMP_DIR/gm.tar.gz" >/dev/null 2>&1; then
    red "下载的包不是有效 tar.gz，可能下到了错误页。检查地址：$FULL_URL"
    exit 1
fi

step "解包到 $PROJECT_DIR"
tar -xzf "$TMP_DIR/gm.tar.gz" -C "$TMP_DIR"
if [ ! -f "$TMP_DIR/bin/gs_main" ]; then
    red "离线包结构异常：缺少 bin/gs_main"
    exit 1
fi
# 两套前端都必须存在，缺一个就会「端口通但页面 404」：
#   www/     对应 /web/    （旧版）
#   new_www/ 对应 /newweb/ （新版，config.json 里 versionType=2 走这套）
# 根路径 / 会被无条件 301 跳到 /newweb，所以 new_www/ 缺失时首页直接 404。
for d in www new_www; do
    if [ ! -d "$TMP_DIR/$d" ]; then
        red "离线包不完整：缺少 $d/ 目录（会导致页面 404），请检查安装包或下载地址"
        exit 1
    fi
done

# 覆盖安装时保留已有配置（服务器列表、凭据都在 config/ 下），只换程序与静态资源。
# 先把要保留的东西挪到独立的临时目录，避免被下面的 rm -rf 误删。
BACKUP_DIR="$(mktemp -d)"
mkdir -p "$CONFIG_DIR" "$LOG_DIR"
if [ -f "$CONFIG_FILE" ]; then
    step "检测到已有配置，备份到 $CONFIG_DIR/config.json.bak.$(date +%s)"
    cp -f "$CONFIG_FILE" "$CONFIG_DIR/config.json.bak.$(date +%s)"
fi
# credential.json 里是已保存的服务器连接凭据，覆盖安装必须原样保留，
# 丢了等于把用户所有已配置的服务器清空。
if [ -f "$CONFIG_DIR/credential.json" ]; then
    step "保留已有凭据文件 credential.json"
    cp -f "$CONFIG_DIR/credential.json" "$BACKUP_DIR/credential.json"
fi

rm -rf "$PROJECT_DIR"
mkdir -p "$PROJECT_DIR"
cp -a "$TMP_DIR/." "$PROJECT_DIR/"

# 包里自带 config/，按官方布局挪到 /app/config（运行时不读包内那份）
mkdir -p "$INSTALL_DIR/config"
if [ -d "$PROJECT_DIR/config" ]; then
    cp -rf "$PROJECT_DIR/config/." "$CONFIG_DIR/"
    rm -rf "$PROJECT_DIR/config"
fi
if [ -f "$BACKUP_DIR/credential.json" ]; then
    cp -f "$BACKUP_DIR/credential.json" "$CONFIG_DIR/credential.json"
fi
rm -rf "$BACKUP_DIR"
chmod +x "$PROJECT_BIN/gs_main"

# ---------- 写配置与 systemd 服务 ----------
if [ ! -f "$CONFIG_FILE" ]; then
    red "缺少 $CONFIG_FILE，离线包结构异常"
    exit 1
fi

step "写入端口配置：$GMSSH_PORT"
if [ -f "$CONFIG_FILE" ]; then
    sed -i -E "s/(\"http_port\"[[:space:]]*:[[:space:]]*\")[^\"]*(\")/\1${GMSSH_PORT}\2/" "$CONFIG_FILE"
fi

step "生成 systemd 服务：$SERVICE_FILE"
cat > "$SERVICE_FILE" <<EOF
[Unit]
Description=GMSSH Service
After=network.target

[Service]
Type=simple
ExecStart=$PROJECT_BIN/gs_main http
WorkingDirectory=$PROJECT_BIN
Restart=always
RestartSec=5
LimitNOFILE=4096
StandardOutput=append:$LOG_DIR/output.log
StandardError=append:$LOG_DIR/error.log

[Install]
WantedBy=multi-user.target
EOF

systemctl daemon-reload
systemctl enable "$SERVICE_NAME" >/dev/null 2>&1 || true
systemctl restart "$SERVICE_NAME"

# ---------- 结果 ----------
step "等待服务就绪"
READY=0
for _ in $(seq 1 20); do
    if curl -fsS -o /dev/null --max-time 2 "http://127.0.0.1:${GMSSH_PORT}/" 2>/dev/null; then
        READY=1
        break
    fi
    sleep 1
done

if [ "$READY" -ne 1 ]; then
    red "服务启动后 20 秒内没能访问到端口 $GMSSH_PORT，查看日志："
    red "  systemctl status $SERVICE_NAME"
    red "  tail -n 100 $LOG_DIR/error.log"
    exit 1
fi

# 取一个可用于提示的 IP（失败不影响安装结果）
HOST_IP="$(hostname -I 2>/dev/null | awk '{print $1}')"
[ -z "$HOST_IP" ] && HOST_IP="<服务器IP>"

green ""
green "GMSSH 安装完成"
echo "  本机访问 : http://127.0.0.1:${GMSSH_PORT}"
echo "  局域网   : http://${HOST_IP}:${GMSSH_PORT}"
echo ""
echo "下一步："
echo "  1. 放行防火墙端口："
echo "       firewall-cmd --add-port=${GMSSH_PORT}/tcp --permanent && firewall-cmd --reload   # CentOS"
echo "       ufw allow ${GMSSH_PORT}/tcp                                                     # Ubuntu"
echo "  2. 让主应用的「打开 GMSSH」按钮显示出来："
echo "       在 .env（Docker 部署）或启动环境变量里设置"
echo "       HARNESS_GMSSH_URL=http://${HOST_IP}:${GMSSH_PORT}"
echo "  3. 常用命令："
echo "       systemctl status $SERVICE_NAME      # 状态"
echo "       systemctl restart $SERVICE_NAME     # 重启"
echo "       tail -f $LOG_DIR/output.log         # 日志"