# -*- coding: utf-8 -*-
"""MallOps 告警分发器（P3-2）：把发件箱里到期的行送达 webhook，未配 webhook 时落日志兜底。

基本约束：
- 单线程 + 固定间隔 + 每轮异常隔离：一轮失败只记日志不打死循环（与 detect/health 同形制）；
- webhook 只认环境变量 `MALL_OPS_ALERT_WEBHOOK_URL`（⛔ 不进文件/代码/日志）；
  未配置 = log 兜底照样置 SENT——「告警可达」的最低形态是进运行日志可审计；
- 失败退避与死信判定都在 `AlertOutboxStore.mark_failed` 里算：attempts+1、next_attempt_at
  指数退避、重试耗尽置 DEAD；死信不重试、⛔ 不删行，人工兜底；
- 退出码（--once）：0 = 本轮全部送达或无到期行；1 = 有失败/死信。

用法：
  python -m jobs.ops_alert_dispatcher --once                  # 单轮（维护/外部排程）
  python -m jobs.ops_alert_dispatcher --loop --interval 15    # 常驻
"""

from __future__ import annotations

import argparse
import json
import logging
import os
import signal
import threading
from typing import Any, Callable, Mapping

from app import db_ops
from app.ops_alert_outbox import AlertOutboxStore

LOGGER = logging.getLogger("mall-ai.ops_alert_dispatcher")
DEFAULT_INTERVAL_SECONDS = 15.0
# 间隔下限 5 秒：分发很轻（读几行 + 几个 POST），不值得更密；再密只会空转。
MIN_INTERVAL_SECONDS = 5.0
WEBHOOK_URL_ENV = "MALL_OPS_ALERT_WEBHOOK_URL"
WEBHOOK_TIMEOUT_SECONDS = 10.0
JOB_ID = "ops_alert_dispatcher"
DEFAULT_BATCH_LIMIT = 20
#: 分发权的数据库命名锁：多实例同时挂分发器时，只有抢到锁的那个跑本轮。
#: 抢不到直接跳过（不排队）——告警晚一轮无妨，同一条发两次才是要防的。
DISPATCH_LOCK_NAME = "mall.ops.alert_dispatcher"


def try_acquire_dispatch_lock(conn) -> bool:
    """抢一轮分发权（`GET_LOCK` 零等待）。True=本实例跑本轮，False=另一实例正在发。

    锁是连接级的：进程崩了连接断开，锁自动释放，没记账的行下一轮照常补发。
    """
    with conn.cursor() as cur:
        cur.execute("SELECT GET_LOCK(%s, 0) AS ok", (DISPATCH_LOCK_NAME,))
        row = cur.fetchone() or {}
    return int(row.get("ok") or 0) == 1


def release_dispatch_lock(conn) -> None:
    """释放分发权；释放失败不致命（连接关闭时数据库自动释放），只记告警。"""
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT RELEASE_LOCK(%s) AS ok", (DISPATCH_LOCK_NAME,))
            cur.fetchone()
    except Exception as exc:  # noqa: BLE001 —— 连接已断时释放失败可接受
        LOGGER.warning("释放分发锁失败（连接关闭时自动释放）：%s: %s", type(exc).__name__, exc)


def effective_interval(seconds: float) -> float:
    """间隔下限 5 秒（防配成 1 秒的自伤档；与其它守护同一口径）。"""
    return max(MIN_INTERVAL_SECONDS, float(seconds))


def _webhook_body(row: Mapping[str, Any]) -> dict:
    """webhook 请求体：payload 列是 JSON 字符串，解析失败按原文透传（⛔ 丢内容）。"""
    raw = row.get("payload")
    try:
        payload = json.loads(raw) if isinstance(raw, str) else raw
    except (TypeError, ValueError):
        payload = {"payload_raw": raw}
    return {"dedup_key": row["dedup_key"], "alert_type": row["alert_type"],
            "incident_id": row.get("incident_id"), "payload": payload}


def _http_post(url: str, body: Mapping[str, Any]) -> int:
    import httpx
    resp = httpx.post(url, json=dict(body), timeout=WEBHOOK_TIMEOUT_SECONDS)
    return resp.status_code


def deliver_row(row: Mapping[str, Any], *, webhook_url: str | None,
                http_post: Callable[[str, Mapping[str, Any]], int] | None = None) -> tuple[bool, str | None, str | None]:
    """送一行。返回 (ok, channel, error)——ok=True 时 channel 为 'webhook'/'log'，error 为空。

    webhook 未配置 = log 兜底恒成功（告警进运行日志，可 grep 可审计）。
    """
    if not webhook_url:
        LOGGER.warning("告警[log兜底] alert_type=%s dedup=%s payload=%s",
                       row.get("alert_type"), row.get("dedup_key"),
                       json.dumps(_webhook_body(row).get("payload"), ensure_ascii=False, default=str))
        return True, "log", None
    post = http_post or _http_post
    try:
        status_code = post(webhook_url, _webhook_body(row))
    except Exception as exc:  # noqa: BLE001 —— 网络/编码异常都按分发失败记账，交退避重试
        return False, None, f"{type(exc).__name__}: {exc}"
    if 200 <= status_code < 300:
        return True, "webhook", None
    return False, None, f"webhook HTTP {status_code}"


def dispatch_round(store: AlertOutboxStore, *, webhook_url: str | None,
                   limit: int = DEFAULT_BATCH_LIMIT,
                   http_post: Callable[[str, Mapping[str, Any]], int] | None = None) -> tuple[int, int, int]:
    """跑一轮：取到期行逐条送达并记账。返回 (sent, failed, dead)——dead 是本轮新入死信的行数。"""
    rows = store.fetch_due(limit=limit)
    sent = failed = dead = 0
    for row in rows:
        ok, channel, error = deliver_row(row, webhook_url=webhook_url, http_post=http_post)
        if ok:
            store.mark_sent(int(row["id"]), channel=channel)
            sent += 1
        else:
            status = store.mark_failed(int(row["id"]), error=error or "unknown")
            if status == "DEAD":
                dead += 1
                LOGGER.error("告警入死信：id=%s dedup=%s error=%s（人工兜底）",
                             row["id"], row["dedup_key"], error)
            else:
                failed += 1
                LOGGER.warning("告警分发失败（退避重试）：id=%s dedup=%s error=%s",
                               row["id"], row["dedup_key"], error)
    return sent, failed, dead


def _on_signal(stop: threading.Event):
    def _handler(signum, _frame):
        LOGGER.info("收到信号 %s，本轮结束后退出", signum)
        stop.set()
    return _handler


def _health_call(health, method: str, *args, **kwargs) -> None:
    """心跳写失败不阻塞分发（心跳是独立观测数据；detect 守护同款 fail-open）。"""
    if health is None:
        return
    try:
        getattr(health, method)(*args, **kwargs)
    except Exception as exc:  # noqa: BLE001
        LOGGER.warning("心跳写失败（不影响分发）：%s %s: %s", method, type(exc).__name__, exc)


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(levelname)s %(name)s %(message)s")
    ap = argparse.ArgumentParser(description="MallOps 告警分发器（P3-2）")
    ap.add_argument("--once", action="store_true", help="只跑一轮后退出（默认）")
    ap.add_argument("--loop", action="store_true", help="常驻分发")
    ap.add_argument("--interval", type=float, default=DEFAULT_INTERVAL_SECONDS,
                    help="轮询间隔秒（下限 5）")
    ap.add_argument("--limit", type=int, default=DEFAULT_BATCH_LIMIT, help="单轮最多分发行数")
    args = ap.parse_args(argv)

    stop = threading.Event()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            signal.signal(sig, _on_signal(stop))
        except (AttributeError, ValueError):
            pass
    if hasattr(signal, "SIGBREAK"):  # Windows：监督者用 CTRL_BREAK 优雅停子进程
        signal.signal(signal.SIGBREAK, _on_signal(stop))

    from app.config import load_settings
    settings = load_settings()
    cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                   database=settings.ops_db_name)
    conn = db_ops.open_writer(cfg)
    store = AlertOutboxStore(conn)
    health = db_ops.JobHealthStore(conn)
    webhook_url = (os.environ.get(WEBHOOK_URL_ENV) or "").strip() or None
    if webhook_url is None:
        LOGGER.info("未配置 %s ⇒ log 兜底（告警进运行日志，仍置 SENT）", WEBHOOK_URL_ENV)

    instance = f"ops-alert-dispatcher-{args.interval:g}s"
    if args.once or not args.loop:
        _health_call(health, "mark_started", JOB_ID, instance)
        if not try_acquire_dispatch_lock(conn):
            LOGGER.info("另一实例正在分发，本轮跳过（不排队，下轮再来）")
            conn.close()
            return 0
        try:
            sent, failed, dead = dispatch_round(store, webhook_url=webhook_url, limit=args.limit)
        except Exception as exc:  # noqa: BLE001 —— 单轮异常隔离：记日志非零退出，不静默
            LOGGER.error("分发一轮失败：%s: %s", type(exc).__name__, exc)
            _health_call(health, "mark_failure", JOB_ID, instance, type(exc).__name__)
            return 1
        finally:
            release_dispatch_lock(conn)
            conn.close()
        _health_call(health, "mark_success", JOB_ID, instance, backlog=failed + dead)
        LOGGER.info("分发一轮：sent=%s failed=%s dead=%s", sent, failed, dead)
        return 1 if (failed or dead) else 0

    LOGGER.info("分发器常驻起：interval=%ss webhook=%s", effective_interval(args.interval),
                "已配置" if webhook_url else "log兜底")
    _health_call(health, "mark_started", JOB_ID, instance)
    while not stop.is_set():
        if not try_acquire_dispatch_lock(conn):
            LOGGER.debug("另一实例正在分发，本轮跳过")
            stop.wait(effective_interval(args.interval))
            continue
        try:
            sent, failed, dead = dispatch_round(store, webhook_url=webhook_url, limit=args.limit)
            _health_call(health, "mark_success", JOB_ID, instance, backlog=failed + dead)
            if sent or failed or dead:
                LOGGER.info("分发一轮：sent=%s failed=%s dead=%s", sent, failed, dead)
        except Exception as exc:  # noqa: BLE001 —— 单轮异常隔离，一轮失败不打死循环
            LOGGER.error("分发一轮失败（继续）：%s: %s", type(exc).__name__, exc)
        finally:
            release_dispatch_lock(conn)
        stop.wait(effective_interval(args.interval))
    conn.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
