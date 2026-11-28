#!/system/bin/sh
# layer2/layer3 回灌重打包（版本戳机制）：
#   layer2 = 当前设备 rootfs 的 /opt/zbox（node + runtime）
#   layer3 = 当前设备 rootfs 的 /opt/zserver（已打本机模式补丁）+ 最新 zserver.sh
# 注：32123 bridge 与自带前端已于 2026-11-28 移除。老设备 opt/zbox/bin/ 下的
#     bridge.cjs / zbox-bridge.sh 不会自动消失（tar -xzf 只覆盖同名文件、不删文件），
#     所以打包前必须显式删掉，否则残留会被原样打进分发包。
# 产物：$WS/layer2.tar.gz、layer3.tar.gz、layer2.ver、layer3.ver（ver 内容 =
# 打包时间戳，zboot.sh 比对不一致即强制重装）
AR=/data/data/com.zbox.shell/files/rootfs
WS=/storage/emulated/0/Zcode
TMP=/data/local/tmp
VER=$(date +%Y%m%d%H%M%S)

set -e

echo "=== 1. 检查根文件系统 + 清掉已废弃的 bridge 残留 ==="
[ -f $AR/opt/zbox/runtime/zcode.cjs ] || { echo "缺少 $AR/opt/zbox/runtime/zcode.cjs"; exit 1; }
rm -f $AR/opt/zbox/bin/bridge.cjs $AR/opt/zbox/bin/zbox-bridge.sh

echo "=== 2. 打 layer2（排除运行态垃圾） ==="
rm -f $AR/opt/.layer2.version $AR/opt/.layer3.version
mkdir -p $AR/opt
tar -czf $TMP/layer2.tar.gz -C $AR opt/zbox opt/.layer2.version 2>/dev/null \
  || tar -czf $TMP/layer2.tar.gz -C $AR opt/zbox
echo "$VER" > $TMP/layer2.ver

echo "=== 3. 打 layer3 ==="
tar -czf $TMP/layer3.tar.gz -C $AR opt/zserver
echo "$VER" > $TMP/layer3.ver

echo "=== 4. 先验证临时产物（失败则中止，绝不覆盖工作区里的旧包） ==="
# 硬门禁：任何一条不满足直接 exit 1。原先这里写成 `grep -c ... || true`，
# 恒返回成功，等于没验。
tar -tzf $TMP/layer2.tar.gz | grep -q 'opt/zbox/runtime/zcode.cjs' \
  || { echo "FAIL: layer2 内缺 runtime/zcode.cjs"; exit 1; }
if tar -tzf $TMP/layer2.tar.gz | grep -q 'opt/zbox/bin/bridge'; then
  echo "FAIL: layer2 内仍含已废弃的 bridge"; exit 1
fi
tar -xzOf $TMP/layer3.tar.gz opt/zserver/dist/entry-http.js \
  | grep -q 'projectStorageHostId = "local"' \
  || { echo "FAIL: layer3 的 entry-http.js 缺本机模式补丁"; exit 1; }
tar -xzOf $TMP/layer3.tar.gz opt/zserver/bin/zserver.sh \
  | grep -q ZCODE_CREDENTIAL_SECRET_FILE \
  || { echo "FAIL: layer3 的 zserver.sh 缺 credential-secret 配置"; exit 1; }
echo "PRODUCTS_OK"

echo "=== 5. 同步到工作区 ==="
cp $TMP/layer2.tar.gz $WS/layer2.tar.gz
cp $TMP/layer3.tar.gz $WS/layer3.tar.gz
cp $TMP/layer2.ver $WS/layer2.ver
cp $TMP/layer3.ver $WS/layer3.ver
ls -lh $WS/layer2.tar.gz $WS/layer3.tar.gz $WS/layer2.ver $WS/layer3.ver
echo "=== REPACK_DONE ver=$VER ==="
