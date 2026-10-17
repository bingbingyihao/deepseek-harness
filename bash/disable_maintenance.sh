#!/bin/bash

# disable_maintenance.sh - 恢复服务：重新生成正常 Nginx 配置

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "🔄 正在恢复服务..."

# 重新执行 nginx_mod_https.sh 来恢复原始配置
if [ ! -f "$SCRIPT_DIR/nginx_mod_https.sh" ]; then
  echo "❌ 错误：未找到 nginx_mod_https.sh"
  exit 1
fi

bash "$SCRIPT_DIR/nginx_mod_https.sh"

echo "🎉 系统已恢复正常运行！"
