#!/bin/bash

# start_front.sh - 构建前端 Vue 项目（不部署）

# 获取脚本所在目录
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CODE_DIR="$SCRIPT_DIR/.."

echo "=================================="
echo "✅ 构建前端项目（不自动部署）"
echo "项目根目录: $SCRIPT_DIR"
echo "代码目录: $CODE_DIR"
echo "⚠️  静态资源需通过 sync_nginx.sh 手动同步"
echo "=================================="

# 函数：检查目录是否存在
check_dir() {
    if [ ! -d "$1" ]; then
        echo "❌ 错误：目录不存在 -> $1"
        exit 1
    fi
}

# 函数：构建 Vue 项目（不部署）
build_frontend() {
    local src_dir="$1"
    local name="$2"

    check_dir "$src_dir"
    echo "🎨 构建 $name 前端项目..."
    cd "$src_dir" || exit 1

    npm install --silent
    # 管理端的 base（/admin/）已写在 admin/vite.config.js 里，
    # 不再需要从外部传 ADMIN_BASE；两端的构建方式因此完全一致。
    npm run build > "$SCRIPT_DIR/front_logs/build-$name.log" 2>&1

    # 检查构建输出
    if [ ! -d "dist" ]; then
        echo "❌ 构建失败：未生成 dist 目录，请检查日志 $SCRIPT_DIR/front_logs/build-$name.log"
        exit 1
    fi

    echo "✅ $name 前端构建成功！产物位于: $src_dir/dist"
}

# 确保日志目录存在
mkdir -p "$SCRIPT_DIR/front_logs"

# ========== 开始构建前端 ==========
echo "📦 开始构建前端项目..."

# 顺序很重要：先构建管理端。
# admin 的 npm run build 会把产物复制到 frontend/public/admin，
# 随后构建用户端时 Vite 把 public/ 一并打包进 frontend/dist，
# 于是最终产物里 frontend/dist/admin 就是管理端 ——
# 开发（5173）与部署（Nginx / 桌面版）都只需提供 user 这一个目录。
build_frontend "$CODE_DIR/admin" "admin"
build_frontend "$CODE_DIR/frontend" "frontend"

# 提示下一步操作
echo ""
echo "✅ 所有前端项目构建完成！🎉"
echo ""
echo "💡 下一步建议执行同步脚本："
echo "   ./sync_nginx.sh"
echo ""
echo "📋 构建产物路径（管理端已内嵌在 admin 子目录）："
echo "   用户端: $CODE_DIR/frontend/dist"
echo "   管理端: $CODE_DIR/frontend/dist/admin"
echo ""
echo "📄 构建日志："
echo "   tail -f front_logs/build-admin.log"
echo "   tail -f front_logs/build-frontend.log"
