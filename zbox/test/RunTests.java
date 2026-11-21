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
        Map<String,String> cfg = ZBoxUtil.parseConfig("# c\n\nZBOX_BRIDGE_PORT=32123\n  ZSERVER_PORT = 3030  \n");
        eq("端口1", "32123", cfg.get("ZBOX_BRIDGE_PORT"));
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

        System.out.println("== originAllowed ==");
        isTrue("null 放行", ZBoxUtil.originAllowed(null));
        isTrue("空串放行", ZBoxUtil.originAllowed(""));
        isTrue("file:// (null) 放行", ZBoxUtil.originAllowed("null"));
        isTrue("127.0.0.1", ZBoxUtil.originAllowed("http://127.0.0.1:32123"));
        isTrue("localhost", ZBoxUtil.originAllowed("http://localhost:32123"));
        isTrue("https 127", ZBoxUtil.originAllowed("https://127.0.0.1"));
        isTrue("拒绝 evil.com", !ZBoxUtil.originAllowed("https://evil.com"));
        isTrue("拒绝前缀伪装", !ZBoxUtil.originAllowed("http://127.0.0.1.evil.com"));
        isTrue("拒绝 localhost 伪装", !ZBoxUtil.originAllowed("http://localhost.evil.com"));
        isTrue("拒绝 file://", !ZBoxUtil.originAllowed("file:///etc/passwd"));
        isTrue("拒绝内网 IP", !ZBoxUtil.originAllowed("http://192.168.1.5:32123"));

        System.out.println("\n结果: PASS=" + pass + " FAIL=" + fail);
        if (fail > 0) System.exit(1);
    }
}
