#!/bin/sh
# ============================================================================
# GMSSH 容器入口：照抄官方 deploy.sh 的「改端口 + 起服务」两步，去掉 systemd 依赖
#
# deploy.sh 在物理机上的做法是：写 /etc/systemd/system/GMServer.service，
# ExecStart=/app/gs/bin/gs_main http，WorkingDirectory=/app/gs/bin，
# 并且用 `sed -i 's/"http_port": *"[0-9]*"/"http_port": "<端口>"/'` 改配置后重启。
# 容器里没有 systemd，所以这里直接前台 exec（PID 1 = gs_main，docker stop 的
# SIGTERM 能直达业务进程，不会留下孤儿）。
# ============================================================================
set -eu

CONFIG_FILE=/app/config/config.json
HTTP_PORT="${GMSSH_HTTP_PORT:-80}"

if [ ! -f "$CONFIG_FILE" ]; then
    echo "[gmssh] 缺少配置文件 $CONFIG_FILE，镜像构建有问题" >&2
    exit 1
fi

# 端口写回配置：gs_main 只认 config.json 里的 http_port，没有命令行参数可用。
# 用 sed 而不是 jq，避免为一个字段多装一个包。
if command -v sed >/dev/null 2>&1; then
    sed -i -E "s/(\"http_port\"[[:space:]]*:[[:space:]]*\")[^\"]*(\")/\1${HTTP_PORT}\2/" "$CONFIG_FILE"
fi

# 授权码（可选）：官方字段名是 authCode，留空则保持配置文件原值不动
if [ -n "${GMSSH_AUTH_CODE:-}" ]; then
    sed -i -E "s/(\"authCode\"[[:space:]]*:[[:space:]]*\")[^\"]*(\")/\1${GMSSH_AUTH_CODE}\2/" "$CONFIG_FILE"
fi

echo "[gmssh] 启动 GMSSH，监听端口 ${HTTP_PORT}（容器内）"

# 工作目录必须是 bin/：gs_main 用相对路径找 ../www 与 ../config
cd /app/gs/bin
exec ./gs_main http