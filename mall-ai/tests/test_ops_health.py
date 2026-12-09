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
    rows = list(rows)
    if not any(row.get("job_id") == "ops_metrics_snapshot" for row in rows):
        rows.append(_row("ops_metrics_snapshot"))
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
    return [_row(), _row("ops_detect"), _row("ops_observe"), _row("ops_metrics_snapshot")]


def test_metrics_snapshot_job_is_required_and_stale_heartbeat_alerts():
    policy = ops_health.JOB_POLICIES["ops_metrics_snapshot"]
    assert policy.required is True
    assert policy.stale_after_seconds == 120
    healthy_jobs = _evaluate([
        _row(), _row("ops_detect"), _row("ops_observe"),
        _row("ops_metrics_snapshot", last_heartbeat_at=NOW - dt.timedelta(seconds=120)),
    ])
    assert healthy_jobs["ops_metrics_snapshot"].status == ops_health.HEALTHY

    stale_jobs = _evaluate([
        _row(), _row("ops_detect"), _row("ops_observe"),
        _row("ops_metrics_snapshot", last_heartbeat_at=NOW - dt.timedelta(seconds=121)),
    ])
    assert stale_jobs["ops_metrics_snapshot"].status == ops_health.STALE
    assert stale_jobs["ops_metrics_snapshot"].reason == "heartbeat_older_than_120s"
    assert stale_jobs["ops_metrics_snapshot"].needs_alert is True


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


# ---------------- L1e 集中日志断流检查（2026-10-26 Vector 停摆现证催生） ----------------

def _es_body(newest_iso, total=100):
    hits = {"total": {"value": total}, "hits": []}
    if newest_iso is not None:
        hits["hits"] = [{"_source": {"@timestamp": newest_iso}}]
    return {"hits": hits}


def test_log_ingest_not_configured_is_skipped_not_alerted():
    now = dt.datetime.now(dt.timezone.utc)
    h = ops_health._observe_log_ingest(now=now, es_url=None)
    assert h.configured is False and h.needs_alert is False


def test_log_ingest_fresh_index_is_not_stale():
    now = dt.datetime.now(dt.timezone.utc)
    h = ops_health._observe_log_ingest(
        now=now, es_url="http://es:9200",
        fetch=lambda url, t: _es_body((now - dt.timedelta(seconds=30)).isoformat()))
    assert h.configured and h.available and h.stale is False and h.docs == 100
    assert h.stale_seconds == 30 and h.needs_alert is False


def test_log_ingest_stale_over_threshold_alerts():
    now = dt.datetime.now(dt.timezone.utc)
    h = ops_health._observe_log_ingest(
        now=now, es_url="http://es:9200", stale_after_seconds=900,
        fetch=lambda url, t: _es_body((now - dt.timedelta(seconds=4000)).isoformat()))
    assert h.stale is True and h.needs_alert is True


def test_log_ingest_empty_index_is_not_stale_but_visible():
    # 从未写过（docs=0）是诚实空态，不判断流
    now = dt.datetime.now(dt.timezone.utc)
    h = ops_health._observe_log_ingest(
        now=now, es_url="http://es:9200", fetch=lambda url, t: _es_body(None, total=0))
    assert h.stale is False and h.docs == 0 and h.newest_at is None


def test_log_ingest_mixes_naive_now_with_aware_timestamp():
    # 真机形态：now=naive（datetime.now），ES @timestamp 带 +08:00 ⇒ 不能直接相减
    now = dt.datetime.now()
    newest = (dt.datetime.now(dt.timezone.utc) - dt.timedelta(seconds=45))
    h = ops_health._observe_log_ingest(
        now=now, es_url="http://es:9200", fetch=lambda url, t: _es_body(newest.isoformat()))
    assert h.available and h.stale is False
    assert h.stale_seconds is not None and h.stale_seconds >= 40


def test_seconds_between_tolerates_aware_earlier_with_naive_later():
    later = dt.datetime.now()
    earlier = dt.datetime.now(dt.timezone.utc) - dt.timedelta(seconds=10)
    assert ops_health._seconds_between(later, earlier) >= 9


def test_log_ingest_es_unreachable_is_alerted_not_swallowed():
    def boom(url, t):
        raise ConnectionError("es down")
    h = ops_health._observe_log_ingest(now=dt.datetime.now(dt.timezone.utc),
                                       es_url="http://es:9200", fetch=boom)
    assert h.configured and h.available is False and h.error_code == "ConnectionError"
    assert h.needs_alert is True      # ⛔ 把"读不到"当"没有日志"（Vector 停摆那次就是这么漏的）


def test_snapshot_overall_counts_log_ingest_and_raise_uses_stable_fingerprint():
    now = dt.datetime.now(dt.timezone.utc)
    stale = ops_health.LogIngestHealth(configured=True, available=True, docs=50,
                                       newest_at=now - dt.timedelta(hours=2),
                                       stale_seconds=7200, stale=True)
    snap = ops_health.HealthSnapshot(available=True, generated_at=now, jobs=(), log_ingest=stale)
    assert snap.overall == ops_health.STALE
    calls = []

    class FakeDbOps:
        @staticmethod
        def upsert_incident_with_evidence(conn, **kwargs):
            calls.append(kwargs)
            return 500, True, 1

    out = ops_health.raise_incidents(object(), snap, db_ops_module=FakeDbOps)
    assert [k for k, _, _ in out] == ["log_ingest"]
    assert calls[0]["fingerprint"] == ops_health.SYSTEM_INCIDENT_PREFIX + "log_ingest"
    # 恢复：fresh 后 recovery_keys 给出 log_ingest 键
    fresh = ops_health.LogIngestHealth(configured=True, available=True, docs=60,
                                       newest_at=now, stale_seconds=0, stale=False)
    keys = ops_health.recovery_keys(ops_health.HealthSnapshot(
        available=True, generated_at=now, jobs=(), log_ingest=fresh))
    assert ("log_ingest", "stale=0;docs=60") in keys


# ---------------- L1e 采集缓冲水位（Vector Prometheus exporter） ----------------

def _metrics(text):
    return lambda url, timeout: text


def test_log_buffer_not_configured_is_skipped():
    h = ops_health._observe_log_buffer(metrics_url=None, limit_mb=500)
    assert h.configured is False and h.needs_alert is False


def test_log_buffer_over_limit_alerts_and_under_does_not():
    under = "vector_buffer_byte_size{component_id=\"es_ops_logs\"} 1048576\n"
    h = ops_health._observe_log_buffer(metrics_url="http://v:9598/metrics", limit_mb=500,
                                       fetch=_metrics(under))
    assert h.available and h.over_limit is False and h.max_buffer_bytes == 1048576

    over = "vector_buffer_byte_size{component_id=\"es_ops_logs\"} 600000000\n"
    h2 = ops_health._observe_log_buffer(metrics_url="http://v:9598/metrics", limit_mb=500,
                                        fetch=_metrics(over))
    assert h2.over_limit is True and h2.needs_alert is True


def test_log_buffer_metric_missing_is_not_fake_zero():
    h = ops_health._observe_log_buffer(metrics_url="http://v:9598/metrics", limit_mb=500,
                                       fetch=_metrics("other_metric 1\n"))
    assert h.available and h.max_buffer_bytes is None and h.over_limit is False


def test_log_buffer_unreachable_alerts_not_swallowed():
    def boom(url, timeout):
        raise ConnectionError("vector api down")
    h = ops_health._observe_log_buffer(metrics_url="http://v:9598/metrics", limit_mb=500, fetch=boom)
    assert h.available is False and h.error_code == "ConnectionError" and h.needs_alert is True


def test_max_buffer_bytes_takes_max_across_components():
    text = ("vector_buffer_byte_size{component_id=\"a\"} 10\n"
            "vector_buffer_byte_size{component_id=\"b\"} 900\n")
    assert ops_health._max_buffer_bytes(text) == 900
