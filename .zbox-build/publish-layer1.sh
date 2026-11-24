#!/bin/sh
# 把 layer1.tar.gz（Ubuntu rootfs，121MB）发布到本仓库的 GitHub Release。
#
# 为什么需要这一步：
#   layer1 超出 GitHub 单文件 100MB 限制，不能直接 commit。
#   GitHub Release 附件单文件上限 2GB，121MB 放得下，且私有仓库的 Release
#   同样是私有的。CI 的 build-apk.yml 会从这里下载。
#
# 用法：
#   sh .zbox-build/publish-layer1.sh            # 用默认 tag layer1-runtime
#   sh .zbox-build/publish-layer1.sh v1.0       # 指定 tag
#
# 前置：gh auth login（需要 repo 权限）
set -e

TAG="${1:-layer1-runtime}"
ASSET="zbox/assets/layer1.tar.gz"
SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT=$(dirname "$SCRIPT_DIR")
cd "$REPO_ROOT"

if [ ! -f "$ASSET" ]; then
    echo "错误：找不到 $ASSET" >&2
    echo "      请先运行 .zbox-build/fetch-layer1.sh 生成，或从已有备份放入。" >&2
    exit 1
fi

SIZE=$(du -h "$ASSET" | cut -f1)
echo "== 待上传: $ASSET ($SIZE)"

# 私有仓库的 release 附件上限 2GB，这里仍做一次明确检查
BYTES=$(wc -c < "$ASSET")
LIMIT=$((2 * 1024 * 1024 * 1024))
if [ "$BYTES" -gt "$LIMIT" ]; then
    echo "错误：文件超过 GitHub Release 单附件 2GB 上限" >&2
    exit 1
fi

# 校验 tar 可解，避免传上去一个坏包让 CI 失败
echo "== 校验 tar 完整性…"
tar -tzf "$ASSET" > /dev/null
echo "   条目数: $(tar -tzf "$ASSET" | wc -l)"

if gh release view "$TAG" > /dev/null 2>&1; then
    echo "== Release $TAG 已存在，覆盖附件"
    gh release upload "$TAG" "$ASSET" --clobber
else
    echo "== 创建 Release $TAG"
    gh release create "$TAG" "$ASSET" \
        --title "ZBox runtime layer1 (Ubuntu base rootfs)" \
        --notes "ZBox 壳首次启动解压用的 Ubuntu base rootfs。

内容：Ubuntu 24.04.5 arm64 + git + curl + ca-certificates
用途：CI 的 build-apk.yml 与本地构建从这里取，避免 121MB 二进制入库。

重新生成：
  rm zbox/assets/layer1.tar.gz
  sh .zbox-build/fetch-layer1.sh        # 从 Ubuntu 官方源拉基础 rootfs
  # 若需补装 git/curl，参考 RECOVER.md 的「重建 layer1」章节
  sh .zbox-build/publish-layer1.sh"
fi

echo
echo "== 完成。下载地址："
gh release view "$TAG" --json assets --jq '.assets[] | select(.name=="layer1.tar.gz") | .url'
