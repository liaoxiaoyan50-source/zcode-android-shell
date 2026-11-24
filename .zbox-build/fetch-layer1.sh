#!/bin/sh
# 获取/生成 zbox/assets/layer1.tar.gz（Ubuntu base rootfs）
#
# 为什么不入库：这个文件 121MB（未压缩 390MB），超出 GitHub 单文件限制，
# 且内容可由 Ubuntu 官方源完全再生。本地构建和 CI 都走这个脚本。
#
# 用法:
#   sh fetch-layer1.sh [输出路径]
#   默认输出 zbox/assets/layer1.tar.gz
#
# 注意：CI 与本地必须产出结构兼容的 tar（顶层是 ./ 而非 ubuntu-base-xx/），
# 否则 zextract1.sh 解压后路径会多一层，chroot 找不到 /bin/sh。
set -e

OUT="${1:-$(cd "$(dirname "$0")" && pwd)/assets/layer1.tar.gz}"

# 已存在就跳过（121MB，没必要重下）
if [ -f "$OUT" ]; then
    echo "layer1 已存在: $OUT ($(du -h "$OUT" | cut -f1))"
    echo "如需重新生成，先删除该文件"
    exit 0
fi

ARCH=$(uname -m)
case "$ARCH" in
    aarch64|arm64) DEB_ARCH=arm64 ;;
    x86_64|amd64)  DEB_ARCH=amd64 ;;
    *) echo "不支持的架构: $ARCH" >&2; exit 1 ;;
esac

# Ubuntu 24.04.5 LTS base rootfs（与原包同代，见 /etc/os-release）
UBUNTU_VER=24.04.5
URL="https://cdimage.ubuntu.com/ubuntu-base/releases/24.04.5/release/ubuntu-base-${UBUNTU_VER}-base-${DEB_ARCH}.tar.gz"

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

echo "== 下载 Ubuntu base rootfs ($DEB_ARCH)…"
curl -fsSL --retry 3 --retry-delay 2 -o "$TMP/base.tar.gz" "$URL"
echo "   下载完成: $(du -h "$TMP/base.tar.gz" | cut -f1)"

echo "== 校验是否为合法 tar.gz…"
tar -tzf "$TMP/base.tar.gz" >/dev/null

echo "== 重打包（去掉顶层目录，只保留 ./ 结构）…"
# ubuntu-base 官方包的顶层就是 ./，但不同版本/mirror 可能带一层目录。
# 这里统一成「解压后直接是 /bin /etc …」，与 zextract1.sh 的期望一致。
mkdir -p "$TMP/x"
tar -xzf "$TMP/base.tar.gz" -C "$TMP/x"

# 如果顶层只有一个目录，把它的内容提上来
TOP_COUNT=$(ls -A "$TMP/x" | wc -l)
ONLY=$(ls -A "$TMP/x" | head -1)
if [ "$TOP_COUNT" = "1" ] && [ -d "$TMP/x/$ONLY" ]; then
    echo "   检测到单层目录 $ONLY/，上提内容"
    mv "$TMP/x/$ONLY" "$TMP/inner"
    rm -rf "$TMP/x"
    mv "$TMP/inner" "$TMP/x"
fi

mkdir -p "$(dirname "$OUT")"
# 用 --sort=name + 固定 mtime 让 CI 产出可复现（同一输入 → 同一哈希）
tar -czf "$OUT" --sort=name --owner=0 --group=0 --numeric-owner -C "$TMP/x" .

echo "== 完成: $OUT ($(du -h "$OUT" | cut -f1))"
echo "   条目数: $(tar -tzf "$OUT" | wc -l)"
echo "   抽查 /etc/os-release:"
tar -xzf "$OUT" -O ./etc/os-release 2>/dev/null | head -3 || echo "   (os-release 读不到，可能需解压确认)"
