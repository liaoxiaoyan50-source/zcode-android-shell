#!/system/bin/sh
# ZBox Layer 1 依赖安装（幂等）：修复 /tmp 权限后安装最小包
R=/data/local/Droidspaces/Containers/000/rootfs/home/Gold/zbox-build/rootfs
echo "=== /tmp 权限 ==="
chmod 1777 "$R/tmp"
ls -ld "$R/tmp"

echo "=== apt install（幂等挂载） ==="
mountpoint -q "$R/dev"    || mount --bind /dev "$R/dev"
mountpoint -q "$R/proc"   || mount -t proc proc "$R/proc"
mountpoint -q "$R/sys"    || mount -t sysfs sys "$R/sys"

chroot "$R" /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root DEBIAN_FRONTEND=noninteractive /bin/sh -c '
  apt-get update -qq 2>&1 | tail -1
  apt-get install -y -qq ca-certificates git curl procps less 2>&1 | tail -1
  echo "GIT=$(git --version 2>/dev/null)"
  echo "CERTS=$(ls /etc/ssl/certs/ca-certificates.crt 2>/dev/null && echo OK)"
  echo "APT_DONE"
'
echo "=== 清理重复挂载 ==="
# 卸载之前叠挂的 proc/sys/dev（保留一个）
for i in 1 2 3 4; do
  umount "$R/proc" 2>/dev/null && echo "umounted proc"
done
mountpoint -q "$R/proc" || mount -t proc proc "$R/proc"
echo "=== FINISHED ==="
