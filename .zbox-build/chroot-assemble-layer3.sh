#!/system/bin/sh
# 组装 layer3 v2：手动独立化 server（dist + 官方依赖 npm install + web dist）
. "$(dirname "$0")/_env.sh"

mountpoint -q "$R/dev"  || mount -o bind /dev "$R/dev"
mountpoint -q "$R/proc" || mount -t proc proc "$R/proc"
mountpoint -q "$R/sys"  || mount -t sysfs sys "$R/sys"
mountpoint -q "$R/src"  || mount -o bind "$SRC" "$R/src"

chroot "$R" /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  HOME=/root TERM=xterm DEBIAN_FRONTEND=noninteractive /bin/sh -c '
  set -e
  export PATH=/opt/zbox/node/bin:$PATH
  echo "=== 1. 骨架 ==="
  rm -rf /srvstage
  mkdir -p /srvstage/server/bin
  cp -r /src/ZCode-main/packages/server/dist /srvstage/server/dist
  mkdir -p /srvstage/server/web
  cp -r /src/ZCode-main/packages/web/dist/. /srvstage/server/web/

  echo "=== 2. package.json + 官方依赖安装 ==="
  cat > /srvstage/server/package.json <<"EOF"
{
  "name": "zserver",
  "private": true,
  "type": "module",
  "dependencies": {
    "@hono/node-server": "^1.19.11",
    "@hono/node-ws": "^1.3.0",
    "@lydell/node-pty-linux-arm64": "1.2.0-beta.10",
    "@napi-rs/keyring": "2.1.2",
    "axios": "^1.13.6",
    "hono": "^4.12.9",
    "node-forge": "^1.4.0",
    "node-pty": "^1.0.0",
    "ssh2": "^1.17.0",
    "undici": "^6.24.1",
    "ws": "^8.20.0",
    "yaml": "^2.9.0",
    "yauzl": "^3.3.0",
    "yazl": "^3.3.1"
  }
}
EOF
  cd /srvstage/server
  npm install --omit=dev --no-audit --no-fund 2>&1 | tail -3

  echo "=== 3. 关键依赖核验 ==="
  for m in hono @hono/node-server @hono/node-ws @napi-rs/keyring node-forge node-pty ws undici axios yaml yauzl yazl; do
    [ -d "node_modules/$m" ] && echo "OK $m" || echo "MISS $m"
  done

  echo "=== 4. 启动脚本 ==="
  cat > bin/zserver.sh <<"EOF"
#!/bin/sh
export PORT=3030
export ZCODE_SERVER_HOST=127.0.0.1
export ZCODE_WEB_STATIC_ROOT=/opt/zserver/web
export ZCODE_AGENT_SERVER_COMMAND=/opt/zbox/node/bin/node
# 注意：本行位于外层 chroot sh -c '...' 的单引号内，内层若再写单引号会被
# 宿主机 shell 直接剥掉，产物里变成 ARGS_JSON=[/opt/...,app-server,--stdio]
# （非法 JSON，agent 起不来）。改用转义双引号：外层单引号内 \" 是字面量，
# 写入文件后由 /bin/sh 解析得到合法 JSON。已用最小复现验证。
export ZCODE_AGENT_SERVER_ARGS_JSON="[\"/opt/zbox/runtime/zcode.cjs\",\"app-server\",\"--stdio\"]"
export ZCODE_DATA_BASE_DIR=/root/.zcode
export ZCODE_STORAGE_DIR=/root/.zcode/storage
export ZCODE_LOG_DIR=/root/.zcode/log
# 凭据是 enc:v2:env: 加密格式，缺这一行 agent 无法解密凭据 → provider registry
# 为空 → 所有 turn 以 prompt_failed 结束（缺失时 server 启动即报 CREDENTIAL_*）
export ZCODE_CREDENTIAL_SECRET_FILE=/root/.zcode/.zcode/v2/credential-secret
export HOME=/root
export LANG=C.UTF-8
export TERM=xterm-256color
mkdir -p "$ZCODE_STORAGE_DIR" "$ZCODE_LOG_DIR"
cd /opt/zserver
exec /opt/zbox/node/bin/node /opt/zserver/dist/entry-http.js
EOF
  chmod +x bin/zserver.sh

  echo "=== 5. 打包 opt/zserver 层 ==="
  mkdir -p /srvstage/opt
  mv /srvstage/server /srvstage/opt/zserver
  cd /srvstage
  # 瘦身（理由同 repack-layer23.sh 第 3 步）：sourcemap 与 win32/darwin 预编译
  # 手机端一律用不到，是 57MB→26MB / 275MB→121MB 的主要构成。
  #
  # 引号必须用双引号：本段整体位于外层 `sh -c "..."` 的单引号内，内层再写单引号
  # 会被宿主机 shell 剥掉（与第 60 行 ARGS_JSON 是同一个坑）。实测被剥掉后
  # `--exclude=opt/.../*.map` 会先做路径名展开，能否正确排除取决于 cwd 下 glob
  # 是否命中 —— 靠巧合成立。双引号在外层单引号内是字面量，能原样传给内层 tar。
  tar -czf /src/ZCode-main/layer3.tar.gz \
    --exclude="*.map" \
    --exclude="opt/zserver/node_modules/node-pty/prebuilds/win32-*" \
    --exclude="opt/zserver/node_modules/node-pty/prebuilds/darwin-*" \
    --exclude="*.pdb" \
    opt/zserver
  ls -lh /src/ZCode-main/layer3.tar.gz
  # 清单可读性前置 + 反向断言 + 正向断言（与 repack-layer23.sh 保持对称）。
  # 正向断言 grep -q 天然不会假绿（读不到就失败），但反向断言必须先证明能列清单。
  L3LIST=$(tar -tzf /src/ZCode-main/layer3.tar.gz 2>/dev/null | wc -l)
  [ "${L3LIST:-0}" -ge 100 ] || { echo "FAIL: 读不出 layer3 清单（条目=$L3LIST）"; exit 1; }
  for pat in "\.map$" "node-pty/prebuilds/win32" "node-pty/prebuilds/darwin" "\.pdb$"; do
    n=$(tar -tzf /src/ZCode-main/layer3.tar.gz | grep -cE "$pat" || true)
    [ "${n:-0}" = "0" ] || { echo "FAIL: 仍含应排除项 $pat（$n 个）"; exit 1; }
  done
  for need in node-pty/prebuilds/linux-arm64/pty.node web/index.html dist/entry-http.js; do
    tar -tzf /src/ZCode-main/layer3.tar.gz | grep -q "$need" \
      || { echo "FAIL: layer3 缺少必需项 $need（瘦身删过头）"; exit 1; }
  done
  echo "=== ASSEMBLE_DONE ==="
'
echo "=== HOST_DONE ==="
