#!/system/bin/sh
# 在构建 rootfs 的 chroot 里准备编译环境（bind mount 源码 + 装 build-essential）
R=/data/local/Droidspaces/Containers/000/rootfs/home/Gold/zbox-build/rootfs

mountpoint -q "$R/dev"  || mount -o bind /dev "$R/dev"
mountpoint -q "$R/proc" || mount -t proc proc "$R/proc"
mountpoint -q "$R/sys"  || mount -t sysfs sys "$R/sys"

# 源码 bind 进 chroot（pnpm 写 node_modules 会落回真实源码树）
mkdir -p "$R/src"
mountpoint -q "$R/src" || mount -o bind /data/local/Droidspaces/Containers/000/rootfs/home/Gold/zbox-build/src "$R/src"

chroot "$R" /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  HOME=/root TERM=xterm DEBIAN_FRONTEND=noninteractive /bin/sh -c '
  apt-get update -qq 2>&1 | tail -1
  apt-get install -y -qq build-essential python3 2>&1 | tail -1
  echo GCC=$(gcc --version 2>/dev/null | head -1)
  echo PY=$(python3 --version 2>/dev/null)
'
echo "=== ENV_READY ==="
