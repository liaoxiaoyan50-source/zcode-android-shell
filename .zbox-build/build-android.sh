#!/data/data/com.termux/files/usr/bin/bash
# ZBox 官方安卓壳（packages/android）端上构建脚本
# 用法（Termux 内）: bash /storage/emulated/0/Zcode/.zbox-build/build-android.sh
set -e
SRC=/storage/emulated/0/Zcode/.zbox-build/android-src   # 工程副本（从 /home/Gold/offbuild/android 传递）
SDK=$HOME/android-sdk
LOG=/storage/emulated/0/Zcode/.zbox-build/android-build.log

echo "=== 0. 依赖工具 ==="
command -v unzip >/dev/null || pkg install -y unzip
command -v java >/dev/null || pkg install -y openjdk-21
java -version 2>&1 | head -1

echo "=== 1. Android SDK (cmdline-tools) ==="
mkdir -p $SDK/cmdline-tools
if [ ! -x $SDK/cmdline-tools/latest/bin/sdkmanager ]; then
  curl -L --retry 3 -o $HOME/clt.zip \
    https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip
  rm -rf $HOME/clt && mkdir -p $HOME/clt && unzip -q $HOME/clt.zip -d $HOME/clt
  mv $HOME/clt/cmdline-tools $SDK/cmdline-tools/latest
fi
export ANDROID_HOME=$SDK
export PATH=$SDK/cmdline-tools/latest/bin:$PATH
yes | sdkmanager --licenses >/dev/null 2>&1 || true
echo "--- 可用平台:"
sdkmanager --list 2>/dev/null | grep -E "platforms;android-36" | head -5
# 优先 36.1，兜底 36
sdkmanager "platforms;android-36.1" "build-tools;36.1.0" 2>/dev/null \
  || sdkmanager "platforms;android-36" "build-tools;36.0.0"

echo "=== 2. Gradle 构建（assembleDebug） ==="
WORK=$HOME/zcode-android
rm -rf $WORK
mkdir -p $WORK
cp -r $SRC/. $WORK/
cd $WORK
chmod +x gradlew
./gradlew assembleDebug --no-daemon 2>&1 | tail -25

echo "=== 3. 产物 ==="
APK=$WORK/app/build/outputs/apk/debug/app-debug.apk
ls -lh $APK
cp $APK /storage/emulated/0/Zcode/zbox/zcode-mobile-debug.apk
echo "APK_OUT=/storage/emulated/0/Zcode/zbox/zcode-mobile-debug.apk"
