#!/system/bin/sh
# ZBox chroot 冒烟测试 #2：HTTPS/DNS/插件清单
R=/data/local/Droidspaces/Containers/000/rootfs/home/Gold/zbox-build/rootfs
mountpoint -q "$R/dev"  || mount --bind /dev "$R/dev"
mountpoint -q "$R/proc" || mount -t proc proc "$R/proc"
mountpoint -q "$R/sys"  || mount -t sysfs sys "$R/sys"

echo "=== HTTPS 连通性 ==="
chroot "$R" /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root LANG=C.UTF-8 /bin/sh -c 'curl -sI --max-time 15 https://api.z.ai | head -1; echo DNS=$(getent hosts api.z.ai | head -1)'

echo "=== plugins list ==="
chroot "$R" /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root TERM=xterm LANG=C.UTF-8 /opt/zbox/bin/zbox plugins list --json 2>/dev/null | head -c 600

echo ""
echo "=== SMOKE2_DONE ==="
