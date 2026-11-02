# -*- coding: utf-8 -*-
"""L5a/L5b 工具安全判据：对象范围、证据对象绑定、DB/证据写入不阻塞事件循环。"""

from __future__ import annotations

import threading

from app.tools import ops_tools

SCOPE = ops_tools.ObjectScope(
    order_ids=frozenset({10017}), order_sns=frozenset({"SO-10017"}),
    apply_ids=frozenset({7}), sku_ids=frozenset({11}), source="incident.order_id")


def _db(calls: list):
    def query(sql: str, params: dict):
        calls.append((sql, dict(params)))
        return [{"id": params.get("order_id") or params.get("apply_id") or params.get("sku_id") or 1}]
    return query


def _sink(records: list):
    def sink(record: dict) -> int:
        records.append(record)
        return 500 + len(records)
    return sink


def _tools(domain: str, *, scope=SCOPE, calls=None, records=None):
    calls = calls if calls is not None else []
    records = records if records is not None else []

    async def pay_query(order_sn):
        return {"ok": True, "data": {"trade_status": "TRADE_SUCCESS", "amount": 1}}

    async def timeline(order_id):
        return {"ok": True, "data": {"history": []}}

    async def trade_events(order_id):
        return {"ok": True, "data": []}

    return ops_tools.build_domain_tools(
        domain, db_query=_db(calls), pay_query=pay_query, order_timeline=timeline,
        trade_events=trade_events, evidence_sink=_sink(records), scope=scope)


async def test_db_tool_allows_incident_order_and_stamps_object_ref():
    records: list = []
    tools = _tools("A", records=records)
    out = await tools["db_readonly:order_snapshot"]({"order_id": 10017})
    assert out["ok"] is True and out["evidence_id"] == 501
    payload = records[0]["payload"]
    assert payload["object_ref"] == {"type": "order", "id": 10017}
    assert payload["scope_source"] == "incident.order_id"


async def test_db_tool_rejects_other_order_without_querying_or_evidence():
    calls: list = []
    records: list = []
    tools = _tools("A", calls=calls, records=records)
    out = await tools["db_readonly:order_snapshot"]({"order_id": 10018})
    assert out["ok"] is False and out["reason"] == "object-out-of-scope:order_id"
    assert calls == [] and records == []


async def test_apply_and_sku_objects_are_scoped():
    calls: list = []
    tools_b = _tools("B", calls=calls)
    assert (await tools_b["db_readonly:refund_state"]({"apply_id": 7}))["ok"] is True
    assert (await tools_b["db_readonly:refund_state"]({"apply_id": 8}))["reason"] == \
        "object-out-of-scope:apply_id"

    tools_c = _tools("C", calls=calls)
    assert (await tools_c["db_readonly:stock_snapshot"]({"sku_id": 11}))["ok"] is True
    assert (await tools_c["db_readonly:stock_snapshot"]({"sku_id": 12}))["reason"] == \
        "object-out-of-scope:sku_id"


async def test_pay_query_and_trade_events_scope():
    tools = _tools("B")
    assert (await tools["active_pay_query"]({"order_sn": "SO-10017"}))["ok"] is True
    assert (await tools["active_pay_query"]({"order_sn": "SO-OTHER"}))["reason"] == \
        "object-out-of-scope:order_sn"

    tools_e = _tools("E")
    assert (await tools_e["trade_events"]({"order_id": 10017}))["ok"] is True
    assert (await tools_e["trade_events"]({"order_id": 10018}))["reason"] == \
        "object-out-of-scope:order_id"


async def test_no_scope_is_backward_compatible():
    tools = _tools("A", scope=None)
    assert (await tools["db_readonly:order_snapshot"]({"order_id": 999}))["ok"] is True


def test_build_object_scope_from_incident_and_relations():
    def query(sql: str, params: dict):
        if "oms_order_return_apply" in sql:
            return [{"id": 7}]
        if "oms_order_item" in sql:
            return [{"product_sku_id": 11}, {"product_sku_id": 12}]
        return []

    scope = ops_tools.build_object_scope(
        {"id": 1, "order_id": 10017, "order_sn": "SO-10017"}, db_query=query)
    assert scope.order_ids == frozenset({10017})
    assert scope.apply_ids == frozenset({7})
    assert scope.sku_ids == frozenset({11, 12})
    assert "incident.order_id" in scope.source
    # fail-closed（L5 §4.1）：order_sn 在库里解析不出唯一 id ⇒ 不进允许集
    #（⛔ 未经核验的 SN 不能凭"incident 带着它"就放行——对象关系必须先复核）；
    # 解析来源里如实记录 not-found，工具层对未入集 SN 的查询返回 object-out-of-scope
    assert scope.order_sns == frozenset()
    assert "object-not-found:order_sn" in scope.source


def test_build_object_scope_accepts_detector_sku_id_without_order():
    """C1/C4 的检测行主键就是 sku id（无订单）；incident.sku_id 必须直接进允许集。"""
    scope = ops_tools.build_object_scope({"id": 1, "sku_id": 98}, db_query=lambda sql, p: [])
    assert scope.sku_ids == frozenset({98})
    assert "incident.sku_id" in scope.source


def test_build_object_scope_resolves_unique_order_sn():
    def query(sql: str, params: dict):
        if "oms_order WHERE order_sn" in sql:
            return [{"id": 10017}]
        if "oms_order_return_apply" in sql:
            return []
        if "oms_order_item" in sql:
            return [{"product_sku_id": 11}]
        return []

    scope = ops_tools.build_object_scope({"id": 1, "order_sn": "SO-10017"}, db_query=query)
    assert scope.order_ids == frozenset({10017})
    assert "oms_order.order_sn->id" in scope.source


def test_build_object_scope_ambiguous_order_sn_fails_closed():
    def query(sql: str, params: dict):
        if "oms_order WHERE order_sn" in sql:
            return [{"id": 1}, {"id": 2}]
        return []

    scope = ops_tools.build_object_scope({"id": 1, "order_sn": "SO-DUP"}, db_query=query)
    assert scope.order_ids == frozenset()
    assert "object-ambiguous:order_sn" in scope.source


async def test_db_query_and_evidence_sink_run_off_the_event_loop():
    """L5b：同步 PyMySQL/证据写入必须走线程池，⛔ 阻塞心跳/取消/SSE 所在的事件循环。"""
    threads: list[str] = []

    def query(sql: str, params: dict):
        threads.append(threading.current_thread().name)
        return [{"id": 10017}]

    def sink(record: dict) -> int:
        threads.append(threading.current_thread().name)
        return 501

    tools = ops_tools.build_domain_tools(
        "A", db_query=query, evidence_sink=sink, scope=SCOPE)
    out = await tools["db_readonly:order_snapshot"]({"order_id": 10017})
    assert out["ok"] is True
    assert len(threads) == 2 and all(name != "MainThread" for name in threads), threads


async def test_db_and_redis_tools_coerce_numeric_string_ids():
    """真模型常把 id 输出成 "10017"；工具层归一成 int 再查，不把唯一一次工具调用浪费在类型上。"""
    calls: list = []
    tools = _tools("A", calls=calls)
    out = await tools["db_readonly:order_snapshot"]({"order_id": "10017"})
    assert out["ok"] is True and calls and calls[0][1]["order_id"] == 10017

    redis_calls: list = []

    async def redis_query(params):
        redis_calls.append(dict(params))
        return [{"id": 1, "seckill_goods_id": 10017, "redis_stock": 5, "db_stock": 3}]

    c_tools = ops_tools.build_domain_tools("C", redis_query=redis_query)
    out2 = await c_tools["redis_stock_mismatch"]({"seckill_goods_id": "10017"})
    assert out2["ok"] is True
    assert redis_calls == [{"seckill_goods_id": 10017}]
