#!/bin/bash
# 离线验证 harness-https-helper.sh 的 lists 子命令输出
#
# 目的：不依赖服务器，先把「白名单计算」这段纯逻辑验证对。
# 这段逻辑决定后端能否放行浏览器的 Origin，一旦算错，
# 症状就是「页面能打开、点登录没反应」，非常难排查。
#
# 用法：bash tools/verify-lists.sh

set -uo pipefail

HELPER="${1:-install/harness-https-helper.sh}"

if [ ! -f "$HELPER" ]; then
    echo "[FAIL] 找不到 $HELPER"
    exit 1
fi

pass=0
fail=0

check() {
    local desc="$1" expected_origins="$2" expected_hosts="$3"
    shift 3
    local out origins hosts
    out="$(bash "$HELPER" lists "$@" 2>/dev/null)"
    origins="$(printf '%s' "$out" | cut -f1)"
    hosts="$(printf '%s' "$out" | cut -f2)"

    local bad=0
    # 逐个检查期望的 origin/host 是否都在结果里
    local IFS_OLD="$IFS"; IFS=','
    for want in $expected_origins; do
        [ -z "$want" ] && continue
        case ",$origins," in
            *",$want,"*) ;;
            *) echo "  缺少 origin: $want"; bad=1 ;;
        esac
    done
    for want in $expected_hosts; do
        [ -z "$want" ] && continue
        case ",$hosts," in
            *",$want,"*) ;;
            *) echo "  缺少 host: $want"; bad=1 ;;
        esac
    done
    IFS="$IFS_OLD"

    if [ "$bad" -eq 0 ]; then
        printf '  [OK]   %s\n' "$desc"
        pass=$((pass + 1))
    else
        printf '  [FAIL] %s\n' "$desc"
        printf '         origins=%s\n' "$origins"
        printf '         hosts=%s\n' "$hosts"
        fail=$((fail + 1))
    fi
}

echo "验证 lists 子命令（helper: $HELPER）"
echo

# 场景 1：HTTP + 裸 IP
check 'HTTP 8080 + 裸IP' \
      'http://10.0.0.5:8080,http://127.0.0.1:8080,http://localhost:8080' \
      '10.0.0.5,127.0.0.1,localhost' \
      --port 8080 --domains 10.0.0.5

# 场景 2：HTTPS 非标准端口 + 裸 IP
check 'HTTPS 8443 + 裸IP' \
      'https://10.0.0.5:8443,https://127.0.0.1:8443' \
      '10.0.0.5,127.0.0.1' \
      --https-port 8443 --domains 10.0.0.5

# 场景 3：HTTPS 443（标准端口，Origin 不带端口）
check 'HTTPS 443 + 域名' \
      'https://agent.example.com' \
      'agent.example.com' \
      --https-port 443 --domains agent.example.com

# 场景 4：用户直接给完整 Origin
check '完整 Origin 输入' \
      'https://1.2.3.4:9443' \
      '1.2.3.4' \
      --https-port 9443 --domains 'https://1.2.3.4:9443'

# 场景 5：多个域名
check '多个域名' \
      'https://a.example.com,https://b.example.com' \
      'a.example.com,b.example.com' \
      --https-port 443 --domains 'a.example.com,b.example.com'

# 场景 6：HTTPS 时同时保留 HTTP 排障入口
check 'HTTPS 保留 HTTP 排障入口' \
      'http://10.0.0.5:8080,http://127.0.0.1:8080' \
      '10.0.0.5,127.0.0.1' \
      --https-port 8443 --port 8080

echo
echo "--- 原始输出样例（HTTPS 8443 + 裸IP）---"
bash "$HELPER" lists --https-port 8443 --domains 10.0.0.5 2>/dev/null | cat -A | head -3

echo
if [ "$fail" -eq 0 ]; then
    echo "结果：全部通过（$pass 项）"
    exit 0
else
    echo "结果：失败 $fail 项 / 共 $((pass + fail)) 项"
    exit 1
fi