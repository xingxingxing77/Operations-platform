# -*- coding: utf-8 -*-
"""R4b 域内工具并行：独立工具并行、C 域依赖链保留、结果按原 plan 顺序合并。"""

from __future__ import annotations

import asyncio
import time

from app import ops_evidence_plan


def _run(coro):
    return asyncio.run(coro)


def _fake(delay: float, data=None, record=None, name=""):
    async def tool(params):
        if record is not None:
            record.append((name, dict(params)))
        await asyncio.sleep(delay)
        return {"ok": True, "data": data}
    return tool


def test_independent_tools_run_in_parallel_and_keep_plan_order():
    tools = {
        "db_readonly:order_snapshot": _fake(0.2, {"id": 1}),
        "db_readonly:order_history": _fake(0.2, []),
    }
    started = time.monotonic()
    rows = _run(ops_evidence_plan.collect_domain_evidence(
        "A", tools, order_id=42, order_sn="SN42", incident={"order_id": 42}))
    elapsed = time.monotonic() - started
    assert elapsed < 0.5, f"两个 0.2s 假工具应并行（实际 {elapsed:.2f}s）"
    assert [row["tool"] for row in rows] == [
        "db_readonly:order_snapshot", "db_readonly:order_history"]
    assert all(row["ok"] for row in rows)


def test_one_tool_exception_becomes_failed_envelope_and_others_survive():
    async def boom(_params):
        raise RuntimeError("boom")

    tools = {
        "db_readonly:order_snapshot": boom,
        "db_readonly:order_history": _fake(0.0, []),
    }
    rows = _run(ops_evidence_plan.collect_domain_evidence(
        "A", tools, order_id=42, order_sn="SN42", incident={"order_id": 42}))
    assert [row["tool"] for row in rows] == [
        "db_readonly:order_snapshot", "db_readonly:order_history"]
    assert rows[0]["ok"] is False and "tool-exception" in rows[0]["reason"]
    assert rows[1]["ok"] is True


def test_c_domain_snapshot_depends_on_order_stock_items():
    record: list[tuple[str, dict]] = []

    async def order_items(params):
        record.append(("order_stock_items", dict(params)))
        return {"ok": True, "data": [{"product_sku_id": 7}, {"product_sku_id": 8}]}

    async def stock_snapshot(params):
        record.append(("stock_snapshot", dict(params)))
        return {"ok": True, "data": []}

    tools = {
        "db_readonly:order_stock_items": order_items,
        "db_readonly:stock_snapshot": stock_snapshot,
    }
    rows = _run(ops_evidence_plan.collect_domain_evidence(
        "C", tools, order_id=42, order_sn="SN42", incident={"order_id": 42},
        plan=("db_readonly:order_stock_items", "db_readonly:stock_snapshot")))
    assert record[0][0] == "order_stock_items"
    assert {sku for name, params in record[1:] for sku in [params.get("sku_id")]} == {7, 8}
    assert rows[0]["tool"] == "db_readonly:order_stock_items"
    assert sum(1 for row in rows if row["tool"] == "db_readonly:stock_snapshot") >= 2
