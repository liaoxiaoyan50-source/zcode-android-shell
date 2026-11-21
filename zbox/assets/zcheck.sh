#!/system/bin/sh
# 环境自检：root 权限 / Layer1 / Layer2 / bridge 状态
id
echo ---
[ -f %R%/etc/os-release ] && echo L1_OK || echo L1_MISSING
[ -f %R%/opt/zbox/bin/zbox-bridge.sh ] && echo L2_OK || echo L2_MISSING
# 注意：实际进程名是 bridge.cjs，原先写 bridge.js 永远匹配不到
pgrep -f "bridge[.]cjs" >/dev/null 2>&1 && echo BRIDGE_UP || echo BRIDGE_DOWN
