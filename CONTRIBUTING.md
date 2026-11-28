# 协作规范

本仓库采用**轻量主干开发（trunk-based）**：`main` 始终可构建，工作分支短命，
靠自动化门禁而非人工审批保证质量。

> 为什么不用 Git Flow：单人 + AI 协作的项目里，`develop` 分支只是多一次合并，
> release 分支只是多一处漂移。发布用 tag 标记 `main` 上的某个提交即可。

---

## 1. 分支策略

```
main ──●────●────●────●────●──   始终可构建，每次推送都跑 CI
        \  /      \  /
         ●         ●            工作分支：几小时到两天，合并即删
```

| 分支 | 用途 | 生命周期 |
|---|---|---|
| `main` | 唯一长期分支，始终可构建 | 永久 |
| `feat/<主题>` | 新功能 | ≤ 2 天 |
| `fix/<主题>` | 修 bug | ≤ 2 天 |
| `chore/<主题>` | 依赖、构建、杂务 | ≤ 2 天 |

**命名**：小写 + 连字符，一眼看懂做什么。

```
✓ feat/oauth-callback-intercept
✓ fix/bridge-residue-cleanup
✓ chore/bump-node-24
✗ my-work          （看不出做什么）
✗ fix2             （没有语义）
✗ test             （test 什么？）
```

> **为什么不常驻 `develop`**：本项目没有「多个版本并行维护」的需求。
> 一旦真的需要（比如同时维护 0.1.x 和 0.2.x），再引入 `release/0.1` 分支，
> 而不是提前空转。

### 顺手清理

```sh
# 删除已合并的本地分支
git branch --merged main | grep -v '^\*' | xargs -r git branch -d

# 删除远端已合并分支
git fetch --prune
```

---

## 2. 提交规范（Conventional Commits）

格式：`<type>(<scope>)!: <subject>`

```
fix(zboot): 回收老设备残留 bridge，并把清理前移到拉起 zserver 之前
│    │      │
│    │      └─ subject：说清「改了什么」，不加句号，≤72 字符
│    └──────── scope：选填，模块名（zboot/shell/build/ci/docs）
└───────────── type：必填，见下表
```

| type | 用途 | 会出现在 CHANGELOG？ |
|---|---|---|
| `feat` | 新功能 | ✓ |
| `fix` | 修 bug | ✓ |
| `security` | 安全修复 | ✓ |
| `perf` | 性能优化 | ✓ |
| `refactor` | 重构（不改行为） | |
| `test` | 补测试 | |
| `docs` | 文档 | |
| `build` | 构建脚本、打包 | |
| `ci` | CI 配置 | |
| `chore` | 杂务、依赖升级 | |
| `style` | 格式（不改语义） | |
| `revert` | 回滚 | ✓ |

**破坏性变更**：type 后加 `!`，正文写 `BREAKING CHANGE:` 段落说明影响和迁移方式。

```
refactor(bridge)!: 移除自建兜底前端与 32123 bridge 进程

BREAKING CHANGE: 依赖 32123 bridge 的外部调用方不再可用。
```

**为什么强制**：提交信息是唯一不需要额外维护的文档。`git log --oneline` 能直接
生成发布说明，`git log --grep 'fix(zboot)'` 能定位某个模块的全部修复。

> 门禁已启用（`.githooks/commit-msg`），格式不对会被拦下。

### subject 语言

中文优先。`type` 和 `scope` 保持英文（工具链依赖），subject 用中文把事说清。

**写「为什么」，不写「改了什么」**——`git diff` 已经说明了改什么。

```
✗ fix: 修改 MainActivity.java 第 143 行
✓ fix(shell): 配置读取失败时用默认值，不再让 App 启动即崩
```

---

## 3. 原子提交

**一个提交只做一件事，且能独立回滚。**

判断标准：把这个提交单独 `git revert`，仓库是否仍能构建？

```
✗ 一个提交里同时：删 bridge + 改 Java + 更新文档 + 改构建脚本
  → 想只回滚「改构建脚本」时，必须手工拆

✓ 六个提交：
  1. refactor(bridge)!: 移除 bridge 与自建前端
  2. refactor(shell): WebView 只走官方 UI
  3. fix(zboot): 回收老设备残留 bridge
  4. fix(build): 打包前清 bridge 残留
  5. docs: 同步端口/层内容/登录链路
  6. docs(changelog): 补变更台账
```

> 2026-11-28 那次 18 文件的大改动就是这样拆的：每个提交都能单独构建、
> 单独回滚。拆完用 `diff -r` 比对确认内容零丢失。

**拆不动怎么办**：说明改动本身耦合过紧，先重构解耦，再实现功能。

---

## 4. 日常工作流

### 开始

```sh
git fetch origin
git switch -c feat/oauth-callback origin/main
```

### 开发中

小步提交，跑测试。钩子会自动检查脚本语法、密钥、单测。

```sh
sh zbox/test/run-tests.sh          # 手动跑一遍更快知道哪里坏了
git add -A
git commit -m "feat(shell): 拦截 zcode:// 回调并转交 JS 钩子"
```

### 合并前（自审）

单人项目也要走这一步——这是唯一能让你在合并前**看见自己整个 diff** 的时机。

```sh
git fetch origin
git rebase -i origin/main          # 整理提交：squash 掉 "wip"、reword 说清的话

# 自查清单
git diff origin/main...HEAD        # 完整 diff，逐行看
git log --oneline origin/main..HEAD # 提交粒度是否合理
sh zbox/test/run-tests.sh
```

### 合并

```sh
git switch main
git merge --ff-only feat/oauth-callback    # 线性历史，不用 --no-ff
git push origin main
git branch -d feat/oauth-callback
```

> **为什么 `--ff-only`**：单人项目 rebase 后必然快进。强制快进能立刻发现
> 「忘了 rebase」，而不是悄悄产生一个合并提交。

### 关于 rebase 与 force-push

- 只有**自己未合并的**分支可以 rebase / force-push
- 永远不要 force-push `main`
- 必须强推时用 `--force-with-lease`（他人有新提交时会拒绝，`--force` 会覆盖）

```sh
git push --force-with-lease origin feat/my-branch   # ✓
git push --force origin feat/my-branch              # ✗ 危险
```

---

## 5. 版本与发布

用 **tag** 标记发布，而不是分支。

```sh
# 发布
git switch main && git pull
git tag -a v0.2.0 -m "v0.2.0: 移除 bridge，WebView 只走官方 UI"
git push origin v0.2.0

# 查看某个版本
git show v0.2.0 --stat
```

**版本号**（语义化，跟随 `zbox/AndroidManifest.xml` 的 `versionName`）：

| 变更 | 版本 |
|---|---|
| 破坏性（如移除 bridge） | major：`0.1.0 → 1.0.0` |
| 新功能 | minor：`0.1.0 → 0.2.0` |
| 修 bug | patch：`0.1.0 → 0.1.1` |

> `build-apk.yml` 产出的 APK 在 Release `apk-latest` 里滚动更新，
> 而 `v*` tag 标记**源码**状态。两者职责不同，不要混用。

### 回滚

```sh
# 情况 1：坏提交还没推送
git reset --hard HEAD~1

# 情况 2：已推送，但想撤销某一个提交（推荐，保留历史）
git revert <sha>

# 情况 3：想知道「上次好的版本是什么」
git tag -l --sort=-v:refname | head -5
git diff v0.1.0..HEAD --stat
```

**任何时候都可以救回来**——`git reflog` 记录了所有 HEAD 移动：

```sh
git reflog                      # 找到误删的提交
git switch -c rescue <sha>      # 从那里拉回来
```

---

## 6. 变更台账（`变更.md`）

每次**有实质影响**的改动（不只是改注释）都要在 `变更.md` 追加一节，含：

- **级别**：L1 注释 / L2 局部 / L3 跨模块
- **规格**：要什么、不要什么
- **范围**：动了哪些文件，为什么
- **验收**：可执行的判据（命令 + 期望输出），不是「应该没问题」
- **拷问**：牵连、数据、回滚点
- **结论**：全过 / 部分过（哪些没验、为什么）

> 为什么值得写：三个月后你只会记得「这里改过」，不会记得**为什么这么改**。
> 变更台账是唯一记录「当时怎么想的」的地方，比 commit message 更适合放长文。

---

## 7. 自动化门禁

### 本地（提交时）

```sh
sh .githooks/install.sh     # 启用钩子（每个 clone 一次）
sh check.sh                 # 或随时手工跑全套检查
```

| 入口 | 检查 | 耗时 |
|---|---|---|
| `commit-msg` 钩子 | Conventional Commits 格式 | <0.1s |
| `pre-commit` 钩子 | 脚本语法、密钥、冲突标记、单测 | ~2s |
| `check.sh` | 上面全部（不依赖钩子） | ~3s |

> **设计原则**：钩子只做「快、稳、零依赖」的检查。慢检查（打包 APK）放 CI。
> 门禁一旦让提交变慢，人就学会 `--no-verify` 绕过它，那还不如没有。

> **为什么还要 `check.sh`**：Git 钩子依赖文件执行位，而本仓库可能被放在
> FUSE / `/storage/emulated` 这类 `chmod` 静默失效的挂载上——这时钩子**不会
> 触发，也不报错**，只打一行 `hint`。`check.sh` 用 `sh` 调用，绕开执行位问题。
> 钩子是顺手，`check.sh` 和 CI 才是硬约束。

紧急情况可 `git commit --no-verify`，但要在 PR 描述里写明原因。

### CI（推送/PR 时）

| 工作流 | 触发 | 内容 | 耗时 |
|---|---|---|---|
| `verify.yml` | 每次 push / PR | 提交规范 + 脚本语法 + 密钥扫描 + 单测 + Java 编译 | ~2 分钟 |
| `build-apk.yml` | 手动 | 完整 APK 构建 + 签名 + 发 Release | 5-10 分钟 |

`verify.yml` 的三个 job 在 PR 页面显示为独立检查项。建议在 GitHub 仓库设置里
把 `hygiene`、`tests`、`java-compile` 设为 `main` 的必需检查：

> Settings → Branches → Add branch protection rule → `main`
> → Require status checks to pass before merging
> → 勾选 `hygiene` / `tests` / `java-compile`

---

## 8. 常见问题

### 提交后发现信息写错了（还没推送）

```sh
git commit --amend          # 改最近一条
git rebase -i origin/main   # 改更早的：把目标行改成 reword
```

### 提交里混进了不该提交的文件

```sh
git rm --cached 大文件.tar.gz    # 从版本控制移除，保留本地文件
echo '大文件.tar.gz' >> .gitignore
git commit --amend
```

已经推送过？那要改历史并强推——只在**自己独占的分支**上做。

### 误把密钥提交了

**先立即作废那个密钥**（revoke），再清理历史。改历史不能挽回已经泄漏的秘密。

```sh
# 清理历史（会重写所有提交，谨慎）
git filter-repo --path 密钥文件 --invert-paths
```

### 想看某个文件的历史

```sh
git log --follow -p zbox/assets/zboot.sh      # 含重命名的完整历史
git log -L 100,150:zbox/assets/zboot.sh       # 只看某几行的演变
```

### 想二分定位哪个提交引入的 bug

```sh
git bisect start
git bisect bad                 # 当前坏
git bisect good v0.1.0         # 已知好的版本
# Git 自动 checkout 中间提交，你验证后回答 bad/good，直到定位
git bisect reset
```

`zbox/test/run-tests.sh` 的退出码可以直接喂给 Git：

```sh
git bisect run sh zbox/test/run-tests.sh
```

---

## 9. 仓库卫生

**绝不入库**（`.gitignore` 已覆盖，钩子和 CI 会拦）：

- 分层产物 `layer{1,2,3}.tar.gz`、`*.apk`（大体积，重新构建即可再生）
- 密钥 `*.keystore` `*.jks` `local.properties` `.zbox-signing` `.zbox-build/.zbox-env`
- 构建中间物 `zbox/.build/`、`android.jar`、日志

**大文件走 Release**：`layer1.tar.gz` 121MB 超过 GitHub 单文件 100MB 限制，
放在 Release `layer1-runtime` 附件里，CI 用 asset API 下载。

**定期检查**：

```sh
git count-objects -vH          # 仓库体积
git ls-files | xargs du -ch | sort -rh | head -10   # 最大的跟踪文件
```
