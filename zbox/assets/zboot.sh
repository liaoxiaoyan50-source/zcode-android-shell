#!/system/bin/sh
# ZBox 引导脚本（由 MainActivity.writeScript 写入 filesDir 后以 root 执行）
#
# 占位符在写入时替换：
#   %R%     -> rootfs 绝对路径
#   %F%     -> App filesDir 绝对路径
#   %WS%    -> 工作区挂载源（如 /storage/emulated/0/Zcode）
#
# 所有步骤都必须输出可判定的标记（L2_INSTALLED / WS_MOUNT_FAILED 等），
# 因为原先整条链用 2>/dev/null 静默，失败时用户只看到「server 就绪」，
# 实际问题（如工作区未挂载导致「选择文件夹」为空）完全查不到。

R=%R%
F=%F%
WS=%WS%

# 关键：把 R/F 解析成真实路径（去掉 /data/data → /data/user/0 软链）。
# 实测 bind mount 挂在「真实路径」上时，通过软链路径访问是空的：
#   /data/data/... → 空（走软链，落在 f2fs 空目录）
#   /data/user/0/... → 正常（bind mount 真正挂的地方）
# 这导致 chroot 内 /workspace 永远读不到内容，UI 选不了任何项目。
R=$(readlink -f "$R")
F=$(readlink -f "$F")

# ---------- 0. layer 版本戳 ----------
# tarball 更新后（layer2.ver/layer3.ver 与已装版本不一致）强制重装，
# 修复「装一次永不更新」：仓库侧修复触达不到既有安装。
install_layer() {  # install_layer <ver文件> <tar文件> <标记前缀>
  VFILE=$WS/$1
  TARBALL=$WS/$2
  INSTALLED=$R/opt/.$1
  # 该层是否已经装上（以关键文件为准，和下面 NEED 的首个判据同源）
  PRESENT=0
  if [ "$2" = "layer2.tar.gz" ] && [ -f $R/opt/zbox/runtime/zcode.cjs ]; then PRESENT=1; fi
  if [ "$2" = "layer3.tar.gz" ] && [ -f $R/opt/zserver/bin/zserver.sh ]; then PRESENT=1; fi
  # 是否由 APK 内置安装（Java 侧装成功后写这个标记）。
  # 有标记 ⇒ 层的权威来源是 APK，工作区里的 tar 一律当陈旧残留处理。
  # 为什么需要这个标记：工作区常留有旧版 tar（用户手工放的/上一版分发的），
  # 它的版本戳与 APK 内置戳必然不同 → 会被判 VERSION_DRIFT → 用旧包把新层覆盖。
  # 实测事故：装上内置三层的新 APK 后，rootfs 里仍是 275MB 未瘦身旧层（2197 个 .map），
  # 就是因为 App 无权删 /storage 下的文件（Java File.delete 静默失败），
  # 于是 zboot 又拿工作区旧包盖了一遍。
  BUNDLED=0
  [ -f $R/opt/.$1.bundled ] && BUNDLED=1
  NEED=0
  if [ "$PRESENT" = "0" ]; then NEED=1; fi
  if [ -f "$VFILE" ] && { [ ! -f "$INSTALLED" ] || ! cmp -s "$VFILE" "$INSTALLED"; }; then
    if [ "$BUNDLED" = "1" ] && [ "$PRESENT" = "1" ]; then
      # 层来自 APK 且已在位：工作区的戳是陈旧残留，不许据此重装
      echo "${3}_IGNORED_STALE_WORKSPACE"
    else
      NEED=1; echo "${3}_VERSION_DRIFT"
    fi
  fi
  if [ "$NEED" = "1" ]; then
    if [ -f "$TARBALL" ]; then
      tar -xzf "$TARBALL" -C $R && cp "$VFILE" "$INSTALLED" 2>/dev/null && echo "${3}_INSTALLED"
    elif [ "$PRESENT" = "1" ]; then
      # 工作区没有 tar，但层已经在（来自 APK 内置安装）：**保留不动**。
      # 保留既有层 + 把戳对齐到工作区，避免下次启动反复判漂移。
      cp "$VFILE" "$INSTALLED" 2>/dev/null
      echo "${3}_KEPT_BUNDLED"
    else
      echo "${3}_NOT_FOUND"
    fi
  else echo "${3}_UP_TO_DATE"; fi
  # 版本戳每次都要可被 App 进程读取（uid 随安装而变，非 root）。
  # 原先没人管权限：cp 出来是 0640 root:root，Java 侧 readHead 读到空串
  # → 判据为空 → 每次启动都当「包变了」清 WebView 缓存，缓存优化形同虚设。
  # 必须放在 NEED 判断之外：已装设备（UP_TO_DATE）不会走上面那段 cp，
  # 光改 cp 处救不回已经落成 0640 的老文件。
  # 用 if 而不是 `[ -f x ] && chmod`：后者在文件不存在时整条命令返回 1，
  # 会成为 install_layer 的返回值（尽管当前调用点没检查返回值，也不该留这种坑）。
  if [ -f "$INSTALLED" ]; then
    chmod 644 "$INSTALLED" 2>/dev/null || true
  fi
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

# ---------- 2. Layer2（node + zcode）----------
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
# 强制重挂判据：workspace 要么是空的，要么被挂成了错误的源（实测出现过
# workspace 被 f2fs 空分区占用 —— /proc/mounts 里是 /dev/block/dm-XX 而非
# bind mount，ls 出来 0 项，UI 里选不了任何项目）。这类「挂了但挂错」的情况
# 必须靠挂载源类型识别，只看「非空」是漏网的。
ws_src_ok() {
  # 期望：bind mount，源是 /data/media/0（或 /storage/emulated/0、pass_through）
  src=$(grep " $R/workspace " /proc/mounts 2>/dev/null | awk '{print $1}')
  case "$src" in
    /data/media/0|/storage/emulated/0|/mnt/pass_through/0/emulated/0) return 0 ;;
    *) return 1 ;;
  esac
}

if [ -n "$(ls -A $R/workspace 2>/dev/null | head -1)" ] && ws_src_ok; then
  echo WS_READY_EXISTING; WS_OK=1
else
  # 目录空，或挂载源不对（f2fs 空分区等）：先卸干净再 bind。
  # 注意 umount 可能因 busy 失败，用 -l 惰性卸载兜底；两条都试后仍失败
  # 就继续尝试 mount（新挂载会叠在上面，虽然不理想但比完全不可用强）。
  if mountpoint -q $R/workspace 2>/dev/null || grep -q " $R/workspace " /proc/mounts 2>/dev/null; then
    echo WS_BAD_SOURCE_REMOUNT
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

# ---------- 4.5 凭据密钥（4.0.0 强制要求，缺失则 startup failed）----------
# 4.0.0 server 启动时强制要求 credential-secret 文件存在（0600，32–4096 字节），
# 用于加密 provider 凭据。首次启动该文件不存在 → CREDENTIAL_SECURE_STORAGE_UNAVAILABLE
# 直接退出。此处幂等生成：已存在则跳过，不存在则 urandom 生成 32 字节并锁权限。
# 注意：必须生成在 chroot 内（$R/root/...），不是宿主路径。
ZCODE_SECRET_DIR="$R/root/.zcode/.zcode/v2"
ZCODE_SECRET_FILE="$ZCODE_SECRET_DIR/credential-secret"
if [ ! -f "$ZCODE_SECRET_FILE" ]; then
  mkdir -p "$ZCODE_SECRET_DIR"
  head -c 32 /dev/urandom > "$ZCODE_SECRET_FILE"
  chmod 600 "$ZCODE_SECRET_FILE"
  echo CREDENTIAL_SECRET_GENERATED
else
  # 权限可能被误改，确保 0600
  chmod 600 "$ZCODE_SECRET_FILE" 2>/dev/null
  echo CREDENTIAL_SECRET_EXISTS
fi

# ---------- 4.9 清理历史遗留的兜底桥（必须在拉起 zserver 之前）----------
# 32123 bridge 与它自带的前端已于 2026-11-28 整体移除（WebView 只加载官方 UI）。
# 但老设备装过的 layer2 里仍留有 /opt/zbox/bin/{bridge.cjs,zbox-bridge.sh}，
# 旧脚本/旧进程拉起它会 spawn 第二个 agent（约 1G 内存），与官方 server 抢内存。
#
# 为什么放在第 5 步之前：放在后面就等于「先把 zserver 拉起来、再制造双 agent 窗口」，
# 正是这段清理要消除的那个窗口。
#
# 为什么先杀子进程再杀父：bridge.cjs 自身没有信号处理器、也不向子进程转发信号，
# 只 kill 父进程会把 `zcode.cjs app-server` 交给 init 收养 —— 内存根本没回收，
# 却打出一个「已收敛」的标记。所以按 PPID 先清子进程。
#
# 标记必须无条件输出（脚本头约定）：任何分支下恰好打印一条 BRIDGE_LEGACY_*。
if pgrep -f "bin/bridge[.]cjs" >/dev/null 2>&1; then
  for p in $(pgrep -f "bin/bridge[.]cjs"); do
    pkill -TERM -P "$p" 2>/dev/null
    kill -TERM "$p" 2>/dev/null
  done
  sleep 1
  if pgrep -f "bin/bridge[.]cjs" >/dev/null 2>&1; then
    for p in $(pgrep -f "bin/bridge[.]cjs"); do
      pkill -KILL -P "$p" 2>/dev/null
      kill -KILL "$p" 2>/dev/null
    done
    echo BRIDGE_LEGACY_KILLED
  else
    echo BRIDGE_LEGACY_STOPPED
  fi
else
  echo BRIDGE_LEGACY_ABSENT
fi

# ---------- 5. 官方 server（3030）----------
# 端口写死说明：真实端口硬编码在 layer3 内 zserver.sh（PORT=3030），root 侧
# 两处 grep 与 conf 的「单一来源」尚未打通（见审查报告「配置漂移」条目）——
# 改端口需三处同改，否则 Java 探测新端口而服务仍听旧端口。
# 竞态修复：原先 nohup 拉起后毫秒级重查 3030（node bind 需秒级）必然查不到，
# 会被判成「没起来」（当时还会因此拉起兜底桥，双 agent 并存约 1G 内存；
# 兜底桥已于 2026-11-28 移除，只剩官方 UI）。
# 现改为「拉起后轮询等端口就绪（最长 60s）再判 ZSERVER_UP」。
wait_zserver_port() {
  i=0
  # 4.0.0 冷启动明显更慢（要初始化 project-storage、provider registry、
  # 还会做一次 workspace presentation 扫描，实测首次 20~40s）。原先 20s
  # 上限会把「还在起」误判成 START_TIMEOUT 并跳过 WS_NS 补挂 ——
  # 表现为工作区空空。放宽到 60s。
  while [ $i -lt 60 ]; do
    command -v ss >/dev/null 2>&1 && ss -ltn 2>/dev/null | grep -q ':3030 ' && return 0
    # 进程已退出就别等了（启动即崩）
    pgrep -f "entry-http" >/dev/null 2>&1 || return 1
    i=$((i+1)); sleep 1
  done
  return 1
}

# 单个 pid 是否属于当前 rootfs（供 owns / orphan 判定共用）
# 返回 0 属于；返回 1 不属于
pid_owns_rootfs() {
  p=$1
  link=$(readlink "/proc/$p/root" 2>/dev/null) || link=""
  case "$link" in
    *==deleted==*) return 1 ;;                 # 卸载残留
  esac
  [ -n "$link" ] || return 1                    # 读不到就当不是
  [ "$link" = "$R" ] && return 0
  # 兼容 /data/data ↔ /data/user/0 的软链写法
  if [ "$(printf '%s' "$link" | sed 's#/data/data/#/data/user/0/#')" = \
       "$(printf '%s' "$R"   | sed 's#/data/data/#/data/user/0/#')" ]; then
    return 0
  fi
  # 兜底：该进程 root 下能读到与本 rootfs 相同的入口文件
  if [ -f "/proc/$p/root/opt/zserver/dist/entry-http.js" ] && \
     [ -f "$R/opt/zserver/dist/entry-http.js" ]; then
    return 0
  fi
  return 1
}

# 是否有**任意**一个 entry-http 属于当前 rootfs
zserver_owns_rootfs() {
  for p in $(pgrep -f "entry-http" 2>/dev/null); do
    pid_owns_rootfs "$p" && return 0
  done
  return 1
}

# 杀掉**不属于**当前 rootfs 的 entry-http（可能同时存在多个，例如：
# 覆盖安装后旧的还在跑、新的也起来了）。返回 0 表示确实杀了东西。
#
# 旧实现有两个洞：
#   1) 只要有一个进程属于自己就整体放弃（zserver_owns_rootfs && return 1），
#      于是「旧孤儿 + 新自己」并存的场景下孤儿永远清不掉；
#   2) 真正清理时 kill 的是**全部** entry-http，会把自己人一起杀。
# 现在改为逐进程判定：自己的留下、别人的杀掉。
kill_orphan_zserver() {
  orphans=""
  for p in $(pgrep -f "entry-http" 2>/dev/null); do
    pid_owns_rootfs "$p" || orphans="$orphans $p"
  done
  [ -n "$orphans" ] || return 1
  for p in $orphans; do
    pkill -TERM -P "$p" 2>/dev/null
    kill -TERM "$p" 2>/dev/null
  done
  sleep 2
  for p in $orphans; do
    kill -0 "$p" 2>/dev/null || continue        # 已经退出
    pkill -KILL -P "$p" 2>/dev/null
    kill -KILL "$p" 2>/dev/null
  done
  # 孤儿拉起的 agent 也可能还在（它们同样挂在已删目录上）。
  # 只清「不是当前 rootfs 的」那些 server 拉起的 agent 无法精确区分，
  # 这里保守跳过：agent 由 server 生命周期管理，server 被杀后它会自己退出。
  return 0
}

ZSERVER_UP=0
if command -v ss >/dev/null 2>&1 && ss -ltn 2>/dev/null | grep -q ':3030 '; then
  if zserver_owns_rootfs; then
    ZSERVER_UP=1; echo ZSERVER_RUNNING
  elif kill_orphan_zserver; then
    echo ZSERVER_ORPHAN_KILLED
  else
    # 端口被占、但找不到 entry-http 进程（别的程序占了 3030）：
    # 不能盲目复用它，也不能瞎杀。报出来让用户知道端口冲突。
    echo ZSERVER_PORT_FOREIGN
  fi
fi
if [ "$ZSERVER_UP" = "0" ] && [ -f $R/opt/zserver/bin/zserver.sh ]; then
  if pgrep -f "entry-http" >/dev/null 2>&1; then
    # 进程活着但端口未绑 = 正在冷启动：等它就绪，而不是判失败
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
elif [ "$ZSERVER_UP" = "0" ]; then
  # 只有「真的没有 zserver 层」才报 NO_ZSERVER。
  # 这里必须是 elif 而不是 else：ZSERVER_UP=1（服务已在跑）时若落进 else，
  # 会同时打出 ZSERVER_RUNNING 和 NO_ZSERVER，Java 侧看到 NO_ZSERVER 就判启动失败、
  # 直接 return，WebView 永远不会被创建 —— 界面就停在原生状态页上。
  # 这个坑是把原来的 elif 链改成分段 if 时引入的，实测复现过。
  echo NO_ZSERVER
fi

# ---------- 5.1 在 zserver 的挂载命名空间里补挂工作区 ----------
# 为什么必须补这一步（实测根因）：
#   zboot.sh 由 MainActivity 以 `su -c "sh zboot.sh"` 执行，脚本里的
#   `nohup ... &` 会让 zserver 脱离进程树，被 init(pid 1) 收养，于是它
#   继承的是 init 的挂载命名空间，而不是脚本所在的那个。第 4 步在脚本
#   namespace 里做的 bind 对 zserver 完全不可见（chroot 内 /workspace 为空，
#   UI 的「选择项目」一个文件夹都列不出来）。
#   实测两个 namespace inode 不同（脚本 4026536331 / zserver 4026536250）。
#   唯一可靠做法：拿 zserver 的 PID，用 nsenter 进它的 namespace 再挂。
#   nsenter 不可用时静默跳过（不阻断启动，UI 顶多看不到工作区）。
mount_workspace_in_server_ns() {
  SPID=$(pgrep -f "entry-http" 2>/dev/null | head -1)
  [ -n "$SPID" ] || { echo WS_NS_NO_SERVER; return 1; }
  command -v nsenter >/dev/null 2>&1 || { echo WS_NS_NO_NSENTER; return 1; }
  # 「已挂好」必须同时满足两条，缺一不可：
  #   a) 挂载源是 /data/media/0（或 sdcard / pass_through）—— 只看挂载点存在会踩坑：
  #      实测 /workspace 曾被 f2fs 空分区(/dev/block/dm-68)占着，挂载点条目存在、
  #      源却完全不对，旧判据据此打 WS_NS_ALREADY 就跳过了补挂，
  #      结果 UI「选择项目」一个文件夹都列不出来（/data/media/0 明明有 39 项）。
  #   b) 目录里真的能读到内容 —— 兜住「挂了但挂错/挂空」的所有变体。
  src=$(nsenter -t "$SPID" -m -- sh -c "grep ' $R/workspace ' /proc/self/mountinfo 2>/dev/null | head -1 | awk '{print \$10}'" 2>/dev/null)
  case "$src" in
    /data/media/0|/storage/emulated/0|/mnt/pass_through/0/emulated/0)
      if [ -n "$(nsenter -t "$SPID" -m -- sh -c "ls -A $R/workspace 2>/dev/null | head -1" 2>/dev/null)" ]; then
        echo WS_NS_ALREADY; return 0
      fi
      echo WS_NS_MOUNTED_BUT_EMPTY
      ;;
    "") : ;;                       # 没有任何挂载条目：正常去挂
    *) echo WS_NS_BAD_SOURCE "$src" ;;   # 被别的东西占着（如 f2fs 分区）
  esac
  # 先清掉错误挂载（空 f2fs / 旧 bind）。umount 可能因 busy 失败，用 -l 惰性卸载兜底。
  nsenter -t "$SPID" -m -- umount "$R/workspace" 2>/dev/null \
    || nsenter -t "$SPID" -m -- umount -l "$R/workspace" 2>/dev/null || true
  if nsenter -t "$SPID" -m -- mount -o bind /data/media/0 "$R/workspace" 2>>$F/ws-mount.err; then
    echo WS_NS_MOUNTED_MEDIA; return 0
  elif nsenter -t "$SPID" -m -- mount -o bind "$WS" "$R/workspace" 2>>$F/ws-mount.err; then
    echo WS_NS_MOUNTED_SDCARD; return 0
  fi
  echo WS_NS_MOUNT_FAILED
  return 1
}

# 别名挂载：把手机存储同时挂到 /sdcard 与 /storage/emulated/0。
#
# 为什么需要：官方 UI 的「选择文件夹」对话框默认落在 /root（chroot 的 HOME），
# 用户按 Android 习惯输 /sdcard 或 /storage 时会报「无法打开此目录」——chroot
# 里这两个路径根本不存在，手机存储只挂在 /workspace。用户不知道要输 /workspace，
# 于是表现为「内部存储没挂上」。
#
# 只做别名，不影响 /workspace 这个既有路径（server 的 ZCODE_SERVER_WORKSPACE
# 仍指向 /workspace）。
mount_storage_aliases_in_server_ns() {
  SPID=$(pgrep -f "entry-http" 2>/dev/null | head -1)
  [ -n "$SPID" ] || { echo WS_ALIAS_NO_SERVER; return 1; }
  command -v nsenter >/dev/null 2>&1 || { echo WS_ALIAS_NO_NSENTER; return 1; }
  OK=0
  # 只挂 /root/sdcard 一个别名。
  #
  # 为什么不铺满 /sdcard、/storage/emulated/0：/data 已经整块 bind 进来
  # （见 mount_android_roots_in_server_ns），/data/media/0 天然可达；同一块
  # 存储再 bind 四份纯属冗余，还容易让人分不清哪个是真身。
  #
  # 保留 /root/sdcard 的理由：chroot 内 HOME 是 /root，选择文件夹对话框默认
  # 就落在那里，一进去直接能看到 sdcard，不用记 /workspace 或 /data/media/0。
  for dst in "$R/root/sdcard"; do
    nsenter -t "$SPID" -m -- mkdir -p "$dst" 2>/dev/null || continue
    # 已经绑过就跳过（判断依据：能列出内容且与 media 一致，不做深比对）
    if nsenter -t "$SPID" -m -- sh -c "ls -A $dst 2>/dev/null | head -1" >/dev/null 2>&1 \
       && [ -n "$(nsenter -t "$SPID" -m -- sh -c "ls -A $dst 2>/dev/null | head -1" 2>/dev/null)" ]; then
      OK=$((OK+1)); continue
    fi
    nsenter -t "$SPID" -m -- umount -l "$dst" 2>/dev/null || true
    if nsenter -t "$SPID" -m -- mount -o bind /data/media/0 "$dst" 2>>$F/ws-mount.err; then
      OK=$((OK+1))
    fi
  done
  [ "$OK" -ge 1 ] && { echo WS_ALIAS_OK "$OK"; return 0; }
  echo WS_ALIAS_FAILED; return 1
}

# 把 Android 的 /data 与 /system 直接 bind 进 chroot，让 chroot 内的绝对路径
# 与真实 Android 一致（/data/data、/system/bin 等直接可访问）。
#
# 只 bind 这两个，不做 chroot 换根：Ubuntu 的用户态环境（/usr /bin /lib）保持不动，
# rootfs 里 /data 与 /system 原本是空目录，bind 上去不覆盖任何东西（已实测
# /usr/bin 仍有 351 个程序、服务 200）。
#
# 注意这会打开范围：rootfs 内任何进程都能读写全部 App 私有数据。仅在用户明确
# 要求「chroot 内路径与真实 Android 一致」时启用。
mount_android_roots_in_server_ns() {
  SPID=$(pgrep -f "entry-http" 2>/dev/null | head -1)
  [ -n "$SPID" ] || { echo WS_ANDROID_NO_SERVER; return 1; }
  command -v nsenter >/dev/null 2>&1 || { echo WS_ANDROID_NO_NSENTER; return 1; }
  OK=0
  for pair in "/data:$R/data" "/system:$R/system"; do
    src=${pair%%:*}; dst=${pair#*:}
    nsenter -t "$SPID" -m -- mkdir -p "$dst" 2>/dev/null || continue
    # 已挂过就跳过：能列出内容即视为就绪
    if [ -n "$(nsenter -t "$SPID" -m -- sh -c "ls -A $dst 2>/dev/null | head -1" 2>/dev/null)" ]; then
      OK=$((OK+1)); continue
    fi
    nsenter -t "$SPID" -m -- umount -l "$dst" 2>/dev/null || true
    if nsenter -t "$SPID" -m -- mount -o bind "$src" "$dst" 2>>$F/ws-mount.err; then
      OK=$((OK+1))
    fi
  done
  [ "$OK" -ge 1 ] && { echo WS_ANDROID_OK "$OK"; return 0; }
  echo WS_ANDROID_FAILED; return 1
}
if [ "$ZSERVER_UP" = "1" ]; then
  mount_workspace_in_server_ns
  mount_storage_aliases_in_server_ns
  mount_android_roots_in_server_ns
elif pgrep -f "entry-http" >/dev/null 2>&1; then
  # 端口还没通但进程在：也先把工作区挂进它的命名空间。
  # 挂载与 server 是否 ready 无关，早挂省得用户看到空工作区。
  mount_workspace_in_server_ns
  mount_storage_aliases_in_server_ns
  mount_android_roots_in_server_ns
fi

echo BOOT_SCRIPT_DONE
