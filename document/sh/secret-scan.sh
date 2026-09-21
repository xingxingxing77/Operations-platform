#!/bin/sh
# 凭据扫描：拦住「把真密钥写进仓库」这类回归（2026-09-21 起因 sa-secret-key123 曾被硬编码而加装）。
# 用法：
#   sh document/sh/secret-scan.sh --staged     # 扫待提交的新增行（pre-commit 用这个）
#   sh document/sh/secret-scan.sh              # 扫工作区已跟踪文件的全文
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
# 并排除本脚本自身：它的规则行必然带着这些字面量（暂存区模式下 diff 行没有文件名前缀，没法按行排除）
CODE_PATHSPEC='*.yml *.yaml *.properties *.java *.xml *.sh *.env .env* *.ts *.js :(exclude)document/sh/secret-scan.sh'

if [ "${1:-}" = "--staged" ]; then
    # shellcheck disable=SC2086
    HITS=$(git diff --cached -U0 --diff-filter=ACM -- $CODE_PATHSPEC | grep -E "^\+[^+]" | grep -E "$PATTERN" || true)
    SCOPE="待提交的代码/配置新增行"
else
    HITS=""
    for path in $CODE_PATHSPEC; do
        HITS="$HITS
$(git grep -nE "$PATTERN" -- "$path" 2>/dev/null || true)"
    done
    HITS=$(printf '%s' "$HITS" | grep -v "document/sh/secret-scan.sh" || true)
    SCOPE="已跟踪的代码/配置文件"
fi

if [ -n "$HITS" ]; then
    echo "❌ secret-scan: 在$SCOPE里发现疑似凭据，提交已中止"
    echo "$HITS"
    echo "正确做法：真值只放 Nacos（dataId 级）或环境变量，yml 里写 \${SA_TOKEN_JWT_SECRET} 占位符；"
    echo "          已入库的历史凭据按「轮换作废」处理而不是改历史（见 docs/decisions.md D38）。"
    exit 1
fi

echo "secret-scan: OK（$SCOPE 未发现疑似凭据）"
