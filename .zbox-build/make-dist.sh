#!/bin/sh
# ZBox 分发包构建 —— 产出一个可直接安装到其他 root 手机的完整包
#
# ## 现在的分发形态（2026-11-28 起）
#
# APK **自带三层**（layer1 rootfs + layer2 node/agent + layer3 server/web），
# 首次启动由 MainActivity 从 assets 解压安装。所以：
#
#   **正常情况直接装 APK 就能用，不需要本脚本。**
#
# 本脚本只在外置兜底场景用：APK 没内置层（老包），或想单独换层而不重打 APK。
# 那种情况下 layer2/layer3 外置在 /storage/emulated/0/Zcode/，
# 由 zboot.sh 从工作区读取。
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
# 若 APK 已自带层，这份外置包就是冗余的（装了 APK 后 Java 会清掉工作区旧层）。
# 明确提示，避免「明明打的是完整 APK 却还在折腾外置层」。
if unzip -l "$ROOT/zbox/.build/zbox-debug-built.apk" 2>/dev/null | grep -q 'assets/layer3.tar.gz'; then
  echo "  ⚠ 该 APK 已内置 layer2/layer3，装完即可使用；本外置包仅供兜底。"
fi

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
# 侧边栏补丁判据：原先写死 bundle 文件名（index-BgCLvYYY.js），官方换版后名字一变
# 就静默失败 —— tar 读不到文件、grep 得 0，这条检查要么恒不过、要么假绿。
# 改为按通配找所有 index-*.js 再逐个内容匹配，命中数 ≥1 才算过。
# 用 while read 而不是 for $(...)：后者会按空格拆文件名，且 grep 无匹配时
# 整个循环不执行（这里虽然会正确判失败，但读起来像是「漏了」而不是「没找到」）。
PATCH_HITS=$(tar -tzf "$ROOT/layer3.tar.gz" 2>/dev/null \
  | grep -E 'opt/zserver/web/assets/index-[A-Za-z0-9_-]+\.js$' \
  | while IFS= read -r f; do
      tar -xzOf "$ROOT/layer3.tar.gz" "$f" 2>/dev/null | grep -c 'A=!0' || true
    done | awk '{s+=$1} END {print s+0}')
chk "layer3 含侧边栏补丁（按通配查找）" 1 "${PATCH_HITS:-0}"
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
# 瘦身判据（同 repack-layer23.sh）：sourcemap 与 win32/darwin 预编译不该进入
# 分发物。先列清单确认读得到，再判 0，避免 tar 读坏时假绿。
LIST=$(tar -tzf "$ROOT/layer3.tar.gz" 2>/dev/null | wc -l)
if [ "${LIST:-0}" -lt 100 ]; then echo "  ✗ 读不出 layer3 清单（假绿风险）"; FAIL=1
else
  BLOAT=0
  for pat in '\.map$' 'node-pty/prebuilds/win32' 'node-pty/prebuilds/darwin' '\.pdb$'; do
    c=$(tar -tzf "$ROOT/layer3.tar.gz" 2>/dev/null | grep -cE "$pat" || true)
    [ "${c:-0}" != "0" ] && { echo "  ✗ layer3 仍含应排除项 $pat（$c 个）"; BLOAT=1; }
  done
  [ "$BLOAT" = "0" ] && echo "  ✓ layer3 已瘦身（无 sourcemap / 无 win32 预编译）" || FAIL=1
  # 正向：瘦身不能删掉运行必需项
  tar -tzf "$ROOT/layer3.tar.gz" 2>/dev/null | grep -q 'node-pty/prebuilds/linux-arm64/pty.node' \
    || { echo "  ✗ layer3 缺 linux-arm64 原生模块（瘦身删过头）"; FAIL=1; }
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