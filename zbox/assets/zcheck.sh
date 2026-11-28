#!/system/bin/sh
# 环境自检：root 权限 / Layer1 / Layer2 状态
id
echo ---
[ -f %R%/etc/os-release ] && echo L1_OK || echo L1_MISSING
[ -f %R%/opt/zbox/runtime/zcode.cjs ] && echo L2_OK || echo L2_MISSING
