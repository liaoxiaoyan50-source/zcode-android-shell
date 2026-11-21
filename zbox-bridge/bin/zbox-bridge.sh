#!/bin/sh
# ZBox bridge launcher — chroot 入口（由 APK 通过 su -c chroot 拉起）
# 环境变量可覆盖：ZBOX_WORKSPACE / ZBOX_BRIDGE_PORT / ZBOX_DATA_DIR
export ZBOX_WORKSPACE="${ZBOX_WORKSPACE:-/workspace}"
export ZBOX_BRIDGE_PORT="${ZBOX_BRIDGE_PORT:-32123}"
export ZCODE_DATA_BASE_DIR="${ZCODE_DATA_BASE_DIR:-/root/.zcode}"
export ZCODE_STORAGE_DIR="${ZCODE_STORAGE_DIR:-/root/.zcode/storage}"
export ZCODE_LOG_DIR="${ZCODE_LOG_DIR:-/root/.zcode/log}"
# 凭据是 enc:v2:env: 加密格式，缺这一项 agent 无法解密 → provider registry 为空
# → model.available=[] → 所有 turn 以 prompt_failed 结束。官方 zserver.sh 同样设置此项。
export ZCODE_CREDENTIAL_SECRET_FILE="${ZCODE_CREDENTIAL_SECRET_FILE:-$ZCODE_DATA_BASE_DIR/.zcode/v2/credential-secret}"
export HOME=/root
export LANG=C.UTF-8
export TERM=xterm-256color
mkdir -p "$ZCODE_STORAGE_DIR" "$ZCODE_LOG_DIR" "$ZBOX_WORKSPACE"
exec /opt/zbox/node/bin/node /opt/zbox/bin/bridge.cjs
