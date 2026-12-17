#!/usr/bin/env python3
"""生成/修正 layer3 的 /opt/zserver/bin/zserver.sh（幂等）。

为什么单独一个脚本：这几个环境变量漏一个，表现都是「UI 里选不了项目 / 发消息
全挂」，但日志里看不出因果，极易误判成 server 版本问题。

必须有（见 RECOVER.md 5.4）：
  ZCODE_SERVER_ID=local           —— serverId 当 ownerHostId；chroot hostname=
                                     localhost 会被当成「远程项目」
  ZCODE_SERVER_WORKSPACE=/workspace —— 不设会回退 process.cwd()=/opt/zserver，
                                     目录选择器与发消息直接失效
  ZCODE_CREDENTIAL_SECRET_FILE    —— 凭据是 enc:v2:env: 加密，缺了 agent 解不开，
                                     provider registry 为空，所有 turn prompt_failed
  ZCODE_AGENT_SERVER_ARGS_JSON    —— agent 以 stdio 子进程方式拉起

用法：python3 make-zserver-sh.py <layer3 解包目录>   （即含 opt/zserver 的目录）
"""
import sys, os, stat

CONTENT = '''#!/bin/sh
export PORT=3030
export ZCODE_SERVER_HOST=127.0.0.1
export ZCODE_WEB_STATIC_ROOT=/opt/zserver/web
# serverId 直接当 ownerHostId 用。chroot 内 hostname=localhost，不写这条
# 会被判成「远程项目」，表现为选目录报 host-offline。
export ZCODE_SERVER_ID=local
# 不设会回退 process.cwd()（/opt/zserver）→「选择项目」列不出文件夹、
# 发消息报错。必须显式指向挂进 rootfs 的手机存储。
export ZCODE_SERVER_WORKSPACE=/workspace
export ZCODE_AGENT_SERVER_COMMAND=/opt/zbox/node/bin/node
export ZCODE_AGENT_SERVER_ARGS_JSON="[\\"/opt/zbox/runtime/zcode.cjs\\",\\"app-server\\",\\"--stdio\\"]"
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
'''

REQUIRED = [
    "ZCODE_SERVER_ID=local",
    "ZCODE_SERVER_WORKSPACE=/workspace",
    "ZCODE_CREDENTIAL_SECRET_FILE",
    "ZCODE_AGENT_SERVER_ARGS_JSON",
    "ZCODE_WEB_STATIC_ROOT",
]


def main():
    if len(sys.argv) < 2:
        print("用法: make-zserver-sh.py <layer3 目录>")
        return 1
    root = sys.argv[1].rstrip("/")
    p = os.path.join(root, "opt", "zserver", "bin", "zserver.sh")
    if not os.path.isdir(os.path.join(root, "opt", "zserver")):
        print("目录里没有 opt/zserver: " + root)
        return 1

    os.makedirs(os.path.dirname(p), exist_ok=True)
    # 已存在且变量齐全则不动，避免覆盖手工调整过的内容
    if os.path.isfile(p):
        cur = open(p, encoding="utf-8").read()
        missing = [k for k in REQUIRED if k not in cur]
        if not missing:
            print("zserver.sh 变量齐全，跳过")
            return 0
        print("zserver.sh 缺: " + ", ".join(missing) + " → 重写")
    else:
        print("zserver.sh 不存在 → 生成")

    open(p, "w", encoding="utf-8").write(CONTENT)
    os.chmod(p, os.stat(p).st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)

    # 写后自检
    cur = open(p, encoding="utf-8").read()
    bad = [k for k in REQUIRED if k not in cur]
    if bad:
        print("自检失败，仍缺: " + ", ".join(bad))
        return 1
    print("zserver.sh 已就位，%d 个必需变量齐全" % len(REQUIRED))
    return 0


if __name__ == "__main__":
    sys.exit(main())
