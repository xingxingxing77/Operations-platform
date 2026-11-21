# -*- coding: utf-8 -*-
"""L4c 独立健康巡检：读任务运行账，判定 stale/missing，并按需建立系统类 incident。

用法：
  python -m jobs.ops_health --once                 # 只读巡检，打印 JSON
  python -m jobs.ops_health --once --write         # 同时写系统类 incident（ops_writer）
  python -m jobs.ops_health --loop --interval 15 --write

退出码：0 = 全部 healthy/disabled；1 = 有 stale/missing 或运行账不可读。
⛔ 本进程不由被巡检的 worker 自己启动；部署位置见 docs/operations/runbook.md §11。
"""

from __future__ import annotations

import argparse
import dataclasses
import json
import logging
import signal
import threading

from app import db_ops, ops_health

LOGGER = logging.getLogger("mall-ai.ops_health")
DEFAULT_INTERVAL_SECONDS = 15
MIN_INTERVAL_SECONDS = 15


def _snapshot_to_dict(snapshot: ops_health.HealthSnapshot) -> dict:
    return {
        "available": snapshot.available,
        "generated_at": snapshot.generated_at.isoformat(),
        "overall": snapshot.overall,
        "error_code": snapshot.error_code,
        "jobs": [dataclasses.asdict(job) for job in snapshot.jobs],
        "backlog": dataclasses.asdict(snapshot.backlog) if snapshot.backlog is not None else None,
        "log_ingest": dataclasses.asdict(snapshot.log_ingest) if snapshot.log_ingest is not None else None,
        "log_buffer": dataclasses.asdict(snapshot.log_buffer) if snapshot.log_buffer is not None else None,
    }


def _run_once(args) -> int:
    from app.config import load_settings
    settings = load_settings()
    cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                   database=settings.ops_db_name)

    reader = db_ops.open_reader(cfg)
    writer = db_ops.open_writer(cfg) if args.write else None
    try:
        def db_query(sql: str, params):
            with reader.cursor() as cur:
                cur.execute(sql, params)
                return list(cur.fetchall())

        snapshot = ops_health.observe_health(
            db_query,
            log_es_url=getattr(settings, "ops_log_health_es_url", None),
            log_stale_after_seconds=getattr(settings, "ops_log_health_stale_seconds", 900),
            log_buffer_metrics_url=getattr(settings, "ops_log_buffer_metrics_url", None),
            log_buffer_max_mb=getattr(settings, "ops_log_buffer_max_mb", 500))
        payload = _snapshot_to_dict(snapshot)
        if writer is not None:
            store = db_ops.JobHealthStore(writer)
            store.mark_started("ops_health", "ops-health-cli")
            if snapshot.available:
                incidents = ops_health.raise_incidents(writer, snapshot, db_ops_module=db_ops)
                payload["incidents"] = [
                    {"job_id": job_id, "incident_id": incident_id, "created": created}
                    for job_id, incident_id, created in incidents]
                recoveries = ops_health.append_recovery_evidence(
                    db_query, writer, snapshot, db_ops_module=db_ops)
                payload["recoveries"] = [
                    {"job_id": job_id, "incident_id": incident_id}
                    for job_id, incident_id in recoveries]
                store.mark_success("ops_health", "ops-health-cli", backlog=len(snapshot.alerts()))
            else:
                store.mark_failure("ops_health", "ops-health-cli", snapshot.error_code or "UNAVAILABLE")
        print(json.dumps(payload, ensure_ascii=False, default=str))
        return 0 if snapshot.overall in (ops_health.HEALTHY, "degraded") else 1
    finally:
        reader.close()
        if writer is not None:
            writer.close()


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(name)s %(levelname)s %(message)s")
    parser = argparse.ArgumentParser(prog="jobs.ops_health",
                                     description="MallOps 独立健康巡检（L4c）")
    parser.add_argument("--once", action="store_true", help="只跑一轮后退出（默认）")
    parser.add_argument("--loop", action="store_true", help="常驻巡检")
    parser.add_argument("--interval", type=int, default=DEFAULT_INTERVAL_SECONDS,
                        help=f"巡检间隔秒（下限 {MIN_INTERVAL_SECONDS}）")
    parser.add_argument("--write", action="store_true", help="写系统类 incident")
    args = parser.parse_args(argv)

    if not args.loop:
        return _run_once(args)

    interval = max(MIN_INTERVAL_SECONDS, int(args.interval))
    stop = threading.Event()

    def _on_signal(signum, _frame):
        LOGGER.info("收到信号 %s，本轮结束后退出", signum)
        stop.set()

    signal.signal(signal.SIGTERM, _on_signal)
    signal.signal(signal.SIGINT, _on_signal)
    if hasattr(signal, "SIGBREAK"):  # Windows：监督者用 CTRL_BREAK 优雅停子进程
        signal.signal(signal.SIGBREAK, _on_signal)
    while not stop.is_set():
        try:
            _run_once(args)
        except Exception:
            LOGGER.exception("健康巡检轮失败（循环继续）")
        stop.wait(interval)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
