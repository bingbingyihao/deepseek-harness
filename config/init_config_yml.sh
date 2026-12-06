#!/bin/bash

# ========================================
# init_config_yml.sh - 把 config/backend 下的配置复制到后端 resources
#
# 为什么需要这一步：config/backend 是「随部署脚本一起分发」的配置模板，
# 而 Spring Boot 只认 backend/src/main/resources 下的 application*.yml。
# 想把口令、端口等按机器改一份而不污染代码目录时，改这里有据可查。
#
# 注意：脚本内所有路径都基于「脚本自身所在目录」推导，不依赖调用者的当前目录。
# 早期版本混用了 "./backend" 与 "./../backend/src/main/resources"，
# 只有在 config 目录里执行才碰巧正确，在仓库根目录执行就会报「目录不存在」。
# ========================================

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

BACKEND_CONFIG_DIR="$SCRIPT_DIR/backend"
BACKEND_PROJECT_RESOURCES="$REPO_ROOT/backend/src/main/resources"

# 检查源目录是否存在
if [ ! -d "$BACKEND_CONFIG_DIR" ]; then
    echo "错误：配置目录不存在 -> $BACKEND_CONFIG_DIR"
    exit 1
fi

# 检查目标项目 resources 目录是否存在
if [ ! -d "$BACKEND_PROJECT_RESOURCES" ]; then
    echo "错误：backend resources 目录不存在 -> $BACKEND_PROJECT_RESOURCES"
    exit 1
fi

# 执行复制操作
echo "正在复制 backend 配置文件到 backend/src/main/resources ..."
cp -r "$BACKEND_CONFIG_DIR"/* "$BACKEND_PROJECT_RESOURCES"/
echo "完成：backend 配置已复制"

echo "所有配置文件复制完成。"