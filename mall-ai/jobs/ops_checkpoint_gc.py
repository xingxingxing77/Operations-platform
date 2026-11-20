# -*- coding: utf-8 -*-
"""P2-1 checkpoint 保留：删除 7 天前已终态 run 的 SQLite checkpoint 线程。

审计真源是 MySQL 的 `ops_diagnosis_run` 快照；SQLite checkpoint 只服务断点续跑，
终态后由 `run_diagnosis` 立即删除，异常遗留由本 GC 按 7 天兜底。⛔ 不删活动 run
（1/2/6）的 checkpoint。
"""

from __future__ import annotations

import argparse
import asyncio
import json
import logging

from app import db_ops
from app.config import load_settings
from jobs.ops_diagnose import open_checkpointer

LOGGER = logging.getLogger("mall-ai.ops_checkpoint_gc")

#: 已终态：DONE(3) / FAILED(4) / INSUFFICIENT_EVIDENCE(5) / CANCELLED(7)
TERMINAL_STATUSES = (3, 4, 5, 7)


def terminal_run_ids(settings, retention_days: int) -> list[int]:
    """列出 finished_at 早于保留线的终态 run（只读；短连接）。"""
    cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                   database=settings.ops_db_name)
    conn = db_ops.open_reader(cfg)
    try:
        with conn.cursor() as cur:
            cur.execute(
                "SELECT id FROM ops_diagnosis_run"
                " WHERE status IN (3, 4, 5, 7) AND finished_at IS NOT NULL"
                " AND finished_at < NOW() - INTERVAL %s DAY ORDER BY id",
                (int(retention_days),))
            return [int(row["id"]) for row in cur.fetchall()]
    finally:
        conn.close()


async def _delete_threads(saver, run_ids: list[int]) -> int:
    deleted = 0
    for run_id in run_ids:
        try:
            await saver.adelete_thread(f"ops-run-{run_id}")
            deleted += 1
        except Exception:  # noqa: BLE001 —— 单条删除失败不打断整轮，下轮再试
            LOGGER.warning("checkpoint 删除失败：run_id=%s", run_id, exc_info=True)
    return deleted


async def cleanup(settings, *, retention_days: int | None = None, dry_run: bool = False,
                  saver=None) -> dict:
    days = int(retention_days if retention_days is not None
               else getattr(settings, "ops_checkpoint_retention_days", 7))
    run_ids = await asyncio.to_thread(terminal_run_ids, settings, days)
    if dry_run:
        return {"candidates": len(run_ids), "deleted": 0, "dry_run": True,
                "retention_days": days, "run_ids": run_ids}
    if saver is not None:
        deleted = await _delete_threads(saver, run_ids)
    else:
        async with open_checkpointer(settings) as own:
            deleted = await _delete_threads(own, run_ids)
    return {"candidates": len(run_ids), "deleted": deleted, "dry_run": False,
            "retention_days": days}


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(name)s %(levelname)s %(message)s")
    parser = argparse.ArgumentParser(prog="jobs.ops_checkpoint_gc",
                                     description="删除保留线之外的诊断 checkpoint 线程")
    parser.add_argument("--retention-days", type=int, default=None)
    parser.add_argument("--dry-run", action="store_true", help="只列候选，不删除")
    args = parser.parse_args(argv)
    settings = load_settings()
    result = asyncio.run(cleanup(settings, retention_days=args.retention_days,
                                 dry_run=args.dry_run))
    print(json.dumps(result, ensure_ascii=False, default=str))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
