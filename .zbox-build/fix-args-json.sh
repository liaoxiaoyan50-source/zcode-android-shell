#!/system/bin/sh
# 修复「草稿会话创建失败」：诊断 ARGS_JSON 引号剥离 + agent.sh 包装方案 + 重启验证
AR=/data/data/com.zbox.shell/files/rootfs
LOG=/data/data/com.zbox.shell/files/zserver.log

echo "=== 1. 修复前取证 ==="
PID=$(pgrep -f 'entry-[h]ttp' | head -1)
[ -n "$PID" ] && tr '\0' '\n' < /proc/$PID/environ 2>/dev/null | grep ARGS_JSON | cut -c1-120
grep -E "FAIL" "$LOG" | tail -2 | cut -c1-150

echo "=== 2. agent.sh 包装脚本 ==="
mkdir -p $AR/opt/zserver/bin
cat > $AR/opt/zserver/bin/agent.sh <<'EOF'
#!/bin/sh
exec /opt/zbox/node/bin/node /opt/zbox/runtime/zcode.cjs "$@"
EOF
chmod +x $AR/opt/zserver/bin/agent.sh

echo "=== 3. 改 zserver.sh（换 COMMAND、删 ARGS_JSON） ==="
sed -i 's|^export ZCODE_AGENT_SERVER_COMMAND=.*|export ZCODE_AGENT_SERVER_COMMAND=/opt/zserver/bin/agent.sh|' $AR/opt/zserver/bin/zserver.sh
sed -i '/^export ZCODE_AGENT_SERVER_ARGS_JSON/d' $AR/opt/zserver/bin/zserver.sh
grep -E "AGENT_SERVER" $AR/opt/zserver/bin/zserver.sh

echo "=== 4. 重启 zserver ==="
pkill -f 'entry-[h]ttp'
sleep 2
setsid sh -c "chroot $AR /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin HOME=/root TERM=xterm LANG=C.UTF-8 /opt/zserver/bin/zserver.sh > $LOG 2>&1" < /dev/null &
sleep 10

echo "=== 5. 验证 server-info ==="
/data/adb/ksu/bin/busybox wget -q -O- -T 4 http://127.0.0.1:3030/api/server-info 2>&1 | head -c 150

echo ""
echo "=== 6. 验证 agent.sh spawn（server 同款方式） ==="
timeout 8 chroot $AR /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin HOME=/root TERM=xterm LANG=C.UTF-8 ZCODE_DATA_BASE_DIR=/root/.zcode ZCODE_CREDENTIAL_SECRET_FILE=/root/.zcode/.zcode/v2/credential-secret /opt/zserver/bin/agent.sh > /data/local/tmp/agent-out3.txt 2>&1
head -c 200 /data/local/tmp/agent-out3.txt

echo ""
echo "=== 7. 重启 App ==="
am force-stop com.zbox.shell
sleep 1
am start -n com.zbox.shell/.MainActivity
echo "=== FIX_DONE ==="
