#!/system/bin/sh
# ZBox Layer 1 构建辅助：root 侧 chroot 安装最小依赖
R=/data/local/Droidspaces/Containers/000/rootfs/home/Gold/zbox-build/rootfs

# 挂载伪文件系统
mkdir -p "$R/proc" "$R/sys" "$R/dev"
mount --bind /dev "$R/dev"
mount -t proc proc "$R/proc"
mount -t sysfs sys "$R/sys"

# DNS（rootfs 里已有从 proot 拷来的 resolv.conf，兜底重写）
printf 'nameserver 223.5.5.5\nnameserver 119.29.29.29\n' > "$R/etc/resolv.conf"

# chroot 安装最小依赖（干净 PATH，勿继承 Android 环境）
chroot "$R" /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin DEBIAN_FRONTEND=noninteractive HOME=/root TERM=xterm /bin/sh -c 'apt-get update -qq 2>&1 | tail -1; apt-get install -y -qq ca-certificates git curl procps less 2>&1 | tail -2; echo GIT=$(git --version); echo CURL_OK=$(curl -sI https://ports.ubuntu.com 2>/dev/null | head -1)'

echo "=== 挂载表 ==="
mount | grep zbox-build || mount | grep "Containers/000/rootfs/tmp" | head -6
