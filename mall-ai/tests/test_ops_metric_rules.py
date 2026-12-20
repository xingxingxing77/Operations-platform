# -*- coding: utf-8 -*-
"""C-P3 指标规则与 metric 执行器判据。"""

from __future__ import annotations

import datetime as dt
import json
import pytest

from app import db_ops, ops_metric_rules, ops_rules
from jobs import ops_detect


NOW = dt.datetime(2026, 12, 9, 12, 0, 0)


def _bucket(le_ms, count):
    return {"le_ms": le_ms, "cumulative_count": count}


def _snapshot(*, observed_at="2026-12-09 11:59:30", started="2026-12-09T10:00:00Z",
              total=100, errors=0, samples=100, buckets=None, missing=None,
              data_source=None, snapshot_id=1, object_id="mall-admin", redis=None):
    if buckets is None:
        buckets = [_bucket(25.0, samples), _bucket(50.0, samples)]
    metrics = {
        "process_started_at": started,
        "missing": list(missing or []),
        "http": {
            "total": total,
            "histogram_window_total": total,
            "histogram_samples": samples,
            "server_errors": errors,
            "histogram_buckets": [*buckets, {"le_ms": None, "le": "+Inf",
                                              "cumulative_count": total}],
        },
        "datasource": data_source or {
            "kind": "druid", "completeness": "complete",
            "active": 1, "max": 20, "waiting": 0,
        },
    }
    if redis is not None:
        metrics["redis"] = redis
    return {"id": snapshot_id, "observed_at": observed_at, "object_id": object_id,
            "completeness": "complete", "error_code": None,
            "metrics": json.dumps(metrics)}


def test_5xx_rate_uses_window_deltas():
    older = _snapshot(total=100, errors=0, samples=100, snapshot_id=1)
    latest = _snapshot(observed_at="2026-12-09 12:00:00", total=120, errors=4,
                       samples=120, snapshot_id=2)

    decision = ops_metric_rules.evaluate(ops_rules.RULES_BY_ID["M1"], [latest, older], now=NOW)

    assert decision.state == ops_metric_rules.FIRING
    assert decision.row["total_delta"] == 20
    assert decision.row["server_errors_delta"] == 4
    assert decision.row["server_error_rate"] == 0.2


def test_p99_uses_only_finite_sample_delta_and_ceil_rank():
    older = _snapshot(total=100, samples=100, snapshot_id=1,
                      buckets=[_bucket(25.0, 100), _bucket(50.0, 100),
                               _bucket(100.0, 100)])
    latest = _snapshot(observed_at="2026-12-09 12:00:00", total=200, samples=200,
                       snapshot_id=2,
                       buckets=[_bucket(25.0, 197), _bucket(50.0, 199),
                                _bucket(100.0, 200)])

    decision = ops_metric_rules.evaluate(ops_rules.RULES_BY_ID["M2"], [latest, older], now=NOW)

    assert decision.state == ops_metric_rules.CLEAR
    assert decision.row["histogram_samples_delta"] == 100
    assert decision.row["target_rank"] == 99
    assert decision.row["window_p99_ms"] == 50.0


def test_p99_ignores_snapshot_percentiles_and_inf_denominator():
    older = _snapshot(total=100, samples=100, snapshot_id=1,
                      buckets=[_bucket(25.0, 100)])
    latest = _snapshot(observed_at="2026-12-09 12:00:00", total=120, samples=120,
                       snapshot_id=2, buckets=[_bucket(25.0, 120)])
    metrics = json.loads(latest["metrics"])
    metrics["http"]["p95_ms"] = 1.0
    metrics["http"]["p99_ms"] = 1.0
    latest["metrics"] = json.dumps(metrics)

    decision = ops_metric_rules.evaluate(ops_rules.RULES_BY_ID["M2"], [latest, older], now=NOW)

    assert decision.row["histogram_samples_delta"] == 20
    assert decision.row["window_p99_ms"] == 25.0


def test_process_restart_partial_negative_and_stale_fail_closed():
    m2 = ops_rules.RULES_BY_ID["M2"]
    older = _snapshot(snapshot_id=1)
    restarted = _snapshot(observed_at="2026-12-09 12:00:00", snapshot_id=2,
                          started="2026-12-09T11:00:00Z")
    assert ops_metric_rules.evaluate(m2, [restarted, older], now=NOW).reason == "process_restarted"

    partial = _snapshot(observed_at="2026-12-09 12:00:00", snapshot_id=2,
                        missing=["http.percentile_partial"])
    assert ops_metric_rules.evaluate(m2, [partial, older], now=NOW).reason == "histogram_partial"

    negative = _snapshot(observed_at="2026-12-09 12:00:00", total=99, samples=99,
                         snapshot_id=2)
    assert ops_metric_rules.evaluate(m2, [negative, older], now=NOW).reason == \
        "counter_delta_negative"

    stale = _snapshot(observed_at="2026-12-09 11:57:00", snapshot_id=2)
    assert ops_metric_rules.evaluate(m2, [stale, older], now=NOW).reason == "snapshot_stale"

    other_object = _snapshot(observed_at="2026-12-09 12:00:00", snapshot_id=3,
                             object_id="service-b")
    assert ops_metric_rules.evaluate(m2, [other_object, older], now=NOW).reason == \
        "object_identity_mismatch"


def test_unavailable_and_missing_sections_fail_closed():
    older = _snapshot(snapshot_id=1)
    latest = _snapshot(observed_at="2026-12-09 12:00:00", snapshot_id=2)
    latest["completeness"] = "unavailable"
    latest["error_code"] = "TIMEOUT"
    assert ops_metric_rules.evaluate(
        ops_rules.RULES_BY_ID["M1"], [latest, older], now=NOW).reason == "snapshot_unavailable"

    missing_http = _snapshot(observed_at="2026-12-09 12:00:00", snapshot_id=3)
    metrics = json.loads(missing_http["metrics"])
    del metrics["http"]
    missing_http["metrics"] = json.dumps(metrics)
    assert ops_metric_rules.evaluate(
        ops_rules.RULES_BY_ID["M2"], [missing_http, older], now=NOW).reason == "snapshot_shape_invalid"

    missing_pool = _snapshot(observed_at="2026-12-09 12:00:00",
                             data_source={"kind": "unknown", "completeness": "missing"})
    assert ops_metric_rules.evaluate(
        ops_rules.RULES_BY_ID["M3"], [missing_pool], now=NOW).reason == "datasource_unavailable"


@pytest.mark.parametrize("mutation", [
    lambda m: m["http"].__setitem__("total", 99),
    lambda m: m["http"].__setitem__("histogram_window_total", 99),
    lambda m: m["http"].__setitem__("histogram_samples", 99),
    lambda m: m["http"]["histogram_buckets"][0].__setitem__("cumulative_count", 99),
])
def test_any_counter_regression_fails_closed(mutation):
    older = _snapshot(snapshot_id=1)
    latest = _snapshot(observed_at="2026-12-09 12:00:00", snapshot_id=2)
    metrics = json.loads(latest["metrics"])
    mutation(metrics)
    latest["metrics"] = json.dumps(metrics)

    decision = ops_metric_rules.evaluate(ops_rules.RULES_BY_ID["M2"], [latest, older], now=NOW)

    assert decision.state == ops_metric_rules.UNAVAILABLE


def test_zero_requests_are_explicit_not_alerts():
    older = _snapshot(total=10, errors=1, samples=10, snapshot_id=1)
    latest = _snapshot(observed_at="2026-12-09 12:00:00", total=10, errors=1,
                       samples=10, snapshot_id=2)

    m1 = ops_metric_rules.evaluate(ops_rules.RULES_BY_ID["M1"], [latest, older], now=NOW)
    m2 = ops_metric_rules.evaluate(ops_rules.RULES_BY_ID["M2"], [latest, older], now=NOW)

    assert m1.state == ops_metric_rules.ZERO_REQUESTS
    assert m2.state == ops_metric_rules.ZERO_REQUESTS


def test_zero_requests_accepts_inf_only_bucket_list():
    older = _snapshot(total=10, errors=1, samples=10, buckets=[], snapshot_id=1)
    latest = _snapshot(observed_at="2026-12-09 12:00:00", total=10, errors=1,
                       samples=10, buckets=[], snapshot_id=2)

    decision = ops_metric_rules.evaluate(ops_rules.RULES_BY_ID["M2"], [latest, older], now=NOW)

    assert decision.state == ops_metric_rules.ZERO_REQUESTS


def test_low_traffic_boundary_is_nineteen_but_not_twenty():
    older = _snapshot(total=100, samples=100, snapshot_id=1,
                      buckets=[_bucket(25.0, 100)])
    nineteen = _snapshot(observed_at="2026-12-09 12:00:00", total=119, errors=1,
                         samples=119, snapshot_id=2,
                         buckets=[_bucket(25.0, 118), _bucket(5000.0, 119)])
    twenty = _snapshot(observed_at="2026-12-09 12:00:00", total=120, errors=2,
                       samples=120, snapshot_id=3,
                       buckets=[_bucket(25.0, 119), _bucket(5000.0, 120)])

    assert ops_metric_rules.evaluate(
        ops_rules.RULES_BY_ID["M1"], [nineteen, older], now=NOW).state == \
        ops_metric_rules.LOW_TRAFFIC
    assert ops_metric_rules.evaluate(
        ops_rules.RULES_BY_ID["M2"], [nineteen, older], now=NOW).state == \
        ops_metric_rules.LOW_TRAFFIC
    assert ops_metric_rules.evaluate(
        ops_rules.RULES_BY_ID["M1"], [twenty, older], now=NOW).state == ops_metric_rules.FIRING
    assert ops_metric_rules.evaluate(
        ops_rules.RULES_BY_ID["M2"], [twenty, older], now=NOW).state == ops_metric_rules.FIRING


def test_low_traffic_is_visible_and_does_not_write_events(monkeypatch):
    now = dt.datetime.now()
    older = _snapshot(observed_at=(now - dt.timedelta(seconds=30)).strftime("%Y-%m-%d %H:%M:%S"),
                      total=100, samples=100, snapshot_id=1)
    latest = _snapshot(observed_at=now.strftime("%Y-%m-%d %H:%M:%S"), total=119, errors=1,
                       samples=119, snapshot_id=2)
    writes = []

    monkeypatch.setattr(db_ops, "scan", lambda reader, sql, params: [latest, older])
    monkeypatch.setattr(db_ops, "upsert_incident_with_evidence",
                        lambda *args, **kwargs: writes.append((args, kwargs)))

    report = ops_detect.run_detection(
        object(), object(), None,
        rules=(ops_rules.RULES_BY_ID["M1"], ops_rules.RULES_BY_ID["M2"]))

    assert [rr.status for rr in report.rules] == ["low_traffic", "low_traffic"]
    assert report.total("hits") == 0
    assert report.total("failed") == 0
    assert ops_detect.failed_exit_code(report) == 0
    assert writes == []


def test_zero_requests_is_visible_in_report_and_does_not_fail(monkeypatch):
    now = dt.datetime.now()
    older = _snapshot(observed_at=(now - dt.timedelta(seconds=30)).strftime("%Y-%m-%d %H:%M:%S"),
                      total=10, errors=1, samples=10, snapshot_id=1)
    latest = _snapshot(observed_at=now.strftime("%Y-%m-%d %H:%M:%S"), total=10, errors=1,
                       samples=10, snapshot_id=2)
    writes = []

    monkeypatch.setattr(db_ops, "scan", lambda reader, sql, params: [latest, older])
    monkeypatch.setattr(db_ops, "upsert_incident_with_evidence",
                        lambda *args, **kwargs: writes.append((args, kwargs)))

    report = ops_detect.run_detection(
        object(), object(), None, rules=(ops_rules.RULES_BY_ID["M1"],))
    rr = report.by_rule("M1")

    assert (rr.status, rr.hits, rr.failed) == ("zero_requests", 0, 0)
    assert ops_detect.failed_exit_code(report) == 0
    assert writes == []


def test_pool_uses_latest_instantaneous_value_and_stale_rejects():
    latest = _snapshot(data_source={"kind": "druid", "completeness": "complete",
                                    "active": 20, "max": 20, "waiting": 2},
                       object_id="service-pool-b")
    decision = ops_metric_rules.evaluate(ops_rules.RULES_BY_ID["M3"], [latest], now=NOW)
    assert decision.state == ops_metric_rules.FIRING
    assert decision.row["pool_utilization"] == 1.0
    assert decision.row["waiting"] == 2
    assert decision.row["object_id"] == "service-pool-b"

    stale = _snapshot(observed_at="2026-12-09 11:57:00", data_source={
        "kind": "druid", "completeness": "complete", "active": 20, "max": 20, "waiting": 2})
    assert ops_metric_rules.evaluate(
        ops_rules.RULES_BY_ID["M3"], [stale], now=NOW).reason == "snapshot_stale"


def test_pool_age_boundary_is_120_seconds():
    at_boundary = _snapshot(observed_at="2026-12-09 11:58:00")
    over_boundary = _snapshot(observed_at="2026-12-09 11:57:59")

    assert ops_metric_rules.evaluate(
        ops_rules.RULES_BY_ID["M3"], [at_boundary], now=NOW).state == ops_metric_rules.CLEAR
    assert ops_metric_rules.evaluate(
        ops_rules.RULES_BY_ID["M3"], [over_boundary], now=NOW).reason == "snapshot_stale"


def test_metric_executor_persists_firing_incident_with_metric_evidence(monkeypatch):
    now = dt.datetime.now()
    latest = _snapshot(observed_at=now.strftime("%Y-%m-%d %H:%M:%S"),
                       total=120, errors=4,
                       samples=120, snapshot_id=2)
    older = _snapshot(observed_at=(now - dt.timedelta(seconds=30)).strftime("%Y-%m-%d %H:%M:%S"),
                      total=100, errors=0, samples=100, snapshot_id=1)
    writes = []

    monkeypatch.setattr(db_ops, "scan", lambda reader, sql, params: [latest, older])

    def fake_upsert(conn, **kwargs):
        writes.append(kwargs)
        return 101, True, 1

    monkeypatch.setattr(db_ops, "upsert_incident_with_evidence", fake_upsert)

    report = ops_detect.run_detection(
        object(), object(), None, rules=(ops_rules.RULES_BY_ID["M1"],))
    rr = report.by_rule("M1")

    assert rr.status == "ok" and rr.scanned == 1 and rr.hits == 1, rr.note
    assert writes[0]["incident_type"] == "HTTP_5XX_RATE_HIGH"
    assert writes[0]["fingerprint"] == "M1:mall-admin:service"
    assert writes[0]["evidences"][0][2]["row"]["server_error_rate"] == 0.2


def test_metric_default_path_isolates_objects_and_merges_same_object(monkeypatch):
    now = dt.datetime.now()
    older_a = _snapshot(observed_at=(now - dt.timedelta(seconds=30)).strftime("%Y-%m-%d %H:%M:%S"),
                        total=100, samples=100, snapshot_id=11, object_id="service-a")
    latest_a = _snapshot(observed_at=now.strftime("%Y-%m-%d %H:%M:%S"), total=120, errors=4,
                         samples=120, snapshot_id=12, object_id="service-a")
    older_b = _snapshot(observed_at=(now - dt.timedelta(seconds=30)).strftime("%Y-%m-%d %H:%M:%S"),
                        total=100, samples=100, snapshot_id=21, object_id="service-b")
    latest_b = _snapshot(observed_at=now.strftime("%Y-%m-%d %H:%M:%S"), total=120, errors=4,
                         samples=120, snapshot_id=22, object_id="service-b")
    scans = iter(([latest_b, older_a, latest_a, older_b],
                  [latest_a, older_a]))
    monkeypatch.setattr(db_ops, "scan", lambda reader, sql, params: next(scans))

    events = {}
    calls = []
    old_global_events = {
        8254: {"last_seen_at": "2026-12-10 20:21:42", "evidence_count": 1},
        8255: {"last_seen_at": None, "evidence_count": 1},
        8256: {"last_seen_at": None, "evidence_count": 1},
    }

    def fake_upsert(_conn, *, fingerprint, evidences, **_kwargs):
        calls.append((fingerprint, evidences))
        if fingerprint in events:
            return events[fingerprint], False, 0
        event_id = 9001 + len(events)
        events[fingerprint] = event_id
        return event_id, True, len(evidences)

    monkeypatch.setattr(db_ops, "upsert_incident_with_evidence", fake_upsert)

    first = ops_detect.run_detection(
        object(), object(), None, rules=(ops_rules.RULES_BY_ID["M1"],))
    second = ops_detect.run_detection(
        object(), object(), None, rules=(ops_rules.RULES_BY_ID["M1"],))

    assert first.by_rule("M1").scanned == 2
    assert (first.by_rule("M1").created, first.by_rule("M1").merged,
            first.by_rule("M1").evidence) == (2, 0, 2)
    assert (second.by_rule("M1").created, second.by_rule("M1").merged,
            second.by_rule("M1").evidence) == (0, 1, 0)
    assert [call[0] for call in calls] == [
        "M1:service-a:service", "M1:service-b:service", "M1:service-a:service"]
    assert [call[1][0][1] for call in calls] == [
        "service:service-a", "service:service-b", "service:service-a"]
    assert len(set(events.values())) == 2
    assert old_global_events == {
        8254: {"last_seen_at": "2026-12-10 20:21:42", "evidence_count": 1},
        8255: {"last_seen_at": None, "evidence_count": 1},
        8256: {"last_seen_at": None, "evidence_count": 1},
    }


def test_metric_snapshot_query_partitions_by_persisted_object_id():
    sql = ops_detect._METRIC_SNAPSHOT_SQL
    assert "object_id" in sql
    assert "PARTITION BY object_id" in sql
    assert "mall-admin" not in sql


def test_redis_memory_fires_above_threshold_and_clears_at_boundary():
    rule = ops_rules.RULES_BY_ID["M4"]
    maxmemory = 268_435_456
    firing = _snapshot(redis={"completeness": "complete",
                              "used_memory": int(maxmemory * 0.7001),
                              "maxmemory": maxmemory})
    decision = ops_metric_rules.evaluate(rule, [firing], now=NOW)

    assert decision.state == ops_metric_rules.FIRING
    assert decision.row["used_memory"] == int(maxmemory * 0.7001)
    assert decision.row["maxmemory"] == maxmemory
    assert round(decision.row["redis_memory_utilization"], 4) == 0.7001
    assert decision.row["threshold"] == 0.7

    boundary = _snapshot(redis={"completeness": "complete",
                                "used_memory": 700_000, "maxmemory": 1_000_000})
    assert ops_metric_rules.evaluate(rule, [boundary], now=NOW).state == \
        ops_metric_rules.CLEAR
    clear = _snapshot(redis={"completeness": "complete",
                             "used_memory": 699_999, "maxmemory": 1_000_000})
    decision_clear = ops_metric_rules.evaluate(rule, [clear], now=NOW)
    assert decision_clear.state == ops_metric_rules.CLEAR
    assert decision_clear.reason == "below_threshold"


def test_redis_memory_missing_or_stale_fails_closed():
    rule = ops_rules.RULES_BY_ID["M4"]
    snapshot = _snapshot(redis={"completeness": "complete",
                                "used_memory": 184_549_376,
                                "maxmemory": 268_435_456})
    stale = _snapshot(observed_at="2026-12-09 11:57:00",
                      redis={"completeness": "complete",
                             "used_memory": 184_549_376,
                             "maxmemory": 268_435_456})
    assert ops_metric_rules.evaluate(rule, [stale], now=NOW).reason == "snapshot_stale"

    missing = _snapshot(redis={"completeness": "missing", "reason": "Redis 不可用或读取失败"})
    assert ops_metric_rules.evaluate(rule, [missing], now=NOW).reason == "redis_unavailable"

    unset = _snapshot(redis={"completeness": "complete",
                             "used_memory": 1024, "maxmemory": 0})
    assert ops_metric_rules.evaluate(rule, [unset], now=NOW).reason == "redis_values_invalid"

    no_redis = _snapshot()
    assert ops_metric_rules.evaluate(rule, [no_redis], now=NOW).reason == "redis_unavailable"


def test_metric_executor_persists_redis_memory_firing_incident(monkeypatch):
    now = dt.datetime.now()
    latest = _snapshot(observed_at=now.strftime("%Y-%m-%d %H:%M:%S"),
                       snapshot_id=2,
                       redis={"completeness": "complete",
                              "used_memory": 201_326_592,
                              "maxmemory": 268_435_456})
    writes = []
    monkeypatch.setattr(db_ops, "scan", lambda reader, sql, params: [latest])

    def fake_upsert(conn, **kwargs):
        writes.append(kwargs)
        return 102, True, 1

    monkeypatch.setattr(db_ops, "upsert_incident_with_evidence", fake_upsert)

    report = ops_detect.run_detection(
        object(), object(), None, rules=(ops_rules.RULES_BY_ID["M4"],))
    rr = report.by_rule("M4")

    assert rr.status == "ok" and rr.scanned == 1 and rr.hits == 1, rr.note
    assert writes[0]["incident_type"] == "REDIS_MEMORY_HIGH"
    assert writes[0]["fingerprint"] == "M4:mall-admin:service"
    assert writes[0]["title"].startswith("Redis 内存占用偏高（75.0%，超过阈值 70.0%）")
    assert writes[0]["evidences"][0][2]["summary"].startswith("Redis 内存占用偏高")
    assert writes[0]["evidences"][0][2]["row"]["used_memory"] == 201_326_592
    assert writes[0]["evidences"][0][2]["row"]["maxmemory"] == 268_435_456
