# -*- coding: utf-8 -*-
"""工作流恢复扫描守护进程 —— 把 tick-all 的循环接进固定心跳。

逻辑层（状态机/落库/编排循环）与 CLI（create/tick/tick-all）都已就位，
本文件只做「定时推进」这一层接线。不改 tick 语义：每轮就是 tick-all 那件事 ——
对全部活动 run 各推一步；未启用动作仍 fail-closed、缺参数仍零写。

形制逐条对应 mall-admin `OpsRepairGateway` 的恢复调度：
- 单线程 + 固定间隔：Java 用 `ScheduledExecutorService.scheduleWithFixedDelay(scan, 0, max(30, N), SECONDS)`，
  这里等价于一个 daemon 线程跑 `while + Event.wait(interval)`（wait 可被停止事件唤醒，停得比 sleep 快）；
- 首轮立即执行（对应 delay=0）：进循环先扫再等；
- 每轮异常隔离（对应 `scanSafely`）：一轮抛异常只记日志，不许打死循环；
- 优雅停止（对应 `@PreDestroy shutdownNow`）：SIGINT/SIGTERM 置停止事件；
- 间隔下限 30 秒（对应 `max(30L, recoveryScanSeconds)`）：不许把心跳配成 1 秒的自伤档；
- 租约/fence 机制照旧：领取走 `store.claim_for_recovery`（`FOR UPDATE SKIP LOCKED` + fence 条件），
  推完 `store.park_run` 交回扫描面（不清 fence —— 旧持有者的迟到更新必须继续被挡）。

用法：
  MALL_OPS_WRITER_PASSWORD=… python -m jobs.ops_workflow_daemon [--interval 300] [--lease 90]
（DSN 走 `MALL_OPS_*`，口令缺失时直接报错退出，与 `jobs/ops_workflow.py` 同一套。）
"""

from __future__ import annotations

import argparse
import logging
import os
import signal
import threading
import time
from typing import Callable, Mapping

from app import db_ops
from app import ops_workflow as wf
from app import ops_workflow_store as store
from app import ops_workflow_runner as runner

LOGGER = logging.getLogger("mall-ai.ops_workflow_daemon")

#: 间隔下限（秒），对应 mall-admin OpsRepairGateway 的 max(30, recoveryScanSeconds) 下限设置
MIN_INTERVAL_SECONDS = 30
DEFAULT_INTERVAL_SECONDS = 300     # 对应配置项 mall.ops.repair.recovery-scan-seconds 的缺省值
DEFAULT_LEASE_SECONDS = 90         # 对应配置项 mall.ops.repair.recovery-lease-seconds 的缺省值


def effective_interval(seconds: int) -> int:
    """间隔下限钳制（对应 `max(30L, recoveryScanSeconds)`）：不许把心跳配成 1 秒这种自伤档。

    特意抽成纯函数：钳制逻辑若内联在主循环里就无法单独测试，断言会测不到它。
    """
    return max(MIN_INTERVAL_SECONDS, int(seconds))


def worker_id() -> str:
    """worker 标识：服务名 + pid（对应 mall-admin 的 SVC_RECOVERY_WORKER + pid 形制）；不写死，多实例并存时要能互相分辨。"""
    return f"svc:ops-workflow-daemon@{os.getpid()}"


def sweep(cfg: db_ops.DbConfig, *, worker: str, lease_seconds: int,
          step_params: Mapping[int, Mapping] | None = None) -> dict:
    """一轮恢复扫描：对每个可领取的活动 run 各推进一步。

    取集 = sweep 开始时的活动 run 快照（`status IN (1,2)`，与 CLI tick-all 同一取集），
    逐个 `claim`（按条件领取：被别人抢了 / 租约未过期 ⇒ 跳过）⇒ `tick`（语义原样）⇒ `park`。
    必须先取快照再循环：park 会清租约，若"claim 到空再 claim"地滚动进行，同一个 run 会被
    立即重新领取 ⇒ 死循环（曾实测到 fence 被刷到 2.7 万、进程撞超时被杀）——每轮每个 run 至多推进一次。
    终态 run（本轮被推到 DONE/BLOCKED/CANCELLED）不 park —— `park_run` 只接受
    RUNNING/STEP_VERIFYING，对终态行调用会当场 `StoreError`。
    """
    params = dict(step_params or {})
    conn = db_ops.open_writer(cfg)
    claimed = 0
    kinds: list[str] = []
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT id FROM ops_workflow_run WHERE status IN (%s, %s) ORDER BY id",
                        (wf.RUN_RUNNING, wf.RUN_STEP_VERIFYING))
            ids = [int(r["id"]) for r in cur.fetchall()]
        for run_id in ids:
            if store.claim_for_recovery(conn, worker=worker, lease_seconds=lease_seconds,
                                        run_id=run_id) is None:
                continue          # 被别的 worker 领取了 / 租约未过期 ⇒ 按条件领取的语义跳过
            claimed += 1
            out = runner.tick(conn, run_id, params.get(run_id, {}))
            kinds.append(f"{run_id}:{out.kind}")
            LOGGER.info("daemon tick run_id=%s kind=%s step=%s detail=%s",
                        run_id, out.kind, out.step_no, out.detail[:120])
            run, _ = store.load(conn, run_id)
            if run.status not in wf.RUN_TERMINAL:
                store.park_run(conn, run_id=run_id, from_status=run.status)
    finally:
        conn.close()
    return {"claimed": claimed, "kinds": kinds}


def daemon_loop(cfg: db_ops.DbConfig, *, interval_seconds: int, worker: str, lease_seconds: int,
                step_params: Mapping[int, Mapping] | None = None,
                sweep_fn: Callable[..., dict] = sweep,
                stop_event: threading.Event | None = None) -> None:
    """心跳主循环：先扫再等（等价于 scheduleWithFixedDelay 的 delay=0）；每轮异常隔离；停止事件置位即退。"""
    stop = stop_event if stop_event is not None else threading.Event()
    interval = effective_interval(interval_seconds)
    LOGGER.info("daemon 起：worker=%s interval=%ds lease=%ds", worker, interval, lease_seconds)
    while not stop.is_set():
        try:
            result = sweep_fn(cfg, worker=worker, lease_seconds=lease_seconds,
                              step_params=step_params)
            if result.get("claimed"):
                LOGGER.info("daemon 一轮：claimed=%s kinds=%s",
                            result["claimed"], result["kinds"])
        except Exception:  # noqa: BLE001 —— 单轮失败只记日志，不许终止循环（对应 scanSafely 的隔离）
            LOGGER.exception("daemon 一轮失败（⛔ 循环继续）")
        if stop.wait(interval):
            break
    LOGGER.info("daemon 停（停止事件置位）")


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(name)s %(levelname)s %(message)s")
    parser = argparse.ArgumentParser(description="M12 工作流恢复扫描守护（心跳推进活动 run）")
    parser.add_argument("--interval", type=int, default=DEFAULT_INTERVAL_SECONDS,
                        help=f"扫描间隔秒（下限 {MIN_INTERVAL_SECONDS}，照 OpsRepairGateway）")
    parser.add_argument("--lease", type=int, default=DEFAULT_LEASE_SECONDS,
                        help="领取租约秒（fence 三件套之一）")
    args = parser.parse_args(argv)

    cfg = db_ops.DbConfig.from_env()
    stop = threading.Event()

    def _on_signal(signum, _frame):
        LOGGER.info("收到信号 %s ⇒ 置停止事件（本轮结束后退）", signum)
        stop.set()

    signal.signal(signal.SIGINT, _on_signal)
    signal.signal(signal.SIGTERM, _on_signal)
    if hasattr(signal, "SIGBREAK"):  # Windows：监督者用 CTRL_BREAK 优雅停子进程
        signal.signal(signal.SIGBREAK, _on_signal)
    try:
        daemon_loop(cfg, interval_seconds=args.interval, worker=worker_id(),
                    lease_seconds=args.lease, stop_event=stop)
    finally:
        LOGGER.info("daemon 退出")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
