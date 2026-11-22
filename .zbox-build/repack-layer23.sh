#!/system/bin/sh
# layer2/layer3 回灌重打包（版本戳机制）：
#   layer2 = 当前设备 rootfs 的 /opt/zbox + 仓库最新 bridge.cjs/zbox-bridge.sh
#   layer3 = 当前设备 rootfs 的 /opt/zserver（已打本机模式补丁）+ 最新 zserver.sh
# 产物：$WS/layer2.tar.gz、layer3.tar.gz、layer2.ver、layer3.ver（ver 内容 =
# 打包时间戳，zboot.sh 比对不一致即强制重装）
AR=/data/data/com.zbox.shell/files/rootfs
WS=/storage/emulated/0/Zcode
VER=$(date +%Y%m%d%H%M%S)

set -e

echo "=== 1. 用仓库真源覆盖运行态副本 ==="
cp /storage/emulated/0/Zcode/zbox-bridge/bin/bridge.cjs $AR/opt/zbox/bin/bridge.cjs
cp /storage/emulated/0/Zcode/zbox-bridge/bin/zbox-bridge.sh $AR/opt/zbox/bin/zbox-bridge.sh
chmod +x $AR/opt/zbox/bin/*

echo "=== 2. 打 layer2（排除运行态垃圾） ==="
rm -f $AR/opt/.layer2.version $AR/opt/.layer3.version
mkdir -p $AR/opt
tar -czf /data/local/tmp/layer2.tar.gz -C $AR opt/zbox opt/.layer2.version 2>/dev/null \
  || tar -czf /data/local/tmp/layer2.tar.gz -C $AR opt/zbox
echo "$VER" > /data/local/tmp/layer2.ver

echo "=== 3. 打 layer3 ==="
tar -czf /data/local/tmp/layer3.tar.gz -C $AR opt/zserver
echo "$VER" > /data/local/tmp/layer3.ver

echo "=== 4. 同步到工作区 ==="
cp /data/local/tmp/layer2.tar.gz $WS/layer2.tar.gz
cp /data/local/tmp/layer3.tar.gz $WS/layer3.tar.gz
cp /data/local/tmp/layer2.ver $WS/layer2.ver
cp /data/local/tmp/layer3.ver $WS/layer3.ver

echo "=== 5. 验证：tar 内 bridge.cjs 应含 respondToServerRequest ==="
tar -xzOf $WS/layer2.tar.gz opt/zbox/bin/bridge.cjs | grep -c respondToServerRequest
echo "=== 6. 验证：tar 内 zserver.sh 应含补丁标记与密钥行 ==="
tar -xzOf $WS/layer3.tar.gz opt/zserver/dist/entry-http.js | grep -c 'projectStorageHostId = "local"'
tar -xzOf $WS/layer3.tar.gz opt/zserver/bin/zserver.sh | grep -c ZCODE_CREDENTIAL_SECRET_FILE
ls -lh $WS/layer2.tar.gz $WS/layer3.tar.gz $WS/layer2.ver $WS/layer3.ver
echo "=== REPACK_DONE ver=$VER ==="
