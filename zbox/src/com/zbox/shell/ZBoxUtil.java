package com.zbox.shell;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ZBox 中不依赖 Android 框架的纯逻辑。
 *
 * 抽出来的目的：这些函数原先散在 MainActivity 里，因为继承 Activity
 * 而无法在普通 JVM 上跑单元测试，导致「日志取末尾」「配置解析」
 * 这类容易写错的逻辑只能靠装机试。放在这里可以直接 JUnit 覆盖。
 *
 * 注：原 originAllowed()（bridge 跨域判定）随 2026-11-28 移除 bridge 一并删除。
 */
public final class ZBoxUtil {

    private ZBoxUtil() {}

    /** 取首行并去掉首尾空白（用于展示 root 检查结果的第一行） */
    public static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        return (i < 0 ? s : s.substring(0, i)).trim();
    }

    /**
     * 读取文件末尾至多 maxBytes 字节。
     *
     * 日志可能很大（全量读会 OOM），而真正的报错总在末尾，
     * 所以必须从尾部读；截断时加「前略」标记，避免读者误以为这是全部内容。
     */
    public static String readTail(File f, int maxBytes) {
        if (f == null || !f.isFile() || maxBytes <= 0) return "";
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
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

    /**
     * 读取文件开头至多 maxBytes 字节（用于版本戳这类小文件）。
     *
     * 与 readTail 相对：版本戳只有十几字节，取尾部没有意义；
     * 全量读则可能因文件被写坏而吃掉内存，故同样设上限。
     */
    public static String readHead(File f, int maxBytes) {
        if (f == null || !f.isFile() || maxBytes <= 0) return "";
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = Math.min(raf.length(), maxBytes);
            if (len <= 0) return "";
            byte[] b = new byte[(int) len];
            raf.readFully(b);
            return new String(b, StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 拼出 WebView 缓存的失效判据。
     *
     * 为什么需要它：zserver 托管静态资源时对非 index.html 一律返回
     * `public, max-age=31536000, immutable`（见 layer3 的 entry-http.js），
     * 只要 URL 不变就永远命中缓存；而这块缓存里同时装着 V8 的 Code Cache
     * （每个 JS 一个编译产物）。所以「每次启动都 clearCache(true)」等于
     * 每次冷启动都把 7.4MB 主 bundle 重新解析编译一遍。
     *
     * 判据取三个会随换包而变的量：layer3 版本戳、index.html 的长度与 mtime。
     * 任一变化 → 戳变 → 清缓存；全部不变 → 沿用缓存。
     * 官方 web 产物是内容哈希命名（index-&lt;hash&gt;.js），bundle 一变文件名就变，
     * index.html 必然跟着变，所以后两项单独就足以覆盖换包；
     * 版本戳是附加信号，且它由 root 侧生成、权限不一定对 App 可读，
     * 因此读不到时不应视为「判据失效」（详见 MainActivity.applyCachePolicy）。
     */
    public static String cacheStamp(String layerVer, long indexLen, long indexMtime) {
        String v = layerVer == null ? "" : layerVer.trim();
        return v + "|" + indexLen + "|" + indexMtime;
    }

    /**
     * 解析 zbox.conf 形式的 KEY=VALUE 文本。
     *
     * 规则：跳过空行与 # 注释；不含 '=' 的行忽略；key 与 value 去首尾空白。
     * 返回顺序稳定的 Map，便于测试与日志输出。
     */
    public static Map<String, String> parseConfig(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        if (text == null) return out;
        for (String raw : text.split("\n")) {
            String t = raw.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            int eq = t.indexOf('=');
            if (eq <= 0) continue;
            String k = t.substring(0, eq).trim();
            String v = t.substring(eq + 1).trim();
            if (!k.isEmpty()) out.put(k, v);
        }
        return out;
    }

    /** 从配置 Map 取整数，缺失或非法时返回 def */
    public static int intOr(Map<String, String> cfg, String key, int def) {
        if (cfg == null) return def;
        String v = cfg.get(key);
        if (v == null) return def;
        try { return Integer.parseInt(v.trim()); } catch (NumberFormatException e) { return def; }
    }

    /**
     * OAuth JS 桥允许的路径白名单。
     *
     * JavascriptInterface 会暴露给当前 WebView 的页面，不能因此变成任意 URL
     * 代理。这里只允许官方 webRegionalOAuth.ts 使用的 /api/v1/oauth/cli/*
     * 相对路径；上游主机固定为 https://zcode.z.ai，path 里再出现 scheme、
     * 反斜线或控制字符也拒绝，防止被拼成其他目标。
     */
    public static boolean isOAuthCliPath(String value) {
        if (value == null || value.length() < 1 || value.length() > 4096) return false;
        if (!value.startsWith("/api/v1/oauth/cli/")) return false;
        if (value.contains("://") || value.contains("\\")) return false;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x20 || ch == 0x7f) return false;
        }
        return true;
    }
}