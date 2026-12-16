#!/bin/bash
# version_ge / maven_version 修复的回归测试
#
# 背景：maven-compiler-plugin:3.13.0 要求 Maven >= 3.6.3，
# 而发行版仓库常见 3.6.2。原实现有两个缺陷：
#   1. maven_version 的正则只取 X.Y，把 3.6.2 截成 3.6，丢失补丁号；
#   2. version_ge 只比较两段，无法区分 3.6.2 与 3.6.3。
# 两者叠加 → 3.6.2 被判为"合格" → 跳过升级 → 构建阶段才失败（错在很远的地方）。

version_ge() {
    local a="${1:-0.0.0}" b="${2:-0.0.0}"
    local a1 a2 a3 b1 b2 b3
    IFS=. read -r a1 a2 a3 <<EOF
$a
EOF
    IFS=. read -r b1 b2 b3 <<EOF
$b
EOF
    case "$a1" in ''|*[!0-9]*) a1=0 ;; esac
    case "$a2" in ''|*[!0-9]*) a2=0 ;; esac
    case "$a3" in ''|*[!0-9]*) a3=0 ;; esac
    case "$b1" in ''|*[!0-9]*) b1=0 ;; esac
    case "$b2" in ''|*[!0-9]*) b2=0 ;; esac
    case "$b3" in ''|*[!0-9]*) b3=0 ;; esac
    [ "$a1" -gt "$b1" ] && return 0
    [ "$a1" -lt "$b1" ] && return 1
    [ "$a2" -gt "$b2" ] && return 0
    [ "$a2" -lt "$b2" ] && return 1
    [ "$a3" -ge "$b3" ]
}

MAVEN_MIN='3.6.3'
pass=0
fail=0

check() {
    local actual="$1" expect="$2" desc="$3"
    if version_ge "$actual" "$MAVEN_MIN"; then
        got='pass'
    else
        got='fail'
    fi
    if [ "$got" = "$expect" ]; then
        printf '  ✓ %-28s %-6s → %s\n' "$desc" "$actual" "$got"
        pass=$((pass + 1))
    else
        printf '  ✗ %-28s %-6s → %s（期望 %s）\n' "$desc" "$actual" "$got" "$expect"
        fail=$((fail + 1))
    fi
}

echo "版本比较回归测试（阈值 $MAVEN_MIN）"
check '3.6.2' 'fail' '发行版常见版本应判不合格'
check '3.6.3' 'pass' '刚好达标应通过'
check '3.6.4' 'pass' '补丁号更高应通过'
check '3.8.8' 'pass' '次版本更高应通过'
check '3.9.3' 'pass' '项目自带版本应通过'
check '4.0.0' 'pass' '主版本更高应通过'
check '3.6'   'fail' '两段写法按 3.6.0 应不合格'
check '3.5.9' 'fail' '次版本更低应不合格'
check '2.9.9' 'fail' '主版本更低应不合格'
check ''      'fail' '空串应兜底为不合格'
check 'abc'   'fail' '非数字应兜底为不合格'

echo
if [ "$fail" -eq 0 ]; then
    echo "全部通过（$pass 项）"
    exit 0
else
    echo "失败 $fail 项 / 共 $((pass + fail)) 项"
    exit 1
fi