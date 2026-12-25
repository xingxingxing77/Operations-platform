#!/usr/bin/env bash
# 计算本次 CI 需要跑到哪一层：改动模块、是否触发第四层完整集成测试、密钥扫描基线。
# 输出写入 GITHUB_OUTPUT（本地调试可设 GITHUB_OUTPUT=/dev/stdout）。
set -euo pipefail

out() { echo "$1=$2" >> "${GITHUB_OUTPUT:-/dev/stdout}"; }

base=""
scan="diff"
full="false"
label_full="${LABEL_FULL:-false}"

# 合并请求上带 ci/full 标签 ⇒ 强制跑第四层（PR 标签 JSON 由工作流传入）
if printf '%s' "${PR_LABELS:-[]}" | grep -q '"ci/full"'; then
  label_full="true"
fi

case "${EVENT_NAME:-}" in
  pull_request)
    base="${PR_BASE:-}"
    if [ "${PR_BASE_REF:-}" = "master" ]; then
      full="true"
    fi
    ;;
  push)
    base="${PUSH_BEFORE:-}"
    case "$base" in
      0000000000000000000000000000000000000000) base="" ;;
    esac
    if [ "${REF:-}" = "refs/heads/master" ]; then
      full="true"
    fi
    ;;
  schedule)
    scan="full"
    full="true"
    ;;
  workflow_dispatch)
    scan="full"
    case "${DISPATCH_FULL:-true}" in
      true|1|yes|Yes|TRUE) full="true" ;;
    esac
    ;;
esac

if [ "$label_full" = "true" ]; then
  full="true"
fi

# PR 只比较分叉点之后的改动，避免源分支落后时把主干上的改动算进来
if [ "${EVENT_NAME:-}" = "pull_request" ] && [ -n "$base" ] \
   && git rev-parse --verify "$base^{commit}" >/dev/null 2>&1; then
  mb="$(git merge-base "$base" HEAD 2>/dev/null || true)"
  [ -n "$mb" ] && base="$mb"
fi

if [ -z "$base" ]; then
  if git rev-parse --verify HEAD~1 >/dev/null 2>&1; then
    base="$(git rev-parse HEAD~1)"
  fi
fi

if [ -n "$base" ] && git rev-parse --verify "$base^{commit}" >/dev/null 2>&1; then
  changed="$(git diff --name-only "$base" HEAD)"
else
  # 没有可用基线（新建分支的首次推送等）按最保守处理：全部文件都算改动
  changed="$(git ls-files)"
  scan="full"
fi

portal="false"
admin="false"
structural="false"

while IFS= read -r f; do
  [ -z "$f" ] && continue
  case "$f" in
    mall-portal/*) portal="true" ;;
  esac
  case "$f" in
    mall-admin/*) admin="true" ;;
  esac
  case "$f" in
    pom.xml|*/pom.xml|mall-common/*|mall-mbg/*|document/sql/*|config/*|mall-gateway/*|mall-auth/*|*/src/main/resources/*|*/src/main/java/*/shared/*)
      structural="true" ;;
  esac
done <<< "$changed"

if [ "$structural" = "true" ]; then
  full="true"
fi

# 第四层是完整集成测试：触发时两个既有模块都跑全部集成测试类，不按单模块截断
if [ "$full" = "true" ]; then
  portal="true"
  admin="true"
fi

out portal "$portal"
out admin "$admin"
out full "$full"
out base "$base"
out scan "$scan"
