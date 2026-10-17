#!/bin/bash

# 脚本说明：将 backend 目录下的配置文件复制到对应 SpringBoot 项目的 resources 目录中
# 注意：此脚本仅执行复制操作，不会进行任何替换或修改原 config 目录内容

# 定义目录变量（可根据实际路径调整）
BACKEND_CONFIG_DIR="./backend"

BACKEND_PROJECT_RESOURCES="./../backend/src/main/resources"

# 检查源目录是否存在
if [ ! -d "$BACKEND_CONFIG_DIR" ]; then
    echo "错误：配置目录不存在 -> $BACKEND_CONFIG_DIR"
    exit 1
fi

# 检查目标项目 resources 目录是否存在
if [ ! -d "$BACKEND_PROJECT_RESOURCES" ]; then
    echo "错误：backend_SpringBoot resources 目录不存在 -> $BACKEND_PROJECT_RESOURCES"
    exit 1
fi

# 执行复制操作
echo "正在复制 backend 配置文件到 backend_SpringBoot..."
cp -r "$BACKEND_CONFIG_DIR"/* "$BACKEND_PROJECT_RESOURCES"/
echo "完成：backend 配置已复制"

echo "所有配置文件复制完成。"
