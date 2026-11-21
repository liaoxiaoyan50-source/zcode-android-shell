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
        byte[] out = readAll(p.getInputStream());
        String err = new String(readAll(p.getErrorStream()));
        int code = p.waitFor();
        return "exit=" + code + "\n" + new String(out) + (err.isEmpty() ? "" : "\n[err] " + err.trim());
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
        try (FileOutputStream fo = new FileOutputStream(f)) { fo.write(real.getBytes()); }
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
                  + "pgrep -f bridge.js >/dev/null 2>&1 && echo BRIDGE_UP || echo BRIDGE_DOWN\n");
            String r0 = su(check);
            log("root: " + firstLine(r0));
            if (!r0.contains("uid=0")) { fail("未获得 root（chroot 必需）\n" + r0); return; }
            boolean l1ok = r0.contains("L1_OK"), l2ok = r0.contains("L2_OK");

            // 1) Layer1: 解压 ubuntu rootfs（首次）
            if (!l1ok) {
                log("解压 Layer1（ubuntu rootfs，约 400M，请稍候）…");
                File t1 = new File(filesDir, "layer1.tar.gz");
                copyAsset("layer1.tar.gz", t1);
                String e1 = writeScript("zextract1.sh",
                        "mkdir -p %R% && tar -xzf %F%/layer1.tar.gz -C %R% && echo EXTRACT1_OK\n");
                String r1 = su(e1);
                if (!r1.contains("EXTRACT1_OK")) { fail("Layer1 解压失败\n" + r1); return; }
                log("Layer1 完成");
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
                  + "mountpoint -q $R/workspace 2>/dev/null || mount -o bind " + WORKSPACE_SRC + " $R/workspace 2>/dev/null"
                  + " || mount -o bind /mnt/pass_through/0/emulated/0/Zcode $R/workspace 2>/dev/null\n"
                  + "if [ -f $R/opt/zserver/bin/zserver.sh ]; then\n"
                  + "  if ! pgrep -f \"entry-http\" >/dev/null 2>&1; then\n"
                  + "    nohup chroot $R /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
                  + " HOME=/root TERM=xterm LANG=C.UTF-8 /opt/zserver/bin/zserver.sh"
                  + " > $F/zserver.log 2>&1 &\n"
                  + "  fi\n"
                  + "else echo NO_ZSERVER; fi\n"
                  + "if ! pgrep -f \"bin/bridge.cjs\" >/dev/null 2>&1; then\n"
                  + "  nohup chroot $R /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
                  + " HOME=/root TERM=xterm LANG=C.UTF-8 /opt/zbox/bin/zbox-bridge.sh"
                  + " > $F/bridge.log 2>&1 &\n"
                  + "fi\n"
                  + "echo BOOT_SCRIPT_DONE\n");
            String r2 = su(boot);
            if (!r2.contains("BOOT_SCRIPT_DONE")) { fail("boot 失败\n" + r2); return; }
            if (r2.contains("L2_NOT_FOUND")) { fail("缺少 layer2.tar.gz（放到 " + WORKSPACE_SRC + "）"); return; }
            if (r2.contains("L2_INSTALLED")) log("Layer2 安装完成");
            if (r2.contains("L3_INSTALLED")) log("Layer3（官方 server+UI）安装完成");
            if (r2.contains("NO_ZSERVER")) log("提示：未找到官方 server 层，仅桥接模式");

            // 3) 等官方 server（3030）就绪；桥（32123）作兜底
            log("等待官方 UI server (127.0.0.1:3030)…");
            boolean up = false;
            for (int i = 0; i < 60; i++) {
                if (httpOk("http://127.0.0.1:3030/api/server-info", 1500)) { up = true; break; }
                Thread.sleep(1000);
            }
            if (!up) {
                log("官方 server 未就绪，回退桥接模式…");
                for (int i = 0; i < 30; i++) {
                    if (httpOk("http://127.0.0.1:" + BRIDGE_PORT + "/status", 1500)) { up = true; break; }
                    Thread.sleep(1000);
                }
            }
            if (!up) {
                File bl = new File(filesDir, "zserver.log");
                String tail = "";
                try (FileInputStream fi = new FileInputStream(bl)) {
                    byte[] b = readAll(fi);
                    tail = new String(b);
                } catch (Exception ignored) {}
                File bl2 = new File(filesDir, "bridge.log");
                try (FileInputStream fi = new FileInputStream(bl2)) {
                    byte[] b = readAll(fi);
                    tail += "\n---bridge---\n" + new String(b);
                } catch (Exception ignored) {}
                fail("server 未就绪\n" + tail.substring(0, Math.min(tail.length(), 800)));
                return;
            }
            log("server 就绪 ✓ 打开官方 UI");

            // 4) WebView
            ui.post(this::openWeb);
        } catch (Exception e) {
            fail("异常: " + e);
        }
    }

    void openWeb() {
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        web.setWebViewClient(new WebViewClient());
        web.setBackgroundColor(Color.parseColor("#101418"));
        root.removeAllViews();
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        web.loadUrl("http://127.0.0.1:3030/");
    }

    @Override public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    boolean httpOk(String url, int timeoutMs) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            return c.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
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
