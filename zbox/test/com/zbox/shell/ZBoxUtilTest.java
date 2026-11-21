package com.zbox.shell;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * ZBoxUtil 单元测试（纯 JVM，无需 Android 设备）。
 *
 * 覆盖审查清单中点出的三处高风险逻辑：
 *   - firstLine：root 检查结果展示
 *   - readTail：日志取末尾（曾误取开头，导致报错永远看不到）
 *   - parseConfig / intOr：端口配置解析（曾 4 处各自写死导致静默失配）
 *   - originAllowed：跨域判定（bridge 加鉴权后的安全边界）
 */
public class ZBoxUtilTest {

    // ---------- firstLine ----------

    @Test
    public void firstLine_takesFirstLineAndTrims() {
        assertEquals("uid=0(root)", ZBoxUtil.firstLine("  uid=0(root)  \nrest here"));
    }

    @Test
    public void firstLine_singleLineNoNewline() {
        assertEquals("abc", ZBoxUtil.firstLine("abc"));
    }

    @Test
    public void firstLine_emptyAndNull() {
        assertEquals("", ZBoxUtil.firstLine(""));
        assertEquals("", ZBoxUtil.firstLine(null));
    }

    @Test
    public void firstLine_leadingNewlineGivesEmpty() {
        // 首行就是空行时返回空串，而不是把第二行内容当成首行
        assertEquals("", ZBoxUtil.firstLine("\nsecond"));
    }

    // ---------- readTail ----------

    @Test
    public void readTail_returnsTailNotHead() throws Exception {
        File f = File.createTempFile("zbox", ".log");
        f.deleteOnExit();
        try (FileOutputStream fo = new FileOutputStream(f)) {
            fo.write("HEAD\n".getBytes(StandardCharsets.UTF_8));
            for (int i = 0; i < 200; i++) fo.write(("line" + i + "\n").getBytes(StandardCharsets.UTF_8));
            fo.write("TAIL_MARKER\n".getBytes(StandardCharsets.UTF_8));
        }
        String got = ZBoxUtil.readTail(f, 64);
        assertTrue("应包含末尾内容", got.contains("TAIL_MARKER"));
        assertFalse("不应包含开头内容", got.contains("HEAD"));
        assertTrue("截断时应有前略标记", got.startsWith("…(前略)"));
    }

    @Test
    public void readTail_smallFileNoTruncationMarker() throws Exception {
        File f = File.createTempFile("zbox", ".log");
        f.deleteOnExit();
        Files.write(f.toPath(), "small".getBytes(StandardCharsets.UTF_8));
        String got = ZBoxUtil.readTail(f, 1024);
        assertEquals("small", got);
    }

    @Test
    public void readTail_missingFileReturnsEmpty() {
        assertEquals("", ZBoxUtil.readTail(new File("/definitely/not/here.log"), 100));
    }

    @Test
    public void readTail_handlesUtf8Boundary() throws Exception {
        File f = File.createTempFile("zbox", ".log");
        f.deleteOnExit();
        // 中文每个字 3 字节，从中间截断会产生半个字符；这里只要求不抛异常
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 100; i++) sb.append("中文日志");
        Files.write(f.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        String got = ZBoxUtil.readTail(f, 31); // 故意不落在字符边界
        assertTrue("不应抛异常且返回非空", got.length() > 0);
    }

    // ---------- parseConfig ----------

    @Test
    public void parseConfig_skipsCommentsAndBlankLines() {
        String txt = "# comment\n\nZBOX_BRIDGE_PORT=32123\n  ZSERVER_PORT = 3030  \n";
        Map<String, String> cfg = ZBoxUtil.parseConfig(txt);
        assertEquals("32123", cfg.get("ZBOX_BRIDGE_PORT"));
        assertEquals("3030", cfg.get("ZSERVER_PORT"));
        assertEquals(2, cfg.size());
    }

    @Test
    public void parseConfig_ignoresMalformedLines() {
        Map<String, String> cfg = ZBoxUtil.parseConfig("noequals\n=novalue\nA=1");
        assertEquals(1, cfg.size());
        assertEquals("1", cfg.get("A"));
    }

    @Test
    public void parseConfig_valueMayContainEquals() {
        Map<String, String> cfg = ZBoxUtil.parseConfig("K=a=b");
        assertEquals("a=b", cfg.get("K"));
    }

    // ---------- intOr ----------

    @Test
    public void intOr_parsesAndFallsBack() {
        Map<String, String> cfg = ZBoxUtil.parseConfig("P=8080\nBAD=abc");
        assertEquals(8080, ZBoxUtil.intOr(cfg, "P", 1));
        assertEquals(1, ZBoxUtil.intOr(cfg, "BAD", 1));   // 非法值回退默认
        assertEquals(1, ZBoxUtil.intOr(cfg, "MISSING", 1)); // 缺失回退默认
        assertEquals(1, ZBoxUtil.intOr(null, "P", 1));
    }

    // ---------- originAllowed ----------

    @Test
    public void originAllowed_acceptsLocalAndNonBrowser() {
        assertTrue(ZBoxUtil.originAllowed(null));            // curl 等无 Origin
        assertTrue(ZBoxUtil.originAllowed(""));              // 空
        assertTrue(ZBoxUtil.originAllowed("null"));          // WebView file://
        assertTrue(ZBoxUtil.originAllowed("http://127.0.0.1:32123"));
        assertTrue(ZBoxUtil.originAllowed("http://localhost:32123"));
        assertTrue(ZBoxUtil.originAllowed("https://127.0.0.1"));
    }

    @Test
    public void originAllowed_rejectsExternal() {
        assertFalse(ZBoxUtil.originAllowed("https://evil.com"));
        assertFalse(ZBoxUtil.originAllowed("http://127.0.0.1.evil.com")); // 前缀伪装
        assertFalse(ZBoxUtil.originAllowed("http://localhost.evil.com"));
        assertFalse(ZBoxUtil.originAllowed("file:///etc/passwd"));
        assertFalse(ZBoxUtil.originAllowed("http://192.168.1.5:32123"));
    }
}