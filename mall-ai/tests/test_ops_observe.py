# -*- coding: utf-8 -*-
"""L1f 只读观察判据。

每条都对准一条边界：
- 未配置/超时/拒绝 ≠ 0 积压（metrics 必须是 None，completeness 非 complete）；
- 只走白名单（Redis 对账口、RMQ 指定队列、ES 指定索引），不扫全库；
- 单来源异常不吞整轮；
- 快照行有可幂等的 observation_id。
"""

from __future__ import annotations

import asyncio
import json

import httpx
import pytest

from app import ops_observe


def _client(handler):
    return httpx.AsyncClient(transport=httpx.MockTransport(handler))


@pytest.mark.asyncio
async def test_redis_not_configured_is_not_zero():
    observer = ops_observe.RedisObserver(admin_base_url=None, internal_token=None)
    async with _client(lambda request: httpx.Response(500)) as client:
        result = await observer.observe(client)
    assert result.completeness == ops_observe.NOT_CONFIGURED
    assert result.error_code == "NOT_CONFIGURED"
    assert result.metrics is None


@pytest.mark.asyncio
async def test_redis_reads_only_whitelist_endpoint_and_reports_mismatches():
    seen = {}

    def handler(request: httpx.Request):
        seen["path"] = request.url.path
        seen["token"] = request.headers.get("X-Mall-Internal-Token")
        return httpx.Response(200, json={"code": 200, "data": [
            {"reason": "REDIS_DRIFT", "redisRemaining": 3, "dbRemaining": 4},
            {"reason": "REDIS_DRIFT", "redisRemaining": 1, "dbRemaining": 2},
            {"reason": "KEY_MISSING", "redisRemaining": None, "dbRemaining": 5},
        ]})

    observer = ops_observe.RedisObserver(admin_base_url="http://admin:8080",
                                         internal_token="t0ken")
    async with _client(handler) as client:
        result = await observer.observe(client)
    assert seen["path"] == "/internal/seckill/stock/mismatches"
    assert seen["token"] == "t0ken"
    assert result.completeness == ops_observe.COMPLETE
    assert result.metrics["mismatch_count"] == 3
    assert result.metrics["by_reason"] == {"REDIS_DRIFT": 2, "KEY_MISSING": 1}
    assert result.metrics["read_mode"] == "whitelist-readonly"


@pytest.mark.asyncio
async def test_redis_timeout_is_unavailable_with_no_metrics():
    async def handler(request):
        await asyncio.sleep(0.05)
        return httpx.Response(200, json={"data": []})

    observer = ops_observe.RedisObserver(admin_base_url="http://admin:8080",
                                         internal_token="t", timeout_seconds=0.01)
    async with _client(handler) as client:
        result = await observer.observe(client)
    assert result.completeness == ops_observe.UNAVAILABLE
    assert result.error_code == "TIMEOUT"
    assert result.metrics is None


@pytest.mark.asyncio
async def test_rabbitmq_not_configured():
    observer = ops_observe.RabbitMqObserver(mgmt_base_url=None, username=None, password=None)
    async with _client(lambda request: httpx.Response(500)) as client:
        result = await observer.observe(client)
    assert result.completeness == ops_observe.NOT_CONFIGURED
    assert result.metrics is None


@pytest.mark.asyncio
async def test_rabbitmq_reads_named_queues_and_marks_missing_partial():
    seen = []

    def handler(request: httpx.Request):
        seen.append(request.url.path)
        if request.url.path.endswith("/mall.order.cancel"):
            return httpx.Response(200, json={
                "messages": 4, "messages_ready": 3, "messages_unacknowledged": 1,
                "consumers": 1, "message_stats": {"redeliver_get": 2}})
        return httpx.Response(404, json={"error": "not_found"})

    observer = ops_observe.RabbitMqObserver(
        mgmt_base_url="http://rabbit:15672", username="u", password="p",
        queues=("mall.order.cancel", "mall.order.cancel.dlq"))
    async with _client(handler) as client:
        result = await observer.observe(client)
    assert all(path.startswith("/api/queues/") for path in seen)
    assert len(seen) == 2                          # 只读白名单两枚，不扫全 vhost
    assert result.completeness == ops_observe.PARTIAL
    assert result.error_code == "QUEUE_PARTIAL"
    present = next(row for row in result.metrics["queues"] if row["state"] == "present")
    assert present["messages_ready"] == 3
    assert present["redeliveries"] == 2


@pytest.mark.asyncio
async def test_es_whitelist_and_partial():
    seen = []

    def handler(request: httpx.Request):
        seen.append(request.url.path)
        if "/_count" in request.url.path and "pms_product" in request.url.path:
            return httpx.Response(200, json={"count": 120})
        if "/_stats/search" in request.url.path:
            return httpx.Response(200, json={"_all": {"total": {"search": {
                "query_total": 9, "query_time_in_millis": 45}}}})
        return httpx.Response(404, json={})

    observer = ops_observe.ElasticsearchObserver(
        es_base_url="http://es:9200", indices=("pms_product", "missing_index"))
    async with _client(handler) as client:
        result = await observer.observe(client)
    assert all(path.endswith(("_count", "_stats/search")) for path in seen)
    assert result.completeness == ops_observe.PARTIAL
    product = next(row for row in result.metrics["indices"] if row["index"] == "pms_product")
    assert product["docs_count"] == 120
    assert product["search_query_time_ms"] == 45


@pytest.mark.asyncio
async def test_mysql_requires_order_and_reports_counts():
    no_order = ops_observe.MysqlObserver(db_query=lambda sql, params: [], order_id=None)
    async with _client(lambda request: httpx.Response(500)) as client:
        result = await no_order.observe(client)
    assert result.completeness == ops_observe.NOT_APPLICABLE
    assert result.error_code == "ORDER_REQUIRED"

    calls = []

    def db_query(sql, params):
        calls.append((sql, params))
        if "ops_trade_fact" in sql:
            return [{"fact_count": 5, "last_observed_at": "2026-10-24 10:00:00"}]
        return [{"attempt_count": 2}]

    observer = ops_observe.MysqlObserver(db_query=db_query, order_id=42)
    async with _client(lambda request: httpx.Response(500)) as client:
        result = await observer.observe(client)
    assert result.completeness == ops_observe.COMPLETE
    assert result.metrics["trade_fact_count"] == 5
    assert result.metrics["message_attempt_count"] == 2
    assert result.freshness_seconds is not None and result.freshness_seconds >= 0
    assert all("order_id" in params for _, params in calls)


@pytest.mark.asyncio
async def test_mysql_permission_denied_is_unavailable():
    def db_query(sql, params):
        raise RuntimeError("(1142, 'SELECT command denied')")

    observer = ops_observe.MysqlObserver(db_query=db_query, order_id=7)
    async with _client(lambda request: httpx.Response(500)) as client:
        result = await observer.observe(client)
    assert result.completeness == ops_observe.UNAVAILABLE
    assert result.error_code == "FORBIDDEN"


@pytest.mark.asyncio
async def test_collect_isolates_failing_source():
    class Boom:
        source = "boom"

        async def observe(self, client, *, order_id=None):
            raise RuntimeError("collector crashed")

    ok = ops_observe.MysqlObserver(db_query=lambda sql, params: [{"fact_count": 0,
                                                                  "last_observed_at": None}],
                                   order_id=1)
    async with _client(lambda request: httpx.Response(500)) as client:
        results = await ops_observe.collect([Boom(), ok], client=client, order_id=1)
    assert [item.source for item in results] == ["boom", "mysql"]
    assert results[0].completeness == ops_observe.UNAVAILABLE
    assert results[0].error_code == "COLLECTOR_ERROR"
    assert results[1].completeness == ops_observe.COMPLETE


def test_observation_row_is_idempotent_and_serializable():
    observation = ops_observe.Observation(
        source="redis", observed_at="2026-10-24T10:00:00.123+00:00",
        completeness=ops_observe.COMPLETE, metrics={"mismatch_count": 0},
        object_type="order", object_id="42", order_id=42)
    row = observation.row()
    assert row["observation_id"].startswith("redis:order:42:ops-observe/v1:")
    assert json.loads(row["metrics"]) == {"mismatch_count": 0}
    assert len(row["observation_id"]) <= 191
