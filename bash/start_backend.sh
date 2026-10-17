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

# ========== JDK 17 环境（重要）==========
# palantir-java-format 使用「运行 Maven 的那个 JDK」自带的 javac 解析源码，且不传
# -source/--release；若 Maven 跑在 JDK 11 上，Java 14+ 的 switch 表达式会被判成
# "illegal start of expression"，validate 阶段的 spotless:check 会直接 BUILD FAILURE。
# Spring Boot 3.4 同样要求 Java 17+，故此处强制让 Maven 使用 JDK 17。
java_major_of() {
    "$1/bin/java" -version 2>&1 | awk -F'"' '/version/ {print $2; exit}' | awk -F'[._]' '{print ($1 == "1") ? $2 : $1}'
}

# 外部已配好 JDK 17+ 就沿用，否则回落到系统安装的 java-17-openjdk
if [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/java" ] && [ "$(java_major_of "$JAVA_HOME")" -ge 17 ] 2>/dev/null; then
    : # 沿用外部 JAVA_HOME
else
    JAVA_HOME=""
    for cand in /usr/lib/jvm/java-17-openjdk /usr/lib/jvm/java-17-openjdk*; do
        if [ -x "$cand/bin/java" ]; then
            JAVA_HOME="$cand"
            break
        fi
    done
fi

if [ -z "$JAVA_HOME" ]; then
    echo "❌ 错误：本项目需要 JDK 17+，但未找到可用的 JDK 17"
    echo "   安装：yum install -y java-17-openjdk-devel"
    echo "   查看：ls /usr/lib/jvm"
    exit 1
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"
echo "☕ 使用 JDK: $JAVA_HOME (Java $(java_major_of "$JAVA_HOME"))"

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
    cd "$dir" || exit 1

    # 先串行执行代码格式化：两个 Maven 进程并发会同时读写同一个 target/ 目录，
    # 容易互相干扰并报出难以定位的错误。
    echo "🎨 代码格式化 (spotless:apply)..."
    if ! mvn spotless:apply > "$SCRIPT_DIR/backend_logs/spotless.log" 2>&1; then
        echo "❌ spotless:apply 失败（源码可能无法解析），详见 $SCRIPT_DIR/backend_logs/spotless.log"
        tail -n 20 "$SCRIPT_DIR/backend_logs/spotless.log"
        exit 1
    fi

    echo "🚀 启动后端..."
    mvn spring-boot:run > "$SCRIPT_DIR/backend_logs/backend.log" 2>&1 &
    BACKEND_PID=$!
    echo "后端 PID: $BACKEND_PID"
    sleep 3

    # 进程若已退出（如 JDK 版本不符、端口占用），明确报错而不是谎报启动成功
    if ! kill -0 "$BACKEND_PID" 2>/dev/null; then
        echo "❌ 后端启动失败（进程已退出），详见 $SCRIPT_DIR/backend_logs/backend.log"
        tail -n 20 "$SCRIPT_DIR/backend_logs/backend.log"
        exit 1
    fi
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
