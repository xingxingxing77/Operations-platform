# -*- coding: utf-8 -*-
"""L1f 只读观察作业：跑一轮 Redis/RabbitMQ/ES/MySQL 观察，可选落快照。

用法：
  python -m jobs.ops_observe --once                      # 只打印 JSON，不写库
  python -m jobs.ops_observe --once --write              # 写 ops_observation_snapshot（用 ops_writer）
  python -m jobs.ops_observe --once --source rabbitmq    # 只跑一个来源（可重复）
  python -m jobs.ops_observe --loop --interval 60 --write

退出码：0 = 没有 partial/unavailable；1 = 至少一个来源读不到（未配置不算失败，见 README/L1 §8）。
⛔ 口令只从环境变量读：MALL_OPS_RABBITMQ_MGMT_URL/USER/PASSWORD、MALL_OPS_WRITER_PASSWORD。
"""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import os
import signal
import threading

import httpx

from app import db_ops, ops_health, ops_observe

LOGGER = logging.getLogger("mall-ai.ops_observe")
DEFAULT_INTERVAL_SECONDS = 60
MIN_INTERVAL_SECONDS = 5


def _run_once(args) -> int:
    from app.config import load_settings
    settings = load_settings()
    health = ops_health.open_health_store(settings)
    instance = getattr(settings, "ops_worker_id", "") or "ops-observe"
    if health is not None:
        health.mark_started("ops_observe", instance)

    db_query = None
    store = None
    writer = None
    reader = None
    wanted = set(args.source or ("redis", "rabbitmq", "elasticsearch", "mysql"))
    need_reader = "mysql" in wanted and args.order_id is not None
    if args.write or need_reader:
        cfg = db_ops.DbConfig.from_env()
        if args.write:
            writer = db_ops.open_writer(cfg)
            store = db_ops.ObservationStore(writer)
        if need_reader:
            reader = db_ops.open_reader(cfg)

        def db_query(sql: str, params: dict):
            with reader.cursor() as cur:
                cur.execute(sql, params)
                return list(cur.fetchall())

    observers = ops_observe.build_observers(
        admin_base_url=settings.admin_base_url,
        internal_token=settings.internal_token,
        rabbit_mgmt_url=(os.environ.get("MALL_OPS_RABBITMQ_MGMT_URL") or "").strip() or None,
        rabbit_user=(os.environ.get("MALL_OPS_RABBITMQ_USER") or "").strip() or None,
        rabbit_password=os.environ.get("MALL_OPS_RABBITMQ_PASSWORD"),
        es_base_url=settings.es_base_url,
        db_query=db_query,
        order_id=args.order_id,
        sources=args.source,
    )

    async def _collect():
        async with httpx.AsyncClient() as client:
            return await ops_observe.collect(observers, client=client, order_id=args.order_id)

    try:
        observations = asyncio.run(_collect())
    except Exception as exc:
        if health is not None:
            health.mark_failure("ops_observe", instance, type(exc).__name__)
            health.close()
        raise
    failed = 0
    for observation in observations:
        row = observation.row()
        if args.write and store is not None:
            written = store.save(row)
            LOGGER.info("观察落库 source=%s completeness=%s written=%s",
                        observation.source, observation.completeness, written)
        print(json.dumps(row, ensure_ascii=False, default=str))
        if observation.completeness in (ops_observe.PARTIAL, ops_observe.UNAVAILABLE):
            failed += 1
    if health is not None:
        health.mark_success("ops_observe", instance, backlog=failed)
        health.close()
    if writer is not None:
        writer.close()
    if reader is not None:
        reader.close()
    # 读不到任何来源也记为失败轮（failed>0），但心跳已写成功——心跳证明"采集器活着"，
    # 源不可用由观察快照的 completeness 表达，两者不混。
    return 1 if failed else 0


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(name)s %(levelname)s %(message)s")
    parser = argparse.ArgumentParser(prog="jobs.ops_observe",
                                     description="L1f 中间件只读观察")
    parser.add_argument("--once", action="store_true", help="只跑一轮后退出（默认）")
    parser.add_argument("--loop", action="store_true", help="常驻循环")
    parser.add_argument("--interval", type=int, default=DEFAULT_INTERVAL_SECONDS,
                        help=f"循环间隔秒（下限 {MIN_INTERVAL_SECONDS}）")
    parser.add_argument("--source", action="append", default=None,
                        help="只跑指定来源 redis/rabbitmq/elasticsearch/mysql（可重复）")
    parser.add_argument("--order-id", type=int, default=None, help="MySQL 观察的目标订单")
    parser.add_argument("--write", action="store_true", help="写 ops_observation_snapshot")
    args = parser.parse_args(argv)

    if not args.loop:
        return _run_once(args)

    interval = max(MIN_INTERVAL_SECONDS, int(args.interval))
    stop = threading.Event()

    def _on_signal(signum, _frame):
        LOGGER.info("收到信号 %s，当前轮结束后退出", signum)
        stop.set()

    signal.signal(signal.SIGTERM, _on_signal)
    signal.signal(signal.SIGINT, _on_signal)
    while not stop.is_set():
        try:
            _run_once(args)
        except Exception:
            LOGGER.exception("观察轮失败（循环继续）")
        stop.wait(interval)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
