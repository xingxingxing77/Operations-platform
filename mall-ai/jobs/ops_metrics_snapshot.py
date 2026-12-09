# -*- coding: utf-8 -*-
"""C-P2 指标快照采集：调 admin 的 `/internal/ops/metrics-snapshot`，落到 `ops_observation_snapshot`。

用法：
  python -m jobs.ops_metrics_snapshot --once                 # 只打一行 JSON，不写库
  python -m jobs.ops_metrics_snapshot --once --write         # 写快照表（ops_writer）
  python -m jobs.ops_metrics_snapshot --loop --interval 60 --write

口径：
- `source="jvm"`、`object_type="service"`、`object_id="mall-admin"`；表结构不新增列/不建新表。
- 成功时 `completeness` 取 admin 返回的 `complete/partial`；取不到时写 `unavailable` + 稳定错误码
  （TIMEOUT / HTTP_500 / BUSINESS_403 / …），⛔ 不把异常文本拼进枚举。
- 采集间隔默认 60 秒（下限 5 秒）；一轮从发请求到落库的耗时远小于 120 秒的上限判据。
"""

from __future__ import annotations

import argparse
import asyncio
import datetime as dt
import json
import logging
import signal
import threading

import httpx

from app import db_ops, ops_health, ops_observe

LOGGER = logging.getLogger("mall-ai.ops_metrics_snapshot")

#: admin 的指标快照接口（内部令牌守卫；只 GET、零写）
SNAPSHOT_PATH = "/internal/ops/metrics-snapshot"
SOURCE = "jvm"
OBJECT_TYPE = "service"
OBJECT_ID = "mall-admin"
COLLECTOR_VERSION = "jvm-metrics-v1"
DEFAULT_INTERVAL_SECONDS = 60
DEFAULT_MAX_AGE_SECONDS = 120
MIN_INTERVAL_SECONDS = 5
_LATEST_SNAPSHOT_SQL = (
    "SELECT observed_at FROM ops_observation_snapshot "
    "WHERE source=%(source)s AND object_id=%(object_id)s "
    "ORDER BY observed_at DESC LIMIT 1"
)


class SnapshotRejected(RuntimeError):
    """HTTP 200 但业务码不是 200 / data 不是对象；错误码稳定，便于告警按码分桶。"""

    def __init__(self, code: str, message: str = ""):
        super().__init__(message or code)
        self.code = code


def _error_code(exc: Exception) -> str:
    if isinstance(exc, SnapshotRejected):
        return exc.code
    if isinstance(exc, httpx.TimeoutException):
        return "TIMEOUT"
    if isinstance(exc, httpx.HTTPStatusError):
        return f"HTTP_{exc.response.status_code}"
    return type(exc).__name__.upper()[:64]


def _parse_instant(value) -> dt.datetime | None:
    if isinstance(value, dt.datetime):
        parsed = value
    elif isinstance(value, str) and value.strip():
        try:
            parsed = dt.datetime.fromisoformat(value.strip().replace("Z", "+00:00"))
        except ValueError:
            return None
    else:
        return None
    return parsed.astimezone() if parsed.tzinfo is not None else parsed


def _normalized_observed_at(value: str | None, now: dt.datetime | None = None) -> str:
    """把 admin 的 ISO-8601（Instant，可能带 9 位纳秒 + Z）转成 MySQL DATETIME(3) 认的形状。

    列是 `DATETIME(3)`：直接塞 `...670240400Z` 会被 MySQL 以 1292 拒绝（真栈现证）。
    统一转本地时区、保留 3 位毫秒，与既有观察器 `datetime.now().isoformat()` 的落库口径一致。
    """
    parsed = _parse_instant(value)
    if parsed is not None:
        return parsed.strftime("%Y-%m-%d %H:%M:%S.%f")[:-3]
    return (now or dt.datetime.now()).strftime("%Y-%m-%d %H:%M:%S.%f")[:-3]


def snapshot_age_seconds(value, *, now: dt.datetime | None = None) -> int | None:
    """返回快照距当前时间的数据年龄；无法解析时返回 None，⛔ 不写 0 冒充新。

    这是"读取时算年龄"的唯一入口：数据库里的 `freshness_seconds` 只记录采集当时的
    处理延迟，旧快照要靠本函数用当前时间减 `observed_at` 重新判断。
    """
    observed = _parse_instant(value)
    if observed is None:
        return None
    if now is None:
        current = dt.datetime.now(observed.tzinfo) if observed.tzinfo else dt.datetime.now()
    else:
        current = now
        if current.tzinfo is None and observed.tzinfo is not None:
            current = current.astimezone()
        elif current.tzinfo is not None and observed.tzinfo is None:
            observed = observed.astimezone()
    return max(0, int((current - observed).total_seconds()))


def latest_snapshot_age_seconds(reader, *, now: dt.datetime | None = None) -> int | None:
    """查最近一条 JVM 快照的数据年龄；没有行时返回 None。只执行 SELECT。"""
    rows = db_ops.scan(reader, _LATEST_SNAPSHOT_SQL,
                       {"source": SOURCE, "object_id": OBJECT_ID})
    if not rows:
        return None
    return snapshot_age_seconds(rows[0].get("observed_at"), now=now)


def build_observation(payload: dict | None, *, error_code: str | None = None,
                      error_message: str | None = None,
                      now: dt.datetime | None = None) -> ops_observe.Observation:
    """把 admin 的 data 对象包成一条观察；`payload=None` 表示这轮没取到。"""
    observed_at = None
    if isinstance(payload, dict):
        observed_at = _normalized_observed_at(payload.get("observed_at"), now)
    if observed_at is None:
        observed_at = _normalized_observed_at(None, now)

    if payload is None:
        return ops_observe.Observation(
            source=SOURCE, object_type=OBJECT_TYPE, object_id=OBJECT_ID,
            observed_at=observed_at, completeness=ops_observe.UNAVAILABLE,
            error_code=(error_code or "UNAVAILABLE")[:64],
            error_message=(error_message or "")[:255],
            metrics=None, collector_version=COLLECTOR_VERSION)

    completeness = payload.get("completeness")
    if completeness not in (ops_observe.COMPLETE, ops_observe.PARTIAL):
        completeness = ops_observe.PARTIAL
    freshness = snapshot_age_seconds(payload.get("observed_at"), now=now)
    return ops_observe.Observation(
        source=SOURCE, object_type=OBJECT_TYPE, object_id=OBJECT_ID,
        observed_at=observed_at, completeness=completeness,
        freshness_seconds=freshness if freshness is not None else 0,
        metrics=payload, collector_version=COLLECTOR_VERSION)


async def fetch_snapshot(client: httpx.AsyncClient, *, admin_base_url: str,
                         internal_token: str, timeout: float = 5.0) -> dict:
    """GET 一次快照；HTTP 错误与业务码错误都抛出去，由采集器换成稳定错误码。"""
    url = admin_base_url.rstrip("/") + SNAPSHOT_PATH
    response = await client.get(url, headers={"X-Mall-Internal-Token": internal_token},
                                timeout=timeout)
    response.raise_for_status()
    body = response.json()
    data = body.get("data") if isinstance(body, dict) else None
    if not isinstance(body, dict) or body.get("code") != 200 or not isinstance(data, dict):
        code = body.get("code") if isinstance(body, dict) else "BAD_BODY"
        raise SnapshotRejected(f"BUSINESS_{code}", str(body.get("message") or "")[:120])
    return data


async def collect_once(client: httpx.AsyncClient, *, admin_base_url: str,
                       internal_token: str, store=None, write: bool = False,
                       timeout: float = 5.0) -> ops_observe.Observation:
    """跑一轮：取数 → 组装 →（可选）落库 → 打印一行。返回观察结果供退出码判断。"""
    try:
        payload = await fetch_snapshot(client, admin_base_url=admin_base_url,
                                       internal_token=internal_token, timeout=timeout)
        observation = build_observation(payload)
    except Exception as exc:  # noqa: BLE001 - 采集器不能因为一次取数失败退出循环
        observation = build_observation(None, error_code=_error_code(exc),
                                        error_message=f"{type(exc).__name__}: {exc}")
    row = observation.row()
    if write and store is not None:
        store.save(row)
    print(json.dumps(row, ensure_ascii=False, default=str))
    return observation


def _run_once(args) -> int:
    from app.config import load_settings
    settings = load_settings()

    writer = None
    store = None
    if args.write:
        writer = db_ops.open_writer(db_ops.DbConfig.from_env())
        store = db_ops.ObservationStore(writer)

    async def _collect() -> ops_observe.Observation:
        async with httpx.AsyncClient() as client:
            return await collect_once(client, admin_base_url=settings.admin_base_url,
                                      internal_token=settings.internal_token,
                                      store=store, write=args.write,
                                      timeout=args.timeout)

    try:
        observation = asyncio.run(_collect())
    finally:
        if writer is not None:
            writer.close()
    return 0 if observation.completeness in (ops_observe.COMPLETE, ops_observe.PARTIAL) else 1


def _check_freshness(args) -> int:
    """只读检查最近快照年龄；用于外部看护/巡检，不触发采集。"""
    reader = db_ops.open_reader(db_ops.DbConfig.from_env())
    try:
        age = latest_snapshot_age_seconds(reader)
    finally:
        reader.close()
    print(json.dumps({"source": SOURCE, "object_id": OBJECT_ID,
                      "age_seconds": age, "max_age_seconds": args.max_age},
                     ensure_ascii=False))
    return 0 if age is not None and age <= args.max_age else 1


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(name)s %(levelname)s %(message)s")
    parser = argparse.ArgumentParser(prog="jobs.ops_metrics_snapshot",
                                     description="C-P2 JVM/HTTP/连接池指标快照采集（只读 admin 内部接口）")
    parser.add_argument("--once", action="store_true", help="只跑一轮后退出（默认）")
    parser.add_argument("--loop", action="store_true", help="常驻循环")
    parser.add_argument("--interval", type=int, default=DEFAULT_INTERVAL_SECONDS,
                        help=f"循环间隔秒（下限 {MIN_INTERVAL_SECONDS}）")
    parser.add_argument("--write", action="store_true", help="写 ops_observation_snapshot")
    parser.add_argument("--timeout", type=float, default=5.0, help="单次 HTTP 超时秒")
    parser.add_argument("--check-freshness", action="store_true",
                        help="只读检查最近快照年龄；超过上限退出非零")
    parser.add_argument("--max-age", type=int, default=DEFAULT_MAX_AGE_SECONDS,
                        help=f"快照年龄上限秒（默认 {DEFAULT_MAX_AGE_SECONDS}）")
    args = parser.parse_args(argv)

    if args.check_freshness:
        return _check_freshness(args)

    if not args.loop:
        return _run_once(args)

    from app.config import load_settings
    settings = load_settings()
    health = ops_health.open_health_store(settings)
    instance = getattr(settings, "ops_worker_id", "") or "ops-metrics-snapshot"
    interval = max(MIN_INTERVAL_SECONDS, int(args.interval))
    stop = threading.Event()

    def _on_signal(signum, _frame):
        LOGGER.info("收到信号 %s，当前轮结束后退出", signum)
        stop.set()

    signal.signal(signal.SIGTERM, _on_signal)
    signal.signal(signal.SIGINT, _on_signal)
    try:
        while not stop.is_set():
            if health is not None:
                health.mark_started("ops_metrics_snapshot", instance)
            try:
                rc = _run_once(args)
            except Exception:  # noqa: BLE001 - 循环不能因单轮异常退出
                LOGGER.exception("指标采集轮失败（循环继续）")
                if health is not None:
                    health.mark_failure("ops_metrics_snapshot", instance, "collector_exception")
            else:
                if health is not None:
                    if rc == 0:
                        health.mark_success("ops_metrics_snapshot", instance)
                    else:
                        health.mark_failure("ops_metrics_snapshot", instance, "snapshot_unavailable")
            stop.wait(interval)
    finally:
        if health is not None:
            health.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
