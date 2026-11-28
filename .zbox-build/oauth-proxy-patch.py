#!/usr/bin/env python3
"""给 layer3 的 entry-http.js 注入 OAuth 代理路由。

问题：官方 web 前端用相对路径请求 /api/v1/oauth/cli/init 等接口，
但本地 zserver 没有这些路由（它们只在远程 zcode.z.ai 上），于是 404，
表现为「点授权登录后走不到授权流程 / 登录永远完不成」。

方案：在 static fallback 之前注册 /api/v1/oauth/* 的转发，
把请求原样代理到 https://zcode.z.ai 并把响应（含 CORS 头）带回。

幂等：已打过则跳过。
用法：python3 oauth-proxy-patch.py /path/to/entry-http.js
"""
import sys, os

MARK = "/* zbox-oauth-proxy */"

SNIPPET = MARK + r"""
  app.all("/api/v1/oauth/*", async (c) => {
    const upstream = "https://zcode.z.ai" + new URL(c.req.url).pathname
      + (new URL(c.req.url).search || "");
    const headers = new Headers();
    for (const [k, v] of c.req.raw.headers) {
      if (k.toLowerCase() === "host") continue;
      headers.set(k, v);
    }
    let body;
    if (c.req.method !== "GET" && c.req.method !== "HEAD") {
      body = await c.req.arrayBuffer();
    }
    try {
      const r = await fetch(upstream, { method: c.req.method, headers, body });
      const out = new Headers();
      const ct = r.headers.get("content-type");
      if (ct) out.set("content-type", ct);
      out.set("access-control-allow-origin", "*");
      out.set("access-control-allow-headers", "*");
      out.set("access-control-allow-methods", "GET,POST,OPTIONS");
      return new Response(await r.arrayBuffer(), { status: r.status, headers: out });
    } catch (e) {
      return c.json({ ok: false, error: "zbox-oauth-proxy: " + String(e) }, 502);
    }
  });
"""

ANCHOR = '  if (options2.staticRoot?.trim()) {\n'

def main():
    if len(sys.argv) < 2:
        print("用法: oauth-proxy-patch.py <entry-http.js>"); return 1
    p = sys.argv[1]
    if not os.path.isfile(p):
        print("找不到文件: " + p); return 1
    s = open(p, encoding="utf-8", errors="replace").read()
    if MARK in s:
        print("已打过补丁，跳过"); return 0
    if ANCHOR not in s:
        print("找不到锚点（staticRoot 段），中止"); return 1
    s = s.replace(ANCHOR, SNIPPET + ANCHOR, 1)
    open(p, "w", encoding="utf-8").write(s)
    print("已注入 OAuth 代理路由")
    return 0

if __name__ == "__main__":
    sys.exit(main())
