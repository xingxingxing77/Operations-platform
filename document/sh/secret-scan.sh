#!/bin/sh
# 凭据扫描：拦住「把真密钥写进仓库」这类回归（2026-09-21 起因 sa-secret-key123 曾被硬编码而加装）。
# 用法：
#   sh document/sh/secret-scan.sh --staged     # 扫待提交的新增行（pre-commit 用这个）
#   sh document/sh/secret-scan.sh --diff <base> # 扫 <base>...HEAD 的新增行（CI 用）
#   sh document/sh/secret-scan.sh              # 扫已跟踪文件的全文
# 应急放行：QODER_SECRET_SCAN_SKIP=1 git commit ...（需在 logs/ 里说明为什么）
set -u

if [ "${QODER_SECRET_SCAN_SKIP:-0}" = "1" ]; then
    echo "secret-scan: 已用 QODER_SECRET_SCAN_SKIP=1 跳过，请在本轮 logs/ 里写明原因"
    exit 0
fi

# 命中即视为凭据：具名弱密钥、JWT 配置给了非占位符的真值、云 AK、私钥块。
# 注意别用「变量名里带 accessKeySecret」当判据 —— OssConfig 的字段名就会误报，
# 必须要求它后面跟着一个字面量赋值
PATTERN='sa-secret-key[0-9]*|jwt-secret-key:[[:space:]]*[^$[:space:]][^[:space:]]*|(accesskeysecret|access_key_secret|accessKeySecret)[[:space:]]*[:=][[:space:]]*"?[A-Za-z0-9+/]{8,}|BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY|LTAI[A-Za-z0-9]{12,}'

# 只扫「会被运行时读到」的文件类型。docs/ logs/ error/ 里那些是在记录证据，
# 把它们一起拦等于逼人把取证写得更含糊 —— 扫得出问题不等于拦得住问题。
# 不再把 :(exclude) 单独当 pathspec：它不带正向路径时会让 git 匹配全仓，把 docs 也扫进来。
CODE_PATHSPEC='*.yml *.yaml *.properties *.java *.xml *.sh *.env .env* *.ts *.js'
SELF='document/sh/secret-scan.sh'

scan_added() {
    # $1 = 1 表示暂存区，0 表示 base...HEAD；$2 = base commit（仅 --diff 用）
    staged="$1"
    base="${2:-}"
    if [ "$staged" = "1" ]; then
        files=$(git diff --cached --name-only --diff-filter=ACM -- $CODE_PATHSPEC)
    else
        files=$(git diff --name-only --diff-filter=ACM "$base"...HEAD -- $CODE_PATHSPEC)
    fi
    hits=""
    for f in $files; do
        [ "$f" = "$SELF" ] && continue
        if [ "$staged" = "1" ]; then
            out=$(git diff --cached -U0 --no-color -- "$f" | grep -E '^\+[^+]' | grep -E "$PATTERN" || true)
        else
            out=$(git diff -U0 --no-color "$base"...HEAD -- "$f" | grep -E '^\+[^+]' | grep -E "$PATTERN" || true)
        fi
        [ -n "$out" ] && hits="$hits
$f: $out"
    done
    if [ -n "$hits" ]; then
        echo "❌ secret-scan: 在$3里发现疑似凭据，提交已中止"
        echo "$hits"
        echo "正确做法：真值只放 Nacos（dataId 级）或环境变量，yml 里写 \${SA_TOKEN_JWT_SECRET} 占位符；"
        echo "          已入库的历史凭据按「轮换作废」处理而不是改历史（见 docs/decisions.md D38）。"
        exit 1
    fi
    echo "secret-scan: OK（$3未发现疑似凭据）"
}

if [ "${1:-}" = "--staged" ]; then
    scan_added 1 "" "待提交的代码/配置新增行"
elif [ "${1:-}" = "--diff" ]; then
    BASE="${2:-}"
    if [ -z "$BASE" ] || ! git cat-file -e "${BASE}^{commit}" 2>/dev/null; then
        echo "secret-scan: --diff 需要一个存在的 base 提交，收到：${BASE:-<空>}" >&2
        exit 2
    fi
    scan_added 0 "$BASE" "本次改动（$BASE...HEAD）的代码/配置新增行"
else
    HITS=""
    for path in $CODE_PATHSPEC; do
        OUT=$(git grep -nE "$PATTERN" -- "$path" 2>/dev/null | grep -v "^$SELF:" || true)
        [ -n "$OUT" ] && HITS="$HITS
$OUT"
    done
    if [ -n "$HITS" ]; then
        echo "❌ secret-scan: 在已跟踪的代码/配置文件里发现疑似凭据，提交已中止"
        echo "$HITS"
        echo "正确做法：真值只放 Nacos（dataId 级）或环境变量，yml 里写 \${SA_TOKEN_JWT_SECRET} 占位符；"
        echo "          已入库的历史凭据按「轮换作废」处理而不是改历史（见 docs/decisions.md D38）。"
        exit 1
    fi
    echo "secret-scan: OK（已跟踪的代码/配置文件未发现疑似凭据）"
fi
