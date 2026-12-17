#!/usr/bin/env python3
"""给 layer3 的 web 前端打 ZBox 必需的补丁（幂等）。

这些是 Android 壳跑起来必需的前端改动，官方 bundle 里没有，官方源码构建
也不会带。此前只记在 RECOVER.md 里靠手工改，换一版 web 就全丢，所以固化成脚本。

调用：python3 web-frontend-patch.py <web目录>

三件事（对应 RECOVER.md 5.2 / 5.3）：
  1. service:n,controller:r  → service:n,controller:void 0
     修归档：window-controller channel 在纯 web 下无实现，不置空会等 1000ms 超时。
  2. k=!!(i&&!t&&!r),A=r||k,j=  → k=!!(i&&!t&&!r),A=!0,j=
     窄屏渲染侧栏 toggle —— 少了它左侧栏按钮直接不出现。
  3. index.html 注入 <style id="zbox-browser-width">
     窄屏浏览器面板从 40% 加宽到 65%。

外加 4. 给 viewport 加 user-scalable=no，禁掉双指捏合缩放。

注意：每条都先查标记再改，重复执行安全。锚点找不到时**报错退出**，
不静默跳过 —— 静默跳过正是「补丁没打上却以为打上了」的根源。
"""
import sys, os, glob

MARK = "zbox-frontend-patch"

PATCHES = [
    # (名字, 查找, 替换, 是否必需)
    ("归档 window-controller",
     "service:n,controller:r},c,e,s",
     "service:n,controller:void 0},c,e,s", True),
    ("窄屏侧栏 toggle",
     "k=!!(i&&!t&&!r),A=r||k,j=",
     "k=!!(i&&!t&&!r),A=!0,j=", True),
]

STYLE_BLOCK = '''<style id="zbox-browser-width">
  @media (max-width: 767px) {
    /* 收起态保持原样 */
    #browser[style*="flex: 0 1 0px"] { flex-grow: 0 !important; }
    /* 展开态：面板从 40% 加宽到 65% */
    #browser:not([style*="flex: 0 1 0px"]) {
      flex-grow: 186 !important;
      flex-basis: 0px !important;
    }
  }
</style>
'''

VIEWPORT_OLD = '<meta name="viewport" content="width=device-width, initial-scale=1.0" />'
VIEWPORT_NEW = '<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />'


def patch_js(web):
    """对 web/assets/index-*.js 打两处替换。返回 (成功项, 失败项)。"""
    cands = sorted(glob.glob(os.path.join(web, "assets", "index-*.js")))
    if not cands:
        return [], ["找不到 web/assets/index-*.js"]
    # 入口 bundle 是最大的那个 index-*.js
    entry = max(cands, key=lambda p: os.path.getsize(p))
    s = open(entry, encoding="utf-8", errors="replace").read()
    orig_len = len(s)
    done, failed = [], []
    for name, old, new, required in PATCHES:
        if new in s:
            done.append(name + "（已打）")
            continue
        if old in s:
            s = s.replace(old, new, 1)
            done.append(name)
        elif required:
            failed.append(name + " 锚点未找到：" + old[:50])
    if s != open(entry, encoding="utf-8", errors="replace").read():
        open(entry, "w", encoding="utf-8").write(s)
    return done, failed, entry


def patch_html(web):
    """index.html：注入样式块 + 禁缩放。"""
    p = os.path.join(web, "index.html")
    if not os.path.isfile(p):
        return [], ["找不到 web/index.html"]
    s = open(p, encoding="utf-8", errors="replace").read()
    done, failed = [], []

    if 'id="zbox-browser-width"' in s:
        done.append("窄屏面板加宽（已打）")
    else:
        # 放在 </head> 前，确保晚于官方样式表加载
        idx = s.rfind("</head>")
        if idx < 0:
            failed.append("窄屏面板加宽：找不到 </head>")
        else:
            s = s[:idx] + STYLE_BLOCK + s[idx:]
            done.append("窄屏面板加宽")

    if "user-scalable=no" in s:
        done.append("禁双指缩放（已打）")
    elif VIEWPORT_OLD in s:
        s = s.replace(VIEWPORT_OLD, VIEWPORT_NEW, 1)
        done.append("禁双指缩放")
    else:
        failed.append("禁双指缩放：viewport 锚点未找到")

    open(p, "w", encoding="utf-8").write(s)
    return done, failed


def main():
    if len(sys.argv) < 2:
        print("用法: web-frontend-patch.py <web目录>")
        return 1
    web = sys.argv[1].rstrip("/")
    if not os.path.isdir(web):
        print("目录不存在: " + web)
        return 1

    r = patch_js(web)
    done1, failed1 = r[0], r[1]
    entry = r[2] if len(r) > 2 else ""
    done2, failed2 = patch_html(web)

    print("=== 前端补丁 ===")
    for d in done1 + done2:
        print("  ✓ " + d)
    for f in failed1 + failed2:
        print("  ✗ " + f)
    if entry:
        print("  入口 bundle: " + os.path.basename(entry))
    if failed1 or failed2:
        print("\n有补丁未打上 —— 中止（不产出残缺 layer3）")
        return 1
    print("全部补丁就位")
    return 0


if __name__ == "__main__":
    sys.exit(main())
