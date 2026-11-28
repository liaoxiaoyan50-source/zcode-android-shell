#!/bin/sh
# 一条命令跑完所有本地检查（= CI 的 verify.yml，去掉需要下载依赖的部分）。
#
# 为什么需要它：Git 钩子需要执行位，而 /storage/emulated、FUSE 挂载、
# 以及本仓库当前所在的 fuseblk 上，chmod 会静默失效——钩子根本不会触发。
# 这时用本脚本手工跑同一套检查，CI 是最终兜底。
#
# 用法：sh check.sh
set -u
cd "$(git rev-parse --show-toplevel 2>/dev/null || dirname "$0")" || exit 1

FAIL=0
ok()   { printf '  \033[32m✓\033[0m %s\n' "$*"; }
no()   { printf '  \033[31m✗\033[0m %s\n' "$*"; FAIL=1; }
head_() { printf '\n\033[1m%s\033[0m\n' "$*"; }

# ---------- 1. shell 语法 ----------
head_ "[1/4] shell 脚本语法"
N=0
for f in $(git ls-files '*.sh'); do
  if sh -n "$f" 2>/dev/null; then N=$((N + 1)); else no "$f"; sh -n "$f" 2>/dev/null || true; fi
done
[ "$FAIL" -eq 0 ] && ok "$N 个脚本全部通过"

# ---------- 2. 提交信息 ----------
head_ "[2/4] 提交信息规范（最后 10 条）"
BAD=0
for sha in $(git rev-list -10 HEAD 2>/dev/null); do
  S=$(git log -1 --format=%s "$sha")
  case "$S" in Merge\ *|Revert\ *|fixup!\ *|squash!\ *) continue ;; esac
  printf '%s' "$S" | grep -qE '^(feat|fix|docs|style|refactor|perf|test|build|ci|chore|security|revert)(\([a-z0-9,-]+\))?!?: .+' \
    || { no "$(git log -1 --format='%h %s' "$sha")"; BAD=1; }
done
[ "$BAD" -eq 0 ] && ok "全部符合 Conventional Commits"
FAIL=$((FAIL + BAD))

# ---------- 3. 密钥与大文件 ----------
head_ "[3/4] 密钥 / 超大文件"
LEAK=0
for f in $(git ls-files); do
  [ -f "$f" ] || continue
  case "$f" in
    *.keystore|*.jks|*.p12|*local.properties) no "密钥文件入库：$f"; LEAK=1; continue ;;
    .githooks/pre-commit|.githooks/commit-msg|.github/workflows/verify.yml|check.sh) continue ;;   # 检测器自身
  esac
  SZ=$(wc -c <"$f" 2>/dev/null || echo 0)
  [ "$SZ" -gt 52428800 ] && { no "$f 超过 50MB"; LEAK=1; }
  file --brief --mime "$f" 2>/dev/null | grep -q 'charset=binary' && continue
  head -n 2000 "$f" 2>/dev/null | grep -qE '(gho_[A-Za-z0-9]{30,}|ghp_[A-Za-z0-9]{30,}|github_pat_|AKIA[0-9A-Z]{16}|-----BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY-----)' \
    && { no "疑似密钥：$f"; LEAK=1; }
done
[ "$LEAK" -eq 0 ] && ok "无密钥、无超大文件"
FAIL=$((FAIL + LEAK))

# ---------- 4. 单测 ----------
head_ "[4/4] 单元测试"
if command -v javac >/dev/null 2>&1; then
  if OUT=$(sh zbox/test/run-tests.sh 2>&1); then
    ok "$(printf '%s' "$OUT" | grep -oE 'PASS=[0-9]+ FAIL=[0-9]+' | tail -1)"
  else
    no "单测失败"
    printf '%s\n' "$OUT" | tail -20
    FAIL=$((FAIL + 1))
  fi
else
  printf '  · 跳过（本机无 javac，CI 会跑）\n'
fi

head_ ""
if [ "$FAIL" -eq 0 ]; then
  printf '\033[32m全部通过，可以提交/推送\033[0m\n'
  exit 0
fi
printf '\033[31m有 %s 项未通过\033[0m\n' "$FAIL"
exit 1
