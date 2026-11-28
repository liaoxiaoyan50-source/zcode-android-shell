package com.zbox.shell;

import android.app.Activity;
import android.content.res.AssetFileDescriptor;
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
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.net.URL;

/**
 * ZBox — ZCode 安卓壳。
 * 引导流程：root 检查 → 解压 Layer1(ubuntu rootfs, APK assets) → Layer2(node+zcode)
 *           → Layer3(官方 server+web UI，带版本戳自动重装)
 *           → root 挂载 + chroot 拉起官方 server → WebView 打开官方 UI。
 * 侧边栏切换：音量上键 —— 向 WebView 派发 Ctrl+B，
 *             走官方 UI 的 toggleSidebar 快捷键处理器（CmdOrCtrl+b 全局绑定）。
 */
public class MainActivity extends Activity {
    static final String TAG = "ZBox";
    /** 端口等取 assets/zbox.conf，避免多处各自写死导致静默失配 */
    int ZSERVER_PORT = 3030;
    String WORKSPACE_SRC = "/storage/emulated/0/Zcode";
    /** 单个 su 脚本的执行上限，超时即销毁进程 */
    static final long SU_TIMEOUT_MS = 300_000L;
    /** WebView 缓存失效判据的持久化键（见 applyCachePolicy） */
    static final String KEY_CACHE_STAMP = "cache_stamp";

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
    /** 登录后复查计数：见 verifyLoginSettled */
    int loginRecheck = 0;
    /** 授权跳转兜底的轮询计数：见 scheduleOAuthNudge */
    int oauthNudgeTicks = 0;
    /** 已经接管过导航的授权 URL：同一 URL 只接管一次，防止反复 loadUrl 形成循环 */
    String nudgeTakenFor = null;

    /**
     * 接收 zcode:// OAuth 回调（配合 AndroidManifest 里的 intent-filter）。
     *
     * 定位：**兜底路径，不是主链路**。
     *
     * 主链路（官方 v4.0.0 的设计，见 packages/web/src/auth/webAuthService.ts）：
     *   点「浏览器授权登录」→ `window.location.assign(authorizeUrl)` 当前页跳转
     *   → chat.z.ai 授权 → HTTP 重定向回 zcode.z.ai/remote/v4?code=...
     *   → WebCallbackPage.handleCallback(window.location.href) 收尾。
     *   全程在 WebView 内、走 http(s)，**不经过 zcode://**。
     *
     * 本方法存在的原因：官方桌面端用 zcode://oauth/callback 作为 redirectUri，
     * 若某条路径（旧版本 bundle、或 layer3 未打 OAuth 钩子补丁）回落到该 scheme，
     * 没有 intent-filter 就会「没有应用可处理此操作」而卡住。补上是防御性的。
     *
     * 注意：不要把主链路改回「打开系统浏览器」——官方 v4.0.0 的注释明确写了
     * 3.18 用 window.open 会导致 App 内置浏览器里弹窗为 null 而登录失败，
     * 他们就是为此才改成同页跳转的。
     *
     * singleTask + 已存在的实例 → 走这里；首次冷启动则走 onCreate 里的 handleIntent。
     */
    @Override protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    /** 从 intent 里取 zcode:// 回调并交给 WebView 那套交付逻辑。 */
    void handleIntent(android.content.Intent intent) {
        if (intent == null || intent.getData() == null) return;
        String u = intent.getData().toString();
        if (!u.startsWith("zcode://")) return;
        // 本 intent-filter 是导出的，任何本机 App 都能拉起我们并塞一个 zcode:// URL。
        // 不校验长度的话，一个几 MB 的 URL 会被塞进 evaluateJavascript 的字符串里
        // （解码后嵌进 JS 字面量），轻则卡顿、重则把页面脚本搞崩。
        // 正常的 OAuth 回调只有几百字节，4096 足够宽松。
        if (u.length() > 4096) {
            log("忽略超长链接（" + u.length() + " 字节）");
            return;
        }
        if (!u.contains("oauth/callback")) {
            // 其余 zcode://（share/import、workspace/open）本壳不支持，忽略
            log("忽略不支持的链接：" + u);
            return;
        }
        log("收到系统回调，正在完成登录…");
        pendingOAuthCallback = u;
        oauthRetries = 0;
        // WebView 可能还没创建（冷启动直接点授权链接）：等它起来后由
        // onPageFinished → deliverPendingOAuth 交付，这里不强行 loadUrl。
        ui.post(() -> {
            if (web != null) {
                deliverPendingOAuth();
            } else {
                log("UI 尚未就绪，回调已暂存，稍后自动交付");
            }
        });
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        filesDir = getFilesDir();
        rootfsDir = new File(filesDir, "rootfs");
        ui = new Handler(Looper.getMainLooper());
        loadConfig();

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

        // 冷启动时若本身是 zcode:// 回调拉起的（浏览器授权后直接跳转，App 未在运行），
        // 回调就在 onCreate 的 intent 里。此时 WebView 还没建，
        // handleIntent 只暂存 URL，等 openWeb → onPageFinished 再交付。
        handleIntent(getIntent());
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

    /**
     * 把 assets 里的文件写到 out。
     *
     * 这里**故意保持流式**，不用 openFd + transferTo 零拷贝：
     *   - 实测本机读 126MB 只要 193ms（658MB/s），零拷贝省下的时间在噪声里；
     *   - AssetFileDescriptor 与 FileInputStream 共享同一个 fd，两者都关会
     *     二次 close，可能让「已经复制成功」的调用在收尾时抛异常；
     *   - 真正的浪费不在这里（必须写 126MB），而在 assetSize() 为了取长度
     *     也把 126MB 读一遍 —— 那个已经用 openFd().getLength() 修掉了。
     * 结论：收益不足以抵消风险，保持最朴素、最不容易错的写法。
     */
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
            ZSERVER_PORT = ZBoxUtil.intOr(cfg, "ZSERVER_PORT", ZSERVER_PORT);
            String ws = cfg.get("ZBOX_WORKSPACE_SRC");
            if (ws != null && !ws.isEmpty()) WORKSPACE_SRC = ws;
            log("配置：server=" + ZSERVER_PORT);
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

    /** 写一个 root 侧脚本（占位符 %R%/%F%/%WS% 由这里替换成真实值） */
    String writeScript(String name, String body) throws Exception {
        String real = body
                .replace("%R%", rootfsDir.getAbsolutePath())
                .replace("%F%", filesDir.getAbsolutePath())
                .replace("%WS%", WORKSPACE_SRC);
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
            // L2 缺失不算致命（下面 install_layer 会从工作区的 tar 装），但要让用户看见
            if (!l2ok) log("Layer2 未安装，将尝试从 " + WORKSPACE_SRC + " 安装");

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

            // 1.5) Layer2/Layer3：优先从 APK 自带 assets 安装（一装就用）
            // 原先这两层外置在 /storage/emulated/0/Zcode/，只装 APK 必然
            // L2_NOT_FOUND 失败。现在把「APK 里有没有这个层」作为第一判据：
            //   - 有 → 拷到 filesDir 再以 root 解压到 rootfs，并把版本戳写进
            //          $R/opt/.layerN.ver（与 zboot.sh 读的是同一个文件名）
            //   - 没有（比如老的分发包）→ 保持原行为，回落到工作区取
            // 判据用版本戳比对，所以换新 APK 时层会跟着重装，不会「装一次永不更新」。
            installBundledLayers();

            // 2) boot: 挂载 + Layer2/Layer3（缺则从工作区取）+ 拉起 zserver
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
            if (r2.contains("L2_NOT_FOUND")) {
                // 新形态下正常不该走到这里：APK 自带 layer2，Java 侧已装。
                // 真走到这里说明「APK 没内置 且 工作区也没有」——
                // 老的分发包才会这样，提示保留但补上新形态的说明。
                fail("缺少 layer2（Node + agent）\n"
                        + "本 APK 未内置该层，需把 layer2.tar.gz 放到 " + WORKSPACE_SRC
                        + " 后重开 App；\n或改装带内置层的完整版 APK");
                return;
            }
            if (r2.contains("L2_INSTALLED")) log("Layer2 安装完成（工作区来源）");
            if (r2.contains("L2_KEPT_BUNDLED")) log("Layer2 沿用 APK 内置版本");
            if (r2.contains("L3_INSTALLED")) log("Layer3（官方 server+UI）安装完成（工作区来源）");
            if (r2.contains("L3_KEPT_BUNDLED")) log("Layer3 沿用 APK 内置版本");
            // 这几个标记原先完全静默，出事时日志里什么都看不到，只能靠猜：
            //   IGNORED_STALE_WORKSPACE —— 工作区旧包被正确忽略（这是好事，要说出来）
            //   ZSERVER_START_TIMEOUT   —— 冷启动超时（下一步会像「server 未就绪」一样失败）
            //   ZSERVER_PORT_FOREIGN    —— 3030 被别的程序占了（不是我们的老进程）
            //   ZSERVER_ORPHAN_KILLED   —— 清掉了卸载残留的孤儿 zserver（之前 404 的根因）
            if (r2.contains("L2_IGNORED_STALE_WORKSPACE") || r2.contains("L3_IGNORED_STALE_WORKSPACE")) {
                log("已忽略工作区旧层包（以 APK 内置层为准）");
            }
            if (r2.contains("ZSERVER_ORPHAN_KILLED")) {
                log("已清理残留的旧 server 进程（上次卸载遗留），正在重启");
            }
            if (r2.contains("ZSERVER_PORT_FOREIGN")) {
                log("⚠ 端口 " + ZSERVER_PORT + " 被其他程序占用，官方 UI 可能打不开");
            }
            if (r2.contains("ZSERVER_START_TIMEOUT")) {
                log("⚠ 官方 server 启动超时（详见下方 zserver.log）");
            }
            // 没有官方 server 层就直接失败：兜底 UI 已移除，再等等也只是空等 60s
            if (r2.contains("NO_ZSERVER")) {
                fail("缺少 layer3（官方 server + web UI）\n"
                        + "本 APK 未内置该层，需把 layer3.tar.gz 放到 " + WORKSPACE_SRC
                        + " 后重开 App；\n或改装带内置层的完整版 APK");
                return;
            }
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

            // 3) 等官方 server 就绪（唯一 Web UI 来源；无兜底 UI，
            //    起不来就停在原生状态页把原因和日志末尾显示出来）
            log("等待官方 UI server (127.0.0.1:" + ZSERVER_PORT + ")…");
            boolean up = false;
            for (int i = 0; i < 60; i++) {
                if (httpOk("http://127.0.0.1:" + ZSERVER_PORT + "/api/server-info", 1500)) { up = true; break; }
                Thread.sleep(1000);
            }
            if (!up) {
                // 只取末尾：报错在最后，全量读大日志既慢又可能 OOM
                String tail = readTail(new File(filesDir, "zserver.log"), 4096);
                fail("官方 server 未就绪（127.0.0.1:" + ZSERVER_PORT + "）\n"
                        + "常见原因见下方 zserver.log 末尾；若提示缺文件，"
                        + "把 " + WORKSPACE_SRC + "/layer3.tar.gz 更新到最新后重开 App\n" + tail);
                return;
            }
            log("server 就绪 ✓ 打开官方 UI");

            // 4) WebView
            ui.post(this::openWeb);
        } catch (Exception e) {
            fail("异常: " + e);
        }
    }

    /**
     * 安装 APK 自带的 layer2/layer3（实现「装一个 APK 就能用」）。
     *
     * 为什么由 Java 做而不是塞进 zboot.sh：
     *   zboot.sh 从工作区（/storage/emulated/0/Zcode/）取层，那是外置分发的形态。
     *   这里改成「APK 里有就从 APK 装」——先拷到 filesDir（root 可读、非 FUSE），
     *   再以 root 解压进 rootfs，最后把版本戳写到 $R/opt/.layerN.ver，
     *   正好是 zboot.sh 的 install_layer() 判断版本漂移时读的同一个文件。
     *
     * **为什么装完还要清掉工作区的同层文件**：
     *   zboot.sh 的 install_layer 只要发现「工作区戳 ≠ 已装戳」就判 VERSION_DRIFT，
     *   并在工作区有 tar 时用**工作区的旧包覆盖**。新 APK 内置的层通常比工作区遗留的
     *   旧包新，于是每次启动都会被旧包盖回去——装的是新版，跑的却是老版。
     *   实测：工作区留旧 layer3.tar.gz + 旧戳时，即使已装新戳，也会走「用旧 tar 覆盖」分支。
     *   所以内置安装成功后把工作区的 tar 与戳一并清掉，让 APK 成为唯一来源。
     *   （文件在 /storage/emulated/0 下，属主是 media_rw；root 删得掉，失败也不致命。）
     *
     * 幂等：版本戳一致就跳过。所以换新 APK（带新戳）会自动重装层。
     * 失败不致命：只记日志，交给 zboot.sh 回落到工作区，行为与改动前一致。
     */
    void installBundledLayers() {
        installBundledLayer("layer2");
        installBundledLayer("layer3");
    }

    /** 安装单个层：installBundledLayer("layer2") 处理 layer2.tar.gz + layer2.ver */
    void installBundledLayer(String name) {
        final String tarName = name + ".tar.gz";
        final String verName = name + ".ver";
        try {
            // APK 里没有这个层：老分发方式，交给 zboot 从工作区取
            String bundledVer = readAsset(verName).trim();
            if (bundledVer.isEmpty()) {
                log(name + "：APK 未内置，沿用工作区");
                return;
            }
            File installedVer = new File(rootfsDir, "opt/." + verName);
            String current = ZBoxUtil.readHead(installedVer, 64);
            if (bundledVer.equals(current)) {
                log(name + "：已是当前版本（" + bundledVer + "）");
                // 戳已一致但标记可能还缺（上一版 APK 装的，没有这个标记）：
                // 补上，否则 zboot 仍可能被工作区旧戳误导去重装。
                writeVersionStamp(new File(rootfsDir, "opt/." + verName + ".bundled"), "1");
                removeWorkspaceLayer(tarName, verName);
                return;
            }
            long need = assetSize(tarName);
            long free = filesDir.getUsableSpace();
            log(name + "：需要 " + (need / 1024 / 1024) + "MB，可用 " + (free / 1024 / 1024) + "MB");
            // 需要同时容纳：临时 tar + 解压后的内容。留 20% 余量。
            if (need > 0 && free < need * 24 / 10) {
                fail(name + " 安装空间不足：需约 " + (need * 24 / 10 / 1024 / 1024)
                        + "MB，当前可用 " + (free / 1024 / 1024) + "MB");
                return;
            }
            File tmp = new File(filesDir, tarName);
            log("解压 " + name + "（约 " + (need / 1024 / 1024) + "MB，请稍候）…");
            copyAsset(tarName, tmp);
            // 解压脚本与 zextract1.sh 同形：%R%/%F% 由 writeScript 替换
            String body = "#!/system/bin/sh\n"
                    + "mkdir -p %R% && tar -xzf %F%/" + tarName + " -C %R% && echo EXTRACT_OK\n";
            String path = writeScript("zex_" + name + ".sh", body);
            String r = su(path);
            if (!r.contains("EXTRACT_OK")) {
                fail(name + " 解压失败\n" + r);
                if (!tmp.delete()) log("warn: 临时包删除失败 " + tmp);
                return;
            }
            if (!tmp.delete()) log("warn: 临时包删除失败 " + tmp);
            // 版本戳落到 zboot.sh 读的那个位置，并保证 App 进程之后也能读到
            // （applyCachePolicy 靠它判断要不要清 WebView 缓存）。
            writeVersionStamp(installedVer, bundledVer);
            // 标记「本层来源 = APK 内置」：zboot.sh 见到它就忽略工作区里陈旧的
            // tar/戳，不再拿旧包覆盖。见 zboot.sh install_layer 的 BUNDLED 分支。
            writeVersionStamp(new File(rootfsDir, "opt/." + verName + ".bundled"), "1");
            log(name + " 安装完成（" + bundledVer + "）");
            removeWorkspaceLayer(tarName, verName);
        } catch (Exception e) {
            // 不致命：zboot.sh 会从工作区再试一次
            log("warn: " + name + " 内置安装失败，交由工作区兜底：" + e);
        }
    }

    /**
     * 删掉工作区里同层的 tar 与版本戳，避免 zboot.sh 拿旧包覆盖刚装好的新层。
     *
     * 为什么必须用 su 而不是 File.delete()：
     *   /storage/emulated/0 是 FUSE 挂载，目录属主是 media_rw(1023) 组 + emulated uid，
     *   与 App 自己的 uid 不同。实测 App 直接 File.delete() 删不掉
     *   ——「删了」是静默失败（返回 false），随后 zboot.sh 照旧拿工作区旧包把新层覆盖，
     *   表现为：装的是新 APK、跑的是旧层（rootfs 里 275MB 未瘦版 + 2197 个 .map）。
     *   这里改用 `su -c rm -f`，root 才删得掉。
     *
     * 只在「APK 内置层已装好」后调用。失败只记日志——删不掉最坏是被旧包覆盖。
     */
    void removeWorkspaceLayer(String tarName, String verName) {
        try {
            String cmd = "rm -f '" + WORKSPACE_SRC + "/" + tarName + "' '"
                    + WORKSPACE_SRC + "/" + verName + "'";
            String r = su(writeScript("zrm_ws.sh", "#!/system/bin/sh\n" + cmd + "\necho RM_DONE\n"));
            if (r.contains("RM_DONE")) {
                log("已清理工作区旧 " + tarName + "/" + verName + "（改用 APK 内置层）");
            } else {
                log("warn: 清理工作区 " + tarName + " 失败：" + firstLine(r));
            }
        } catch (Exception e) {
            log("warn: 清理工作区 " + tarName + " 异常：" + e);
        }
    }

    /**
     * 写版本戳并修权限。
     *
     * 写成 644 而不是默认的 600/640：App 进程（非 root，uid 随安装而变）
     * 要读它做缓存判据。老设备上这个文件曾被 root 侧 cp 成 0640，
     * 导致 Java 侧永远读到空串、缓存优化完全失效——这里不留同一个坑。
     */
    /**
     * 写版本戳并修权限。
     *
     * 必须用 root 写，不能用 Java FileOutputStream：
     *   rootfs 是 root 侧 tar 解压出来的，目录属主是 1000:1000、权限 755，
     *   而 App 自己的 uid 随安装而变（实测重装会从 10416 变到 10419）。
     *   实测 App 对这个目录的权限位只有 r-x → FileOutputStream 直接抛
     *   EACCES，异常被外层 catch 吞掉只留一行 warn，表现是「启动正常、
     *   但版本戳永远写不进去」，于是每次启动都重复解压 120MB。
     *   这里改走 su 写（root 才能落盘），并 chmod 644 让 App 之后读得到
     *   （applyCachePolicy 要靠它判断是否清 WebView 缓存）。
     */
    void writeVersionStamp(File out, String ver) throws Exception {
        String body = "#!/system/bin/sh\n"
                + "mkdir -p '" + out.getParentFile().getAbsolutePath() + "' && "
                + "printf '%s\\n' '" + ver + "' > '" + out.getAbsolutePath() + "' && "
                + "chmod 644 '" + out.getAbsolutePath() + "' && echo STAMP_OK\n";
        String path = writeScript("zstamp_" + out.getName().replaceAll("[^A-Za-z0-9]", "_") + ".sh", body);
        String r = su(path);
        if (!r.contains("STAMP_OK")) {
            // 不静默：戳写不进去会导致每次启动重复解压，必须让日志能看出来
            log("warn: 版本戳写入失败 " + out.getName() + "：" + firstLine(r));
        }
    }

    /**
     * OAuth 交付后复查界面是否真的切到「已登录」。
     *
     * 为什么需要：回调交付只代表把 URL 交给了前端钩子，前端还要经 WebSocket RPC
     * 找 server 兑换 token、再更新本地状态与路由。实测这段时间界面停在欢迎页，
     * 而 server 侧 provider_config.json 里 apiKey 已经写好了 ——
     * 用户看到的就是「授权完一直停在这个页面」，其实已经登录成功。
     *
     * 判据用登录页特有的按钮文案（「浏览器授权登录」），命中才重载：
     * 不命中的情况（已经进了主界面）绝不能刷新，否则会把用户正在看的会话打断。
     */
    /** OAuth 桥的上游响应。只承载 JSON/HTML 小响应，限制 1MB，避免异常膨胀。 */
    static final class OAuthResult {
        final int status;
        final String contentType;
        final byte[] body;
        OAuthResult(int status, String contentType, byte[] body) {
            this.status = status; this.contentType = contentType; this.body = body;
        }
    }

    /**
     * 同步请求固定上游 https://zcode.z.ai。
     * JavascriptInterface 在 JavaBridge 线程执行，因此这里允许阻塞；
     * 只透传 Authorization/Content-Type/Accept，不转发 Cookie 或 Host。
     */
    OAuthResult fetchOAuth(String pathAndQuery, String method, String auth,
                           String contentType, byte[] body) throws Exception {
        if (!ZBoxUtil.isOAuthCliPath(pathAndQuery)) {
            throw new IllegalArgumentException("OAuth path not allowed");
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("https://zcode.z.ai" + pathAndQuery).openConnection();
            c.setRequestMethod(method == null ? "GET" : method);
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(false);
            if (auth != null && !auth.isEmpty()) c.setRequestProperty("Authorization", auth);
            if (contentType != null && !contentType.isEmpty()) c.setRequestProperty("Content-Type", contentType);
            if (body != null && body.length > 0) {
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = c.getOutputStream()) { out.write(body); }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (in != null) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (out.size() + n > 1024 * 1024) throw new Exception("OAuth response too large");
                    out.write(buf, 0, n);
                }
                in.close();
            }
            log("OAuth 转发 " + method + " " + pathAndQuery.split("\\?", 2)[0]
                    + " body=" + (body == null ? 0 : body.length) + " → " + code);
            return new OAuthResult(code, c.getContentType(), out.toByteArray());
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * 页面 fetch → Java 的窄桥。只用于官方 OAuth CLI 三个接口。
     * 返回 JSON：status/contentType/body(base64)，JS 再构造 Response。
     */
    public final class OAuthBridge {
        @android.webkit.JavascriptInterface
        public String request(String pathAndQuery, String method, String headersJson, String body64) {
            try {
                String auth = null, contentType = null;
                if (headersJson != null && !headersJson.isEmpty()) {
                    org.json.JSONObject h = new org.json.JSONObject(headersJson);
                    auth = h.optString("authorization", h.optString("Authorization", null));
                    contentType = h.optString("content-type", h.optString("Content-Type", null));
                }
                byte[] body = body64 == null || body64.isEmpty() ? new byte[0]
                        : android.util.Base64.decode(body64, android.util.Base64.NO_WRAP);
                OAuthResult r = fetchOAuth(pathAndQuery, method, auth, contentType, body);
                org.json.JSONObject out = new org.json.JSONObject();
                out.put("status", r.status);
                out.put("contentType", r.contentType == null ? "application/json" : r.contentType);
                out.put("body", android.util.Base64.encodeToString(r.body, android.util.Base64.NO_WRAP));
                return out.toString();
            } catch (Exception e) {
                try {
                    org.json.JSONObject out = new org.json.JSONObject();
                    out.put("status", 502);
                    out.put("contentType", "application/json");
                    byte[] b = new org.json.JSONObject().put("error", String.valueOf(e)).toString()
                            .getBytes(StandardCharsets.UTF_8);
                    out.put("body", android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP));
                    return out.toString();
                } catch (Exception nested) {
                    return "{\"status\":502,\"contentType\":\"application/json\",\"body\":\"e30=\"}";
                }
            }
        }
    }

    /**
     * 在页面 fetch 层转发 OAuth，完整携带 init 的 POST body。
     *
     * 旧方案 shouldInterceptRequest 能拿到 URL 和头，却拿不到可靠 POST body：
     * 真机表现为远程直连 200/code:0，而代理后 400/3001 parameter error。
     * 现在由 JS 显式把 body(base64) 交给上面的 Java 桥，避免这层平台限制。
     */
    void installOAuthFetchBridge(WebView v) {
        if (v == null) return;
        final String js =
                "(function(){if(window.__zboxOAuthFetch)return 'ALREADY';"
                + "if(!window.ZBoxOAuth)return 'NO_BRIDGE';window.__zboxOAuthFetch=1;"
                + "var original=window.fetch;"
                + "window.fetch=function(input,init){try{"
                + "var raw=typeof input==='string'?input:(input&&input.url)||String(input);"
                + "var u=new URL(raw,location.href);"
                + "if(u.origin===location.origin&&u.pathname.indexOf('/api/v1/oauth/cli/')===0){"
                + "var method=(init&&init.method)||(input&&input.method)||'GET';"
                + "var headers={};var hs=(init&&init.headers)||(input&&input.headers);"
                + "if(hs)new Headers(hs).forEach(function(v,k){headers[k]=v});"
                + "var text=(init&&typeof init.body==='string')?init.body:'';"
                + "var bytes=new TextEncoder().encode(text),bin='';"
                + "for(var i=0;i<bytes.length;i++)bin+=String.fromCharCode(bytes[i]);"
                + "var encoded=bin?btoa(bin):'';"
                + "var rawResult=window.ZBoxOAuth.request(u.pathname+u.search,method,JSON.stringify(headers),encoded);"
                + "var result=JSON.parse(rawResult),outBin=atob(result.body||''),outBytes=new Uint8Array(outBin.length);"
                + "for(var j=0;j<outBin.length;j++)outBytes[j]=outBin.charCodeAt(j);"
                + "return Promise.resolve(new Response(outBytes,{status:result.status,"
                + "headers:{'Content-Type':result.contentType||'application/json'}}));}"
                + "}catch(e){return Promise.reject(e)}return original.apply(this,arguments)};"
                + "return 'INSTALLED';})()";
        v.evaluateJavascript(js, null);
    }

    /**
     * 装一个「授权跳转兜底」脚本。
     *
     * 背景（真机实测）：官方 v4.0.0 前端在 startLogin 里用
     *   this.runtime.assign(authorizeUrl)   // = window.location.assign
     * 发起同页跳转。但在本 WebView 环境下这一步**没有真正生效**：
     * 界面停在「等待浏览器完成认证...」，并且出现了官方的兜底文案
     * 「浏览器没打开？复制登录链接」—— 说明前端自己也判定跳转失败。
     * 而同一时刻手动 location.href 到同一个授权地址是成功的
     * （实测能正常打开 zchat.z.ai 的「授权应用」页），所以不是网络或拦截问题。
     *
     * 兜底做法：hook location.assign / window.open，把目标 URL 记在
     * window.__zboxAuthUrl 上；若 2.5 秒后页面仍未离开，就由壳侧
     * loadUrl 主动导航过去。这样无论是 assign 静默失败还是被策略拦下，
     * 用户都能真正到达授权页。
     *
     * 只对「zchat.z.ai / chat.z.ai 的 oauth authorize」生效，避免误劫持其他外链。
     */
    void installOAuthJumpGuard(WebView v) {
        if (v == null) return;
        final String js =
                "(function(){"
                + "if(window.__zboxGuardInstalled)return 'ALREADY';"
                + "window.__zboxGuardInstalled=true;"
                + "var isAuth=function(u){u=String(u||'');"
                + "return /(^|\\.)zchat\\.z\\.ai\\/.*authorize|(^|\\.)chat\\.z\\.ai\\/.*authorize|oauth\\/authorize/i.test(u);};"
                + "var save=function(u){if(isAuth(u)){window.__zboxAuthUrl=String(u);}};"
                + "try{var oa=window.location.assign.bind(window.location);"
                + "window.location.assign=function(u){save(u);try{return oa(u);}catch(e){return undefined;}};}catch(e){}"
                + "try{var orp=window.location.replace.bind(window.location);"
                + "window.location.replace=function(u){save(u);try{return orp(u);}catch(e){return undefined;}};}catch(e){}"
                + "try{var ow=window.open;window.open=function(u){save(u);var r=null;"
                + "try{r=ow.apply(window,arguments);}catch(e){}"
                + "if(!r){try{window.location.href=String(u);}catch(e){}}return r;};}catch(e){}"
                + "return 'INSTALLED';})()";
        v.evaluateJavascript(js, null);
    }

    /**
     * 由 Java 侧轮询：如果前端已经把授权 URL 记下来了，但页面迟迟没走，
     * 就主动导航过去。见 installOAuthJumpGuard。
     */
    void nudgeOAuthIfStuck() {
        if (web == null) return;
        final String js =
                "(function(){var u=window.__zboxAuthUrl;"
                + "if(!u)return 'NONE';"
                + "if(location.href.indexOf('zchat.z.ai')>=0||location.href.indexOf('chat.z.ai')>=0)return 'ALREADY_THERE';"
                + "return 'URL:'+u;})()";
        web.evaluateJavascript(js, value -> {
            if (value == null || value.contains("NONE") || value.contains("ALREADY_THERE")) return;
            if (!value.contains("URL:")) return;
            String raw = value.substring(value.indexOf("URL:") + 4).replace("\"", "").trim();
            if (raw.isEmpty()) return;
            // 同一个授权 URL 只接管一次：否则每次轮询都会 loadUrl，
            // 页面被反复重载，用户永远来不及在授权页点「继续」。
            if (raw.equals(nudgeTakenFor)) return;
            nudgeTakenFor = raw;
            log("⚠ 前端未自动跳转授权页，壳侧接管导航");
            if (web != null) web.loadUrl(raw);
        });
    }

    /**
     * 周期检查「授权页该跳但没跳」。共 20 次 × 3 秒 ≈ 1 分钟，
     * 覆盖用户从页面就绪到点登录按钮的常见间隔；超时后停止，不长期空转。
     */
    void scheduleOAuthNudge() {
        if (web == null) return;
        if (oauthNudgeTicks >= 20) return;
        oauthNudgeTicks++;
        ui.postDelayed(() -> {
            nudgeOAuthIfStuck();
            scheduleOAuthNudge();
        }, 3000);
    }

    void verifyLoginSettled() {
        if (web == null) return;
        final String js =
                "(function(){var t=document.body?document.body.innerText:'';"
                + "return (t.indexOf('浏览器授权登录')>=0||t.indexOf('Sign in')>=0||"
                + "t.indexOf('Welcome to ZCode')>=0||t.indexOf('欢迎来到 ZCode')>=0)?'STILL_LOGIN':'OK';})()";
        web.evaluateJavascript(js, value -> {
            if (value == null) return;
            if (value.contains("STILL_LOGIN")) {
                // 先看是不是「授权页没跳过去」：前端停在等待态但已拿到授权链接。
                // 这是真机实测到的主故障，比「登录没生效」更早发生，优先处理。
                nudgeOAuthIfStuck();
                // 判定当前是否处在「授权进行中」：页面停在等待态、或已经跳到授权站。
                // 这种情况下**绝不能重载**——重载会把人从授权流程里踢回登录页，
                // 然后 nudge 又把他推去授权页，形成「跳过去→被打回→再跳」的死循环
                // （真机实测：接管导航后 2.7 秒就收到 zcode:// 回调，用户根本来不及点「继续」）。
                web.evaluateJavascript(
                        "(function(){var t=document.body?document.body.innerText:'';"
                        + "var h=location.href;"
                        + "if(h.indexOf('zchat.z.ai')>=0||h.indexOf('chat.z.ai')>=0)return 'IN_AUTH';"
                        + "if(t.indexOf('等待浏览器')>=0||t.indexOf('Waiting for browser')>=0)return 'IN_AUTH';"
                        + "return 'IDLE';})()",
                        inner -> {
                            if (inner != null && inner.contains("IN_AUTH")) {
                                log("授权进行中，暂停自动刷新以免打断");
                                loginRecheck = 0;
                                return;   // 不重载，等用户完成授权
                            }
                            loginRecheck++;
                            if (loginRecheck <= 1) {
                                log("登录状态尚未生效，稍后自动刷新…");
                                ui.postDelayed(MainActivity.this::verifyLoginSettled, 5000);
                            } else {
                                log("登录状态未生效，正在刷新界面…");
                                loginRecheck = 0;
                                if (web != null) {
                                    web.loadUrl("http://127.0.0.1:" + loadedPort
                                            + "/?zbc=" + System.currentTimeMillis());
                                }
                            }
                        });
            } else {
                log("登录已完成 ✓");
                loginRecheck = 0;
            }
        });
    }

    /**
     * 按「包是否变过」决定是否清 WebView 缓存。
     *
     * 判据写进 SharedPreferences，所以判据本身必须能反映换包：
     *   - index.html 长度/mtime：主判据。官方 web 产物是内容哈希命名的
     *     （index-<hash>.js），bundle 一变文件名就变，index.html 必然跟着变；
     *     手工改窄屏 CSS 这类也只动这里。
     *   - layer3 版本戳：附加信号，能多捕捉「重装层但 index.html 恰好没变」。
     *     它由 root 侧生成，权限可能不是 App 可读（老设备是 0640 root:root），
     *     所以**读不到不算判据失效**——只靠 index.html 判据仍然成立。
     * 只有 index.html 也读不到（目录没挂、层没装）才保守清缓存：
     * 宁可多下一次，也不要让页面拿到和当前 bundle 不匹配的旧缓存。
     */
    void applyCachePolicy() {
        File verFile = new File(rootfsDir, "opt/.layer3.ver");
        File indexHtml = new File(rootfsDir, "opt/zserver/web/index.html");
        String ver = ZBoxUtil.readHead(verFile, 64);
        long len = indexHtml.isFile() ? indexHtml.length() : 0;
        long mtime = indexHtml.isFile() ? indexHtml.lastModified() : 0;
        String stamp = ZBoxUtil.cacheStamp(ver, len, mtime);
        boolean unknown = (len == 0);
        String saved = getPreferences(MODE_PRIVATE).getString(KEY_CACHE_STAMP, "");
        if (unknown || !stamp.equals(saved)) {
            web.clearCache(true);
            getPreferences(MODE_PRIVATE).edit().putString(KEY_CACHE_STAMP, stamp).apply();
            log("缓存已清（判据变更：" + (unknown ? "web 资源不可读" : stamp) + "）");
        } else {
            log("沿用 WebView 缓存（layer3 未变）" + (ver.isEmpty() ? "（版本戳不可读，按 index.html 判定）" : ""));
        }
    }

    void openWeb() {
        web = new WebView(this);
        // 打开 WebView 远程调试：之后可用 chrome://inspect（USB/端口转发）或
        // CDP 直连 http://127.0.0.1:9222/json 检查真实 DOM、改 CSS 即时预览。
        // 这是排查窄屏布局唯一可靠的手段——4.0.0 的 class 经过压缩，靠读 bundle
        // 反推选择器命中率极低。仅 debug 构建开启；正式发布应移除此行。
        WebView.setWebContentsDebuggingEnabled(true);
        // 缓存策略：只在「包变了」时清，不再每次启动无条件清。
        // 原先每次 openWeb 都 clearCache(true)，把 HTTP 缓存（实测 11MB / 218 条）
        // 与 V8 Code Cache（实测 8.6MB，按 JS 逐个缓存编译产物）一起丢掉，
        // 于是每次冷启动都要重新下载并重新编译 7.4MB 主 bundle。
        // 判据见 ZBoxUtil.cacheStamp：layer3 版本戳 + index.html 长度/mtime。
        applyCachePolicy();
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
        // 只加载 127.0.0.1 的官方 UI，不需要 file:// 访问能力。
        s.setAllowFileAccess(false);
        loadedPort = ZSERVER_PORT;
        // OAuth 回调拦截：授权完成后网站回跳 zcode://oauth/callback?code=…&state=…，
        // 该 scheme 在 WebView 里解析不了（ERR_UNKNOWN_URL_SCHEME）。桌面版靠系统协议处理
        // 把 URL 转给 renderer；纯 web 构建的 platform.onOAuthCallback 是空函数，所以我们在
        // layer3 的 web bundle 里把它改写成 window.__zboxOAuthHandler 钩子。这里拦下回调 URL
        // → 暂存 → 重载本地 UI（当前页正要跳走，钩子会随导航销毁）→ 页面就绪后经钩子把原始
        // URL 交给前端 oauthService.handleCallback（走 WebSocket RPC 到 server 兑换 token）。
        // 注册窄范围 OAuth JS 桥：只转发 /api/v1/oauth/cli/* 到固定云端，
        // 避免 shouldInterceptRequest 拿不到 POST body 导致 init 参数丢失。
        web.addJavascriptInterface(new OAuthBridge(), "ZBoxOAuth");
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, android.webkit.WebResourceRequest req) {
                String u = req.getUrl().toString();
                if (u.startsWith("zcode://oauth/callback")) {
                    log("捕获 OAuth 回调，正在完成登录…");
                    pendingOAuthCallback = u;
                    oauthRetries = 0;
                    // 不能在 shouldOverrideUrlLoading 里同步 loadUrl：
                    // 此刻当前页面正处于「要跳到 zcode:// 但被拦下」的中间状态，
                    // 同步发起新导航会被上一条导航的收尾互相打断 ——
                    // 实测表现为有时页面不重载、有时重载后仍停在登录页（虽然 token 已换到）。
                    // 这里回到主线程下一轮再发起，等本轮导航决策彻底结束。
                    ui.post(() -> {
                        if (web != null) {
                            web.loadUrl("http://127.0.0.1:" + loadedPort
                                    + "/?zbc=" + System.currentTimeMillis());
                        }
                    });
                    return true;
                }
                // 其余 zcode://（share/import、workspace/open）本壳不支持，吞掉避免错误页
                return u.startsWith("zcode://");
            }
            @Override public void onPageFinished(WebView v, String url) {
                super.onPageFinished(v, url);
                // 每帧都装一次：有些导航是整页 reload，注入的脚本会丢。
                // 目的见 installOAuthJumpGuard 的注释。
                // 已经到达授权站：清掉「已接管」标记，下一次登录才能再次接管
                if (url != null && (url.contains("zchat.z.ai") || url.contains("chat.z.ai"))) {
                    nudgeTakenFor = null;
                }
                installOAuthFetchBridge(v);
                installOAuthJumpGuard(v);
                // 独立兜底：不等 OAuth 回调（那个只在 zcode:// 回来后才触发）。
                // 用户点「浏览器授权登录」后若前端没跳走，这里 3 秒后会接管导航。
                // 周期性检查而不是一次性：用户可能在页面就绪很久之后才点登录按钮。
                // 用计数器限制总次数，避免页面长期停留时空转。
                oauthNudgeTicks = 0;
                scheduleOAuthNudge();
                deliverPendingOAuth();
                // 页面就绪后再补一次：DeliveryPendingOAuth 的 8 次重试只覆盖 onPageFinished
                // 之后约 3.2s，而 React 的 useEffect 在低端机上可能更晚才注册钩子。
                // 这里兜一个更长的窗口，避免「回调丢了但界面看起来正常」。
                if (pendingOAuthCallback != null) {
                    ui.postDelayed(MainActivity.this::deliverPendingOAuth, 3000);
                }
            }
            // 页面加载失败原先完全静默（既没有错误页也没有日志），
            // 404/ERR_CONNECTION_REFUSED 这类问题只能靠猜。这里落日志，
            // 并按主文档失败上报到状态栏，避免用户对着白屏无从下手。
            @Override public void onReceivedError(WebView v, android.webkit.WebResourceRequest req,
                                                  android.webkit.WebResourceError err) {
                boolean main = req != null && req.isForMainFrame();
                Log.e("ZBoxWeb", "onReceivedError main=" + main
                        + " code=" + (err == null ? "?" : err.getErrorCode())
                        + " desc=" + (err == null ? "?" : err.getDescription())
                        + " url=" + (req == null ? "?" : req.getUrl()));
                if (main) log("⚠ 页面加载失败（" + (err == null ? "?" : err.getDescription()) + "）");
            }
            @Override public void onReceivedHttpError(WebView v, android.webkit.WebResourceRequest req,
                                                      android.webkit.WebResourceResponse r) {
                boolean main = req != null && req.isForMainFrame();
                Log.e("ZBoxWeb", "onReceivedHttpError main=" + main
                        + " status=" + (r == null ? "?" : r.getStatusCode())
                        + " url=" + (req == null ? "?" : req.getUrl()));
                // 主文档 404 正是「孤儿 zserver 占着端口」那次的症状，必须显式报出来
                if (main && r != null && r.getStatusCode() >= 400) {
                    log("⚠ 页面返回 " + r.getStatusCode() + "（服务在跑但资源缺失，可能复用了旧进程）");
                }
            }
        });
        // JS 控制台消息转发到 logcat（tag=ZBoxConsole）：官方 UI 的客户端侧报错
        // （如归档点击未产生服务器请求时的异常）只有这里能看到
        web.setWebChromeClient(new android.webkit.WebChromeClient() {
            /**
             * 拦截 window.open，改用系统浏览器打开。
             *
             * 为什么必须拦：官方 web 的 openExternal 实现就是
             *   `openExternal: e => window.open(e, '_blank', 'noopener,noreferrer')`
             * （见 web/assets/index-*.js）。桌面版跑在 Electron 里，window.open 会被
             * 主进程接管并交给系统浏览器；而 WebView 里若不实现 onCreateWindow，
             * 行为是**在当前 WebView 内就地打开**。
             *
             * 后果（实测）：点「浏览器授权登录」后，WebView 自己跳到了
             *   https://zchat.z.ai/auth/oauth/authorize?...
             * 用户看到的授权页被塞在 App 里，授权完成后既回不到本地 UI，
             * 也拿不到 zcode:// 回调 —— 表现就是「授权完一直停在这个页面」。
             *
             * 现在把外部 http(s) 一律交给系统浏览器：
             *   授权在浏览器里完成 → 回调 zcode:// 由系统的 intent 处理
             *   （或由本 Activity 的 intent-filter 接住，见 AndroidManifest）。
             * 内部 127.0.0.1 的导航仍然留在 WebView 内。
             */
            /**
             * 官方 v4.0.0 的 web 登录是**同页跳转**，不是弹窗。
             *
             * 依据（官方源码 packages/web/src/auth/webAuthService.ts）：
             *   // Bug 原因：3.18 用 window.open 打开授权新标签、原页内存轮询。
             *   // App 内置浏览器里弹窗为 null、替换当前页或原页后台暂停，登录失败。
             *   // 改为同页跳转：flow 记入同源 pending，回调页继续完成。
             *   this.runtime.assign(authorizeUrl.toString());   // = window.location.assign
             *
             * 也就是说：点「浏览器授权登录」后，页面会在**当前 WebView 内**跳到
             * chat.z.ai 授权，授权完再重定向回 https://zcode.z.ai/remote/v4
             * （webRemoteCallbackUrl），由前端 WebCallbackPage.handleCallback 收尾。
             * 全程用 HTTP 重定向，不依赖 zcode:// scheme，也不需要系统浏览器。
             *
             * 因此这里**不接管** window.open：一旦接管就会把官方流程打断
             * （临时 WebView 只截一次 URL，页面拿不到授权结果）。
             * 保留默认行为即可；只有极少数仍用弹窗的旧路径才会走到下面的兜底。
             */
            @Override public boolean onCreateWindow(WebView view, boolean isDialog,
                                                    boolean isUserGesture, android.os.Message resultMsg) {
                // 让 WebView 按默认方式处理（官方同页跳转不经过这里，兜底交给系统浏览器）
                if (resultMsg == null) return false;
                try {
                    WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
                    final WebView proxy = new WebView(getApplicationContext());
                    final java.util.concurrent.atomic.AtomicBoolean once =
                            new java.util.concurrent.atomic.AtomicBoolean(false);
                    // 兜底回收：take() 只在「拿到 http(s)/zcode 目标」时才会 destroy。
                    // 若 window.open 的目标一直触发不到这两个回调（例如被拦在 about:blank、
                    // 或用户很快切走导致导航取消），proxy 会一直持有 WebView 与其 Context。
                    // 用 getApplicationContext() 构造已经避免泄漏 Activity，
                    // 这里再加一个 5s 超时，无论如何都回收，防止长期累积。
                    final Runnable reaper = () -> {
                        if (once.compareAndSet(false, true)) {
                            try { proxy.destroy(); } catch (Exception ignored) {}
                        }
                    };
                    ui.postDelayed(reaper, 5000);
                    proxy.setWebViewClient(new WebViewClient() {
                        private void take(String url) {
                            if (!once.compareAndSet(false, true)) return;
                            openExternal(url);
                            try { proxy.destroy(); } catch (Exception ignored) {}
                        }
                        @Override public boolean shouldOverrideUrlLoading(WebView v, android.webkit.WebResourceRequest req) {
                            take(req.getUrl().toString());
                            return true;
                        }
                        @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap favicon) {
                            super.onPageStarted(v, url, favicon);
                            if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) take(url);
                        }
                    });
                    transport.setWebView(proxy);
                    resultMsg.sendToTarget();
                    return true;
                } catch (Exception e) {
                    Log.w(TAG, "onCreateWindow 处理失败：" + e);
                    return false;
                }
            }

            /** 用系统浏览器打开外部链接；失败则退回 WebView 内加载并提示。 */
            private void openExternal(String url) {
                try {
                    android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(url));
                    i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                    log("已在系统浏览器中打开：" + shortUrl(url));
                } catch (Exception e) {
                    log("⚠ 无法打开系统浏览器，改为当前页加载：" + shortUrl(url));
                    if (web != null) web.loadUrl(url);
                }
            }

            private String shortUrl(String u) {
                if (u == null) return "?";
                int q = u.indexOf('?');
                return q > 0 ? u.substring(0, q) : u;
            }

            @Override public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
                Log.w("ZBoxConsole", "[" + m.messageLevel() + "] " + m.message());
                return true;
            }
        });
        web.setBackgroundColor(Color.parseColor("#101418"));
        root.removeAllViews();
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // 官方 UI 模式：侧边栏切换走 音量上键（派发 Ctrl+B），
        // 不再加悬浮按钮（官方 web 形态本身没有切换按钮——toggle 被门控在
        // usesCustomCaptionArea = isWindowsDesktop || isLinuxDesktop）
        // 加 cache-buster：index.html 由 zserver 直接托管，WebView 会按 URL
        // 缓存它；改完 web/index.html（如窄屏 CSS 补丁）后不换 URL 就永远拿到
        // 旧版本，表现为「改了 HTML 但界面没变」。
        web.loadUrl("http://127.0.0.1:" + ZSERVER_PORT + "/?zb=" + System.currentTimeMillis());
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
                    // 交付成功 ≠ 界面已变成登录后状态：前端要经 WebSocket RPC 向 server
                    // 兑换 token 再切换路由，中间有几百毫秒到数秒的空窗。
                    // 实测「授权后停在登录页」就是这个空窗 —— token 其实已写入
                    // provider_config.json，但 React 还停在欢迎页，用户以为失败。
                    // 这里延迟复查：若页面仍停在登录页（存在「浏览器授权登录」文案），
                    // 就带 cache-buster 重载一次，让前端以已登录状态重新初始化。
                    ui.postDelayed(MainActivity.this::verifyLoginSettled, 4000);
                } else if (value.contains("ERR:")) {
                    log("OAuth 处理出错：" + value.replace("\"", ""));
                    pendingOAuthCallback = null; oauthRetries = 0;
                } else if (oauthRetries < 25) {
                    // 8×400ms=3.2s 不够：冷启动（尤其首装解压后）React 要等
                    // server-info / setting 拉完才挂载 useEffect，实测可到 8~10s。
                    // 放宽到 25×400ms=10s，仍失败才报「钩子未就绪」。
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
     *  是内存耗尽事故的存量构成。
     *
     *  注意不能在主线程等：原先在这里同步 exec + waitFor，su 冷启动 + pkill
     *  实测要几百毫秒，退到桌面时就是一次可见的卡顿（严重时 ANR）。
     *  这里丢到后台线程，不等结果、也不往已销毁的 UI 写日志。 */
    @Override protected void onDestroy() {
        try {
            if (rootfsDir.exists()) {
                Thread t = new Thread(() -> {
                    try {
                        Process p = Runtime.getRuntime().exec(
                                new String[]{"su", "-c", "pkill -f 'zcode.cjs app-server' 2>/dev/null"});
                        p.waitFor();
                    } catch (Exception e) {
                        Log.w(TAG, "回收 agent 失败：" + e);
                    }
                }, "zbox-kill-agent");
                t.setDaemon(true);
                t.start();
            }
        } catch (Exception ignored) {}
        // 清掉所有延迟回调：它们都持有 Activity 强引用（MainActivity.this::xxx），
        // Activity 销毁后若仍排队，会在已 destroy 的 WebView 上执行 evaluateJavascript，
        // 轻则 logcat 刷 "WebView.destroy() called but WebView is still doing work"，
        // 重则抛 IllegalStateException。用 removeCallbacksAndMessages(null) 一次清干净。
        try {
            if (ui != null) ui.removeCallbacksAndMessages(null);
        } catch (Exception ignored) {}
        if (web != null) {
            try {
                web.stopLoading();
                web.setWebChromeClient(null);
                web.setWebViewClient(new WebViewClient());   // 先摘掉自定义 client，避免销毁期间回调
                web.destroy();
            } catch (Exception e) {
                Log.w(TAG, "销毁 WebView 失败：" + e);
            }
        }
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

    /**
     * 读取 assets 中某文件大小（用于复制前估算空间），失败返回 -1。
     *
     * 必须用 openFd().getLength()：原实现用 read() 循环把 126MB 整个读一遍
     * 只为了得到一个长度（实测本机 193ms，且白白吃掉一段内存带宽）。
     * 压缩资产拿不到 FD 时才退回流式计数——那种情况下长度确实只能靠读。
     * 注意：不能用 InputStream.available()，它只返回「可无阻塞读取的字节数」，
     * 对压缩流往往远小于真实大小，会让空间校验形同虚设。
     */
    long assetSize(String name) {
        try (AssetFileDescriptor afd = getAssets().openFd(name)) {
            long len = afd.getLength();
            if (len > 0) return len;
        } catch (Exception ignored) {
            // 压缩资产：没有 FD，下面退回流式计数
        }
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
