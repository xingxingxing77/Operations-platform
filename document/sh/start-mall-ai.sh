#!/usr/bin/env bash
# mall-ai 开发期启动脚本（A-P1）
# 用途：以受管前台进程形态起 uvicorn（开发档 = venv + uvicorn；容器档见 A-P5 的 cm-ai）。
# 退出：SIGTERM/SIGINT 直接交给 uvicorn 自己收尾（关闭 HTTP 客户端、最多等
#       --timeout-graceful-shutdown 秒把在途请求跑完）；`exec` 保证信号打到的是 uvicorn 本身，
#       所以 `sh start-mall-ai.sh & echo $!` 拿到的就是可以 kill 的 PID。
# 环境：四把 MALL_AI_* 凭据按运行时环境注入（dev 通道 `source .qoder-tmp/b236/ai-env.sh`，
#       仓外备份 E:\_mall-secrets\）；⛔ 凭据不写进本文件/日志/进程参数。
#       /ready 的查库分支还要 MALL_OPS_READER_PASSWORD；缺了服务照常起，但 /ready 会如实回
#       db_unreachable（也可用 `mall.ai.readiness.check-db=false` 临时关掉这一项）。
# 日志：.qoder-tmp/mall-ai/uvicorn.log（追加写）。
set -euo pipefail

cd "$(dirname "$0")/../.."   # 仓库根（mall-dev）
mkdir -p .qoder-tmp/mall-ai

# venv 解释器：Windows(Git Bash) 在 Scripts/，Linux/WSL 在 bin/
if [ -x mall-ai/.venv/Scripts/python.exe ]; then
  PY="mall-ai/.venv/Scripts/python.exe"
elif [ -x mall-ai/.venv/bin/python ]; then
  PY="mall-ai/.venv/bin/python"
else
  echo "start-mall-ai: 找不到 mall-ai/.venv 的解释器（应在 mall-dev 仓库根运行）" >&2
  exit 2
fi

exec "$PY" -m uvicorn app.main:app \
  --app-dir mall-ai --host 127.0.0.1 --port 8000 \
  --timeout-graceful-shutdown 15 \
  >> .qoder-tmp/mall-ai/uvicorn.log 2>&1
