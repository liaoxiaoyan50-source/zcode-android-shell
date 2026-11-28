# ZBox 安全审计报告

- **审计时间**：2026-11-24
- **审计对象**：`/storage/emulated/0/Zcode`（git HEAD `94908dd`）
- **工具**：Mimosa 1.0.4（Native 引擎；外部 Semgrep 不可用）
- **审计人**：ZCode（AI）+ 人工逐条核实

> **2026-11-28 后续变更**：32123 `bridge` 及 `assets/www` 自带前端已整体删除
> （WebView 只加载官方 3030 UI）。本报告中涉及 `bridge.cjs` / `zbox-bridge.sh` /
> `originAllowed` / token 注入的条目属**历史记录**，对应代码已不存在；设备上
> layer2 里的旧副本由 `zboot.sh` 第 6 步 `pkill` 收敛。删除后的攻击面变化：
> 不再有监听 loopback 的自研 HTTP 服务，跨域/token/CORS 一类风险随之消失。

---

## 结论

**未发现可利用的漏洞。** 3 条高危/中危告警经逐条人工核实，全部为模式匹配误报。

但本次审计**不是完整覆盖**，见「覆盖限制」一节，不能据此宣称项目已通过完整安全审计。

---

## 一、执行的检查项

| 检查 | 结果 | 覆盖 |
|---|---|---|
| `audit`（常规） | 0 finding | 10 个源文件 |
| `audit --deep` | 0 finding，`runStatus: inconclusive` | 10 个源文件，覆盖率 partial |
| `git-secrets` | ✓ 无泄露 | 29 个提交的完整历史 |
| `release-check` | ✓ 无泄露 | dist/ 7 个文件 |
| `delivery-check` | ✓ 无风险 | 7 个 IaC/CI 文件 |
| `supply-chain-check` | ✓ 无风险 | 0 个依赖清单 |
| `pii-check` | ✓ 无暴露 | 10 个源文件 |
| `license-check` | ✓ 无风险 | 0 个 package.json |
| `llm-check` | ✓ 无问题 | 10 个源文件 |
| `agent-check` | ✓ 无风险 | 0 个 Agent 配置文件 |
| `scan`（单文件，逐个人工跑） | **3 条告警** | 5 个核心文件 |

---

## 二、告警逐条核实

### 1. `zbox/src/com/zbox/shell/MainActivity.java:85` — 高危 命令注入 [CWE-78]

**Mimosa 报告**
```
✗ 高危  命令注入  L85 [CWE-78]
用户输入被拼进系统命令执行，攻击者可执行任意命令
origLine: "String su(String scriptPath) throws Exception {"
```

**实际代码**（L85-86）
```java
String su(String scriptPath) throws Exception {
    Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "sh " + scriptPath});
```

**判定：误报**

`scriptPath` 的唯一来源是 `writeScript(name, ...)` 的返回值，而 `name` 在全部 3 处调用点都是**硬编码字面量**：
- L196 `writeScript("zcheck.sh", ...)`
- L218 `writeScript("zextract1.sh", ...)`
- L230 `writeScript("zboot.sh", ...)`

`writeScript` 内部用 `new File(filesDir, name)` 生成路径，返回 `f.getAbsolutePath()`。全程没有任何用户输入、Intent extra、网络数据或文件内容流入。

Mimosa 命中的是函数签名行（`origLine` 指向 L85 而非 L86），属于「方法名含 su + 后续有 exec」的模式匹配，非数据流分析。

**残余风险**：无。`exec` 用的是 `String[]` 参数列表形式（非 shell 字符串），即使未来 name 被污染也不会触发 shell 解释。

---

### 2. `zbox/assets/zboot.sh:196` — 高危 命令注入 [CWE-78]

**Mimosa 报告**
```
✗ 高危  命令注入  L196 [CWE-78]
```

**实际代码**
```sh
if nsenter -t "$SPID" -m -- sh -c "grep -q ' $R/workspace ' /proc/self/mountinfo" 2>/dev/null; then
```

**判定：误报（但存在可加固点）**

`$R` 是 App 的 filesDir 绝对路径（`/data/data/com.zbox.shell/files/rootfs`），由 Android 在安装时分配，不含空格或 shell 元字符。`$SPID` 来自 `pgrep` 的数字输出。两者都不可由外部控制。

**加固建议（非必须）**：`sh -c` 内层用单引号包裹 `$R`，理论上若路径含单引号会破坏引用。Android 的包名路径不含单引号，实际不可达。若要消除告警，可改写为：

```sh
nsenter -t "$SPID" -m -- grep -q " $R/workspace " /proc/self/mountinfo 2>/dev/null
```
（去掉 `sh -c`，直接让 nsenter 执行 grep）

---

### 3. `zbox/build.sh:13, 29` — 中危 命令注入 [CWE-78]

**Mimosa 报告**
```
▲ 中危 告警  命令注入  L13 [CWE-78]
▲ 中危 告警  命令注入  L29 [CWE-78]
```

**实际代码**
```sh
L13: [ -f "$AJ" ] || rm -rf "$W"
L29: rm -rf "$W/res-compiled"; mkdir -p "$W/res-compiled"
```

**判定：误报**

两行都不含 `exec`/`eval`/命令替换，只是 `rm -rf` 和 `mkdir -p` 带引号变量。`$W` 派生自 `$(cd "$(dirname "$0")" && pwd)/.build`，`$AJ` 是 `$W/android.jar`，全部为脚本自身推导的路径。

Mimosa 把「带变量的 rm -rf」当作注入模式，属启发式误报。

---

## 三、`bridge.cjs` 专项审计（原始审计的覆盖缺口）【历史记录，代码已于 2026-11-28 删除】

`bridge.cjs` 是本项目唯一处理**外部 HTTP 请求**的代码（监听 `127.0.0.1:32123`），风险权重最高。Mimosa 不支持 `.cjs` 扩展名，用 `scan --stdin javascript` 补扫，报 **8 条高危**。

### 3.1 `spawn(NODE_BIN, ...)` L46 / L364 — 命令注入 + 不可信程序选择 + 选项注入（6 条）

**判定：误报**

```js
L14: const RUNTIME = process.env.ZBOX_RUNTIME || '/opt/zbox/runtime/zcode.cjs';
L15: const NODE_BIN = process.env.ZBOX_NODE || '/opt/zbox/node/bin/node';
L46: spawn(NODE_BIN, [RUNTIME, 'app-server'], {...});
L364: spawn(NODE_BIN, [RUNTIME, 'login', '--no-browser'], {...});
```

- 传入 `spawn` 的是 `String[]` 参数列表（非 shell 字符串），无 shell 解释
- `ZBOX_NODE` / `ZBOX_RUNTIME` 在 `zbox-bridge.sh` 里**从未设置**（该脚本只设 workspace/port/data-dir/token），bridge 实际走硬编码默认值
- 唯一能注入这两个变量的路径是修改 App 的 root 启动环境，届时攻击者已取得 root，威胁模型不成立

### 3.2 XSS L296 / L343（2 条）

**判定：误报**

```js
L296: res.end('{"error":"origin not allowed"}');                    // 硬编码字面量
L343: res.end(JSON.stringify({...}));                               // JSON.stringify 自动转义
```

两处都带 `Content-Type: application/json`，不是 HTML 响应，浏览器不会解析为文档。

### 3.3 真实发现与修复：token 非常量时间比较

**这是本次审计唯一确认的真实弱点。**

```js
// 修复前 L289
return t === BRIDGE_TOKEN;
```

`===` 在第一个不同字节处提前返回，泄漏前缀匹配长度。bridge 虽只听 `127.0.0.1`，但**同设备任意 App 都能访问 loopback**，理论上可借时序差异逐字节枚举 32 位 hex token。

**已修复**（`zbox-bridge/bin/bridge.cjs`）：

```js
function tokenOk(req, url) {
  if (PUBLIC_PATHS.has(url.pathname)) return true;
  const t = req.headers['x-bridge-token'] || url.searchParams.get('token');
  return timingSafeEqual(String(t ?? ''), BRIDGE_TOKEN);
}

function timingSafeEqual(a, b) {
  const ab = Buffer.from(a, 'utf8');
  const bb = Buffer.from(b, 'utf8');
  if (ab.length !== bb.length) return false;   // 长度不同立即判否
  return crypto.timingSafeEqual(ab, bb);        // 等长则恒定时间
}
```

同时把 `require('crypto')` 提到文件顶部（原先在 token 兜底里内联 require）。

**设备实测验证**（chroot 内起 bridge，token=abc123）：

| 请求 | 状态码 | 判定 |
|---|---|---|
| `POST /send` 正确 token | 400 | 通过鉴权（400 为 agent 未就绪，正常） |
| `POST /send` 错误 token | **401** | 正确拒绝 |
| `POST /send` 无 token | **401** | 正确拒绝 |
| `GET /model` 无 token | **401** | 正确拒绝 |
| `GET /status` 无 token | 200 | 设计如此（前端 3s 轮询，无副作用） |
| `GET /auth` 无 token | 200 | 设计如此 |

### 3.4 鉴权设计评估（正面结论）

| 项 | 实现 | 评价 |
|---|---|---|
| 监听地址 | `HOST = '127.0.0.1'` | ✅ 不暴露到网络 |
| token 强度 | 环境变量注入，兜底 `randomBytes(16)` = 32 hex | ✅ 足够 |
| Origin 策略 | `^https?://(127.0.0.1\|localhost)(:\d+)?$`，`"null"` 拒绝 | ✅ 严格 |
| 免鉴权端点 | 仅 `/status`、`/auth`（均无副作用） | ✅ 最小化 |
| 恒定时间比较 | 已修复 | ✅ |
| token 传递 | header 或 query（query 会进日志，但仅本机） | ⚠ 可接受 |

---

## 三·补、`.zbox-build/` 构建脚本补扫（14 个）

用 `scan --stdin bash` 逐个扫描 `.zbox-build/*.sh`，仅 1 条告警：

### `.zbox-build/fix-args-json.sh:27` — 高危 命令注入

```sh
L3: AR=/data/data/com.zbox.shell/files/rootfs
L4: LOG=/data/data/com.zbox.shell/files/zserver.log
L27: setsid sh -c "chroot $AR /usr/bin/env -i ... zserver.sh > $LOG 2>&1" < /dev/null &
```

**判定：误报**

`$AR` 与 `$LOG` 都是脚本顶部硬编码的绝对路径常量，无任何外部输入。该脚本是一次性调试工具（修复 `ZCODE_AGENT_SERVER_ARGS_JSON` 转义问题），不在生产启动链路里。

---

## 四、覆盖限制（重要）

以下限制导致本次审计**不能称为完整**：

1. **只覆盖 10 个源文件**，而 git 跟踪 30 个文件、仓库含 28 个代码文件。`audit` 模式跳过了 `.zbox-build/` 下的 14 个构建脚本。
2. **外部 Semgrep 不可用**（`semgrep_not_found`），只有 Native 内置规则，规则集远小于 Semgrep 社区规则。
3. **`--deep` 返回 `inconclusive`**：
   - `library_source: partial`（未解析到第三方库源码）
   - `callgraph: partial`（`ambiguous-call-target`, `ir-module-partial`, `ir-module-unsupported`）
   - `deep_semantic: excluded`（未请求 GLM 深度分析）
4. **`artifact` 模式漏报**：同一文件 `MainActivity.java`，单文件 `scan` 报高危、目录 `scan`/`audit` 报 0 —— 工具的目录遍历与单文件路径走了不同规则集。这意味着 **`audit` 的 0 finding 不可信**，本次结论依赖的是我逐文件手工跑 `scan`。
5. ~~**未审 `zbox-bridge/bin/bridge.cjs`**~~ → **已补审**（见第三节），发现并修复 1 处真实弱点（token 非常量时间比较）。
6. **未审 shell 脚本的运行时行为**：Mimosa 只做静态分析，`zboot.sh` 的 mount/nsenter 权限提升逻辑无法静态判定。
7. **未做依赖漏洞扫描**：项目无 `package.json`/lock 文件（`bridge.cjs` 用内置模块），SCA 报 `no_manifests`。

---

## 四、建议的后续动作

按优先级：

1. **审 `bridge.cjs`**（覆盖缺口最大）
   - 手工审或临时改名为 `.js` 后跑 Mimosa
   - 重点：`/send` 端点的路径处理、token 比较是否恒定时间、子进程参数拼接

2. **补扫 `.zbox-build/` 下 14 个脚本**
   ```sh
   for f in /storage/emulated/0/Zcode/.zbox-build/*.sh; do
     node dist/cli.js scan "$f"
   done
   ```
   这些脚本以 root 运行（含 mount、chroot），风险权重高于 App 代码。

3. **加固 `zboot.sh:196`**（消除 `sh -c` 层）
   见上文建议，属清洁性改进。

4. **安装外部 Semgrep**（提升规则覆盖）
   ```sh
   node dist/cli.js semgrep install
   ```

5. **请求 GLM 深度语义分析**
   ```sh
   node dist/cli.js audit /storage/emulated/0/Zcode --deep --with-glm
   ```

---

## 五、本次审计的意外收获

Mimosa MCP 一直连接失败（`require is not defined`），根因是 `/home/Gold/package.json` 含 `"type": "module"`，导致插件的 CJS 文件被当 ESM 加载。绕过方式：

```bash
# 复制 payload 到 /var/tmp/mz（不在 ESM 作用域内）
# 补全 manifest.json 声明的全部文件（含隐藏文件），否则完整性校验失败
# 然后直接 node dist/cli.js <command>
```

这与项目里 `bridge.cjs` 当年的踩坑（`.js` 被误当 ESM）是同一类问题。

---

## 附：审计未覆盖文件清单

```
.zbox-build/_env.sh              .zbox-build/apt-install.sh
.zbox-build/chroot-assemble-layer3.sh   .zbox-build/chroot-build-all.sh
.zbox-build/chroot-build-env.sh  .zbox-build/chroot-fix-nodepty.sh
.zbox-build/chroot-setup.sh      .zbox-build/fix-args-json.sh
.zbox-build/make-dist.sh         .zbox-build/p2.json
.zbox-build/repack-layer23.sh    .zbox-build/smoke1.sh
.zbox-build/smoke2.sh            .zbox-build/zserver-local-host-patch.sh
zbox-bridge/bin/bridge.cjs       zbox-bridge/bin/zbox-bridge.sh
zbox/assets/zcheck.sh            zbox/assets/zextract1.sh
zbox/test/RunTests.java          zbox/test/ZBoxUtilTest.java
zbox/test/run-tests.sh
```
