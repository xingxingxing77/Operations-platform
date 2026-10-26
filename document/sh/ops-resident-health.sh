#!/usr/bin/env bash
# L4c 独立健康巡检 · 常驻部署包（监督循环）
# 用途：把 `python -m jobs.ops_health --loop --interval 15 --write` 以"崩溃自动拉起"的
#       常驻形态跑起来（每轮：运行账巡检 + 补偿队列告警 + L1e 日志断流检查 + 恢复证据）。
# 环境：四把 MALL_AI_* 凭据经运行时环境注入（dev 通道 `source .qoder-tmp/b236/ai-env.sh`，
#       仓外备份 E:\_mall-secrets\）；⛔ 凭据不写进本文件/日志/进程参数。
# 停法：kill 本脚本的 bash（SIGTERM 会转给巡检进程优雅退出）；日志 document/sh/ops-resident-health.log。
set -u

cd "$(dirname "$0")/../.."   # 仓库根（mall-dev）
PY="mall-ai/.venv/Scripts/python.exe"
# 🔴 python -m jobs.* 必须以 mall-ai/ 为 cwd（jobs 是 mall-ai 下的包）；supervisor 在仓库根
LOG="document/sh/ops-resident-health.log"
MAX_BACKOFF=60                # 连续崩溃的退避上限（秒）

if [ ! -x "$PY" ]; then
  echo "ops-resident-health: 找不到 $PY（应在 mall-dev 仓库根运行）" >&2
  exit 2
fi

# 巡检读写 ops_* 表需要两把库口令；缺了会让子进程每轮 DbError 并无限退避重试 ⇒ 启动前 fail-loud
for v in MALL_OPS_READER_PASSWORD MALL_OPS_WRITER_PASSWORD; do
  if [ -z "${!v:-}" ]; then
    echo "ops-resident-health: 缺环境变量 $v（dev 从 .qoder-tmp/m1d/ops-passwords.txt 注入；⛔ 不写进本文件/日志）" >&2
    exit 2
  fi
done

child=0
backoff=2
term() { trap - TERM INT; [ "$child" -gt 0 ] && kill -TERM "$child" 2>/dev/null; wait "$child" 2>/dev/null; exit 0; }
trap term TERM INT

echo "$(date '+%F %T') ops-resident-health: supervisor 启动" >> "$LOG"
while true; do
  # exec 让子 shell 直接被 python 取代：$! 就是 python 本体，trap 的 TERM 才打得到
  # （旧写法 `bash -c '…'` 只记到包装器，停监督器后 python 会成孤儿继续跑）
  ( cd mall-ai && exec .venv/Scripts/python.exe -m jobs.ops_health --loop --interval 15 --write ) >> "$LOG" 2>&1 &
  child=$!
  wait "$child"
  rc=$?
  echo "$(date '+%F %T') ops-resident-health: 巡检退出 rc=$rc，${backoff}s 后拉起" >> "$LOG"
  sleep "$backoff"
  backoff=$(( backoff * 2 )); [ "$backoff" -gt "$MAX_BACKOFF" ] && backoff=$MAX_BACKOFF
done
