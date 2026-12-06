#!/bin/bash

# ========================================
# redis_init.sh - 初始化 Redis（设置访问密码并重启生效）
#
# 为什么本项目需要 Redis：
#   1. 限流令牌桶（rate/RedisRateLimiter）：跨实例共享且重启不清零，
#      放在进程内 Map 里「重启即清零」，撞库防护等于可被主动重置；
#   2. 登录会话（session/RedisSessionStore）：令牌必须能在 Redis 里查到，
#      登出与「强制下线」才真正生效，服务重启也不会掉登录。
# 两者都不是可选项：连不上 Redis 时登录类接口会 fail-closed 直接 503。
#
# 密码占位符 xxx 由 config/init_config_sh.sh 统一替换成本机口令，
# 与 install.sh 里的 MySQL 口令同一套约定（不要在仓库里提交真实口令）。
#
# 执行方式：dos2unix redis_init.sh && sudo ./redis_init.sh
# ========================================

# 设置密码（由 config/init_config_sh.sh 替换；也可手动修改）
REDIS_PASSWORD="xxx"

# ============== 1. 定位配置文件 ==============
# CentOS 7 / RHEL 的 redis 包放在 /etc/redis.conf；
# Debian / Ubuntu 与较新的 RPM 包放在 /etc/redis/redis.conf。
# 不写死单一路径：写死会让另一类发行版上这个脚本直接失败。
CONF=""
for cand in /etc/redis.conf /etc/redis/redis.conf; do
    if [[ -f "$cand" ]]; then
        CONF="$cand"
        break
    fi
done

if [[ -z "$CONF" ]]; then
    echo "❌ 错误：未找到 redis 配置文件"
    echo "   已尝试：/etc/redis.conf、/etc/redis/redis.conf"
    echo "   请先执行 install.sh 安装 redis，再重跑本脚本"
    exit 1
fi

echo "🔧 使用配置文件: $CONF"

# ============== 2. 写入 requirepass ==============
# 三种情况都要覆盖到，否则会出现「脚本跑完看着成功、实际没设密码」：
#   a) 已有生效的 requirepass 行  → 直接改值
#   b) 只有被注释的示例行          → 整行替换成生效配置（不能只追加，否则文件里两行 requirepass）
#   c) 完全没有该行                → 追加到文件末尾
if [[ "$REDIS_PASSWORD" == "xxx" ]]; then
    echo "⚠️  警告：REDIS_PASSWORD 仍是占位符 xxx"
    echo "   请先执行 config/init_config_sh.sh 替换口令，或直接修改本文件后再运行"
fi

if grep -qE '^[[:space:]]*requirepass[[:space:]]' "$CONF"; then
    sed -i -E "s|^[[:space:]]*requirepass[[:space:]]+.*|requirepass ${REDIS_PASSWORD}|" "$CONF"
    echo "✅ 已更新已有的 requirepass"
elif grep -qE '^[[:space:]]*#[[:space:]]*requirepass[[:space:]]' "$CONF"; then
    sed -i -E "s|^[[:space:]]*#[[:space:]]*requirepass[[:space:]]+.*|requirepass ${REDIS_PASSWORD}|" "$CONF"
    echo "✅ 已把注释掉的 requirepass 示例改为生效配置"
else
    printf '\n# 本项目（限流 + 登录会话）访问口令\nrequirepass %s\n' "$REDIS_PASSWORD" >> "$CONF"
    echo "✅ 已追加 requirepass"
fi

# ============== 3. 只允许本机访问 ==============
# 后端与 Redis 同机部署，默认走 127.0.0.1。
# 这里只做「收紧」，绝不把 bind 改宽：Redis 直接暴露公网是最常见的被挖矿入口。
if ! grep -qE '^[[:space:]]*bind[[:space:]]+127\.0\.0\.1' "$CONF"; then
    echo "ℹ️  提示：$CONF 的 bind 没有限定为 127.0.0.1，请确认 Redis 未直接暴露到公网"
fi

# ============== 4. 重启并验证 ==============
echo "🔄 重启 redis 使配置生效..."
systemctl restart redis 2>/dev/null || systemctl restart redis-server 2>/dev/null || systemctl restart redis.service

# 等待端口就绪：redis 启动比 nginx 快，但 systemctl 返回时不一定已监听
for _ in $(seq 1 10); do
    if redis-cli -a "$REDIS_PASSWORD" --no-auth-warning ping 2>/dev/null | grep -q PONG; then
        echo "✅ Redis 已启动，且用新口令验证通过"
        echo "   redis-cli -a <你的口令> ping  →  PONG"
        exit 0
    fi
    sleep 1
done

echo "❌ 验证失败：用新口令 ping 不通"
echo "   排查：systemctl status redis；journalctl -u redis -n 50"
echo "   常见原因：口令含特殊字符导致配置文件解析异常（请避免使用空格与引号）"
exit 1