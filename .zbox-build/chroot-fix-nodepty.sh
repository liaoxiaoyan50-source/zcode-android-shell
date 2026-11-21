#!/system/bin/sh
# 在 chroot 内编译 node-pty 的 linux-arm64 绑定，替换进 /srvstage 并重打 layer3
R=/data/local/Droidspaces/Containers/000/rootfs/home/Gold/zbox-build/rootfs

mountpoint -q "$R/src" || mount -o bind /data/local/Droidspaces/Containers/000/rootfs/home/Gold/zbox-build/src "$R/src"

chroot "$R" /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  HOME=/root TERM=xterm DEBIAN_FRONTEND=noninteractive /bin/sh -c '
  set -e
  export PATH=/opt/zbox/node/bin:$PATH
  echo "=== 1. 编译 node-pty（linux-arm64） ==="
  cd /src/ZCode-main/node_modules/node-pty
  npx -y node-gyp rebuild 2>&1 | tail -3
  ls -la build/Release/pty.node
  echo "=== 2. 替换进独立目录 ==="
  rm -rf /srvstage/opt/zserver/node_modules/node-pty
  cp -r /src/ZCode-main/node_modules/node-pty /srvstage/opt/zserver/node_modules/node-pty
  echo "=== 3. 加载冒烟测试 ==="
  cd /srvstage/opt/zserver
  /opt/zbox/node/bin/node -e "import(\"node-pty\").then(m=>{console.log(\"NODEPTY_OK\", typeof (m.spawn||m.default&&m.default.spawn))}).catch(e=>{console.log(\"NODEPTY_FAIL\",String(e).slice(0,200));process.exit(1)})"
  echo "=== 4. 重打 layer3 ==="
  cd /srvstage
  rm -f /src/ZCode-main/layer3.tar.gz
  tar -czf /src/ZCode-main/layer3.tar.gz opt/zserver
  ls -lh /src/ZCode-main/layer3.tar.gz
  echo "=== RETAR_DONE ==="
'
echo "=== HOST_DONE ==="
