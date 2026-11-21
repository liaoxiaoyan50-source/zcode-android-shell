#!/system/bin/sh
# zserver 本机模式补丁 —— 对 layer3 产物 opt/zserver/dist/entry-http.js 的三处修改
#
# 背景：zserver 的 host 身份由 remote:server:<serverId> 推导，恒不等于 "local"。
# 官方桌面端靠先创建项目绕过；安卓壳单机场景下 UI 把本机识别为 "local"，
# 两边对不上，产生三类错误（同一根源）：
#   1. 添加工作目录 → project.host-offline
#   2. 发消息       → project.remote-project-required
#   3. 保存项目     → project.host-immutable / UI 报「此设备已从项目列表移除」
#
# 用法：sh zserver-local-host-patch.sh /path/to/rootfs
# 幂等：重复执行会跳过已打的补丁。
set -e
R="${1:-/data/data/com.zbox.shell/files/rootfs}"
F="$R/opt/zserver/dist/entry-http.js"
[ -f "$F" ] || { echo "找不到 $F"; exit 1; }

python3 - "$F" <<'PYEOF'
import sys
p = sys.argv[1]
s = open(p, encoding='utf-8', errors='replace').read()
applied = []

# ---------- 补丁 1：projectStorageHostId 收敛为 "local"（根源）----------
old = """const projectStorageHostId = remoteHostIdFromWorkspaceIdentity(
    buildServerRemoteWorkspaceIdentity({ serverId: options2.sourceServerId, workspacePath: "/" })
  );
  if (!projectStorageHostId) throw new Error("Invalid Source Server storage identity");"""
new = """// 单机部署（安卓壳/本机 server）：host 必须是 "local"。
// 原值由 remote:server:<serverId> 身份推导，恒不为 "local"，导致
// 设备列表投影永远为空（UI 报「此设备已从项目列表移除」）、
// prepareSession 强制要求 projectId（发消息报 remote-project-required）、
// 目录路由报 host-offline。三处症状同此根源，故在源头收敛为 local。
const projectStorageHostId = "local";"""
if old in s:
    s = s.replace(old, new, 1); applied.append("projectStorageHostId=local")
elif 'const projectStorageHostId = "local";' in s:
    applied.append("projectStorageHostId=local (已打)")

# ---------- 补丁 2：route() 把 ownerHostId/local 都视为本地 ----------
old2 = """  const route = async (hostId) => {
    if (!hostId || hostId === (options2.ownerHostId ?? "local")) return null;
    if (!options2.resolveHost) throw new Error("project.host-offline");
    return options2.resolveHost(hostId);
  };"""
new2 = """  const route = async (hostId) => {
    if (!hostId) return null;
    const owner = options2.ownerHostId ?? "local";
    if (hostId === "local" || hostId === owner) return null;
    if (!options2.resolveHost) throw new Error("project.host-offline");
    return options2.resolveHost(hostId);
  };"""
if old2 in s:
    s = s.replace(old2, new2, 1); applied.append("route 本地判定")
elif 'if (hostId === "local" || hostId === owner) return null;' in s:
    applied.append("route 本地判定 (已打)")

# ---------- 补丁 3：prepareSession 允许无项目走 draft ----------
old3 = """      const remoteOwner = Boolean(options2.ownerHostId && options2.ownerHostId !== "local");
      if (remoteOwner && !id3) throw new Error("project.remote-project-required");"""
new3 = """      const remoteOwner = false;"""
if old3 in s:
    s = s.replace(old3, new3, 1); applied.append("prepareSession 允许 draft")
elif 'const remoteOwner = false;' in s:
    applied.append("prepareSession 允许 draft (已打)")

# ---------- 补丁 4：saveProject 的 host 一致性判定 ----------
old4 = """      if (old && old.hostId !== hostId) throw new Error("project.cross-host-move");
      if (input2.hostId && input2.hostId !== hostId) throw new Error("project.host-immutable");"""
new4 = """      const isSameHost = (h) => h === hostId || h === "local" || hostId === "local";
      if (old && !isSameHost(old.hostId)) throw new Error("project.cross-host-move");
      if (input2.hostId && !isSameHost(input2.hostId)) throw new Error("project.host-immutable");"""
if old4 in s:
    s = s.replace(old4, new4, 1); applied.append("saveProject host 一致性")
elif 'const isSameHost = (h) => h === hostId' in s:
    applied.append("saveProject host 一致性 (已打)")

open(p, 'w', encoding='utf-8', errors='replace').write(s)
print("已应用补丁:", ", ".join(applied) if applied else "无")
PYEOF

echo "=== 语法校验 ==="
chroot "$R" /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin HOME=/root \
  /opt/zbox/node/bin/node --check /opt/zserver/dist/entry-http.js && echo "语法 OK"

echo "=== 同时确保 zserver.sh 设置工作区 ==="
ZS="$R/opt/zserver/bin/zserver.sh"
if [ -f "$ZS" ] && ! grep -q "ZCODE_SERVER_WORKSPACE" "$ZS"; then
  sed -i 's|^export ZCODE_WEB_STATIC_ROOT=.*|&\n# 缺省时 server 回退到 process.cwd()（/opt/zserver），导致目录选择器与发消息全挂\nexport ZCODE_SERVER_WORKSPACE=/workspace|' "$ZS"
  echo "已补 ZCODE_SERVER_WORKSPACE=/workspace"
else
  echo "ZCODE_SERVER_WORKSPACE 已设置"
fi
echo "=== 完成 ==="