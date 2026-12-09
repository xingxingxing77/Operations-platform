# -*- coding: utf-8 -*-
"""C-P2 指标快照采集判据：成功/缺项/超时/业务码拒绝/落库形状。

不连 admin、不连库：HTTP 用 httpx.MockTransport，写入用记行的假 store。
"""

from __future__ import annotations

import datetime as dt

import httpx
import pytest

from app import ops_observe
from jobs import ops_metrics_snapshot


class _Store:
    def __init__(self):
        self.rows = []

    def save(self, row):
        self.rows.append(row)
        return True


def _client(handler):
    return httpx.AsyncClient(transport=httpx.MockTransport(handler))


def _payload(**overrides):
    data = {
        "observed_at": "2026-12-07T13:00:00.123Z",
        "window": "process_lifetime",
        "process_started_at": "2026-12-07T12:00:00Z",
        "completeness": "complete",
        "http": {"total": 15, "total_scope": "since_process_start",
                 "server_errors": 5, "server_error_rate": 0.3333,
                 "histogram_window": "rolling_3650d", "histogram_window_total": 15,
                 "histogram_samples": 15,
                 "histogram_buckets": [{"le_ms": 100.0, "cumulative_count": 10},
                                       {"le_ms": 500.0, "cumulative_count": 15},
                                       {"le_ms": None, "le": "+Inf", "cumulative_count": 15}],
                 "p95_ms": 500.0, "p99_ms": 500.0},
        "datasource": {"kind": "druid", "completeness": "complete"},
        "gc": {"collections": 3},
        "executors": [],
        "mq": {"completeness": "missing"},
        "missing": ["mq", "executors"],
    }
    data.update(overrides)
    return data


def test_success_payload_becomes_complete_observation():
    observation = ops_metrics_snapshot.build_observation(_payload())

    assert observation.source == "jvm"
    assert observation.object_type == "service"
    assert observation.object_id == "mall-admin"
    assert observation.completeness == ops_observe.COMPLETE
    assert observation.freshness_seconds >= 0
    assert observation.metrics["http"]["server_error_rate"] == 0.3333
    assert observation.metrics["http"]["total"] == 15
    assert observation.metrics["http"]["histogram_window_total"] == 15
    assert observation.metrics["http"]["histogram_buckets"][-1]["le"] == "+Inf"
    assert observation.metrics["http"]["histogram_buckets"][-1]["le_ms"] is None

    row = observation.row()
    assert row["observation_id"].startswith("jvm:service:mall-admin:jvm-metrics-v1:")
    assert row["source"] == "jvm"
    assert "server_error_rate" in row["metrics"]
    # DATETIME(3) 只认空格分隔 + 3 位毫秒；ISO 的 T/Z 不能直接落库
    assert "T" not in row["observed_at"] and not row["observed_at"].endswith("Z")
    dt.datetime.strptime(row["observed_at"], "%Y-%m-%d %H:%M:%S.%f")


def test_java_instant_is_truncated_to_mysql_millis():
    observation = ops_metrics_snapshot.build_observation(
        _payload(observed_at="2026-12-07T13:44:25.670240400Z"))

    assert observation.observed_at.endswith(".670")
    assert "T" not in observation.observed_at and "Z" not in observation.observed_at
    dt.datetime.strptime(observation.observed_at, "%Y-%m-%d %H:%M:%S.%f")
    observation.row()   # 不抛 1292 的前提：能解析、能被 pymysql 当 DATETIME(3) 收下


def test_partial_or_unknown_completeness_stays_partial():
    assert ops_metrics_snapshot.build_observation(
        _payload(completeness="partial")).completeness == ops_observe.PARTIAL
    assert ops_metrics_snapshot.build_observation(
        _payload(completeness="weird")).completeness == ops_observe.PARTIAL


def test_freshness_is_measured_from_observed_at():
    now = dt.datetime(2026, 12, 7, 13, 0, 10, tzinfo=dt.timezone.utc)

    observation = ops_metrics_snapshot.build_observation(_payload(), now=now)

    assert observation.freshness_seconds == 9


def test_latest_snapshot_age_reads_newest_row(monkeypatch):
    from app import db_ops
    now = dt.datetime(2026, 12, 7, 13, 5, 0)
    calls = {}

    def fake_scan(reader, sql, params):
        calls.update({"sql": sql, "params": params})
        return [{"observed_at": now - dt.timedelta(seconds=130)}]

    monkeypatch.setattr(db_ops, "scan", fake_scan)

    age = ops_metrics_snapshot.latest_snapshot_age_seconds(object(), now=now)

    assert age == 130
    assert "ORDER BY observed_at DESC" in calls["sql"]
    assert calls["params"] == {"source": "jvm", "object_id": "mall-admin"}


def test_latest_snapshot_age_is_none_when_table_has_no_row(monkeypatch):
    from app import db_ops
    monkeypatch.setattr(db_ops, "scan", lambda *a, **k: [])

    assert ops_metrics_snapshot.latest_snapshot_age_seconds(object()) is None


def test_failure_becomes_unavailable_with_stable_code():
    observation = ops_metrics_snapshot.build_observation(
        None, error_code="TIMEOUT", error_message="ReadTimeout: 5s")

    assert observation.completeness == ops_observe.UNAVAILABLE
    assert observation.error_code == "TIMEOUT"
    assert observation.metrics is None
    assert observation.row()["error_message"].startswith("ReadTimeout")


@pytest.mark.asyncio
async def test_fetch_uses_internal_token_and_snapshot_path():
    seen = {}

    def handler(request):
        seen["path"] = request.url.path
        seen["token"] = request.headers.get("X-Mall-Internal-Token")
        return httpx.Response(200, json={"code": 200, "message": "success", "data": _payload()})

    async with _client(handler) as client:
        data = await ops_metrics_snapshot.fetch_snapshot(
            client, admin_base_url="http://admin:8080/", internal_token="t0ken")

    assert seen["path"] == "/internal/ops/metrics-snapshot"
    assert seen["token"] == "t0ken"
    assert data["http"]["total"] == 15


@pytest.mark.asyncio
async def test_fetch_rejects_non_200_business_code():
    async def handler(request):
        return httpx.Response(200, json={"code": 403, "message": "内部令牌不可用", "data": None})

    async with _client(handler) as client:
        with pytest.raises(ops_metrics_snapshot.SnapshotRejected) as exc:
            await ops_metrics_snapshot.fetch_snapshot(
                client, admin_base_url="http://admin:8080", internal_token="bad")

    assert exc.value.code == "BUSINESS_403"


@pytest.mark.asyncio
async def test_collect_once_writes_snapshot_row():
    async def handler(request):
        return httpx.Response(200, json={"code": 200, "data": _payload()})

    store = _Store()
    async with _client(handler) as client:
        observation = await ops_metrics_snapshot.collect_once(
            client, admin_base_url="http://admin:8080", internal_token="t",
            store=store, write=True)

    assert observation.completeness == ops_observe.COMPLETE
    assert len(store.rows) == 1
    assert store.rows[0]["source"] == "jvm"
    assert store.rows[0]["completeness"] == "complete"


@pytest.mark.asyncio
async def test_http_error_writes_unavailable_not_crash():
    async def handler(request):
        return httpx.Response(500, text="boom")

    store = _Store()
    async with _client(handler) as client:
        observation = await ops_metrics_snapshot.collect_once(
            client, admin_base_url="http://admin:8080", internal_token="t",
            store=store, write=True)

    assert observation.completeness == ops_observe.UNAVAILABLE
    assert observation.error_code == "HTTP_500"
    assert store.rows[0]["completeness"] == "unavailable"
    assert store.rows[0]["error_code"] == "HTTP_500"


@pytest.mark.asyncio
async def test_timeout_is_mapped_to_stable_code():
    async def handler(request):
        raise httpx.ReadTimeout("slow", request=request)

    async with _client(handler) as client:
        observation = await ops_metrics_snapshot.collect_once(
            client, admin_base_url="http://admin:8080", internal_token="t")

    assert observation.completeness == ops_observe.UNAVAILABLE
    assert observation.error_code == "TIMEOUT"
