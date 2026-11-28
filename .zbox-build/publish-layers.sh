#!/bin/sh
# 把 layer2/layer3 与版本戳发布到 Release，供 CI 打进 APK 的 assets。
#
# 为什么需要：目标是「装一个 APK 就能用」。
#   APK 里必须同时含 layer1 + layer2 + layer3，首次启动由 MainActivity
#   从 assets 解压安装。而这三层都超过 GitHub 单文件 100MB 限制
#   （layer1 121MB、layer2 94MB、layer3 58MB），不能 commit 进仓库，
#   只能走 Release 附件（单附件上限 2GB，私有仓库同样私有）。
#
# 发布前会做瘦身，与 repack-layer23.sh / RECOVER.md 的规则一致：
#   layer2：剔除废弃的 bridge（bin/bridge.cjs、bin/zbox-bridge.sh）
#   layer3：剔除 sourcemap、win32/darwin 预编译、.pdb（58MB→26MB）
#
# 用法：
#   sh .zbox-build/publish-layers.sh                 # 用默认 tag runtime-layers
#   sh .zbox-build/publish-layers.sh my-tag
#   LAYER2=/path/layer2.tar.gz LAYER3=/path/layer3.tar.gz sh ...   # 指定源文件
#
# 前置：gh auth login（需要 repo 权限）
set -e

TAG="${1:-runtime-layers}"
SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT=$(dirname "$SCRIPT_DIR")
cd "$REPO_ROOT"

L2="${LAYER2:-layer2.tar.gz}"
L3="${LAYER3:-layer3.tar.gz}"

for f in "$L2" "$L3"; do
  [ -f "$f" ] || { echo "错误：找不到 $f" >&2; exit 1; }
  tar -tzf "$f" > /dev/null || { echo "错误：$f 不是有效的 tar.gz" >&2; exit 1; }
done

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

echo "=== 1. 瘦身 layer2（剔除 bridge 残留）==="
mkdir -p "$TMP/l2"
tar -xzf "$L2" -C "$TMP/l2" \
  --exclude='opt/zbox/bin/bridge.cjs' \
  --exclude='opt/zbox/bin/zbox-bridge.sh'
# 硬门禁：真正的 bridge 必须为 0（注意 visualize 插件里那个
# standalone-host-bridge.js 是官方资源，不能误伤，所以按精确路径判）
if tar -tzf "$L2" | grep -qE 'opt/zbox/bin/bridge\.cjs|zbox-bridge\.sh'; then
  echo "  源包内含 bridge，已排除"
fi
( cd "$TMP/l2" && tar -czf "$TMP/layer2.tar.gz" opt )
tar -tzf "$TMP/layer2.tar.gz" | grep -q 'opt/zbox/runtime/zcode.cjs' \
  || { echo "FAIL: layer2 缺 runtime/zcode.cjs"; exit 1; }
tar -tzf "$TMP/layer2.tar.gz" | grep -q 'opt/zbox/node/bin/node' \
  || { echo "FAIL: layer2 缺 node"; exit 1; }
n=$(tar -tzf "$TMP/layer2.tar.gz" | grep -cE 'opt/zbox/bin/bridge\.cjs|zbox-bridge\.sh' || true)
[ "${n:-0}" = "0" ] || { echo "FAIL: layer2 仍有 bridge（$n）"; exit 1; }
echo "  OK：$(du -h "$TMP/layer2.tar.gz" | cut -f1)，$(tar -tzf "$TMP/layer2.tar.gz" | wc -l) 条目"

echo "=== 2. 瘦身 layer3（剔除 sourcemap / 跨平台预编译）==="
mkdir -p "$TMP/l3"
tar -xzf "$L3" -C "$TMP/l3" \
  --exclude='*.map' \
  --exclude='opt/zserver/node_modules/node-pty/prebuilds/win32-*' \
  --exclude='opt/zserver/node_modules/node-pty/prebuilds/darwin-*' \
  --exclude='*.pdb'
( cd "$TMP/l3" && tar -czf "$TMP/layer3.tar.gz" opt/zserver )
L3LIST=$(tar -tzf "$TMP/layer3.tar.gz" | wc -l)
[ "${L3LIST:-0}" -ge 100 ] || { echo "FAIL: 读不出 layer3 清单（$L3LIST）"; exit 1; }
for pat in '\.map$' 'prebuilds/win32' 'prebuilds/darwin' '\.pdb$'; do
  n=$(tar -tzf "$TMP/layer3.tar.gz" | grep -cE "$pat" || true)
  [ "${n:-0}" = "0" ] || { echo "FAIL: layer3 仍含 $pat（$n）"; exit 1; }
done
for need in 'node-pty/prebuilds/linux-arm64/pty.node' 'web/index.html' 'dist/entry-http.js' 'bin/zserver.sh'; do
  tar -tzf "$TMP/layer3.tar.gz" | grep -q "$need" \
    || { echo "FAIL: layer3 缺必需项 $need（瘦身删过头）"; exit 1; }
done
# 补丁必须还在，否则装上去也是坏的
tar -xzOf "$TMP/layer3.tar.gz" opt/zserver/dist/entry-http.js \
  | grep -q 'projectStorageHostId = "local"' \
  || { echo "FAIL: layer3 缺本机模式补丁"; exit 1; }
tar -xzOf "$TMP/layer3.tar.gz" opt/zserver/bin/zserver.sh \
  | grep -q ZCODE_CREDENTIAL_SECRET_FILE \
  || { echo "FAIL: layer3 缺 credential-secret 配置"; exit 1; }
echo "  OK：$(du -h "$TMP/layer3.tar.gz" | cut -f1)，$L3LIST 条目"

echo "=== 3. 生成版本戳 ==="
VER=$(date +%Y%m%d%H%M%S)
printf '%s\n' "$VER" > "$TMP/layer2.ver"
printf '%s\n' "$VER" > "$TMP/layer3.ver"
echo "  ver=$VER（两层同戳，换 APK 时会自动重装）"

echo "=== 4. 创建/复用 Release $TAG ==="
if gh release view "$TAG" >/dev/null 2>&1; then
  echo "  Release 已存在，覆盖附件"
else
  gh release create "$TAG" \
    --title "ZBox runtime layers (layer2 + layer3)" \
    --notes "ZBox 运行层，供 build-apk.yml 打进 APK 的 assets，实现「装一个 APK 就能用」。

- layer2.tar.gz：Node + zcode agent（已剔除废弃 bridge）
- layer3.tar.gz：官方 server + web UI（已瘦身，剔除 sourcemap 与跨平台预编译）
- layer*.ver：版本戳，越新越会触发重装

重新发布：sh .zbox-build/publish-layers.sh"
fi

echo "=== 5. 上传 ==="
for n in layer2.tar.gz layer3.tar.gz layer2.ver layer3.ver; do
  gh release upload "$TAG" "$TMP/$n" --clobber
  echo "  ✓ $n"
done

echo
echo "=== 完成 ==="
gh release view "$TAG" --json assets --jq '.assets[] | "  " + .name + "  " + (.size|tostring) + "B"'
echo
echo "下一步：触发 CI 出包（Actions → Build ZBox APK → Run workflow）"
echo "        CI 会从本 Release 拉取，产出内置三层的完整 APK。"
