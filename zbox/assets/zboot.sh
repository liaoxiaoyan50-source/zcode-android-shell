#!/system/bin/sh
# ZBox 引导脚本（由 MainActivity.writeScript 写入 filesDir 后以 root 执行）
#
# 占位符在写入时替换：
#   %R%     -> rootfs 绝对路径
#   %F%     -> App filesDir 绝对路径
#   %WS%    -> 工作区挂载源（如 /storage/emulated/0/Zcode）
#   %TOKEN% -> bridge 鉴权 token（App 随机生成，随环境注入 bridge 进程，
#              并通过 WebView 加载 URL 的 ?token= 交给自家 UI）
#
# 所有步骤都必须输出可判定的标记（L2_INSTALLED / WS_MOUNT_FAILED 等），
# 因为原先整条链用 2>/dev/null 静默，失败时用户只看到「server 就绪」，
# 实际问题（如工作区未挂载导致「选择文件夹」为空）完全查不到。

R=%R%
F=%F%
WS=%WS%
TOKEN=%TOKEN%

# ---------- 0. layer 版本戳 ----------
# tarball 更新后（layer2.ver/layer3.ver 与已装版本不一致）强制重装，
# 修复「装一次永不更新」：仓库侧修复触达不到既有安装。
install_layer() {  # install_layer <ver文件> <tar文件> <标记前缀>
  VFILE=$WS/$1
  TARBALL=$WS/$2
  INSTALLED=$R/opt/.$1
  NEED=0
  if [ "$2" = "layer2.tar.gz" ] && [ ! -f $R/opt/zbox/bin/zbox-bridge.sh ]; then NEED=1; fi
  if [ "$2" = "layer3.tar.gz" ] && [ ! -f $R/opt/zserver/bin/zserver.sh ]; then NEED=1; fi
  if [ -f "$VFILE" ] && { [ ! -f "$INSTALLED" ] || ! cmp -s "$VFILE" "$INSTALLED"; }; then
    NEED=1; echo "${3}_VERSION_DRIFT"
  fi
  if [ "$NEED" = "1" ]; then
    if [ -f "$TARBALL" ]; then
      tar -xzf "$TARBALL" -C $R && cp "$VFILE" "$INSTALLED" 2>/dev/null && echo "${3}_INSTALLED"
    else echo "${3}_NOT_FOUND"; fi
  else echo "${3}_UP_TO_DATE"; fi
}

# ---------- 1. 伪文件系统 ----------
mountpoint -q $R/dev  2>/dev/null || mount -o bind /dev $R/dev
mountpoint -q $R/proc || mount -t proc proc $R/proc
mountpoint -q $R/sys  || mount -t sysfs sys $R/sys

# ---------- 1.1 伪终端（node-pty 依赖 /dev/ptmx + devpts） ----------
# 实测结论（在 App 的 su 命名空间内验证）：
#   - `mount -t devpts` 在此环境会失败（静默被吞，导致 ptmxmode 仍是 000）
#   - 直接 mknod 出来的节点上下文是 app_data_file，SELinux 拒绝 forkpty
#   - 唯一有效做法：把宿主真实 /dev/pts（内核已挂好的 devpts）bind 到 chroot
#     再建 /dev/ptmx -> /dev/pts/ptmx 符号链接（glibc openpty 走这条）
mkdir -p $R/dev/pts
if ! ls $R/dev/pts/ptmx >/dev/null 2>&1; then
  # 清掉可能存在的错误挂载（ptmxmode=000 或空 devpts）
  mountpoint -q $R/dev/pts 2>/dev/null && umount $R/dev/pts 2>/dev/null
  umount -l $R/dev/pts 2>/dev/null || true
  # 首选：bind 宿主真实 devpts（可拿到 ptmx 且上下文为 devpts）
  mount -o bind /dev/pts $R/dev/pts 2>>$F/pty.err \
    || mount -t devpts -o ptmxmode=0666 devpts $R/dev/pts 2>>$F/pty.err || true
fi
rm -f $R/dev/ptmx
ln -s /dev/pts/ptmx $R/dev/ptmx
# 自检：拿不到 ptmx 节点就明确报出来（否则终端只会报 forkpty failed）
if [ -e $R/dev/pts/ptmx ]; then echo PTY_READY; else echo PTY_MISSING; fi

# ---------- 2. Layer2（node + zcode + bridge）----------
install_layer layer2.ver layer2.tar.gz L2

# ---------- 3. Layer3（官方 server + web UI）----------
install_layer layer3.ver layer3.tar.gz L3

# ---------- 4. 工作区挂载 ----------
# workspace = 整个内部存储（/storage/emulated/0 的底层真实路径 /data/media/0），
# 不是某个子文件夹——官方 UI 的「选择项目」据此能看到手机里所有文件夹
# （Download/DCIM/Zcode…），任意文件夹都能选为项目根。
#
# 判据说明：Android 的 /storage 是 FUSE 挂载，`mountpoint -q` 对这类路径
# 可能返回「非挂载点」，若据此再 bind 一次会把正常内容盖掉。
# 因此先用「目录非空」判断是否已就绪，再退化为 mountpoint。
#
# bind 源优先级（设备重启后 App 的 su 命名空间里 FUSE 的 /storage 与
# /mnt/pass_through 都可能不可见——实测重启后 workspace bind 计数=0，
# 「内部存储没挂载」的根因），而 /data/media/0 是底层真实路径，root 在
# 任何命名空间都可见，故列为首选：
#   1) /data/media/0                  内部存储底层真实路径（首选）
#   2) $WS                            conf 配置的工作区（FUSE 视图）
#   3) /mnt/pass_through/0/emulated/0 passthrough 视图
mkdir -p /data/media/0 $WS $R/workspace 2>/dev/null
WS_OK=0
if [ -n "$(ls -A $R/workspace 2>/dev/null | head -1)" ]; then
  # 目录非空：无论是否挂载点，都已可用
  echo WS_READY_EXISTING; WS_OK=1
else
  # 目录为空：可能是未挂载，也可能是被挂成了空的底层（f2fs/tmpfs）。
  # 不能只凭 mountpoint 就跳过，先卸掉空挂载再 bind。
  if mountpoint -q $R/workspace 2>/dev/null; then
    umount $R/workspace 2>/dev/null || umount -l $R/workspace 2>/dev/null || true
  fi
  if mount -o bind /data/media/0 $R/workspace 2>>$F/ws-mount.err; then
    echo WS_MOUNTED_MEDIA; WS_OK=1
  elif mount -o bind $WS $R/workspace 2>>$F/ws-mount.err; then
    echo WS_MOUNTED_SDCARD; WS_OK=1
  elif mount -o bind /mnt/pass_through/0/emulated/0 $R/workspace 2>>$F/ws-mount.err; then
    echo WS_MOUNTED_PASSTHROUGH; WS_OK=1
  else
    echo WS_MOUNT_FAILED
    cat $F/ws-mount.err 2>/dev/null | head -3
  fi
fi
# 标记成功但实际为空 => 挂载源本身是空的
if [ "$WS_OK" = "1" ] && [ -z "$(ls -A $R/workspace 2>/dev/null | head -1)" ]; then
  echo WS_EMPTY
fi

# ---------- 5. 官方 server（3030）----------
# 端口写死说明：真实端口硬编码在 layer3 内 zserver.sh（PORT=3030），root 侧
# 两处 grep 与 conf 的「单一来源」尚未打通（见审查报告「配置漂移」条目）——
# 改端口需三处同改，否则 Java 探测新端口而服务仍听旧端口。
# 竞态修复：原先 nohup 拉起后毫秒级重查 3030（node bind 需秒级）必然查不到，
# 导致兜底桥被拉起、双 agent 并存约 1G 内存（实测 13:14:59 同秒发生）。
# 现改为「拉起后轮询等端口就绪（最长 20s）再判 ZSERVER_UP」。
wait_zserver_port() {
  i=0
  while [ $i -lt 20 ]; do
    command -v ss >/dev/null 2>&1 && ss -ltn 2>/dev/null | grep -q ':3030 ' && return 0
    # 进程已退出就别等了（启动即崩）
    pgrep -f "entry-http" >/dev/null 2>&1 || return 1
    i=$((i+1)); sleep 1
  done
  return 1
}

ZSERVER_UP=0
if command -v ss >/dev/null 2>&1 && ss -ltn 2>/dev/null | grep -q ':3030 '; then
  ZSERVER_UP=1; echo ZSERVER_RUNNING
elif [ -f $R/opt/zserver/bin/zserver.sh ]; then
  if pgrep -f "entry-http" >/dev/null 2>&1; then
    # 进程活着但端口未绑 = 正在冷启动：等它就绪，而不是判失败去拉兜底桥
    wait_zserver_port && ZSERVER_UP=1 && echo ZSERVER_READY_AFTER_WAIT \
      || echo ZSERVER_START_TIMEOUT
  else
    nohup chroot $R /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
      HOME=/root TERM=xterm LANG=C.UTF-8 /opt/zserver/bin/zserver.sh \
      > $F/zserver.log 2>&1 &
    echo $! > $F/zserver.pid
    echo ZSERVER_STARTED
    wait_zserver_port && ZSERVER_UP=1 && echo ZSERVER_READY_AFTER_WAIT \
      || echo ZSERVER_START_TIMEOUT
  fi
else echo NO_ZSERVER; fi

# ---------- 6. bridge（32123，仅兜底模式）----------
# 内存优化：官方 server 就绪（ZSERVER_UP=1，含冷启动等待）时收敛旧桥——
# 旧桥会 spawn 第二个 agent（约 1G 内存），是发烫卡顿的推手之一。
# 旧桥只在 server 确认没起来时才作为兜底拉起。
if [ "$ZSERVER_UP" = "1" ]; then
  pgrep -f "bin/bridge[.]cjs" >/dev/null 2>&1 \
    && { pkill -f "bin/bridge[.]cjs" 2>/dev/null; echo BRIDGE_STOPPED_FOR_MEMORY; } \
    || echo BRIDGE_NOT_RUNNING
else
  if ! pgrep -f "bin/bridge[.]cjs" >/dev/null 2>&1; then
    nohup chroot $R /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
      HOME=/root TERM=xterm LANG=C.UTF-8 ZBOX_BRIDGE_TOKEN="$TOKEN" /opt/zbox/bin/zbox-bridge.sh \
      > $F/bridge.log 2>&1 &
    echo BRIDGE_STARTED_FALLBACK
  else echo BRIDGE_RUNNING; fi
fi

echo BOOT_SCRIPT_DONE