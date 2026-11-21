#!/system/bin/sh
# ZBox chroot 冒烟测试 #1：版本 + doctor
R=/data/local/Droidspaces/Containers/000/rootfs/home/Gold/zbox-build/rootfs

mountpoint -q "$R/dev"  || mount --bind /dev "$R/dev"
mountpoint -q "$R/proc" || mount -t proc proc "$R/proc"
mountpoint -q "$R/sys"  || mount -t sysfs sys "$R/sys"

echo "=== zbox --version ==="
chroot "$R" /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root TERM=xterm LANG=C.UTF-8 /opt/zbox/bin/zbox --version

echo "=== zbox doctor --json (截断) ==="
chroot "$R" /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root TERM=xterm LANG=C.UTF-8 /opt/zbox/bin/zbox doctor --json 2>&1 | head -c 1500

echo ""
echo "=== SMOKE1_DONE ==="
