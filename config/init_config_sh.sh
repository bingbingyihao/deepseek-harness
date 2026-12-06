#!/bin/bash

# ========================================
# 初始化配置脚本：统一设置 MySQL / Redis 口令，并写进部署脚本
#
# 为什么要有这一步：口令不该出现在仓库里。bash/ 与 config/ 下的脚本只保留
# 占位符 xxx，部署时由本脚本替换成本机真实口令，脚本本身可以放心提交。
#
# 约定：
#   - MySQL root 口令 → bash/install.sh 里的 'xxx'
#   - Redis 口令      → bash/redis_init.sh 里的 "xxx"
# 同一份配置要能同时覆盖「改口令」与「重跑」：所有替换都基于 .bak 原始副本，
# 因此重复执行不会把已经替换过的口令再替换一遍（否则第二次会替换不到、静默失效）。
# ========================================

# 设置密码（可以修改为你想要的密码）
# 口令里不要包含空格、单引号、双引号与反斜杠：它们会被直接拼进 sed 表达式与
# Redis 配置文件，属于「换了之后服务起不来且报错难懂」的常见来源。
MYSQL_ROOT_PASSWORD="xxx"
REDIS_PASSWORD="xxx"

# 脚本所在目录（config/），据此定位仓库内的其它脚本，不依赖调用者的当前目录
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

INSTALL_SCRIPT="$REPO_ROOT/bash/install.sh"
REDIS_INIT_SCRIPT="$REPO_ROOT/bash/redis_init.sh"

# 检查文件是否存在
if [[ ! -f "$INSTALL_SCRIPT" ]]; then
    echo "错误: $INSTALL_SCRIPT 不存在！"
    exit 1
fi

if [[ ! -f "$REDIS_INIT_SCRIPT" ]]; then
    echo "错误: $REDIS_INIT_SCRIPT 不存在！"
    exit 1
fi

# 备份原始文件（首次运行时）。
# 重复执行时以 .bak 为源重新生成，保证「改了口令再跑一次」也能生效。
[[ -f "${INSTALL_SCRIPT}.bak" ]] || cp "$INSTALL_SCRIPT" "${INSTALL_SCRIPT}.bak"
[[ -f "${REDIS_INIT_SCRIPT}.bak" ]] || cp "$REDIS_INIT_SCRIPT" "${REDIS_INIT_SCRIPT}.bak"

# 从原始副本恢复后再替换：避免在已被替换过的文件上二次替换（那样占位符已不存在，
# 结果就是「提示成功、实际口令还是旧的」）
cp "${INSTALL_SCRIPT}.bak" "$INSTALL_SCRIPT"
cp "${REDIS_INIT_SCRIPT}.bak" "$REDIS_INIT_SCRIPT"

# 替换 install.sh 中的 mysql 密码（只替换 'xxx'，避免影响其他内容）
sed -i "s/'xxx'/'$MYSQL_ROOT_PASSWORD'/g" "$INSTALL_SCRIPT"

# 替换 redis_init.sh 中的 redis 密码（该脚本里写作 "xxx"，不带单引号）
sed -i "s/\"xxx\"/\"$REDIS_PASSWORD\"/g" "$REDIS_INIT_SCRIPT"

echo "✅ 配置完成！"
echo "   MySQL root 密码已设置为: $MYSQL_ROOT_PASSWORD"
echo "   Redis 密码已设置为: $REDIS_PASSWORD"
echo "   原始文件已备份为 .bak"

# 提醒后端也要读到同一份口令：application.yml 走环境变量，
# 只改脚本不改环境变量，后端仍会用默认口令连不上
echo ""
echo "ℹ️  后端连接信息通过环境变量注入，部署时请同步设置："
echo "   export DB_PASSWORD='$MYSQL_ROOT_PASSWORD'"
echo "   export REDIS_PASSWORD='$REDIS_PASSWORD'"