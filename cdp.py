#!/usr/bin/env python3
"""CDP 客户端：通过 abstract unix socket 直连 WebView devtools。

用法:
  python3 cdp.py list                 # 列出可调试页面 (/json)
  python3 cdp.py eval '<js>'          # 在页面执行 JS 并打印结果
"""
import json
import os
import socket
import sys
import time

def _discover_socket(pkg=None):
    """自动发现 WebView devtools abstract socket 名。

    壳重启后 PID 会变，socket 名形如 @webview_devtools_remote_<pid>，
    写死必然连不上。这里扫 /proc/net/unix。

    关键：socket 名里的数字就是**进程 pid**。同一台设备上可能同时开着多个
    WebView —— 实测踩过：ai.zcodeshell 也开着 WebView（server 3.17.1），
    被当成 ZBox 的 4.0.0 页面来诊断，导致「页面停在 17800」这类错误结论。
    因此必须按包名过滤，默认只认 com.zbox.shell 的 pid。
    """
    pkg = pkg or os.environ.get("ZBOX_PKG", "com.zbox.shell")
    pids = set()
    for d in os.listdir("/proc"):
        if not d.isdigit():
            continue
        try:
            with open("/proc/%s/cmdline" % d, "rb") as f:
                cmd = f.read().decode("utf-8", "replace").replace("\0", " ")
        except Exception:
            continue
        if pkg in cmd:
            pids.add(d)
    try:
        with open("/proc/net/unix", "r") as f:
            for line in f:
                if "webview_devtools_remote_" not in line:
                    continue
                name = line.strip().split()[-1]
                if not name.startswith("@"):
                    continue
                pid = name.rsplit("_", 1)[-1]
                # 有 pid 列表时只认自己的；列表为空（App 未运行）则不返回任何东西
                if pids and pid not in pids:
                    continue
                if not pids:
                    return None
                sock = "\0" + name[1:]
                # 只做「能连上」的粗筛，连不上就跳过该条目继续找下一个。
                # 注意不能因为探测失败就放弃整个 socket：devtools 的 abstract
                # socket 允许连上后不立刻响应，探测本身可能超时，
                # 但真正的 /json 请求（下面的 http_get）照样能成功。
                if _socket_alive(sock) or _socket_exists_only(sock):
                    return sock
    except Exception:
        pass
    return None


def _socket_exists_only(path):
    """是否存在同名 abstract socket（不做读写，只判断内核里有这条绑定）。"""
    try:
        with open("/proc/net/unix", "r") as f:
            want = path.lstrip("\0")
            for line in f:
                if line.rstrip().endswith("@" + want):
                    return True
    except Exception:
        pass
    return False


def _socket_alive(path):
    """试探 unix socket 是否可连（用于过滤 /proc/net/unix 里的残留条目）。"""
    try:
        t = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        t.settimeout(1.0)
        t.connect(path)
        t.close()
        return True
    except Exception:
        return False


SOCK_NAME = _discover_socket()


def _require_socket():
    if SOCK_NAME is None:
        print("找不到 %s 的 WebView devtools socket（App 可能没在运行）。\n"
              "  先确认：pgrep -f com.zbox.shell\n"
              "  注意：本工具只连自己的包，避免误连设备上其它 WebView。"
              % os.environ.get("ZBOX_PKG", "com.zbox.shell"), file=sys.stderr)
        sys.exit(2)
    return SOCK_NAME


def http_get(sock_path, path, retries=6):
    """对 devtools unix socket 发一个最小 HTTP/1.1 GET。

    devtools 的 abstract socket 一次只接受一个连接，前一个没完全释放时会
    返回 EAGAIN（BlockingIOError: [Errno 11]）。实测连着查状态时经常撞上，
    这里做有限重试，避免把「连接忙」误判成「页面挂了」。
    """
    last = None
    for attempt in range(retries):
        s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        s.settimeout(10)
        try:
            s.connect(sock_path)
            break
        except (BlockingIOError, OSError) as e:
            last = e
            s.close()
            if attempt == retries - 1:
                raise
            time.sleep(0.5 * (attempt + 1))
    req = (
        f"GET {path} HTTP/1.1\r\n"
        "Host: localhost\r\n"
        "Connection: close\r\n\r\n"
    )
    s.sendall(req.encode())
    chunks = []
    while True:
        try:
            b = s.recv(65536)
        except socket.timeout:
            break
        if not b:
            break
        chunks.append(b)
    s.close()
    raw = b"".join(chunks)
    # 去掉 HTTP 头
    idx = raw.find(b"\r\n\r\n")
    return raw[idx + 4:] if idx >= 0 else raw


def ws_connect(sock_path, ws_path):
    """极简 WebSocket 握手（CDP 只需文本帧）。"""
    import base64
    import os

    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(30)
    s.connect(sock_path)
    key = base64.b64encode(os.urandom(16)).decode()
    req = (
        f"GET {ws_path} HTTP/1.1\r\n"
        "Host: localhost\r\n"
        "Upgrade: websocket\r\n"
        "Connection: Upgrade\r\n"
        f"Sec-WebSocket-Key: {key}\r\n"
        "Sec-WebSocket-Version: 13\r\n\r\n"
    )
    s.sendall(req.encode())
    buf = b""
    while b"\r\n\r\n" not in buf:
        buf += s.recv(4096)
    if b"101" not in buf.split(b"\r\n")[0]:
        raise RuntimeError("handshake failed: " + buf[:200].decode("utf-8", "replace"))
    return s


def ws_send(s, text):
    """发送一个带掩码的文本帧。"""
    import os

    payload = text.encode()
    mask = os.urandom(4)
    masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
    n = len(payload)
    if n < 126:
        header = bytes([0x81, 0x80 | n])
    elif n < 65536:
        header = bytes([0x81, 0x80 | 126]) + n.to_bytes(2, "big")
    else:
        header = bytes([0x81, 0x80 | 127]) + n.to_bytes(8, "big")
    s.sendall(header + mask + masked)


def ws_recv(s):
    """读一个帧，返回文本（忽略 ping 等控制帧）。"""
    def read_exact(n):
        out = b""
        while len(out) < n:
            b = s.recv(n - len(out))
            if not b:
                raise RuntimeError("connection closed")
            out += b
        return out

    while True:
        h = read_exact(2)
        opcode = h[0] & 0x0F
        masked = h[1] & 0x80
        ln = h[1] & 0x7F
        if ln == 126:
            ln = int.from_bytes(read_exact(2), "big")
        elif ln == 127:
            ln = int.from_bytes(read_exact(8), "big")
        mk = read_exact(4) if masked else None
        data = read_exact(ln) if ln else b""
        if mk:
            data = bytes(b ^ mk[i % 4] for i, b in enumerate(data))
        if opcode == 0x1:
            return data.decode("utf-8", "replace")
        if opcode == 0x8:
            raise RuntimeError("server closed")
        # 其它帧（ping/pong/binary）跳过


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 1
    cmd = sys.argv[1]

    if cmd == "list":
        body = http_get(_require_socket(), "/json")
        pages = json.loads(body.decode("utf-8", "replace"))
        for p in pages:
            print(f"{p.get('type'):10} {p.get('title')!r}")
            print(f"  url  = {p.get('url')}")
            print(f"  ws   = {p.get('webSocketDebuggerUrl')}")
        return 0

    if cmd == "eval":
        js = sys.argv[2]
        body = http_get(_require_socket(), "/json")
        pages = json.loads(body.decode("utf-8", "replace"))
        target = next((p for p in pages if p.get("type") == "page"), None)
        if not target:
            print("no page target", file=sys.stderr)
            return 1
        # webSocketDebuggerUrl 形如 ws://localhost:9222/devtools/page/<id>
        ws_path = target["webSocketDebuggerUrl"].split("localhost", 1)[1]
        ws_path = ws_path[ws_path.find("/"):]
        s = ws_connect(SOCK_NAME, ws_path)
        ws_send(s, json.dumps({
            "id": 1,
            "method": "Runtime.evaluate",
            "params": {
                "expression": js,
                "returnByValue": True,
                "awaitPromise": True,
            },
        }))
        while True:
            msg = json.loads(ws_recv(s))
            if msg.get("id") == 1:
                res = msg.get("result", {})
                if "exceptionDetails" in res:
                    print("EXCEPTION:", json.dumps(res["exceptionDetails"], ensure_ascii=False))
                else:
                    val = res.get("result", {}).get("value")
                    print(json.dumps(val, ensure_ascii=False, indent=2)
                          if not isinstance(val, str) else val)
                s.close()
                return 0
        return 0

    print("unknown command", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
