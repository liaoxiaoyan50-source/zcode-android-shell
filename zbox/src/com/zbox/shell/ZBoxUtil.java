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
     * 判断 Origin 是否允许跨域访问 bridge。
     *
     * 无 Origin（同源/非浏览器客户端）与 "null"（WebView 的 file:// 页面）放行，
     * 其余只允许 127.0.0.1 / localhost。与 bridge.cjs 的 originAllowed() 保持一致。
     */
    public static boolean originAllowed(String origin) {
        if (origin == null || origin.isEmpty()) return true;
        if ("null".equals(origin)) return true;
        return origin.matches("^https?://(127\\.0\\.0\\.1|localhost)(:\\d+)?$");
    }
}