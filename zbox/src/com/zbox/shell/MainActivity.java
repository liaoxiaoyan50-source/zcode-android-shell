package com.zbox.shell;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.net.URL;

/**
 * ZBox — ZCode 安卓壳。
 * 引导流程：root 检查 → 解压 Layer1(ubuntu rootfs, APK assets) → Layer2(node+zcode+bridge)
 *           → Layer3(官方 server+web UI，带版本戳自动重装)
 *           → root 挂载 + chroot 拉起官方 server 与 bridge.cjs → WebView 打开官方 UI。
 * 侧边栏切换：音量上键 —— 向 WebView 派发 Ctrl+B，
 *             走官方 UI 的 toggleSidebar 快捷键处理器（CmdOrCtrl+b 全局绑定）。
 */
public class MainActivity extends Activity {
    static final String TAG = "ZBox";
    /** 端口等取 assets/zbox.conf，避免 4 处各自写死导致静默失配 */
    int BRIDGE_PORT = 32123;
    int ZSERVER_PORT = 3030;
    String WORKSPACE_SRC = "/storage/emulated/0/Zcode";
    /** 单个 su 脚本的执行上限，超时即销毁进程 */
    static final long SU_TIMEOUT_MS = 300_000L;

    /** bridge 鉴权 token：App 随机生成，随引导注入 bridge 环境 + WebView URL */
    String bridgeToken;

    File filesDir, rootfsDir;
    FrameLayout root;
    TextView status;
    WebView web;
    Handler ui;
    /** 当前加载的本地端口（3030 官方 UI），供 OAuth 回调补发时拼 URL */
    int loadedPort = 0;
    /** 待交付的 zcode:// OAuth 回调 URL（页面导航销毁钩子时暂存，重载后补发） */
    String pendingOAuthCallback;
    /** 补发重试计数：本地 UI 的 React useEffect 注册钩子可能晚于 onPageFinished */
    int oauthRetries = 0;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        filesDir = getFilesDir();
        rootfsDir = new File(filesDir, "rootfs");
        ui = new Handler(Looper.getMainLooper());
        loadConfig();
        try { bridgeToken = ensureBridgeToken(); } catch (Exception e) { fail("token 生成失败: " + e); }

        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF101418);
        status = new TextView(this);
        status.setTextColor(0xFF9BE49B);
        status.setTextSize(13);
        status.setTypeface(Typeface.MONOSPACE);
        status.setPadding(40, 80, 40, 40);
        root.addView(status, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        log("ZBox v0.1 启动…");

        new Thread(this::bootstrap).start();
    }

    void log(final String s) {
        Log.i(TAG, s);
        ui.post(() -> status.append("\n" + s));
    }

    // ---------- root 执行 ----------

    String su(String scriptPath) throws Exception {
        Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "sh " + scriptPath});
        // 原实现先 readAll(stdout) 再 readAll(stderr)：若子进程 stderr 写满 64KB 管道
        // 缓冲就会阻塞，stdout 永不 EOF，双方互等 → App 永久卡在启动日志上。
        // 改为并发读取两路流。
        final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Thread errThread = new Thread(() -> {
            try (InputStream es = p.getErrorStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = es.read(buf)) > 0) errBuf.write(buf, 0, n);
            } catch (Exception ignored) {}
        });
        errThread.setDaemon(true);
        errThread.start();
        byte[] out = readAll(p.getInputStream());
        // 给 waitFor 设上限，避免 su 卡死时无限等待
        final Process proc = p;
        Thread timeoutThread = new Thread(() -> {
            try { Thread.sleep(SU_TIMEOUT_MS); proc.destroy(); } catch (Exception ignored) {}
        });
        timeoutThread.setDaemon(true);
        timeoutThread.start();
        int code = p.waitFor();
        try { errThread.join(2000); } catch (InterruptedException ignored) {}
        String err = new String(errBuf.toByteArray(), StandardCharsets.UTF_8);
        String outStr = new String(out, StandardCharsets.UTF_8);
        if (code != 0 && outStr.isEmpty() && err.isEmpty()) {
            return "exit=" + code + "\n(超时或被终止，无输出)";
        }
        return "exit=" + code + "\n" + outStr + (err.isEmpty() ? "" : "\n[err] " + err.trim());
    }

    /** 读取文件末尾 maxBytes 字节（实现见 ZBoxUtil，便于单测） */
    static String readTail(File f, int maxBytes) {
        return ZBoxUtil.readTail(f, maxBytes);
    }

    static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    void copyAsset(String name, File out) throws Exception {
        try (InputStream in = getAssets().open(name); OutputStream fo = new FileOutputStream(out)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
        }
    }

    /** 读取 assets/zbox.conf 的 KEY=VALUE 配置（缺项保留默认值） */
    void loadConfig() {
        try {
            java.util.Map<String, String> cfg = ZBoxUtil.parseConfig(readAsset("zbox.conf"));
            BRIDGE_PORT = ZBoxUtil.intOr(cfg, "ZBOX_BRIDGE_PORT", BRIDGE_PORT);
            ZSERVER_PORT = ZBoxUtil.intOr(cfg, "ZSERVER_PORT", ZSERVER_PORT);
            String ws = cfg.get("ZBOX_WORKSPACE_SRC");
            if (ws != null && !ws.isEmpty()) WORKSPACE_SRC = ws;
            log("配置：server=" + ZSERVER_PORT + " bridge=" + BRIDGE_PORT);
        } catch (Exception e) {
            log("配置读取失败，用默认值：" + e);
        }
    }

    /** 读取 assets 中的文本文件（UTF-8） */
    String readAsset(String name) throws Exception {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** 读取或生成 bridge 鉴权 token（持久化在 filesDir，重装/重启保持一致） */
    String ensureBridgeToken() throws Exception {
        File f = new File(filesDir, "bridge-token");
        if (f.exists()) {
            byte[] b = readAll(new FileInputStream(f));
            String t = new String(b, StandardCharsets.UTF_8).trim();
            if (!t.isEmpty()) return t;
        }
        String t = java.util.UUID.randomUUID().toString().replace("-", "");
        try (FileOutputStream fo = new FileOutputStream(f)) { fo.write(t.getBytes(StandardCharsets.UTF_8)); }
        return t;
    }

    /** 写一个 root 侧脚本（占位符 %R%/%F%/%WS%/%TOKEN% 由这里替换成真实值） */
    String writeScript(String name, String body) throws Exception {
        String real = body
                .replace("%R%", rootfsDir.getAbsolutePath())
                .replace("%F%", filesDir.getAbsolutePath())
                .replace("%WS%", WORKSPACE_SRC)
                .replace("%TOKEN%", bridgeToken);
        File f = new File(filesDir, name);
        try (FileOutputStream fo = new FileOutputStream(f)) { fo.write(real.getBytes(StandardCharsets.UTF_8)); }
        if (!f.setReadable(true, false)) log("warn: setReadable failed " + name);
        if (!f.setExecutable(true, false)) log("warn: setExecutable failed " + name);
        return f.getAbsolutePath();
    }

    // ---------- 引导 ----------

    void bootstrap() {
        try {
            // 0) root 检查
            String check = writeScript("zcheck.sh", readAsset("zcheck.sh"));
            String r0 = su(check);
            log("root: " + firstLine(r0));
            if (!r0.contains("uid=0")) { fail("未获得 root（chroot 必需）\n" + r0); return; }
            boolean l1ok = r0.contains("L1_OK"), l2ok = r0.contains("L2_OK");
            // 这行输出原先无人读取，等于白探测；现在如实反映到界面
            if (r0.contains("BRIDGE_UP")) log("bridge 已在运行中");

            // 1) Layer1: 解压 ubuntu rootfs（首次）
            if (!l1ok) {
                log("解压 Layer1（ubuntu rootfs，约 400M，请稍候）…");
                File t1 = new File(filesDir, "layer1.tar.gz");
                // 复制前先确认空间：assets 里已有一份 120MB，再拷一份是 240MB 峰值
                long need = assetSize("layer1.tar.gz");
                long free = t1.getParentFile().getUsableSpace();
                log("Layer1 需要 " + (need / 1024 / 1024) + "MB，可用 " + (free / 1024 / 1024) + "MB");
                if (need > 0 && free < need * 12 / 10) {
                    fail("内部存储空间不足：需约 " + (need * 12 / 10 / 1024 / 1024)
                            + "MB，当前可用 " + (free / 1024 / 1024) + "MB");
                    return;
                }
                copyAsset("layer1.tar.gz", t1);
                String e1 = writeScript("zextract1.sh", readAsset("zextract1.sh"));
                String r1 = su(e1);
                if (!r1.contains("EXTRACT1_OK")) { fail("Layer1 解压失败\n" + r1); return; }
                // 解压成功后删除临时 tar：原先从不删除，长期白占 120MB
                if (t1.delete()) log("Layer1 完成（已清理临时包）");
                else log("Layer1 完成（临时包删除失败：" + t1 + "）");
            } else log("Layer1 已就绪");

            // 2) boot: 挂载 + Layer2/Layer3（缺则从工作区取）+ 拉起 zserver 与 bridge
            log("挂载 + 启动官方 server…");
            // 引导脚本从 assets 读取，不再拼接 Java 字符串：
            // 原先 30 行 shell 内嵌在 Java 里，改一个引号就要重编译 APK 才能验证。
            String boot = writeScript("zboot.sh", readAsset("zboot.sh"));
            String r2 = su(boot);
            // 把 zboot.sh 的完整输出落盘。之前这些标记只经 log() 进 UI，
            // App 被杀后无从查起——「工作区为空」排查时只能靠反复猜。
            try (java.io.Writer w = new java.io.OutputStreamWriter(
                    new java.io.FileOutputStream(new File(filesDir, "boot.log")),
                    StandardCharsets.UTF_8)) {
                w.write(r2);
            } catch (Exception e) { log("warn: boot.log 写入失败 " + e); }
            if (!r2.contains("BOOT_SCRIPT_DONE")) { fail("boot 失败\n" + r2); return; }
            if (r2.contains("L2_NOT_FOUND")) { fail("缺少 layer2.tar.gz（放到 " + WORKSPACE_SRC + "）"); return; }
            if (r2.contains("L2_INSTALLED")) log("Layer2 安装完成");
            if (r2.contains("L3_INSTALLED")) log("Layer3（官方 server+UI）安装完成");
            if (r2.contains("NO_ZSERVER")) log("提示：未找到官方 server 层，仅桥接模式");
            // 工作区挂载结果（原先静默，导致「选择文件夹」无子目录却查不到原因）
            if (r2.contains("WS_READY_EXISTING")) log("工作区已就绪（沿用既有挂载）");
            else if (r2.contains("WS_MOUNTED_SDCARD")) log("工作区已挂载（sdcard）");
            else if (r2.contains("WS_MOUNTED_PASSTHROUGH")) log("工作区已挂载（passthrough）");
            else if (r2.contains("WS_MOUNTED_EMPTY")) log("工作区挂载点存在但内容为空");
            else if (r2.contains("WS_MOUNT_FAILED")) log("⚠ 工作区挂载失败，「选择项目」将不可用");
            if (r2.contains("WS_EMPTY")) log("⚠ 工作区为空（挂载源无内容），选文件夹会是空的");
            // 伪终端自检：拿不到 ptmx 时终端只会报 forkpty failed，这里提前暴露
            if (r2.contains("PTY_MISSING")) log("⚠ 伪终端不可用（终端将无法打开）");
            else if (r2.contains("PTY_READY")) log("伪终端就绪");

            // 3) 等官方 server 就绪；桥作兜底
            log("等待官方 UI server (127.0.0.1:" + ZSERVER_PORT + ")…");
            boolean up = false;
            // 记录实际就绪端口：原实现两个分支都只置 up=true，
            // 而 openWeb() 写死 3030，导致回退到桥之后仍然打开 3030 → 必然白屏。
            int readyPort = 0;
            for (int i = 0; i < 60; i++) {
                if (httpOk("http://127.0.0.1:" + ZSERVER_PORT + "/api/server-info", 1500)) { up = true; readyPort = ZSERVER_PORT; break; }
                Thread.sleep(1000);
            }
            if (!up) {
                log("官方 server 未就绪，回退桥接模式…");
                for (int i = 0; i < 30; i++) {
                    if (httpOk("http://127.0.0.1:" + BRIDGE_PORT + "/status", 1500)) { up = true; readyPort = BRIDGE_PORT; break; }
                    Thread.sleep(1000);
                }
            }
            if (!up) {
                // 只取末尾：报错在最后，全量读大日志既慢又可能 OOM
                String tail = readTail(new File(filesDir, "zserver.log"), 4096);
                tail += "\n--- bridge ---\n" + readTail(new File(filesDir, "bridge.log"), 2048);
                fail("server 未就绪\n" + tail);
                return;
            }
            log("server 就绪 ✓ 打开官方 UI");

            // 4) WebView
            final int port = readyPort;
            ui.post(() -> openWeb(port));
        } catch (Exception e) {
            fail("异常: " + e);
        }
    }

    void openWeb(final int readyPortArg) {
        int port = readyPortArg == 0 ? ZSERVER_PORT : readyPortArg;
        web = new WebView(this);
        // 打开 WebView 远程调试：之后可用 chrome://inspect（USB/端口转发）或
        // CDP 直连 http://127.0.0.1:9222/json 检查真实 DOM、改 CSS 即时预览。
        // 这是排查窄屏布局唯一可靠的手段——4.0.0 的 class 经过压缩，靠读 bundle
        // 反推选择器命中率极低。仅 debug 构建开启；正式发布应移除此行。
        WebView.setWebContentsDebuggingEnabled(true);
        // 官方 web bundle 的 JS 响应头是 immutable（强缓存一年）。
        // 我们给资源打过补丁后必须让 WebView 重新下载，否则旧文件会被一直复用。
        // 这里在每次加载前清缓存；index.html 本身是 no-cache，清一次即可拿到最新 JS。
        web.clearCache(true);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        // 视口与缩放：这四个开关决定页面按 CSS 像素还是"桌面宽度"排版。
        // 默认 useWideViewPort=false 时，WebView 按约 980px 的虚拟宽度渲染再整体
        // 缩放——官方 UI 于是认为自己有 980px 可用，把侧面板与对话区并排摆开，
        // 在 393px 的真机上表现为：面板被压窄、内部卡片（图标 + 打开按钮）溢出裁切。
        // 打开 useWideViewPort 后页面严格按 device-width 排版，媒体的窄屏样式
        // 与我们的 @media (max-width:600px) 覆盖才会真正命中。
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(false);            // 官方 UI 自带缩放控件，禁用系统双击缩放
        s.setBuiltInZoomControls(false);
        s.setTextZoom(100);                 // 不跟随系统字体缩放，避免布局抖动
        // 本地 127.0.0.1 页面不需要 file:// 访问能力。
        // 但桥模式要加载 file:///android_asset/ —— 该路径由 allowFileAccess 控制，
        // 所以只在官方 UI 模式下关闭。
        s.setAllowFileAccess(false);
        loadedPort = port;
        // OAuth 回调拦截：授权完成后网站回跳 zcode://oauth/callback?code=…&state=…，
        // 该 scheme 在 WebView 里解析不了（ERR_UNKNOWN_URL_SCHEME）。桌面版靠系统协议处理
        // 把 URL 转给 renderer；纯 web 构建的 platform.onOAuthCallback 是空函数，所以我们在
        // layer3 的 web bundle 里把它改写成 window.__zboxOAuthHandler 钩子。这里拦下回调 URL
        // → 暂存 → 重载本地 UI（当前页正要跳走，钩子会随导航销毁）→ 页面就绪后经钩子把原始
        // URL 交给前端 oauthService.handleCallback（走 WebSocket RPC 到 server 兑换 token）。
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, android.webkit.WebResourceRequest req) {
                String u = req.getUrl().toString();
                if (u.startsWith("zcode://oauth/callback")) {
                    log("捕获 OAuth 回调，正在完成登录…");
                    pendingOAuthCallback = u;
                    oauthRetries = 0;
                    v.loadUrl("http://127.0.0.1:" + loadedPort + "/?zbc=" + System.currentTimeMillis());
                    return true;
                }
                // 其余 zcode://（share/import、workspace/open）本壳不支持，吞掉避免错误页
                return u.startsWith("zcode://");
            }
            @Override public void onPageFinished(WebView v, String url) {
                super.onPageFinished(v, url);
                deliverPendingOAuth();
            }
        });
        // JS 控制台消息转发到 logcat（tag=ZBoxConsole）：官方 UI 的客户端侧报错
        // （如归档点击未产生服务器请求时的异常）只有这里能看到
        web.setWebChromeClient(new android.webkit.WebChromeClient() {
            @Override public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
                Log.w("ZBoxConsole", "[" + m.messageLevel() + "] " + m.message());
                return true;
            }
        });
        web.setBackgroundColor(Color.parseColor("#101418"));
        root.removeAllViews();
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // 桥模式没有自带首页（bridge 只提供 /status /send /events 等 JSON 接口），
        // 直接打开 32123 会是 404。这时用打包进 assets 的桥 UI。
        if (port == BRIDGE_PORT) {
            log("使用内置桥接界面");
            // android_asset 需要 file 访问能力，桥模式单独打开
            s.setAllowFileAccess(true);
            // token 经加载 URL 注入（不再走 /token 免鉴权端点）
            web.loadUrl("file:///android_asset/www/index.html?port=" + BRIDGE_PORT
                    + "&token=" + bridgeToken);
        } else {
            // 官方 UI 模式：侧边栏切换走 音量上键（派发 Ctrl+B），
            // 不再加悬浮按钮（官方 web 形态本身没有切换按钮——toggle 被门控在
            // usesCustomCaptionArea = isWindowsDesktop || isLinuxDesktop）
            // 加 cache-buster：index.html 由 zserver 直接托管，WebView 会按 URL
            // 缓存它；改完 web/index.html（如窄屏 CSS 补丁）后不换 URL 就永远拿到
            // 旧版本，表现为「改了 HTML 但界面没变」。
            web.loadUrl("http://127.0.0.1:" + port + "/?zb=" + System.currentTimeMillis());
        }
    }

    /**
     * 把暂存的 zcode:// OAuth 回调交付给页面 JS 钩子 window.__zboxOAuthHandler。
     *
     * 时序坑：onPageFinished 触发时 React 的 useEffect（注册钩子那次）可能还没跑完，
     * 钩子未定义。这里轮询探测，最多重试 8 次（每次 400ms，覆盖约 3.2s 挂载窗口）。
     * URL 先 URLEncoder 编码再以 decodeURIComponent 还原：编码串只含 [A-Za-z0-9.*_-]
     * 与 %XX，可安全嵌进 JS 双引号字面量，杜绝引号/括号注入。
     */
    void deliverPendingOAuth() {
        if (pendingOAuthCallback == null || web == null) return;
        final String enc;
        try {
            enc = java.net.URLEncoder.encode(pendingOAuthCallback, "UTF-8").replace("+", "%20");
        } catch (Exception e) { pendingOAuthCallback = null; return; }
        final String js =
                "(function(){var u=decodeURIComponent(\"" + enc + "\");"
                + "if(typeof window.__zboxOAuthHandler==='function'){"
                + "try{window.__zboxOAuthHandler(u);return 'SENT';}catch(err){return 'ERR:'+err;}}"
                + "return 'NOHOOK';})()";
        web.evaluateJavascript(js, new android.webkit.ValueCallback<String>() {
            @Override public void onReceiveValue(String value) {
                if (value == null) value = "";
                if (value.contains("SENT")) {
                    log("OAuth 回调已交付，登录完成中…");
                    pendingOAuthCallback = null; oauthRetries = 0;
                } else if (value.contains("ERR:")) {
                    log("OAuth 处理出错：" + value.replace("\"", ""));
                    pendingOAuthCallback = null; oauthRetries = 0;
                } else if (oauthRetries < 8) {
                    oauthRetries++;
                    ui.postDelayed(MainActivity.this::deliverPendingOAuth, 400);
                } else {
                    log("⚠ OAuth 钩子未就绪（重试耗尽），请在 UI 内重新发起登录");
                    pendingOAuthCallback = null; oauthRetries = 0;
                }
            }
        });
    }

    /** 向 WebView 派发 Ctrl+B，触发官方 UI 的 toggleSidebar 快捷键（CmdOrCtrl+b 全局绑定） */
    void dispatchToggleSidebar() {
        if (web == null) return;
        web.dispatchKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN,
                android.view.KeyEvent.KEYCODE_CTRL_LEFT));
        web.dispatchKeyEvent(new android.view.KeyEvent(0, 0, android.view.KeyEvent.ACTION_DOWN,
                android.view.KeyEvent.KEYCODE_B, 0, android.view.KeyEvent.META_CTRL_ON));
        web.dispatchKeyEvent(new android.view.KeyEvent(0, 0, android.view.KeyEvent.ACTION_UP,
                android.view.KeyEvent.KEYCODE_B, 0, android.view.KeyEvent.META_CTRL_ON));
        web.dispatchKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP,
                android.view.KeyEvent.KEYCODE_CTRL_LEFT));
    }

    /** 音量上键 = 切换侧边栏（拦截，不再调音量）；音量下键保持原功能。
     *  getRepeatCount()==0：长按会连发带 repeat 标记的 ACTION_DOWN，不过滤的话
     *  侧栏会以键盘重复率高频来回切换。 */
    @Override public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        if (event.getAction() == android.view.KeyEvent.ACTION_DOWN
                && event.getKeyCode() == android.view.KeyEvent.KEYCODE_VOLUME_UP
                && event.getRepeatCount() == 0
                && web != null) {
            dispatchToggleSidebar();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    /** 退出壳时回收 agent 子进程（zserver 保留：热启动快，agent 按需重生）。
     *  审查实证：App 退出后 zserver+3 个 agent（约 514MB RSS）常驻不回收，
     *  是内存耗尽事故的存量构成。 */
    @Override protected void onDestroy() {
        try {
            if (rootfsDir.exists()) {
                Process p = Runtime.getRuntime().exec(
                        new String[]{"su", "-c", "pkill -f 'zcode.cjs app-server' 2>/dev/null"});
                p.waitFor();
            }
        } catch (Exception ignored) {}
        if (web != null) web.destroy();
        super.onDestroy();
    }

    boolean httpOk(String url, int timeoutMs) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            return c.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        } finally {
            // 原先不 disconnect，启动阶段最多轮询 90 次，连接会堆积
            if (c != null) c.disconnect();
        }
    }

    /** 读取 assets 中某文件大小（用于复制前估算空间），失败返回 -1。
     *  注意：不能用 InputStream.available()，它只返回「可无阻塞读取的字节数」，
     *  对压缩流往往远小于真实大小，会导致空间校验形同虚设。 */
    long assetSize(String name) {
        try (InputStream in = getAssets().open(name)) {
            long total = 0;
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) total += n;
            return total;
        } catch (Exception e) {
            return -1;
        }
    }

    static String firstLine(String s) {
        return ZBoxUtil.firstLine(s);
    }

    void fail(final String msg) {
        Log.e(TAG, msg);
        ui.post(() -> { status.append("\n\n[失败] " + msg); status.setTextColor(0xFFFF8A8A); });
    }
}
