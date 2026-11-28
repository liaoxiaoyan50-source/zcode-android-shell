# ZBox 灾后重建指南

> 目标：拿到一份只有源码的仓库，从零恢复出可安装、可运行的 ZBox APK。
> 适用于手机丢失 / 系统重置 / 换新设备。

---

## 0. ZBox 是什么

Android APK 壳（`com.zbox.shell`），内部通过 **chroot + WebView** 在手机上**本地运行 ZCode**：

```
WebView (壳 UI)
   │ http://127.0.0.1:3030
   ▼
chroot Ubuntu (filesDir/rootfs)
   ├── /opt/zserver   官方 @zcode/server，托管官方 web UI
   └── /opt/zbox      Node + zcode.cjs (agent)，由 server 以 stdio 拉起
```

**三层结构**（三层都在 APK 的 assets 里，不入 git）：

| 层 | 内容 | 大小 | 来源 |
|---|---|---|---|
| layer1 | Ubuntu 24.04.5 arm64 base rootfs | 121MB | Ubuntu 官方 + 补装 git/curl |
| layer2 | `/opt/zbox`：Node 24 + zcode.cjs + 内置插件 | 89MB | ZCode 官方 deb |
| layer3 | `/opt/zserver`：官方 server dist + web dist + 依赖 | 57MB（瘦身后 26MB；解压 275MB→121MB） | 本地 `pnpm build` |

> **装一个 APK 就能用**（2026-11-28 起的形态）。三层都由 CI 从 Release
> `runtime-layers` 拉取后打进 APK，首次启动由 `MainActivity.installBundledLayers()`
> 从 assets 解压进 rootfs，版本戳写到 `rootfs/opt/.layerN.ver`。
> 装完直接打开即可，不再需要手工往 `/storage/emulated/0/Zcode/` 拷任何文件。
> 总包约 246MB（121+94+26）。
>
> 老形态（APK 只含 layer1，layer2/3 外置在工作区）仍被支持：APK 里没有内置层时，
> 会自动回落到 `zboot.sh` 从工作区取值（见 `install_layer`）。但不要两种混用——
> 内置层装成功后，Java 会清掉工作区里同名的旧 tar 与版本戳，
> 否则 `zboot.sh` 会拿旧包把新层覆盖回去。

---

## 1. 先决条件

- **设备**：Android arm64，**已 root**（KernelSU / Magisk 均可，需要 `su`）
- **重装后必须重新授权 root**：卸载重装会让 Android 分配新的 uid
  （实测同一台设备连续重装：10416 → 10417 → 10419），而 KernelSU/Magisk 的
  授权是按 uid 记录的，旧授权不会自动跟到新 uid 上。
  症状：App 启动页直接停在
  `[失败] 异常: java.io.IOException: Cannot run program "su": error=2, No such file or directory`
  —— 这句话有误导性：`/system/bin/su` 其实存在，是 KernelSU 没有把 su 挂进
  这个进程的挂载命名空间（未授权进程看不到）。
  处理：打开 KernelSU/Magisk → 应用列表 → 找到「ZCode / com.zbox.shell」→
  重新打开授权开关 → 杀掉 App 重开。
  判断依据（root shell 下）：
  ```sh
  # 当前 App 的 uid
  stat -c '%u' /data/data/com.zbox.shell
  # KernelSU 授权表里记录的 uid（应该与上面一致）
  # 不一致就是掉授权了
  ```
- **端口**：只有 3030（zserver）。32123 bridge 与其自带前端已于 2026-11-28 移除
- **磁盘**：约 1.5GB 可用（rootfs 390MB 解压 + node_modules）
- **构建机**：Linux x64/arm64 或 Termux，需要：
  - JDK 17
  - Android build-tools（`aapt2`、`d8`、`apksigner`、`zipalign`）
  - Node 24.x + pnpm 10.33.x（仅在重建 layer2/3 时需要）

> **targetSdk 必须是 28**。Android 10+ 强制 W^X：应用私有目录里「可写」的文件
> 不允许 exec，而 rootfs（含 `/bin/sh`、`node`）正解压在 `filesDir` 这种可写目录。
> 改高会直接导致 chroot 起不来。

---

## 2. 用 GitHub Actions 云构建（推荐，无需本地环境）

仓库已配好 `.github/workflows/build-apk.yml`，在 GitHub 网页上点几下就能产出 APK：

**操作**：仓库页 → **Actions** → 左侧 `Build ZBox APK` → 右上 **Run workflow** → Run

约 6-10 分钟完成（要拉 121+94+26MB 三个层），产物自动发到 **Releases → `apk-latest`**
的附件（`zbox-debug.apk`，约 246MB）。

**下载后直接安装、直接打开就能用**——三层都在 APK 里，首次启动会自动解压安装，
不需要再往手机里拷任何文件。

下载直链：
```
https://github.com/<you>/zcode-android-shell/releases/download/apk-latest/zbox-debug.apk
```

**工作流做了什么**：
1. 装 JDK 17 + Google 官方 cmdline-tools 的 build-tools 34（apt 的 29 没有 d8）
2. 从 Release `layer1-runtime` 拉 121MB rootfs
3. 从 Release `runtime-layers` 拉 layer2（94MB）+ layer3（26MB）+ 两个版本戳
4. 跑 32 项单元测试（失败即中止）
5. `aapt2 link`（含 assets，`-0 .tar.gz` 保证 layer 不压缩）→ `javac` → `d8` → `zipalign` → `apksigner`
6. 校验 `targetSdk=28`、assets 含三个 layer + 版本戳、总量 ≥240MB（防打包不全）
7. 发布到 Release 附件

> 为什么发 Release 而不是 Actions Artifact：Artifact 免费配额只有 500MB，
> 打满后报 `Artifact storage quota has been hit`；Release 附件不计该配额。

> 为什么 layer 走 Release 而不是入库：三个层都超过 GitHub 单文件 100MB 限制
> （121/94/58MB），无法 commit。Release 附件上限 2GB，私有仓库同样私有。
> 重新发布层：`sh .zbox-build/publish-layers.sh`（会自动瘦身并校验）。

### 签名 Secrets（本仓库已配置）

> **当前状态：三个 Secrets 已配好**，CI 产物签名 `CN=ZBox Debug`，
> 指纹 `0bc6800cf5ab3ae350fd4069d4847465077e1d12cea68e81638dff0a64a58014`，
> 与本地构建一致，**可直接覆盖安装**现有 ZBox。

若换机器/重建仓库，需要重新配置这三个 Secrets
（Settings → Secrets and variables → Actions）：

| Secret | 内容 |
|---|---|
| `ZBOX_KEYSTORE_BASE64` | `base64 -w0 zbox/zbox.keystore` 的输出 |
| `ZBOX_STORE_PASS` | keystore 口令 |
| `ZBOX_KEY_PASS` | key 口令（通常与上面相同） |

拿本地的 keystore：
```sh
# 你的仓库里没有 keystore（.gitignore 排除），从旧手机/备份取 zbox.keystore
base64 -w0 zbox.keystore | pbcopy     # macOS
base64 -w0 zbox.keystore              # Linux，复制输出
```

---

## 3. 只想要 APK（本地构建）

三层都在 Release 里：`layer1-runtime` 存 layer1，`runtime-layers` 存 layer2/layer3。

```sh
git clone https://github.com/<you>/zcode-android-shell
cd zcode-android-shell

# 取三个层到 assets（这样打出来的 APK 才是一装就用）
gh release download layer1-runtime --pattern 'layer1.tar.gz' --dir zbox/assets/
gh release download runtime-layers --pattern '*.tar.gz'      --dir zbox/assets/
gh release download runtime-layers --pattern '*.ver'         --dir zbox/assets/

# 构建
sh zbox/build.sh

# 装（先拷到 /data/local/tmp，pm 读不了 FUSE 路径）
adb push zbox/zbox-debug.apk /data/local/tmp/
adb shell pm install -r /data/local/tmp/zbox-debug.apk
adb shell am start -n com.zbox.shell/.MainActivity
```

**装完直接能用**，不需要再往 `/storage/emulated/0/Zcode/` 放任何东西。

### 3.1 只想单独换某个层（不重打 APK）

外置兜底形态仍支持——把层放到工作区即可，`zboot.sh` 会按版本戳重装：

```sh
su -c 'cp layer3.tar.gz /storage/emulated/0/Zcode/'
su -c 'date +%Y%m%d%H%M%S > /storage/emulated/0/Zcode/layer3.ver'
```

> 注意：如果用的是**内置三层的新 APK**，Java 侧在启动时会优先用内置层，
> 并在装好后清掉工作区里同名的 tar/戳。想长期用外置层，请用不含内置层的旧 APK；
> 两者不要混用，否则每次启动都以内置层为准。

---

## 4. 完整重建（layer 也丢了）

### 4.1 重建 layer1（Ubuntu rootfs）

基础 rootfs 可从 Ubuntu 官方拉（约 30MB 下载 / 390MB 解压）：

```sh
rm -f zbox/assets/layer1.tar.gz
sh .zbox-build/fetch-layer1.sh
```

但这只给你**纯净 rootfs**。ZBox 还需要 `git` 和 `curl`（agent 拉代码、下插件）。
在 rootfs 内补装：

```sh
ROOTFS=/tmp/rootfs
mkdir -p $ROOTFS
sudo tar -xzf zbox/assets/layer1.tar.gz -C $ROOTFS

# arm64 rootfs 在 x64 机器上需要 qemu 才能 chroot
sudo apt-get install -y qemu-user-static binfmt-support
sudo cp /usr/bin/qemu-aarch64-static $ROOTFS/usr/bin/ 2>/dev/null || true

sudo mount --bind /dev $ROOTFS/dev
sudo mount -t proc proc $ROOTFS/proc
sudo mount -t sysfs sys $ROOTFS/sys
sudo cp /etc/resolv.conf $ROOTFS/etc/

sudo chroot $ROOTFS /bin/sh -c '
  cat > /etc/apt/sources.list.d/ubuntu.sources <<EOF
Types: deb
URIs: http://ports.ubuntu.com/ubuntu-ports
Suites: noble noble-updates
Components: main universe
Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg
EOF
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -qq
  apt-get install -y -qq --no-install-recommends git curl ca-certificates
  apt-get clean; rm -rf /var/lib/apt/lists/*
'

sudo umount $ROOTFS/sys $ROOTFS/proc $ROOTFS/dev
sudo rm -f $ROOTFS/usr/bin/qemu-aarch64-static

# 重打包（顶层必须是 ./bin ./etc …，zextract1.sh 直接解到 rootfs 根）
sudo tar -czf zbox/assets/layer1.tar.gz --sort=name --owner=0 --group=0 \
  --numeric-owner -C $ROOTFS .
sudo rm -rf $ROOTFS

sh .zbox-build/publish-layer1.sh      # 上传到 Release，供 CI 使用
```

### 4.2 重建 layer2（Node + agent）

从 ZCode 官方 deb 提取，只替换 `runtime/`，保留 `node/`。

> 2026-11-28 起 layer2 不再包含 `opt/zbox/bin/{bridge.cjs,zbox-bridge.sh}`。
> 老设备盘上可能仍有这两个文件（`tar -xzf` 只覆盖同名文件、不删文件），但不会再被
> 拉起：`zboot.sh` 第 4.9 步（在拉起 zserver **之前**）先杀 bridge 的子进程再杀
> 自身，打印 `BRIDGE_LEGACY_STOPPED` / `_KILLED` / `_ABSENT`。要彻底清盘，
> 用 `.zbox-build/repack-layer23.sh` 重打 layer2（它打包前会 `rm -f` 这两个文件）。

```sh
# 1) 下载官方 4.0.0 arm64 deb（约 195MB）
curl -L -o zc4.deb \
  https://cdn-zcode.z.ai/zcode/electron/releases/4.0.0/linux-arm64/ZCode-4.0.0-linux-arm64.deb
dpkg-deb -x zc4.deb zc4x
# 官方 agent 在 resources/glm/：zcode.cjs + packages/ + node-runtime/

# 2) 解出现有 layer2（若还有备份），或从 APK assets 结构重建 node/
mkdir -p l2/opt/zbox/runtime
tar cf - -C zc4x/opt/ZCode/resources/glm zcode.cjs packages node-runtime \
  | tar xf - -C l2/opt/zbox/runtime
cp zc4x/opt/ZCode/resources/config/provider/zcode-builtin.json l2/opt/zbox/runtime/provider/

# 3) 拷入 Node 24（可复用 layer2 备份里的 opt/zbox/node）
# 4) 打包（没有 bridge 步骤了：自带前端与 bridge 已移除）
cd l2 && tar -czf ../layer2.tar.gz opt
```

> **agent 版本必须与 server 匹配**。4.0.0 server 的 setting schema 含
> `totalTokensReminderEnabled` / `agentAlwaysBackgroundEnabled`，0.17.3 的
> zod strict 不认，会报 `unrecognized_keys` 白屏。0.18.0 才支持。

### 4.3 重建 layer3（官方 server + web）

```sh
# 1) 官方源码（约 95MB）
curl -L -o zc4-src.tgz https://codeload.github.com/zai-org/ZCode/tar.gz/refs/tags/v4.0.0
mkdir -p build && tar -xzf zc4-src.tgz -C build   # → build/ZCode-4.0.0

# 2) 装依赖 + 构建（Node 24 + pnpm 10.33.2）
cd build/ZCode-4.0.0
pnpm install --frozen-lockfile --ignore-scripts
pnpm --filter @zcode/web build        # 约 3.5 分钟
pnpm --filter @zcode/server build     # 约 2 秒

# 3) 装配
mkdir -p ../../stage/opt/zserver/{dist,web,bin}
cp -r packages/server/dist/* ../../stage/opt/zserver/dist/
cp -r packages/web/dist/*    ../../stage/opt/zserver/web/

# 4) 运行时依赖（server 外置了 ssh2/node-pty/undici 等）
cd ../../stage/opt/zserver
cat > package.json <<'EOF'
{"name":"zserver","private":true,"type":"module","dependencies":{
 "@hono/node-server":"^1.19.11","@hono/node-ws":"^1.3.0",
 "@lydell/node-pty-linux-arm64":"1.2.0-beta.10","@napi-rs/keyring":"2.1.2",
 "axios":"^1.13.6","combined-stream":"^1.0.8","follow-redirects":"^1.16.0",
 "form-data":"^4.0.5","hono":"^4.12.9","node-forge":"^1.4.0",
 "node-pty":"^1.0.0","proxy-from-env":"^1.1.0","ssh2":"^1.17.0",
 "undici":"^6.24.1","ws":"^8.20.0","yaml":"^2.9.0","yauzl":"^3.3.0","yazl":"^3.3.1"}}
EOF
pnpm install --config.node-linker=hoisted

# 5) node-pty 原生模块：复用预编译，免 gcc
mkdir -p node_modules/node-pty/prebuilds/linux-arm64
cp node_modules/@lydell/node-pty-linux-arm64/prebuilds/linux-arm64/pty.node \
   node_modules/node-pty/prebuilds/linux-arm64/

# 6) 启动脚本见下节「必须的运行时补丁」
#
# 7) 打包（含瘦身，与 .zbox-build/repack-layer23.sh 保持一致）
#    排除的两类文件手机端用不到，是解压 275MB → 121MB 的主要构成：
#      *.map                 —— sourcemap，全层 2229 个（2197 在 web/assets，
#                               另 32 个散在 node_modules）。entry-http.js 里
#                               只有 MIME 映射表引用它，没有代码主动加载。
#                               必须全层排除：只写 web/assets 与 dist 两条会残留 32 个。
#      win32-*/darwin-* 预编译 —— node-pty 按 prebuilds/${platform}-${arch} 取模块，
#                               Android 只命中 linux-arm64；win32 目录还带 10 个 .pdb
cd .. && tar -czf ../layer3.tar.gz \
  --exclude='*.map' \
  --exclude='opt/zserver/node_modules/node-pty/prebuilds/win32-*' \
  --exclude='opt/zserver/node_modules/node-pty/prebuilds/darwin-*' \
  --exclude='*.pdb' \
  opt
# 打完务必确认 linux-arm64 原生模块还在（删掉它终端会 forkpty failed）：
tar -tzf ../layer3.tar.gz | grep -q 'node-pty/prebuilds/linux-arm64/pty.node' \
  || echo "FAIL: 瘦身删过头，缺 linux-arm64 原生模块"
```

---

## 5. 必须的运行时补丁（漏了会各种失败）

这些是对官方 4.0.0 产物的修改，**重建 layer3 后必须重新应用**。

### 5.1 `entry-http.js` 四处补丁

| 位置 | 改法 | 不改的后果 |
|---|---|---|
| `createServerHostServices` 的 `projectStorageHostId` | 直接 `= "local"` | 「草稿会话创建失败」+「无法获取系统信息/无子目录」 |
| `getTaskRow` | 查询加 workspacePath / taskId 兜底 | 归档、重命名报「task index 中不存在」 |
| `updateTaskState` 的 UPDATE WHERE | 用 `row.workspace_key` 而非 `workspaceKey4(params)` | 归档静默失效（SQLite 更新 0 行不报错） |
| `updateTaskPresentation` 同上 | 同上 | 重命名静默失效 |

### 5.2 前端 bundle 两处补丁（`web/assets/index-*.js`）

| 查找 | 替换 | 作用 |
|---|---|---|
| `service:n,controller:r},c,e,s` | `service:n,controller:void 0},c,e,s` | 修归档（window-controller channel 无实现，等 1000ms 超时） |
| `k=!!(i&&!t&&!r),A=r||k,j=` | `k=!!(i&&!t&&!r),A=!0,j=` | 窄屏渲染侧栏 toggle |

### 5.3 `web/index.html` 窄屏面板加宽

```html
<style id="zbox-browser-width">
  @media (max-width: 767px) {
    /* 收起态保持原样 */
    #browser[style*="flex: 0 1 0px"] { flex-grow: 0 !important; }
    /* 展开态：面板从 40% 加宽到 65% */
    #browser:not([style*="flex: 0 1 0px"]) {
      flex-grow: 186 !important;
      flex-basis: 0px !important;
    }
  }
</style>
```

> **绝不给 `#conversation-column` 加 `!important`**。面板收起时官方状态是
> browser `0 1 0px` / 对话区 `100 1 0px`，被改写后布局塌成 0 宽 → 白屏。
>
> 也不要用全屏浮层（`width:100%`）：内部按 144px 完成测量的子树不会重算，
> 整屏变黑。

### 5.4 `zserver.sh` 环境变量

```sh
export ZCODE_SERVER_ID=local            # 4.0.0 用 serverId 当 ownerHostId，
                                        # chroot hostname=localhost 会被当远程项目
export ZCODE_SERVER_WORKSPACE=/workspace  # 不设会回退 process.cwd()=/opt/zserver
export ZCODE_CREDENTIAL_SECRET_FILE=/root/.zcode/.zcode/v2/credential-secret
export ZCODE_AGENT_SERVER_ARGS_JSON='["/opt/zbox/runtime/zcode.cjs","app-server","--stdio"]'
```

---

## 6. 登录凭据怎么办

**首选：在壳内直接登录。** 授权完成后网站回跳 `zcode://oauth/callback?code=…`，
这个 scheme WebView 自己打不开，但壳会**拦截**它：
`MainActivity.shouldOverrideUrlLoading` 存下原始 URL → 带 cache-buster 重载
`http://127.0.0.1:3030/` → `onPageFinished` 后轮询探测页面上的
`window.__zboxOAuthHandler`（最多 8 次 × 400ms，覆盖 React 挂载窗口）→ 把 URL
交给它，由前端 `oauthService.handleCallback` 经 WebSocket RPC 向 server 兑换 token。

> 这条链路成立的前提是 **layer3 的 web bundle 打了 OAuth 钩子补丁**
> （`web/assets/index-*.js` 里搜得到 `__zboxOAuthHandler`）。
> 用官方原包重建 layer3 而没打这个补丁时，钩子不存在，壳会打
> `⚠ OAuth 钩子未就绪（重试耗尽）`，此时才需要下面的凭据播种。

**兜底：从桌面版播种**（仅当上一条走不通）——把桌面版 `~/.zcode/` 下的
`credentials.json`、`credential-secret`、`provider_config.json`
复制到设备的 `rootfs/root/.zcode/`。

> 曾经的 32123 bridge 前端也自带一套 `/login` 流程，但它已被删除：
> 该模式下 OAuth 回调会被重载到 bridge 端口并 404，本身就走不通。

---

## 7. 验证清单

装好后逐项确认：

| 项 | 怎么验 | 期望 |
|---|---|---|
| chroot 起来 | 看 `filesDir/boot.log` | 末行 `BOOT_SCRIPT_DONE` |
| 层都装上 | boot.log 里 | `L2_UP_TO_DATE` / `L3_UP_TO_DATE` |
| 缓存策略 | 看原生状态页日志 + `adb shell run-as` 不行时用 su 看缓存目录 | 首次 `缓存已清（判据变更…）`，再次启动 `沿用 WebView 缓存（layer3 未变）` |
| 工作区挂载 | boot.log + UI 选文件夹 | `WS_MOUNTED_MEDIA` + `WS_NS_ALREADY`，能列出手机文件夹 |
| server 就绪 | `curl 127.0.0.1:3030/api/server-info` | `serverId":"local"`、`version":"4.0.0"` |
| 会话能建 | UI 发一句话 | 有回复（不是 `remote-project-required`） |
| 归档能用 | 点归档 | 任务从列表消失（不是静默失败） |
| 侧栏能切 | 音量上键 | 侧栏开合 |
| 旧桥已收敛 | boot.log 里搜 `BRIDGE_LEGACY_` | 恰好一条，且为 `_ABSENT` 或 `_STOPPED` 或 `_KILLED` |
| 没有第二个 agent | `su -c 'pgrep -af "zcode.cjs app-server"'` | 只有官方 server 拉起那一个 |

---

## 8. 排查工具

### CDP（查真实 DOM，最有用）

壳里已开 `WebView.setWebContentsDebuggingEnabled(true)`：

```sh
python3 cdp.py list                    # 列出页面
python3 cdp.py eval 'JSON.stringify(innerWidth)'   # 执行 JS
```

> 必须用 **Termux 的 python3**（`/data/data/com.termux/files/usr/bin/python3`），
> 且以 root 运行——容器直连 abstract socket 会被 reset。

### 日志位置

| 文件 | 内容 |
|---|---|
| `filesDir/boot.log` | zboot.sh 完整输出（层安装、挂载、启动标记） |
| `filesDir/zserver.log` | server 运行日志（含 RPC 调用与错误） |
| `logcat -s ZBoxConsole` | WebView 的 console 输出 |

---

## 9. 已知限制

- **root 专属**：需要 KernelSU/Magisk 提供 `su`，无法在无 root 设备运行
- **重装丢授权**：卸载重装后 uid 会变，KernelSU 授权需在管理器里重新打开一次，
  否则表现为 `Cannot run program "su": error=2`（详见第 1 节先决条件）
- **签名不可变**：换 keystore 后无法覆盖安装，必须先卸载（会丢应用数据）
- **内存**：zserver + agent + WebView 同时跑约占 1.5-2GB，低内存设备会卡。
  实测反向教训：在设备上再起一个 zserver 副本（哪怕只多 ~200MB）
  就能触发 lowmemorykiller 直接杀掉 App。**不要在设备上并行跑第二份 zserver**，
  要验证 layer 内容请用 3131 之类别的端口 + 独立 `ZCODE_DATA_BASE_DIR`，
  且验完立刻收掉。
- **官方 UI 是桌面版**：窄屏适配靠上述 CSS 补丁，深层面板仍非移动端设计
- **WebView 调试开关**：正式发布应改成 `if (BuildConfig.DEBUG)` 包裹
- **缓存判据依赖 layer3 版本戳**：如果你手工改 `web/` 下的资源又保留了旧 mtime
  （例如用 `cp -p` / `tar --touch` 覆盖），判据不变就不会清缓存，
  表现为「改了资源但界面没变」。此时重装 layer3 或改一下 index.html 的 mtime 即可。
- **首次启动可能长时间转圈**：新建任务页要等 `client-scenes.list`、
  `provider-settings.refresh` 等**串行外网请求**，实测单个 7-11 秒。
  账号没有订阅（`entitled:false`）时 `provider-settings.refresh` 还会反复重试，
  几个请求叠在一起会让界面转圈十几秒以上。数据缓存建立后恢复正常（实测重启 2 次不再出现）。
  **不要误判为卡死**；实在等不出来就杀 App 重开（缓存已落盘，第二次会快）。
- **「没有可用模型」= 账号没订阅**，不是 bug：UI 读的是
  `zcode:usage-entitlement:subscription-v2:account:zai-*-plan` 的 `entitled` 字段，
  由服务端 `/api/v1/zcode-plan/billing/{current,balance}` 的 plans/entitlements 决定，
  客户端无法绕过。换有订阅的账号，或配自定义 provider（自带 API key）。

### 9.1 日志里这些「错误」不是 bug（别照着去修）

排查时容易把官方降级路径当成故障。以下几条实测确认**功能正常**：

| 日志 | 真相 |
|---|---|
| `ZCode Agent runtime is not running` | agent 是 server 的 **stdio 子进程**（`--stdio`），不以独立 `zcode.cjs` 出现在进程表；启动瞬间打这行属正常时序，随后全部 OK |
| `Error: Usage: pty.resize(fd, cols, rows, ...)` | 调用方传了非整数 cols/rows，只在窗口 resize 时出现；PTY 本身正常（实测 `chroot ... node -e pty.spawn` → exit 0 / `TERM_OK`）|
| `读取 task index meta_json 非法` | 官方 `taskIndexRepo.ts` 的既有降级路径：解析失败返回 `title:""` / `createdAt:0` 兜底结构 + `logger.warn`；UI 会正确过滤这类空记录 |
| `marketing-touch.query FAIL` ZodError | 官方营销推送接口，离线环境拿不到 locale，每分钟 1 次，不影响任何功能 |
| `Unknown channel: window-controller` | 前端补丁（`controller:void 0`）生效后**已消失**；出现说明 layer3 的 bundle 没打该补丁 |

### 9.2 诊断工具的两个坑（我踩过，会得出完全错误的结论）

1. **`nsenter -t <pid> -m` 只能切 mount namespace，切不到 chroot 的 root**。
   想读 server 在 chroot 里看到的内容，必须走 `/proc/<pid>/root/...`。
   用 `nsenter -m` 后执行 `ls /` 会看到 Android 的 `/`（有 apex/acct），
   据此判断「挂载失败」是错的。
2. **`tasks-index.sqlite` 的 WAL 可能远大于主库**（实测 786KB vs 274KB）。
   只拷主库会读到「0 行」，得出「任务没持久化」的错误结论。
   必须连 `-wal`/`-shm` 一起复制，或让 sqlite 正常打开。
