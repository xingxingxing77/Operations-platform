# -*- coding: utf-8 -*-
"""AG-P3 通用调查员有界循环判据（B 段）。

保护的行为：
- 多步工具循环：工具请求 → 服务端执行 → 观察摘要回喂 → 终稿；
- 步数 / 工具调用总数 / 连续无进展 停线返回部分结果 + stop_reason，不抛异常；
- 越权工具/非法参数/越出实体范围 整条拒绝且不执行；单步工具上限与总工具上限；
- 终稿证据闸（缺 id / 跨 incident / 跨任务证据）、格式修复最多 1 次；
- 预算/取消/失租异常向上传播。
"""

from __future__ import annotations

import json

import pytest

from app import ops_state
from app.agents import ops_task_loop


def _task(**over):
    base = dict(task_id="payment_not_posted-family-payment-1", kind="investigate",
                title="payment 证据", objective="查证 payment 证据",
                questions=["H4 金额是否一致"], evidence_kinds=["payment_facts"],
                allowed_tools=["db_readonly:payment_facts"], max_steps=4, max_tool_calls=4)
    base.update(over)
    return ops_state.TaskSpec(**base)


def _incident():
    return {"id": 7, "incident_no": "INC-1", "type": "PAY_ORDER_MISMATCH",
            "order_id": 11, "order_sn": "SO-1", "title": "支付迟到"}


class SeqExecutor:
    def __init__(self, responses):
        self.responses = list(responses)
        self.calls = []

    async def __call__(self, messages, tools=None):
        self.calls.append(messages)
        if not self.responses:
            raise AssertionError("executor 被多调了一次")
        resp = self.responses.pop(0)
        if isinstance(resp, Exception):
            raise resp
        return resp


def _final(ids):
    findings = ([{"statement": "本地支付事实与订单一致",
                  "evidence_ids": list(ids), "confidence_note": ""}] if ids else [])
    return json.dumps({"type": "result", "task_id": "payment_not_posted-family-payment-1",
                       "findings": findings,
                       "unresolved": [], "missing_evidence": []}, ensure_ascii=False)


def _req(*pairs):
    return json.dumps({"tool_requests": [{"tool": t, "params": p} for t, p in pairs]},
                      ensure_ascii=False)


class Sink:
    def __init__(self, start=100):
        self.calls = []
        self.next = start

    def sink(self, record):
        self.calls.append(record)
        self.next += 1
        return self.next


def _tools(sink, *, fail=None):
    async def payment_facts(params):
        if fail:
            raise fail
        eid = sink.sink({"domain": "B", "source_type": 1, "reference_id": "payment_facts",
                         "payload": {"data": {"id": 11, "trade_status": "TRADE_SUCCESS"}}})
        return {"ok": True, "tool": "db_readonly:payment_facts", "data": [{"id": 11}],
                "evidence_id": eid, "attempts": 1}

    async def other(params):
        return {"ok": True, "tool": "other", "data": []}

    return {"db_readonly:payment_facts": payment_facts, "other": other}


def _index(sink):
    """证据索引：Sink 写出的证据 id（101 起）都属于 incident 7。"""
    return {i: ops_state.EvidenceRef(id=i, incident_id=7, domain="B")
            for i in range(101, sink.next + 1)}


async def test_run_task_multi_step_loop_reaches_final():
    """两步工具调用 → 观察回喂 → 终稿；steps/tool_calls 计数与 stop_reason 正确。"""
    sink = Sink()
    ex = SeqExecutor([_req(("db_readonly:payment_facts", {"order_id": 11})),
                      _req(("db_readonly:payment_facts", {"order_id": 11})),
                      _final([101])])
    res = await ops_task_loop.run_task(
        _task(), incident=_incident(), tools=_tools(sink), executor=ex,
        index=lambda: _index(sink), incident_id=7)
    assert res["ok"] is True and res["result"].findings[0].evidence_ids == [101]
    assert res["steps_used"] == 3 and res["tool_calls_used"] == 2
    assert res["stop_reason"] == "final" and len(sink.calls) == 2
    assert [r["tool"] for r in res["tool_results"]] == ["db_readonly:payment_facts"] * 2


async def test_run_task_rejects_not_allowed_tool_without_executing():
    """不在 task.allowed_tools 里的工具整条拒绝，不执行、不产生证据。"""
    sink = Sink()
    ex = SeqExecutor([_req(("other", {}), ("db_readonly:payment_facts", {"order_id": 11})),
                      _final([101])])
    res = await ops_task_loop.run_task(
        _task(), incident=_incident(), tools=_tools(sink), executor=ex,
        index=lambda: _index(sink), incident_id=7)
    assert res["ok"] is True
    assert res["steps"][0]["rejected"] == 1
    assert [r["tool"] for r in res["tool_results"]] == ["db_readonly:payment_facts"]
    assert len(sink.calls) == 1


async def test_run_task_rejects_invalid_params_and_out_of_scope():
    """参数不在 schema（少键/多键/非正整数）与越出 entity_scope 的请求被拒且不执行。"""
    sink = Sink()
    ex = SeqExecutor([
        _req(("db_readonly:payment_facts", {"order_id": 999}),
             ("db_readonly:payment_facts", {"order_id": -1}),
             ("db_readonly:payment_facts", {"order_id": 11, "extra": 1})),
        _final([])])
    res = await ops_task_loop.run_task(
        _task(entity_scope={"order_id": 11}), incident=_incident(), tools=_tools(sink),
        executor=ex, index=lambda: {}, incident_id=7, scope_order_id=11)
    assert res["ok"] is True
    assert res["steps"][0]["rejected"] == 3
    assert res["tool_results"] == []


async def test_run_task_stops_at_max_steps_and_returns_partial():
    """到达 max_steps 仍无终稿 ⇒ 部分结果 + stop_reason=max_steps，不抛异常。"""
    sink = Sink()
    ex = SeqExecutor([_req(("db_readonly:payment_facts", {"order_id": 11}))
                      for _ in range(3)])
    res = await ops_task_loop.run_task(
        _task(max_steps=2), incident=_incident(), tools=_tools(sink), executor=ex,
        index=lambda: {}, incident_id=7)
    assert res["ok"] is False and res["stop_reason"] == "max_steps"
    assert res["steps_used"] == 2 and res["result"] is None
    assert len(res["tool_results"]) == 2


async def test_run_task_stops_at_max_tool_calls():
    """工具调用总数到 max_tool_calls 后不再执行新调用。"""
    sink = Sink()
    ex = SeqExecutor([_req(("db_readonly:payment_facts", {"order_id": 11})) for _ in range(4)])
    res = await ops_task_loop.run_task(
        _task(max_steps=4, max_tool_calls=2), incident=_incident(), tools=_tools(sink),
        executor=ex, index=lambda: {}, incident_id=7, max_step_tool_calls=2)
    assert res["stop_reason"] in ("max_tool_calls", "no_progress")
    assert res["tool_calls_used"] == 2 and len(sink.calls) == 2


async def test_run_task_rejects_evidence_gate_missing_or_foreign_id():
    """终稿引用不存在的证据 id 或跨 incident id ⇒ 证据闸拒（不伪装成功）。"""
    sink = Sink()
    ex = SeqExecutor([_final([999999]), _final([999999])])
    res = await ops_task_loop.run_task(
        _task(), incident=_incident(), tools=_tools(sink), executor=ex,
        index=lambda: {}, incident_id=7)
    assert res["ok"] is False and "evidence-gate" in (res["reason"] or "")


async def test_run_task_format_repair_at_most_once():
    """格式坏输出后固定纠错回喂一次；仍坏 ⇒ failed 信封（invalid-output）。"""
    sink = Sink()
    ex = SeqExecutor(["不是 JSON", "仍然不是 JSON"])
    res = await ops_task_loop.run_task(
        _task(), incident=_incident(), tools=_tools(sink), executor=ex,
        index=lambda: {}, incident_id=7)
    assert res["ok"] is False and res["reason"] == "invalid-output"
    assert len(ex.calls) == 2                      # 原始 + 1 次修复
    # 第二次修复后成功
    sink2 = Sink()
    ex2 = SeqExecutor(["坏输出", _final([101])])
    res2 = await ops_task_loop.run_task(
        _task(), incident=_incident(), tools=_tools(sink2), executor=ex2,
        index=lambda: {101: ops_state.EvidenceRef(id=101, incident_id=7, domain="B")},
        incident_id=7)
    assert res2["ok"] is True and len(ex2.calls) == 2


async def test_run_task_stop_exceptions_propagate():
    """预算耗尽/取消异常必须向上传播，不被吞成单任务失败。"""
    for exc in (ops_state.BudgetExhausted("OVER_BUDGET_LIMIT", "x"),
                ops_state.RunCancelled("cancel")):
        sink = Sink()
        ex = SeqExecutor([exc])
        with pytest.raises(type(exc)):
            await ops_task_loop.run_task(
                _task(), incident=_incident(), tools=_tools(sink), executor=ex,
                index=lambda: {}, incident_id=7)


async def test_run_task_no_progress_stops_after_two_steps():
    """连续 2 步工具执行无新证据 ⇒ stop_reason=no_progress。"""
    async def empty_tool(params):
        return {"ok": False, "tool": "db_readonly:payment_facts", "reason": "db-error:boom"}

    ex = SeqExecutor([_req(("db_readonly:payment_facts", {"order_id": 11}))
                      for _ in range(3)])
    res = await ops_task_loop.run_task(
        _task(max_steps=4), incident=_incident(),
        tools={"db_readonly:payment_facts": empty_tool}, executor=ex,
        index=lambda: {}, incident_id=7)
    assert res["ok"] is False and res["stop_reason"] == "no_progress"


async def test_run_task_observation_truncates_rows():
    """工具观察回喂前做行数/字符截断（不把整表回喂模型）。"""
    rows = [{"id": i, "note": "x" * 30} for i in range(30)]

    async def big_tool(params):
        return {"ok": True, "tool": "db_readonly:payment_facts", "data": rows, "evidence_id": 101}

    ex = SeqExecutor([_req(("db_readonly:payment_facts", {"order_id": 11})), _final([101])])
    res = await ops_task_loop.run_task(
        _task(), incident=_incident(), tools={"db_readonly:payment_facts": big_tool},
        executor=ex,
        index=lambda: {101: ops_state.EvidenceRef(id=101, incident_id=7, domain="B")},
        incident_id=7, max_observation_chars=800)
    assert res["ok"] is True
    assert res["tool_results"][0]["truncated"] is True
    assert len(res["tool_results"][0]["data"]) == 20
    # 回喂的消息里截断后的 JSON 长度受控
    assert len(json.dumps(ex.calls[1], ensure_ascii=False, default=str)) < 3000


async def test_run_investigator_task_entry_and_legacy_wrapper():
    """新入口 `run_investigator_task` 按任务执行；旧 `run_investigator(domain,...)` 包装仍可用。"""
    from app.agents import ops_investigators
    sink = Sink()
    ex = SeqExecutor([_final([101])])
    task = _task()
    res = await ops_investigators.run_investigator_task(
        task, incident=_incident(), executor=ex, tools=_tools(sink),
        index=lambda: {101: ops_state.EvidenceRef(id=101, incident_id=7, domain="B")},
        incident_id=7)
    assert res["ok"] is True and res["task_id"] == task.task_id
    # 旧包装：域码构造的旧 TaskSpec 仍可跑通
    old_task = ops_state.TaskSpec(task_id="a-investigation", domain="A", objective="核验订单",
                                  tool_hints=[], allowed_tools=["db_readonly:payment_facts"])
    ex2 = SeqExecutor([_final([101])])
    res2 = await ops_investigators.run_investigator_task(
        old_task, incident=_incident(), executor=ex2, tools=_tools(sink),
        index=lambda: {101: ops_state.EvidenceRef(id=101, incident_id=7, domain="B")},
        incident_id=7)
    assert res2["ok"] is True and res2["result"].domain == "A"
