#!/system/bin/sh
# ZBox 引导脚本（由 MainActivity.writeScript 写入 filesDir 后以 root 执行）
#
# 占位符在写入时替换：
#   %R%  -> rootfs 绝对路径
#   %F%  -> App filesDir 绝对路径
#   %WS% -> 工作区挂载源（如 /storage/emulated/0/Zcode）
#
# 所有步骤都必须输出可判定的标记（L2_INSTALLED / WS_MOUNT_FAILED 等），
# 因为原先整条链用 2>/dev/null 静默，失败时用户只看到「server 就绪」，
# 实际问题（如工作区未挂载导致「选择文件夹」为空）完全查不到。

R=%R%
F=%F%
WS=%WS%

# ---------- 1. 伪文件系统 ----------
mountpoint -q $R/dev  2>/dev/null || mount -o bind /dev $R/dev
mountpoint -q $R/proc || mount -t proc proc $R/proc
mountpoint -q $R/sys  || mount -t sysfs sys $R/sys

# ---------- 2. Layer2（node + zcode + bridge）----------
if [ ! -f $R/opt/zbox/bin/zbox-bridge.sh ]; then
  if [ -f $WS/layer2.tar.gz ]; then
    mkdir -p $R/opt
    tar -xzf $WS/layer2.tar.gz -C $R && echo L2_INSTALLED
  else echo L2_NOT_FOUND; fi
fi

# ---------- 3. Layer3（官方 server + web UI）----------
if [ ! -f $R/opt/zserver/bin/zserver.sh ]; then
  if [ -f $WS/layer3.tar.gz ]; then
    tar -xzf $WS/layer3.tar.gz -C $R && echo L3_INSTALLED
  else echo L3_NOT_FOUND; fi
fi

# ---------- 4. 工作区挂载 ----------
# 判据说明：Android 的 /storage 是 FUSE 挂载，`mountpoint -q` 对这类路径
# 可能返回「非挂载点」，若据此再 bind 一次会把正常内容盖掉。
# 因此先用「目录非空」判断是否已就绪，再退化为 mountpoint。
mkdir -p $WS $R/workspace 2>/dev/null
WS_OK=0
if [ -n "$(ls -A $R/workspace 2>/dev/null | head -1)" ]; then
  echo WS_READY_EXISTING; WS_OK=1
elif mountpoint -q $R/workspace 2>/dev/null; then
  echo WS_MOUNTED_EMPTY; WS_OK=1
elif mount -o bind $WS $R/workspace 2>$F/ws-mount.err; then
  echo WS_MOUNTED_SDCARD; WS_OK=1
elif mount -o bind /mnt/pass_through/0/emulated/0/Zcode $R/workspace 2>>$F/ws-mount.err; then
  echo WS_MOUNTED_PASSTHROUGH; WS_OK=1
else
  echo WS_MOUNT_FAILED
  cat $F/ws-mount.err 2>/dev/null | head -3
fi
# 标记成功但实际为空 => 挂载源本身是空的
if [ "$WS_OK" = "1" ] && [ -z "$(ls -A $R/workspace 2>/dev/null | head -1)" ]; then
  echo WS_EMPTY
fi

# ---------- 5. 官方 server（3030）----------
if [ -f $R/opt/zserver/bin/zserver.sh ]; then
  # 用「端口是否在听」判定，而不是进程名：进程名匹配会被同名无关进程骗到，
  # 也会在服务僵死时误判为「已运行」而跳过重启（实测发生过）。
  if ! (command -v ss >/dev/null && ss -ltn 2>/dev/null | grep -q ':3030 ') \
     && ! pgrep -f "entry-http" >/dev/null 2>&1; then
    nohup chroot $R /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
      HOME=/root TERM=xterm LANG=C.UTF-8 /opt/zserver/bin/zserver.sh \
      > $F/zserver.log 2>&1 &
    echo ZSERVER_STARTED
  else echo ZSERVER_RUNNING; fi
else echo NO_ZSERVER; fi

# ---------- 6. bridge（32123）----------
# 注意 pgrep 模式要用 bridge[.]cjs：原先写 "bridge.js" 与实际进程名
# bridge.cjs 不匹配，永远判为未运行。
if ! pgrep -f "bin/bridge[.]cjs" >/dev/null 2>&1; then
  nohup chroot $R /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    HOME=/root TERM=xterm LANG=C.UTF-8 /opt/zbox/bin/zbox-bridge.sh \
    > $F/bridge.log 2>&1 &
  echo BRIDGE_STARTED
else echo BRIDGE_RUNNING; fi

echo BOOT_SCRIPT_DONE