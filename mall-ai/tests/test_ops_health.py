# -*- coding: utf-8 -*-
"""L4c 独立健康判定判据。

覆盖：missing / disabled / deadline / 心跳过旧 / 从未成功 / healthy，lag 与 backlog，
DB 不可读时 unavailable（⛔ 报成健康），系统事件指纹与禁止自动诊断的判定。
"""

from __future__ import annotations

import datetime as dt

from app import ops_health

NOW = dt.datetime(2026, 10, 24, 12, 0, 0)


def _row(job_id="ops_worker", **over):
    row = {
        "job_id": job_id, "instance_id": "inst-1", "enabled": 1,
        "last_started_at": NOW - dt.timedelta(seconds=20),
        "last_heartbeat_at": NOW - dt.timedelta(seconds=5),
        "last_success_at": NOW - dt.timedelta(seconds=15),
        "deadline_at": NOW + dt.timedelta(seconds=60),
        "consecutive_failures": 0, "backlog": 0, "last_error_code": None,
    }
    row.update(over)
    return row


def _evaluate(rows):
    out = ops_health.evaluate(rows, now=NOW)
    return {job.job_id: job for job in out}


def test_healthy_job_has_lag_and_backlog():
    jobs = _evaluate([_row(), _row("ops_detect"), _row("ops_observe")])
    assert jobs["ops_worker"].status == ops_health.HEALTHY
    assert jobs["ops_worker"].lag_seconds == 15
    assert jobs["ops_worker"].backlog == 0


def test_missing_required_job_is_visible():
    jobs = _evaluate([_row()])
    assert jobs["ops_detect"].status == ops_health.MISSING
    assert jobs["ops_detect"].needs_alert is True
    # ops_health 自己是可选登记项：未被巡检进程写入时不算 missing
    assert "ops_health" not in jobs


def test_explicit_disable_is_not_alerted():
    jobs = _evaluate([_row(enabled=0), _row("ops_detect"), _row("ops_observe")])
    assert jobs["ops_worker"].status == ops_health.DISABLED
    assert jobs["ops_worker"].needs_alert is False


def test_expired_deadline_is_stale():
    jobs = _evaluate([_row(deadline_at=NOW - dt.timedelta(seconds=1)),
                      _row("ops_detect"), _row("ops_observe")])
    assert jobs["ops_worker"].status == ops_health.STALE
    assert jobs["ops_worker"].reason == "deadline_exceeded"


def test_old_heartbeat_is_stale():
    jobs = _evaluate([_row(last_heartbeat_at=NOW - dt.timedelta(seconds=181)),
                      _row("ops_detect"), _row("ops_observe")])
    assert jobs["ops_worker"].status == ops_health.STALE
    assert "heartbeat_older_than_180s" in jobs["ops_worker"].reason


def test_heartbeat_but_no_success_is_stale():
    """有心跳但从未完成过预定工作：可见的"空转"，⛔ 当健康。"""
    jobs = _evaluate([_row(last_success_at=None), _row("ops_detect"), _row("ops_observe")])
    assert jobs["ops_worker"].status == ops_health.STALE
    assert jobs["ops_worker"].reason == "no_successful_round"
    assert jobs["ops_worker"].lag_seconds is None


def test_overall_and_alerts():
    snapshot = ops_health.HealthSnapshot(
        available=True, generated_at=NOW,
        jobs=tuple(_evaluate([_row()]).values()))
    assert snapshot.overall == ops_health.STALE       # 缺 ops_detect/ops_observe
    assert {job.job_id for job in snapshot.alerts()} == {"ops_detect", "ops_observe"}


def test_db_unavailable_is_not_reported_healthy():
    def boom(sql, params):
        raise RuntimeError("(1142, 'SELECT command denied')")

    snapshot = ops_health.observe_health(boom, now=NOW)
    assert snapshot.available is False
    assert snapshot.overall == ops_health.UNAVAILABLE
    assert snapshot.error_code == "FORBIDDEN"


def test_system_incident_prefix_is_recognised():
    assert ops_health.is_system_incident("system:health:ops_worker")
    assert not ops_health.is_system_incident("A1:oms_order:42:PAY_ORDER_MISMATCH")
    assert not ops_health.is_system_incident(None)


def test_raise_incidents_only_for_alerts_and_uses_stable_fingerprint():
    calls = []

    class FakeDbOps:
        @staticmethod
        def upsert_incident_with_evidence(conn, **kwargs):
            calls.append(kwargs)
            return 100 + len(calls), True, 1

    snapshot = ops_health.HealthSnapshot(
        available=True, generated_at=NOW,
        jobs=tuple(_evaluate([_row(), _row("ops_detect", last_heartbeat_at=NOW - dt.timedelta(seconds=999))]).values()))
    out = ops_health.raise_incidents(object(), snapshot, db_ops_module=FakeDbOps)
    jobs = sorted(item[0] for item in out)
    assert jobs == ["ops_detect", "ops_observe"]       # worker healthy ⇒ 不建事件
    for call in calls:
        assert call["fingerprint"].startswith(ops_health.SYSTEM_INCIDENT_PREFIX)
        assert call["incident_type"] == ops_health.SYSTEM_INCIDENT_TYPE


# ── L4c：补偿队列告警接线（failed>0 / 队列读不到）与恢复证据 ──────────────────

def _query_factory(heartbeats, backlog_rows=None, backlog_boom=False):
    """同一个 db_query 按 SQL 分流：运行账 vs 补偿队列。"""
    def query(sql: str, params):
        if "ops_evidence_backlog" in sql:
            if backlog_boom:
                raise RuntimeError("(1142, 'SELECT command denied')")
            return list(backlog_rows or [])
        return list(heartbeats)
    return query


def _healthy_rows():
    return [_row(), _row("ops_detect"), _row("ops_observe")]


def test_backlog_failed_is_alerted_with_stable_fingerprint():
    backlog = [{"status": "FAILED", "n": 2, "oldest": NOW - dt.timedelta(minutes=5)},
               {"status": "PENDING", "n": 3, "oldest": NOW - dt.timedelta(minutes=1)}]
    snapshot = ops_health.observe_health(_query_factory(_healthy_rows(), backlog), now=NOW)
    assert snapshot.backlog is not None
    assert snapshot.backlog.available is True
    assert snapshot.backlog.failed == 2
    assert snapshot.backlog.pending == 3
    assert snapshot.backlog.needs_alert is True
    assert snapshot.overall == ops_health.STALE

    calls = []

    class FakeDbOps:
        @staticmethod
        def upsert_incident_with_evidence(conn, **kwargs):
            calls.append(kwargs)
            return 201, True, 1

    out = ops_health.raise_incidents(object(), snapshot, db_ops_module=FakeDbOps)
    assert ("ops_evidence_backlog", 201, True) in out
    assert calls[0]["fingerprint"] == f"{ops_health.SYSTEM_INCIDENT_PREFIX}ops_evidence_backlog"
    assert calls[0]["evidences"][0][1].endswith(":failed")
    assert calls[0]["evidences"][0][2]["failed"] == 2


def test_backlog_pending_only_is_not_an_alert():
    """正常积压不是故障：pending>0 只作读数，⛔ 建系统事件。"""
    backlog = [{"status": "PENDING", "n": 7, "oldest": NOW - dt.timedelta(minutes=2)}]
    snapshot = ops_health.observe_health(_query_factory(_healthy_rows(), backlog), now=NOW)
    assert snapshot.backlog is not None
    assert snapshot.backlog.pending == 7
    assert snapshot.backlog.failed == 0
    assert snapshot.backlog.needs_alert is False
    assert snapshot.overall == ops_health.HEALTHY

    calls = []

    class FakeDbOps:
        @staticmethod
        def upsert_incident_with_evidence(conn, **kwargs):
            calls.append(kwargs)
            return 201, True, 1

    assert ops_health.raise_incidents(object(), snapshot, db_ops_module=FakeDbOps) == []
    assert calls == []


def test_backlog_unreadable_is_not_reported_healthy():
    snapshot = ops_health.observe_health(
        _query_factory(_healthy_rows(), backlog_boom=True), now=NOW)
    assert snapshot.backlog is not None
    assert snapshot.backlog.available is False
    assert snapshot.backlog.error_code == "FORBIDDEN"
    assert snapshot.backlog.needs_alert is True
    assert snapshot.overall == ops_health.STALE


def test_recovery_evidence_only_for_healthy_job_with_active_incident():
    snapshot = ops_health.HealthSnapshot(
        available=True, generated_at=NOW,
        jobs=tuple(_evaluate(_healthy_rows()).values()),
        backlog=ops_health.BacklogHealth(available=True, pending=1, failed=0))
    appended = []

    class FakeDbOps:
        @staticmethod
        def append_evidence(conn, **kwargs):
            appended.append(kwargs)
            return len(appended)

    def reader_query(sql, params):
        # 只有 ops_worker 还有活动事件；其余（含补偿队列）没有
        return [{"id": 77}] if params and params[0].endswith("ops_worker") else []

    out = ops_health.append_recovery_evidence(
        reader_query, object(), snapshot, db_ops_module=FakeDbOps, now=NOW)
    assert ("ops_worker", 77) in out
    assert len(appended) == 1
    assert appended[0]["incident_id"] == 77
    assert appended[0]["source_type"] == 4
    assert appended[0]["reference_id"] == "system-health:ops_worker:recovered"
    assert appended[0]["payload"]["recovered_at"] == NOW.isoformat()


def test_recovery_not_appended_for_alerting_job():
    snapshot = ops_health.HealthSnapshot(
        available=True, generated_at=NOW,
        jobs=tuple(_evaluate([_row(last_heartbeat_at=NOW - dt.timedelta(seconds=999)),
                              _row("ops_detect"), _row("ops_observe")]).values()),
        backlog=ops_health.BacklogHealth(available=True))
    appended = []

    class FakeDbOps:
        @staticmethod
        def append_evidence(conn, **kwargs):
            appended.append(kwargs)

    calls = []

    def reader_query(sql, params):
        calls.append(params)
        return [{"id": 88}] if params and params[0].endswith("ops_detect") else []

    out = ops_health.append_recovery_evidence(
        reader_query, object(), snapshot, db_ops_module=FakeDbOps, now=NOW)
    # worker 是 stale → 不在恢复集合；只有 ops_detect 有活动事件 ⇒ 只补这一条
    assert ("ops_worker", 88) not in out
    assert out == [("ops_detect", 88)]
    assert len(appended) == 1
