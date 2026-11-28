import com.zbox.shell.ZBoxUtil;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

/**
 * 最小测试运行器：不依赖 JUnit jar（环境里没有），
 * 直接调用 ZBoxUtil 的纯函数并断言，行为与 ZBoxUtilTest 一致。
 */
public class RunTests {
    static int pass = 0, fail = 0;

    static void eq(String name, Object exp, Object got) {
        if (exp == null ? got == null : exp.equals(got)) { pass++; System.out.println("  PASS " + name); }
        else { fail++; System.out.println("  FAIL " + name + "  expected=" + exp + " got=" + got); }
    }
    static void isTrue(String name, boolean v) {
        if (v) { pass++; System.out.println("  PASS " + name); }
        else { fail++; System.out.println("  FAIL " + name); }
    }

    public static void main(String[] a) throws Exception {
        System.out.println("== firstLine ==");
        eq("首行+trim", "uid=0(root)", ZBoxUtil.firstLine("  uid=0(root)  \nrest"));
        eq("单行", "abc", ZBoxUtil.firstLine("abc"));
        eq("空串", "", ZBoxUtil.firstLine(""));
        eq("null", "", ZBoxUtil.firstLine(null));
        eq("首行空行", "", ZBoxUtil.firstLine("\nsecond"));

        System.out.println("== readTail ==");
        File f = File.createTempFile("zbox", ".log"); f.deleteOnExit();
        try (FileOutputStream fo = new FileOutputStream(f)) {
            fo.write("HEAD\n".getBytes(StandardCharsets.UTF_8));
            for (int i = 0; i < 200; i++) fo.write(("line" + i + "\n").getBytes(StandardCharsets.UTF_8));
            fo.write("TAIL_MARKER\n".getBytes(StandardCharsets.UTF_8));
        }
        String got = ZBoxUtil.readTail(f, 64);
        isTrue("含末尾标记", got.contains("TAIL_MARKER"));
        isTrue("不含开头内容", !got.contains("HEAD"));
        isTrue("有前略标记", got.startsWith("…(前略)"));

        File small = File.createTempFile("zbox", ".log"); small.deleteOnExit();
        Files.write(small.toPath(), "small".getBytes(StandardCharsets.UTF_8));
        eq("小文件不截断", "small", ZBoxUtil.readTail(small, 1024));
        eq("文件不存在", "", ZBoxUtil.readTail(new File("/nope/x.log"), 100));

        File cn = File.createTempFile("zbox", ".log"); cn.deleteOnExit();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 100; i++) sb.append("中文日志");
        Files.write(cn.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        isTrue("非字符边界不抛异常", ZBoxUtil.readTail(cn, 31).length() > 0);

        System.out.println("== parseConfig ==");
        Map<String,String> cfg = ZBoxUtil.parseConfig("# c\n\nPORT_A=32123\n  ZSERVER_PORT = 3030  \n");
        eq("端口1", "32123", cfg.get("PORT_A"));
        eq("端口2", "3030", cfg.get("ZSERVER_PORT"));
        eq("条目数", 2, cfg.size());
        Map<String,String> m2 = ZBoxUtil.parseConfig("noequals\n=novalue\nA=1");
        eq("忽略畸形行", 1, m2.size());
        eq("值含等号", "a=b", ZBoxUtil.parseConfig("K=a=b").get("K"));

        System.out.println("== intOr ==");
        Map<String,String> c2 = ZBoxUtil.parseConfig("P=8080\nBAD=abc");
        eq("正常解析", 8080, ZBoxUtil.intOr(c2, "P", 1));
        eq("非法回退", 1, ZBoxUtil.intOr(c2, "BAD", 1));
        eq("缺失回退", 1, ZBoxUtil.intOr(c2, "MISSING", 1));
        eq("null map", 1, ZBoxUtil.intOr(null, "P", 1));

        System.out.println("== readHead ==");
        File vf = File.createTempFile("zbox", ".ver"); vf.deleteOnExit();
        Files.write(vf.toPath(), "20261128062319\n".getBytes(StandardCharsets.UTF_8));
        eq("版本戳取头并去空白", "20261128062319", ZBoxUtil.readHead(vf, 64));
        File longFile = File.createTempFile("zbox", ".txt"); longFile.deleteOnExit();
        Files.write(longFile.toPath(), "ABCDEFGHIJ".getBytes(StandardCharsets.UTF_8));
        eq("超长只取前 N 字节", "ABCD", ZBoxUtil.readHead(longFile, 4));
        eq("空文件返回空串", "", ZBoxUtil.readHead(File.createTempFile("zbox", ".empty"), 64));
        eq("文件不存在返回空串", "", ZBoxUtil.readHead(new File("/nope/x.ver"), 64));
        eq("null 返回空串", "", ZBoxUtil.readHead(null, 64));
        eq("maxBytes<=0 返回空串", "", ZBoxUtil.readHead(vf, 0));

        System.out.println("== cacheStamp ==");
        String base = ZBoxUtil.cacheStamp("v1", 100, 200);
        eq("同输入同戳", base, ZBoxUtil.cacheStamp("v1", 100, 200));
        isTrue("版本变了戳要变", !base.equals(ZBoxUtil.cacheStamp("v2", 100, 200)));
        isTrue("长度变了戳要变", !base.equals(ZBoxUtil.cacheStamp("v1", 101, 200)));
        isTrue("mtime 变了戳要变", !base.equals(ZBoxUtil.cacheStamp("v1", 100, 201)));
        eq("null 版本按空串算", ZBoxUtil.cacheStamp(null, 100, 200), ZBoxUtil.cacheStamp("", 100, 200));
        eq("版本首尾空白被折叠", ZBoxUtil.cacheStamp(" v1 ", 100, 200), base);

        System.out.println("== OAuth CLI 路径白名单 ==");
        isTrue("允许 init", ZBoxUtil.isOAuthCliPath("/api/v1/oauth/cli/init"));
        isTrue("允许 poll 与查询", ZBoxUtil.isOAuthCliPath("/api/v1/oauth/cli/poll/abc?x=1"));
        isTrue("允许 callback", ZBoxUtil.isOAuthCliPath("/api/v1/oauth/cli/callback/zai_cn?code=a&state=b"));
        isTrue("拒绝其他 API", !ZBoxUtil.isOAuthCliPath("/api/v1/users"));
        isTrue("拒绝绝对 URL", !ZBoxUtil.isOAuthCliPath("https://evil.example/api/v1/oauth/cli/init"));
        isTrue("拒绝路径里的 scheme", !ZBoxUtil.isOAuthCliPath("/api/v1/oauth/cli/https://evil.example"));
        isTrue("拒绝反斜线", !ZBoxUtil.isOAuthCliPath("/api/v1/oauth/cli/\\init"));
        isTrue("拒绝控制字符", !ZBoxUtil.isOAuthCliPath("/api/v1/oauth/cli/init\r\nX: y"));
        isTrue("拒绝空值", !ZBoxUtil.isOAuthCliPath(null));

        System.out.println("\n结果: PASS=" + pass + " FAIL=" + fail);
        if (fail > 0) System.exit(1);
    }
}
