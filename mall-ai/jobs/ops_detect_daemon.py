# -*- coding: utf-8 -*-
"""MallOps 检测器常驻调度（L1a）：按固定间隔跑一轮 `ops_detect.sweep`。

- 单轮异常隔离：一轮失败只记日志，不打死循环；
- 间隔下限 5 秒（防止 0 间隔自伤）；默认 60 秒，A-3 目标 300 秒内发现异常；
- SIGTERM/SIGINT 受控停止：当前轮跑完再退；
- `--once` 供维护/外部排程单跑，退出码沿用 `failed_exit_code`（部分失败非零）。

用法：
  python -m jobs.ops_detect_daemon                 # 常驻
  python -m jobs.ops_detect_daemon --once          # 单轮
  python -m jobs.ops_detect_daemon --interval 60
"""

from __future__ import annotations

import argparse
import logging
import signal
import threading

from app import ops_health
from jobs import ops_detect

LOGGER = logging.getLogger("mall-ai.ops_detect_daemon")
DEFAULT_INTERVAL_SECONDS = 60
MIN_INTERVAL_SECONDS = 5


def _log_report(report) -> None:
    failed_rules = [rr.rule_id for rr in report.rules if rr.status == "failed"]
    unsupported_rules = [rr.rule_id for rr in report.rules if rr.status == "unsupported"]
    LOGGER.info("检测一轮：created=%s merged=%s evidence=%s unknown=%s failed=%s "
                "rules_failed=%s rules_unsupported=%s",
                report.total("created"), report.total("merged"), report.total("evidence"),
                report.total("unknown"), report.total("failed"), failed_rules,
                unsupported_rules)
    # L1a 证据补偿队列：pending/failed 存量进常驻日志（可查询读数见 db_ops.evidence_backlog_status）；
    # failed 存量 > 0 或队列自身故障 = 告警读数（LOGGER.warning，⛔ 静默积压）
    if report.backlog is not None:
        br = report.backlog
        log = LOGGER.warning if (br.status == "failed" or br.failed) else LOGGER.info
        log("证据补偿队列：%s%s", br.as_summary(), f" | {br.note}" if br.note else "")


def record_round_health(health, instance: str, report) -> str:
    """把一轮报告写进任务账；返回失败原因（空 = 成功）。

    单轮有失败/未实现规则时都记失败，⛔ 不刷新成功时间；`health=None` 时只返回原因。
    """
    reason = ops_detect.failure_reason(report)
    if health is not None:
        if reason:
            health.mark_failure("ops_detect", instance, reason)
        else:
            health.mark_success("ops_detect", instance)
    return reason


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(name)s %(levelname)s %(message)s")
    ap = argparse.ArgumentParser(prog="jobs.ops_detect_daemon",
                                 description="MallOps 检测器常驻调度（L1a）")
    ap.add_argument("--once", action="store_true", help="只跑一轮后退出")
    ap.add_argument("--interval", type=int, default=DEFAULT_INTERVAL_SECONDS,
                    help=f"扫描间隔秒（下限 {MIN_INTERVAL_SECONDS}）")
    ap.add_argument("--rule", action="append", default=None, help="只跑指定规则（可重复）")
    ap.add_argument("--dry-run", action="store_true", help="只扫只判，不落库、不推进游标")
    ap.add_argument("--limit", type=int, default=None, help="覆盖单规则批次上限")
    args = ap.parse_args(argv)

    from app.config import load_settings
    settings = load_settings()
    health = ops_health.open_health_store(settings)
    instance = getattr(settings, "ops_worker_id", "") or "ops-detect-daemon"
    LOGGER.info("任务运行账：%s", "已连接" if health is not None else "未连接（心跳不写）")

    def _round():
        if health is not None:
            health.mark_started("ops_detect", instance)
        try:
            report = ops_detect.sweep(settings, rule_ids=args.rule, dry_run=args.dry_run,
                                      limit=args.limit)
        except Exception as exc:
            if health is not None:
                health.mark_failure("ops_detect", instance, type(exc).__name__)
            raise
        record_round_health(health, instance, report)
        return report

    if args.once:
        try:
            report = _round()
            _log_report(report)
            return ops_detect.failed_exit_code(report)
        finally:
            if health is not None:
                health.close()

    interval = max(MIN_INTERVAL_SECONDS, int(args.interval))
    stop = threading.Event()

    def _on_signal(signum, _frame):
        LOGGER.info("收到信号 %s ⇒ 置停止事件（本轮结束后退）", signum)
        stop.set()

    signal.signal(signal.SIGINT, _on_signal)
    try:
        signal.signal(signal.SIGTERM, _on_signal)
    except (AttributeError, ValueError):
        pass
    if hasattr(signal, "SIGBREAK"):  # Windows：监督者用 CTRL_BREAK 优雅停子进程
        signal.signal(signal.SIGBREAK, _on_signal)

    LOGGER.info("检测 daemon 起：interval=%ss", interval)
    while not stop.is_set():
        try:
            # 🔴 必须走 _round：常驻模式原来直接调 sweep，绕过了 mark_started/mark_success ⇒
            #    运行账里 ops_detect 永远 missing（2026-10-26 主库真跑现证）。
            report = _round()
            _log_report(report)
        except Exception:   # noqa: BLE001 —— 单轮失败只记日志，循环继续
            LOGGER.exception("检测一轮失败（⛔ 循环继续）")
        if stop.wait(interval):
            break
    LOGGER.info("检测 daemon 停（停止事件置位）")
    return 0


if __name__ == "__main__":  # pragma: no cover
    raise SystemExit(main())
