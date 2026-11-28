#!/bin/sh
# ZBox on-device APK 构建（aapt2 + javac + d8 + apksigner）
#
# 路径不再写死：P 取自本脚本所在目录，因此无论工程放在
# /storage/emulated/0/Zcode/zbox 还是别处都能用。
# 原实现 P=/storage/emulated/0/Zcode/zbox，在非设备环境运行时
# 会因 mkdir -p 凭空创建整棵目录树并往里下载 132MB android.jar。
set -e
P=$(cd "$(dirname "$0")" && pwd)
W=$P/.build
KS_KEEP=$P/zbox.keystore
AJ="$W/android.jar"
[ -f "$AJ" ] || rm -rf "$W"
mkdir -p "$W/classes" "$W/dex"
# keystore 放构建目录外持久保存，保证更新安装不丢应用数据
[ -f "$KS_KEEP" ] && cp "$KS_KEEP" "$W/zbox.keystore" 2>/dev/null || true

if [ ! -f "$AJ" ]; then
  echo "== 下载 android.jar（robolectric android-all, API34）…"
  curl -sL --retry 3 -o "$AJ" \
    "https://repo1.maven.org/maven2/org/robolectric/android-all/14-robolectric-10818077/android-all-14-robolectric-10818077.jar"
  ls -lh "$AJ"
fi

echo "== aapt2 link…"
# res/ 存在时先编译成 .flat 再链入（network_security_config 等需要）
RES_ARG=""
if [ -d "$P/res" ]; then
  rm -rf "$W/res-compiled"; mkdir -p "$W/res-compiled"
  aapt2 compile --dir "$P/res" -o "$W/res-compiled"
  RES_ARG=$(ls "$W/res-compiled"/*.flat 2>/dev/null | sed 's|^|-R |' | tr '\n' ' ')
fi
# -0 .tar.gz：强制 layer1.tar.gz 在 APK 里保持 STORE（不压缩）。
# 为什么显式写：assetSize() 用 openFd().getLength() 取长度、copyAsset 走流式，
# 都依赖「能拿到真实 FD」这个前提 —— 只有未压缩资产才有 FD。当前 .gz 后缀本来
# 就会被 aapt2 默认跳过压缩，但那是巧合而非契约：哪天换后缀或 aapt2 改策略，
# 资产会变成 Deflate，openFd 直接抛异常，assetSize 退回把 126MB 整读一遍。
aapt2 link -o "$W/base.apk" -I "$AJ" \
  --manifest "$P/AndroidManifest.xml" -A "$P/assets" $RES_ARG \
  -0 .tar.gz \
  --min-sdk-version 26 --target-sdk-version 28

echo "== 单元测试（纯逻辑，失败即中止）=="
# 用 -f 判据而不是 -x：/storage/emulated 是 FUSE 挂载（noexec），所有文件
# 都不报告执行位，[ -x ] 恒假曾让单测在设备构建里被静默跳过
if [ -f "$P/test/run-tests.sh" ]; then
  sh "$P/test/run-tests.sh"
else
  echo "跳过（未找到 test/run-tests.sh）"
fi

echo "== javac…"
javac --release 8 -classpath "$AJ" -d "$W/classes" \
  "$P/src/com/zbox/shell/ZBoxUtil.java" "$P/src/com/zbox/shell/MainActivity.java" 2>&1 | grep -v "^warning" | grep -v "^注:" || true
[ -f "$W/classes/com/zbox/shell/MainActivity.class" ] || { echo "javac 未产出 class"; exit 1; }

echo "== d8…"
jar cf "$W/classes.jar" -C "$W/classes" .
d8 --release --min-api 26 --output "$W/dex" "$W/classes.jar"
ls -la "$W/dex"

echo "== 合成 APK…"
jar uf "$W/base.apk" -C "$W/dex" classes.dex

echo "== 签名…"
# 签名口令不再硬编码：优先读环境变量，未设置时回退到本地文件
# （.zbox-signing 已在 .gitignore 中排除，避免口令进入版本库）
SIGN_STORE_PASS="${ZBOX_STORE_PASS:-}"
SIGN_KEY_PASS="${ZBOX_KEY_PASS:-$SIGN_STORE_PASS}"
if [ -z "$SIGN_STORE_PASS" ] && [ -f "$P/.zbox-signing" ]; then
  . "$P/.zbox-signing"
  SIGN_STORE_PASS="${ZBOX_STORE_PASS:-}"
  SIGN_KEY_PASS="${ZBOX_KEY_PASS:-$SIGN_STORE_PASS}"
fi
if [ -z "$SIGN_STORE_PASS" ]; then
  echo "错误：未提供签名口令。请设置 ZBOX_STORE_PASS 环境变量，" >&2
  echo "      或在 $P/.zbox-signing 中定义 ZBOX_STORE_PASS=...（该文件不入库）" >&2
  exit 1
fi
KS="$W/zbox.keystore"
if [ ! -f "$KS" ] && [ -f "$KS_KEEP" ]; then
  cp "$KS_KEEP" "$KS"
fi
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias zbox -storepass "$SIGN_STORE_PASS" \
    -keypass "$SIGN_KEY_PASS" -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=ZBox Debug,O=ZBox,C=CN"
  cp "$KS" "$KS_KEEP"
fi
apksigner sign --ks "$KS" --ks-pass "pass:$SIGN_STORE_PASS" --ks-key-alias zbox \
  --key-pass "pass:$SIGN_KEY_PASS" \
  --out "$P/zbox-debug.apk" "$W/base.apk"
apksigner verify --print-certs "$P/zbox-debug.apk" | head -3
echo "APK=$P/zbox-debug.apk"
