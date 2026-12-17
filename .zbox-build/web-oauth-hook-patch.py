#!/usr/bin/env python3
"""给 layer3 的 web bundle 注入 window.__zboxOAuthHandler 钩子。

背景：
  纯 web 构建的 platform 对象里 onOAuthCallback 是空实现：
      onOAuthCallback:()=>()=>{},
  桌面版靠系统协议处理把 zcode://oauth/callback 转给 renderer；
  Android 壳是 WebView，zcode:// scheme 打不开（ERR_UNKNOWN_URL_SCHEME），
  所以壳侧 MainActivity.shouldOverrideUrlLoading 拦下回调 URL，
  重载本地 UI 后轮询调用 window.__zboxOAuthHandler(url)，把原始回调
  交给前端 oauthService.handleCallback 去换 token。

  本补丁就负责让那个钩子存在：把空实现替换为「注册到 window」的实现。

用法：python3 web-oauth-hook-patch.py <web/assets/index-*.js>
幂等：已打过则跳过。
"""
import sys, os, glob

MARK = "/*zbox-oauth-hook*/"

# 原串（4.2.x 实测形态，注意是模板串反引号不是普通引号）
OLD = "onOAuthCallback:()=>()=>{},"
# 替换：保持函数签名 onOAuthCallback(cb) => unregister，同时把 cb 挂到 window，
# 并把注册的 cb 存起来供钩子调用。壳侧只认 window.__zboxOAuthHandler(url)。
NEW = (MARK +
       "onOAuthCallback:e=>{"
       "window.__zboxOAuthHandler=function(u){"
       "try{return e(u)}catch(err){console.error('[zbox] oauth handler error',err)}};"
       "return()=>{try{delete window.__zboxOAuthHandler}catch(_){}}}," 
       )


def main():
    if len(sys.argv) < 2:
        print("用法: web-oauth-hook-patch.py <index-*.js>")
        return 1
    p = sys.argv[1]
    if not os.path.isfile(p):
        print("找不到文件: " + p)
        return 1
    s = open(p, encoding="utf-8", errors="replace").read()
    if MARK in s:
        print("已打过补丁，跳过")
        return 0
    n = s.count(OLD)
    if n == 0:
        print("找不到锚点 onOAuthCallback:()=>()=>{}, —— 中止")
        return 1
    if n > 1:
        print(f"警告：锚点出现 {n} 次，只替换第 1 处")
    s = s.replace(OLD, NEW, 1)
    open(p, "w", encoding="utf-8").write(s)
    print(f"已注入 __zboxOAuthHandler 钩子（替换 {1}/{n} 处）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
