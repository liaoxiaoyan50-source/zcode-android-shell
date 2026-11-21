#!/system/bin/sh
# 一体化：chroot 环境准备 + pnpm install + 构建 web/server（由 root 执行）
R=/data/local/Droidspaces/Containers/000/rootfs/home/Gold/zbox-build/rootfs

mountpoint -q "$R/dev"  || mount -o bind /dev "$R/dev"
mountpoint -q "$R/proc" || mount -t proc proc "$R/proc"
mountpoint -q "$R/sys"  || mount -t sysfs sys "$R/sys"
mkdir -p "$R/src"
mountpoint -q "$R/src" || mount -o bind /data/local/Droidspaces/Containers/000/rootfs/home/Gold/zbox-build/src "$R/src"

chroot "$R" /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  HOME=/root TERM=xterm DEBIAN_FRONTEND=noninteractive /bin/sh -c '
  set -e
  echo "=== 1. 编译环境 ==="
  apt-get update -qq 2>&1 | tail -1
  apt-get install -y -qq build-essential python3 2>&1 | tail -1
  gcc --version | head -1

  echo "=== 2. pnpm（chroot 内自带 node） ==="
  export PATH=/opt/zbox/node/bin:$PATH
  command -v pnpm >/dev/null || npm i -g pnpm@10.33.2 2>&1 | tail -1
  pnpm --version

  echo "=== 3. pnpm install（重试，装 node-pty/cpu-features 原生编译） ==="
  cd /src/ZCode-main
  npx -y pnpm@10.33.2 install --frozen-lockfile 2>&1 | tail -5

  echo "=== 4. 构建 web + server ==="
  npx -y pnpm@10.33.2 --filter @zcode/web build 2>&1 | tail -5
  npx -y pnpm@10.33.2 --filter @zcode/server build 2>&1 | tail -5

  echo "=== 5. 产物 ==="
  ls packages/web/dist/ | head -5
  ls packages/server/dist/ | head -5
  echo BUILD_ALL_DONE
'
echo "=== HOST_SCRIPT_DONE ==="
