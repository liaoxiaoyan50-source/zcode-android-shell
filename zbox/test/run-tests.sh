#!/bin/sh
# ZBox 纯逻辑单元测试
#
# 不依赖 JUnit jar（构建环境里没有），用自带的极简断言器直接跑
# ZBoxUtil 的纯函数。这些函数刻意做成不依赖 Android 框架，
# 才能在这里快速验证；曾经因为继承 Activity 而无法单测，
# 「日志取开头而非末尾」这类 bug 只能装机才被发现。
#
# 用法：zbox/test/run-tests.sh
# 退出码 0 = 全通过，1 = 有失败（可直接接入 CI）
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
SRC=$(cd "$HERE/.." && pwd)
# JDK 发现：优先 JAVA_BIN 环境变量，否则取 PATH 上的 javac 所在目录。
# 不再硬编码旧构建机路径（/opt/jdk-17 在本机不存在，曾导致 set -e 下整条构建中止）。
if [ -z "$JAVA_BIN" ]; then
  JAVAC=$(command -v javac 2>/dev/null) || { echo "javac 不在 PATH，设 JAVA_BIN 后重试"; exit 1; }
  JAVA_BIN=$(dirname "$(readlink -f "$JAVAC")")
fi
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT

"$JAVA_BIN/javac" -encoding UTF-8 -d "$OUT" \
  "$SRC/src/com/zbox/shell/ZBoxUtil.java" "$HERE/RunTests.java"
"$JAVA_BIN/java" -cp "$OUT" RunTests
