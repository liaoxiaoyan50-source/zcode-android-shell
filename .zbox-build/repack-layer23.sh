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
# 版本戳文件名是 opt/.layer2.ver / opt/.layer3.ver（zboot.sh: INSTALLED=$R/opt/.$1，
# $1 即 layer2.ver / layer3.ver）。这里原写成 .layer2.version / .layer3.version，
# 多了个 "sion" —— 于是 rm 删的是不存在的文件、tar 打进来的是不存在的文件，
# 而真正在用的 .layer2.ver 从来没被清过。后果不只是「打不进新戳」：
# Java 侧 applyCachePolicy 读 .layer3.ver，若这里把旧戳打进 layer2，
# 换层后判据不变 → 不清 WebView 缓存 → 拿到上一版 bundle 对应的旧缓存。
rm -f $AR/opt/.layer2.ver $AR/opt/.layer3.ver
mkdir -p $AR/opt
# 只打 opt/zbox：版本戳已在上一行删掉，不该（也不可能）打进 layer2。
# 原先这里写成 `tar ... opt/zbox opt/.layer2.version || tar ... opt/zbox`，
# 两条路径里第一条必然因为文件不存在而失败、永远走第二条 —— 是段死分支。
tar -czf $TMP/layer2.tar.gz -C $AR opt/zbox
echo "$VER" > $TMP/layer2.ver

echo "=== 3. 打 layer3 ==="
# 瘦身：排除手机端用不到的文件（实测压缩包 57MB→26MB，解压 275MB→121MB）
#   *.map  —— sourcemap。全层 2229 个：2197 个在 web/assets，另 32 个散在
#             node_modules（@hono/node-forge/axios/agent-base/https-proxy-agent/node-pty）。
#             entry-http.js 里对 .map 只有 MIME 映射表一处引用，没有代码主动
#             加载；浏览器仅在 devtools 打开时才拉，手机上永远用不到。
#             **必须全层排除（--exclude='*.map'），不能只写 web/assets 与 dist 两条**：
#             实测只写那两条会残留 32 个，正好撞上下面断言里的 '\.map$'，出包必失败。
#   win32-*/darwin-* 预编译 —— node-pty 按 prebuilds/${platform}-${arch} 取模块
#             （见 node-pty/lib/utils.js），Android 只命中 linux-arm64；win32 目录
#             里还带 10 个 .pdb 调试符号。实测删后 pty.spawn 正常（exit 0、有输出）。
tar -czf $TMP/layer3.tar.gz \
  --exclude='*.map' \
  --exclude='opt/zserver/node_modules/node-pty/prebuilds/win32-*' \
  --exclude='opt/zserver/node_modules/node-pty/prebuilds/darwin-*' \
  --exclude='*.pdb' \
  -C $AR opt/zserver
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
# 瘦身反向断言：必须「先证明能列出清单」再判 0，否则 tar 读坏时 grep 照样得 0，
# 是假绿（与 make-dist.sh 里同类问题的修法一致）。
L3LIST=$(tar -tzf $TMP/layer3.tar.gz 2>/dev/null | wc -l)
if [ "${L3LIST:-0}" -lt 100 ]; then
  echo "FAIL: 读不出 layer3 清单（条目数=$L3LIST，假绿风险）"; exit 1
fi
for pat in '\.map$' 'node-pty/prebuilds/win32' 'node-pty/prebuilds/darwin' '\.pdb$'; do
  n=$(tar -tzf $TMP/layer3.tar.gz | grep -cE "$pat" || true)
  if [ "${n:-0}" != "0" ]; then echo "FAIL: layer3 仍含应排除项 $pat（$n 个）"; exit 1; fi
done
# 正向断言：瘦身不能把真正要用的东西删掉（linux-arm64 原生模块 + pty 入口）
for need in 'node-pty/prebuilds/linux-arm64/pty.node' 'web/index.html' 'dist/entry-http.js'; do
  tar -tzf $TMP/layer3.tar.gz | grep -q "$need" \
    || { echo "FAIL: layer3 缺少必需项 $need（瘦身删过头）"; exit 1; }
done
echo "PRODUCTS_OK"

echo "=== 5. 同步到工作区 ==="
cp $TMP/layer2.tar.gz $WS/layer2.tar.gz
cp $TMP/layer3.tar.gz $WS/layer3.tar.gz
cp $TMP/layer2.ver $WS/layer2.ver
cp $TMP/layer3.ver $WS/layer3.ver
ls -lh $WS/layer2.tar.gz $WS/layer3.tar.gz $WS/layer2.ver $WS/layer3.ver
echo "=== REPACK_DONE ver=$VER ==="
