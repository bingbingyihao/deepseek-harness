#!/bin/bash

# start_backend.sh - 启动 Spring Boot 后端服务

# 获取脚本所在目录
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CODE_DIR="$SCRIPT_DIR/.."

echo "=================================="
echo "✅ 启动后端服务"
echo "项目根目录: $SCRIPT_DIR"
echo "代码目录: $CODE_DIR"
echo "日志目录: $SCRIPT_DIR/backend_logs"
echo "=================================="

# 函数：检查目录是否存在
check_dir() {
    if [ ! -d "$1" ]; then
        echo "❌ 错误：目录不存在 -> $1"
        exit 1
    fi
}

# 确保日志目录存在
mkdir -p "$SCRIPT_DIR/backend_logs"

# 启动 Spring Boot 后端 (后台运行)
start_backend() {
    local dir="$CODE_DIR/backend"
    check_dir "$dir"
    echo "🚀 启动后端..."
    cd "$dir" || exit 1
    mvn spotless:apply > "$SCRIPT_DIR/backend_logs/spotless.log" 2>&1 &
    mvn spring-boot:run > "$SCRIPT_DIR/backend_logs/backend.log" 2>&1 &
    BACKEND_PID=$!
    echo "后端 PID: $BACKEND_PID"
    sleep 3
}

# ========== 开始启动后端 ==========
echo "📦 正在启动后端服务..."

start_backend

# 输出访问信息
echo ""
echo "✅ 后端服务已启动！🎉"
echo "🔌 后端 API: http://localhost/api → 转发到 :8080"
echo ""
echo "📌 日志文件保存在: $SCRIPT_DIR/backend_logs/"
echo ""
echo "💡 查看日志命令："
echo "   tail -f backend_logs/backend.log"
echo ""
echo "⛔ 停止服务：kill $BACKEND_PID 或 pkill -f java"
