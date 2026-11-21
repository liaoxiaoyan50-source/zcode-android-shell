package com.zbox.shell;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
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
 * 引导流程：root 检查 → 解压 Layer1(ubuntu rootfs, APK assets) → Layer2(node+zcode, sdcard/URL)
 * → root 挂载 + chroot 拉起 bridge.js → WebView 打开本机 UI。
 */
public class MainActivity extends Activity {
    static final String TAG = "ZBox";
    static final int BRIDGE_PORT = 32123;
    static final String WORKSPACE_SRC = "/storage/emulated/0/Zcode";
    /** 单个 su 脚本的执行上限，超时即销毁进程 */
    static final long SU_TIMEOUT_MS = 300_000L;

    File filesDir, rootfsDir;
    FrameLayout root;
    TextView status;
    WebView web;
    Handler ui;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        filesDir = getFilesDir();
        rootfsDir = new File(filesDir, "rootfs");
        ui = new Handler(Looper.getMainLooper());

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

    /** 读取文件末尾 maxBytes 字节（日志可能很大，全量读会 OOM；且报错在末尾） */
    static String readTail(File f, int maxBytes) {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long len = raf.length();
            long start = Math.max(0, len - maxBytes);
            raf.seek(start);
            byte[] b = new byte[(int) (len - start)];
            raf.readFully(b);
            return (start > 0 ? "…(前略)\n" : "") + new String(b, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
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

    /** 写一个 root 侧脚本（占位符 %R%/%F% 由这里替换成真实路径） */
    String writeScript(String name, String body) throws Exception {
        String real = body
                .replace("%R%", rootfsDir.getAbsolutePath())
                .replace("%F%", filesDir.getAbsolutePath());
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
            String check = writeScript("zcheck.sh",
                    "id; echo ---; [ -f %R%/etc/os-release ] && echo L1_OK || echo L1_MISSING; "
                  + "[ -f %R%/opt/zbox/bin/zbox-bridge.sh ] && echo L2_OK || echo L2_MISSING; "
                  + "pgrep -f bridge[.]cjs >/dev/null 2>&1 && echo BRIDGE_UP || echo BRIDGE_DOWN\n");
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
                String e1 = writeScript("zextract1.sh",
                        "mkdir -p %R% && tar -xzf %F%/layer1.tar.gz -C %R% && echo EXTRACT1_OK\n");
                String r1 = su(e1);
                if (!r1.contains("EXTRACT1_OK")) { fail("Layer1 解压失败\n" + r1); return; }
                // 解压成功后删除临时 tar：原先从不删除，长期白占 120MB
                if (t1.delete()) log("Layer1 完成（已清理临时包）");
                else log("Layer1 完成（临时包删除失败：" + t1 + "）");
            } else log("Layer1 已就绪");

            // 2) boot: 挂载 + Layer2/Layer3（缺则从工作区取）+ 拉起 zserver 与 bridge
            log("挂载 + 启动官方 server…");
            String boot = writeScript("zboot.sh",
                    "R=%R%\nF=%F%\n"
                  + "mountpoint -q $R/dev  2>/dev/null || mount -o bind /dev $R/dev\n"
                  + "mountpoint -q $R/proc || mount -t proc proc $R/proc\n"
                  + "mountpoint -q $R/sys  || mount -t sysfs sys $R/sys\n"
                  + "if [ ! -f $R/opt/zbox/bin/zbox-bridge.sh ]; then\n"
                  + "  if [ -f " + WORKSPACE_SRC + "/layer2.tar.gz ]; then\n"
                  + "    mkdir -p $R/opt\n"
                  + "    tar -xzf " + WORKSPACE_SRC + "/layer2.tar.gz -C $R && echo L2_INSTALLED\n"
                  + "  else echo L2_NOT_FOUND; fi\n"
                  + "fi\n"
                  + "if [ ! -f $R/opt/zserver/bin/zserver.sh ]; then\n"
                  + "  if [ -f " + WORKSPACE_SRC + "/layer3.tar.gz ]; then\n"
                  + "    tar -xzf " + WORKSPACE_SRC + "/layer3.tar.gz -C $R && echo L3_INSTALLED\n"
                  + "  else echo L3_NOT_FOUND; fi\n"
                  + "fi\n"
                  + "mkdir -p " + WORKSPACE_SRC + " $R/workspace 2>/dev/null\n"
                  // 工作区挂载：三级回退，每一步都留下可判断的结果。
                  // 原实现整条链 2>/dev/null，挂载失败完全无声——表现为「选择文件夹」报「无子目录」。
                  //
                  // 注意判据：Android 的 /storage 是 FUSE 挂载，`mountpoint -q` 对这类路径
                  // 可能返回「非挂载点」，若据此再 bind 一次会把正常内容盖掉。
                  // 因此先用「目录非空」判断是否已就绪，再退化为 mountpoint。
                  + "WS_OK=0\n"
                  + "if [ -n \"$(ls -A $R/workspace 2>/dev/null | head -1)\" ]; then\n"
                  + "  echo WS_READY_EXISTING; WS_OK=1\n"
                  + "elif mountpoint -q $R/workspace 2>/dev/null; then\n"
                  + "  echo WS_MOUNTED_EMPTY; WS_OK=1\n"
                  + "elif mount -o bind " + WORKSPACE_SRC + " $R/workspace 2>$F/ws-mount.err; then\n"
                  + "  echo WS_MOUNTED_SDCARD; WS_OK=1\n"
                  + "elif mount -o bind /mnt/pass_through/0/emulated/0/Zcode $R/workspace 2>>$F/ws-mount.err; then\n"
                  + "  echo WS_MOUNTED_PASSTHROUGH; WS_OK=1\n"
                  + "else\n"
                  + "  echo WS_MOUNT_FAILED\n"
                  + "  cat $F/ws-mount.err 2>/dev/null | head -3\n"
                  + "fi\n"
                  // 最终校验：标记成功但实际为空，说明挂载源本身是空的
                  + "if [ \"$WS_OK\" = \"1\" ] && [ -z \"$(ls -A $R/workspace 2>/dev/null | head -1)\" ]; then echo WS_EMPTY; fi\n"
                  + "if [ -f $R/opt/zserver/bin/zserver.sh ]; then\n"
                  // 用「端口是否在听」判定，而不是进程名：进程名匹配会被同名无关进程骗到，
                  // 也会在服务僵死时误判为「已运行」而跳过重启（实测发生过）。
                  + "  if ! (command -v ss >/dev/null && ss -ltn 2>/dev/null | grep -q ':3030 ') && ! (pgrep -f \"entry-http\" >/dev/null 2>&1); then\n"
                  + "    nohup chroot $R /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
                  + " HOME=/root TERM=xterm LANG=C.UTF-8 /opt/zserver/bin/zserver.sh"
                  + " > $F/zserver.log 2>&1 &\n"
                  + "    echo ZSERVER_STARTED\n"
                  + "  else echo ZSERVER_RUNNING; fi\n"
                  + "else echo NO_ZSERVER; fi\n"
                  + "if ! pgrep -f \"bin/bridge[.]cjs\" >/dev/null 2>&1; then\n"
                  + "  nohup chroot $R /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
                  + " HOME=/root TERM=xterm LANG=C.UTF-8 /opt/zbox/bin/zbox-bridge.sh"
                  + " > $F/bridge.log 2>&1 &\n"
                  + "  echo BRIDGE_STARTED\n"
                  + "else echo BRIDGE_RUNNING; fi\n"
                  + "echo BOOT_SCRIPT_DONE\n");
            String r2 = su(boot);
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

            // 3) 等官方 server（3030）就绪；桥（32123）作兜底
            log("等待官方 UI server (127.0.0.1:3030)…");
            boolean up = false;
            // 记录实际就绪端口：原实现两个分支都只置 up=true，
            // 而 openWeb() 写死 3030，导致回退到桥之后仍然打开 3030 → 必然白屏。
            int readyPort = 0;
            for (int i = 0; i < 60; i++) {
                if (httpOk("http://127.0.0.1:3030/api/server-info", 1500)) { up = true; readyPort = 3030; break; }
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
        int port = readyPortArg == 0 ? 3030 : readyPortArg;
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        // 本地 127.0.0.1 页面不需要 file:// 访问能力。
        // 但桥模式要加载 file:///android_asset/ —— 该路径由 allowFileAccess 控制，
        // 所以只在官方 UI 模式下关闭。
        s.setAllowFileAccess(false);
        web.setWebViewClient(new WebViewClient());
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
            web.loadUrl("file:///android_asset/www/index.html");
        } else {
            web.loadUrl("http://127.0.0.1:" + port + "/");
        }
    }

    @Override public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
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
        int i = s.indexOf('\n');
        return (i < 0 ? s : s.substring(0, i)).trim();
    }

    void fail(final String msg) {
        Log.e(TAG, msg);
        ui.post(() -> { status.append("\n\n[失败] " + msg); status.setTextColor(0xFFFF8A8A); });
    }
}
