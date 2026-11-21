#!/system/bin/sh
# ZBox 构建环境公共配置 —— 所有 chroot 脚本 source 本文件。
#
# 原先 8 个脚本各自硬编码同一台旧构建机的绝对路径：
#   R=/data/local/Droidspaces/Containers/000/rootfs/home/Gold/zbox-build/rootfs
# 该目录在当前环境并不存在，导致脚本直接报
#   chroot: cannot change root directory
# 与 ZBox 本身无关，排查时极容易误判。
#
# 用法：设置 ZBOX_ROOTFS 指向目标 rootfs，或在同目录 .zbox-env 中定义。
#   ZBOX_ROOTFS=/path/to/rootfs sh smoke1.sh
#
# 本文件不改变默认值语义：未设置时仍指向原路径，只是现在会先校验存在性。

# 允许从同目录的 .zbox-env 覆盖（该文件为本机私有，建议加入 .gitignore）
[ -f "$(dirname "$0")/.zbox-env" ] && . "$(dirname "$0")/.zbox-env"

R="${ZBOX_ROOTFS:-/data/local/Droidspaces/Containers/000/rootfs/home/Gold/zbox-build/rootfs}"
SRC="${ZBOX_SRC:-/data/local/Droidspaces/Containers/000/rootfs/home/Gold/zbox-build/src}"

if [ ! -d "$R" ]; then
  echo "错误：rootfs 目录不存在：$R" >&2
  echo "      请设置 ZBOX_ROOTFS 环境变量，或在本目录 .zbox-env 中定义：" >&2
  echo "      export ZBOX_ROOTFS=/实际/路径/rootfs" >&2
  exit 1
fi

# 幂等挂载伪文件系统（所有脚本的第一步都相同）
zbox_mount_pseudo() {
  mountpoint -q "$R/dev"  2>/dev/null || mount -o bind /dev "$R/dev"
  mountpoint -q "$R/proc" 2>/dev/null || mount -t proc proc "$R/proc"
  mountpoint -q "$R/sys"  2>/dev/null || mount -t sysfs sys "$R/sys"
}

export R SRC