#!/data/data/com.termux/files/usr/bin/bash
# ZBox on-device APK 构建（Termux: aapt2 + javac + d8 + apksigner）
set -e
P=/storage/emulated/0/Zcode/zbox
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
aapt2 link -o "$W/base.apk" -I "$AJ" \
  --manifest "$P/AndroidManifest.xml" -A "$P/assets" \
  --min-sdk-version 26 --target-sdk-version 28

echo "== javac…"
javac --release 8 -classpath "$AJ" -d "$W/classes" \
  "$P/src/com/zbox/shell/MainActivity.java" 2>&1 | grep -v "^warning" | grep -v "^注:" || true
[ -f "$W/classes/com/zbox/shell/MainActivity.class" ] || { echo "javac 未产出 class"; exit 1; }

echo "== d8…"
jar cf "$W/classes.jar" -C "$W/classes" .
d8 --release --min-api 26 --output "$W/dex" "$W/classes.jar"
ls -la "$W/dex"

echo "== 合成 APK…"
jar uf "$W/base.apk" -C "$W/dex" classes.dex

echo "== 签名…"
KS="$W/zbox.keystore"
if [ ! -f "$KS" ] && [ -f "$KS_KEEP" ]; then
  cp "$KS_KEEP" "$KS"
fi
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias zbox -storepass zbox123456 \
    -keypass zbox123456 -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=ZBox Debug,O=ZBox,C=CN"
  cp "$KS" "$KS_KEEP"
fi
apksigner sign --ks "$KS" --ks-pass pass:zbox123456 --ks-key-alias zbox \
  --out "$P/zbox-debug.apk" "$W/base.apk"
apksigner verify --print-certs "$P/zbox-debug.apk" | head -3
echo "APK=$P/zbox-debug.apk"
