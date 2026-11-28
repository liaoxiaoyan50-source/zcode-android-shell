#!/bin/sh
# 一条命令启用仓库内的 Git 钩子。
#
# 为什么需要它：Git 不会自动读取 .githooks/，而 .git/hooks 不入库。
# 每个新 clone / 新机器执行一次即可；升级钩子后不需要重装
# （core.hooksPath 指向目录，钩子文件本身就在版本控制里）。
#
# 用法：sh .githooks/install.sh
set -e
cd "$(git rev-parse --show-toplevel)"

chmod +x .githooks/* 2>/dev/null || true
git config core.hooksPath .githooks

echo "✓ 已启用 Git 钩子（core.hooksPath = .githooks）"
echo
echo "  commit-msg  强制 Conventional Commits"
echo "  pre-commit  脚本语法 / 密钥拦截 / 冲突标记 / 单测"
echo
echo "  跳过单次检查：git commit --no-verify"
echo "  关闭钩子：    git config --unset core.hooksPath"
