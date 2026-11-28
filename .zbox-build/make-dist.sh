#!/bin/sh
# ZBox 分发包构建 —— 产出一个可直接安装到其他 root 手机的完整包
#
# 背景：APK 里只含 layer1（Ubuntu rootfs）+ 引导脚本；
# layer2（node+zcode，90MB）和 layer3（官方 server+web，61MB）
# 是**外置**的，由 zboot.sh 从 /storage/emulated/0/Zcode/ 读取。
# 只发 APK 到新手机，启动会直接 L2_NOT_FOUND 失败。
#
# 因此完整分发物 = APK + layer2.tar.gz + layer3.tar.gz + 两个 .ver 版本戳。
#
# 用法：
#   sh .zbox-build/make-dist.sh [输出目录]
# 产物：
#   <输出目录>/zbox-dist-<时间戳>.zip
#   含 APK、两个 layer、两个 ver、以及一份安装说明
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/.." && pwd)
OUT=${1:-$ROOT/dist}
STAMP=$(date +%Y%m%d%H%M%S)
WORK="$OUT/zbox-dist-$STAMP"
TK=/proc/1/root/data/local/tmp

echo "=== 0. 前置检查 ==="
for f in zbox/.build/zbox-debug-built.apk layer2.tar.gz layer3.tar.gz; do
  [ -f "$ROOT/$f" ] || { echo "缺少 $f，先构建"; exit 1; }
done
echo "  APK / layer2 / layer3 齐全"

echo "=== 1. 产物自检（补丁必须真的在包里）==="
FAIL=0
chk() { # chk <描述> <期望次数> <实际次数>
  if [ "$3" -ge "$2" ]; then echo "  ✓ $1"; else echo "  ✗ $1 (得到 $3，期望 ≥$2)"; FAIL=1; fi
}
n=$(unzip -p "$ROOT/zbox/.build/zbox-debug-built.apk" assets/zboot.sh 2>/dev/null | grep -c "PTY_MISSING" || true)
chk "APK 内 zboot.sh 含伪终端自检" 1 "${n:-0}"
n=$(unzip -p "$ROOT/zbox/.build/zbox-debug-built.apk" assets/zboot.sh 2>/dev/null | grep -c "bind /dev/pts" || true)
chk "APK 内 zboot.sh 含 bind /dev/pts" 1 "${n:-0}"
n=$(tar -xzOf "$ROOT/layer3.tar.gz" opt/zserver/dist/entry-http.js 2>/dev/null | grep -c 'projectStorageHostId = "local"' || true)
chk "layer3 含本机模式补丁" 1 "${n:-0}"
n=$(tar -xzOf "$ROOT/layer3.tar.gz" opt/zserver/web/assets/index-BgCLvYYY.js 2>/dev/null | grep -c 'A=!0' || true)
chk "layer3 含侧边栏补丁" 1 "${n:-0}"
n=$(tar -xzOf "$ROOT/layer3.tar.gz" opt/zserver/bin/zserver.sh 2>/dev/null | grep -c 'ZCODE_APP_VERSION' || true)
chk "layer3 含 APP_VERSION" 1 "${n:-0}"
# 反向判据：bridge 与自带前端已移除，包里绝不能再出现
# 注意两个坑：
#   1) 不能用 chk —— 它的判据是「≥期望次数」，期望 0 时永远成立；
#   2) 必须先确认「能列出内容」再判 0 —— 文件损坏/路径写错时 unzip 与 tar
#      都只是没输出，grep -c 照样得 0，反向断言会假绿。
LIST=$(unzip -l "$ROOT/zbox/.build/zbox-debug-built.apk" 2>/dev/null | wc -l)
if [ "${LIST:-0}" -lt 5 ]; then echo "  ✗ 读不出 APK 清单（假绿风险）"; FAIL=1
else
  n=$(unzip -l "$ROOT/zbox/.build/zbox-debug-built.apk" 2>/dev/null | grep -c 'www/index.html' || true)
  if [ "${n:-0}" != "0" ]; then echo "  ✗ APK 里仍有 assets/www/index.html（已废弃）"; FAIL=1
  else echo "  ✓ APK 不含已删除的兜底前端"; fi
fi
LIST=$(tar -tzf "$ROOT/layer2.tar.gz" 2>/dev/null | wc -l)
if [ "${LIST:-0}" -lt 5 ]; then echo "  ✗ 读不出 layer2 清单（假绿风险）"; FAIL=1
else
  n=$(tar -tzf "$ROOT/layer2.tar.gz" 2>/dev/null | grep -c 'opt/zbox/bin/bridge' || true)
  if [ "${n:-0}" != "0" ]; then echo "  ✗ layer2 里仍有 bridge（已废弃）"; FAIL=1
  else echo "  ✓ layer2 不含 bridge"; fi
fi
[ "$FAIL" = "0" ] || { echo "自检失败，中止"; exit 1; }

echo "=== 2. 准备版本戳 ==="
mkdir -p "$WORK"
# 版本戳用本包时间戳，保证新手机首次安装会重装（而不是沿用旧的）
echo "$STAMP" > "$WORK/layer2.ver"
echo "$STAMP" > "$WORK/layer3.ver"

echo "=== 3. 拷贝产物 ==="
cp "$ROOT/zbox/.build/zbox-debug-built.apk" "$WORK/zbox-debug.apk"
cp "$ROOT/layer2.tar.gz" "$WORK/"
cp "$ROOT/layer3.tar.gz" "$WORK/"

echo "=== 4. 写安装说明 ==="
cat > "$WORK/安装说明.md" <<'DOC'
# ZBox 安装说明

## 前提
- 手机已 root（KernelSU / Magisk 均可），且 App 能获得 su
- 内部存储至少有 **6 GB** 空闲（解压后 rootfs 约 2.5 GB）

## 步骤

### 1. 放文件（关键，漏了会起不来）
把本包里的这几个文件，全部复制到手机内部存储的这个目录：

```
/storage/emulated/0/Zcode/
├── layer2.tar.gz
├── layer2.ver
├── layer3.tar.gz
├── layer3.ver
```

> 只装 APK 不放这些 tar，启动会报「缺少 layer2.tar.gz」。

### 2. 安装 APK
```
adb install zbox-debug.apk
```
或直接点开 APK 允许「安装未知来源应用」。

### 3. 首次启动
打开 ZBox，等待引导完成（首次解压 rootfs 约需 3–10 分钟，屏幕会有进度日志）。

正常应看到：
```
伪终端就绪
工作区已挂载（...）
server 就绪 ✓ 打开官方 UI
```

若看到：
- `⚠ 伪终端不可用` → 终端打不开，检查 /dev/pts bind
- `⚠ 工作区挂载失败` → 文件管理器里选项目会是空的
- `缺少 layer2.tar.gz` → 回到步骤 1

### 4. 登录
首次使用需登录 Z.AI 账号。进入 UI 后按提示完成授权。

## 包内文件说明
| 文件 | 大小 | 作用 |
|---|---|---|
| zbox-debug.apk | ~120MB | 应用本体（内含 layer1 Ubuntu rootfs） |
| layer2.tar.gz | ~90MB | node + zcode CLI（bridge 已移除） |
| layer3.tar.gz | ~61MB | 官方 server + Web UI（已打本机模式补丁） |
| layer2.ver / layer3.ver | 15B | 版本戳，与已装版本不一致会自动重装 |
DOC

echo "=== 5. 打包 zip ==="
cd "$OUT"
if command -v zip >/dev/null 2>&1; then
  zip -qr "zbox-dist-$STAMP.zip" "zbox-dist-$STAMP"
  ZIP="zbox-dist-$STAMP.zip"
else
  tar -czf "zbox-dist-$STAMP.tar.gz" "zbox-dist-$STAMP"
  ZIP="zbox-dist-$STAMP.tar.gz"
fi

echo "=== 完成 ==="
ls -lh "$OUT/$ZIP" | awk '{print "  分发包:", $5, $9}'
echo "  内容:"
ls -lh "$WORK" | tail -n +2 | awk '{print "    ", $5, $9}'
echo "  STAMP=$STAMP"