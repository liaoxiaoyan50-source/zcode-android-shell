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
JAVA_BIN=${JAVA_BIN:-/opt/jdk-17/bin}
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT

"$JAVA_BIN/javac" -encoding UTF-8 -d "$OUT" \
  "$SRC/src/com/zbox/shell/ZBoxUtil.java" "$HERE/RunTests.java"
"$JAVA_BIN/java" -cp "$OUT" RunTests
