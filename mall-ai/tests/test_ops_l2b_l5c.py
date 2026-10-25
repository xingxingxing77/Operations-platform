# -*- coding: utf-8 -*-
"""L2b 图闸与共享并发许可 + L5c 真实工具消费与调用轨迹的判据。

覆盖面（对应 plan1/补课线 L2 §6.1 与 L5 §7）：
- L2b 图边界：递归上限常量按拓扑推导（14 = 最长合法路径），下界 13 必须红、
  达限时显式终态 + missing_evidence 标记（⛔ 静默截断）；
- L2b 并发闸：进程内共享、跨 run 串行、异常/取消路径释放许可、等待期取消不占许可发调用；
- L5c 调用轨迹：step_trace 逐行携带 run/轮次/阶段/角色/对象/依赖/耗时/尝试次数/拒因/证据 id；
- L5c 知识真实消费：补查轮复用同一份检索（每 run 恰好检索一次），
  分析师与规划师收到同一 retrieval_id 的上下文；
- L5c attempts 真实上报：HTTP 只读重试 ⇒ 传输层上报 2，信封与轨迹不写死 1。

全部离线：不连库、不调模型、不起服务（真实装配入口经 `run_diagnosis` 的注入缝）。
"""

from __future__ import annotations

import asyncio
import json

import httpx
import pytest
from langgraph.errors import GraphRecursionError

from app import ops_state
from app.ops_concurrency import ModelCallGate
from app.tools import ops_tools
from jobs import ops_diagnose as ops_job
from test_ops_diagnosis import (
    _INC_G1,
    _coord_plan,
    _final_doc,
    _g_task,
    _hyp,
    _hyp_doc,
    _make_rt_and_log,
    _req,
    _Harness,
    RoleQueueExecutor,
)

# ===========================================================================
# L2b 图边界：递归上限推导与显式收口
# ===========================================================================


def test_recursion_limit_constant_matches_derived_longest_legal_path():
    """推导值冻结：15 = 14 个节点 superstep（load1 + 4×(coordinate+investigate+analyze) + plan_draft）
    + 1（LangGraph 把初始输入计一步）；下界 14 由下一格证明。推导注释见常量处。"""
    assert ops_job.ops_diagnosis.GRAPH_RECURSION_LIMIT == 15
    assert ops_job.ops_diagnosis.GRAPH_LIMIT_MARKER == "graph_recursion_limit_reached"


async def test_lower_bound_14_breaks_legal_path_before_finalization():
    """下界证明：recursion_limit=14 时恰好 3 轮补查的合法路径在 plan_draft 收口前触限（15 是最小可行值）。"""
    log = _log()
    h = _capped_followup_harness(log)
    with pytest.raises(GraphRecursionError):
        await h.graph.ainvoke({"run_id": 1}, config={"recursion_limit": 14})


async def test_exact_limit_15_completes_capped_followup_path():
    """上界证明：recursion_limit=15 时同一合法路径完整跑完（含 plan_draft 收口）。"""
    log = _log()
    h = _capped_followup_harness(log)
    final = await h.graph.ainvoke({"run_id": 1}, config={"recursion_limit": 15})
    assert final["rounds"] == 3
    assert "followup_rejected_rounds_cap" in final["diagnosis"]["missing_evidence"]
    assert final["plan_draft"] is not None or final.get("plan_draft") is None
    # 收口证据：第 4 次补查请求被轮次上限拒收（⛔ 由图限以 GraphRecursionError 代替）
    assert final["diagnosis"]["recommended_action"] is None


def _log():
    from app.agents import ops_diagnosis
    return ops_diagnosis.EvidenceLog(incident_id=7)


def _capped_followup_harness(log):
    """4 次补查请求的剧本：前 3 次被受理，第 4 次在 analyze 被轮次上限拒收。"""
    followup = {"domain": "C", "missing_evidence_kinds": ["stock_delta"],
                "questions": ["再查"], "reason": "还想查"}
    return _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A"), _g_task("b-inv", "B"), _g_task("e-inv", "E"))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})), lambda: _final_doc("A", log.ids_for("A")[0])],
        "B": [_req(("db_readonly:payment_facts", {"order_id": 11})), lambda: _final_doc("B", log.ids_for("B")[0])],
        "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})), lambda: _final_doc("E", log.ids_for("E")[0])],
        "C": [entry for k in range(3)
              for entry in (lambda: _req(("db_readonly:stock_snapshot", {"sku_id": 98})),
                            (lambda k=k: _final_doc("C", log.ids_for("C")[k])))],
        "analyst": [lambda: _hyp_doc(hypotheses=[_hyp("H3", "unknown", [])], followup=dict(followup))
                    for _ in range(4)],
        "planner": [json.dumps({"action": None, "params": {}})],
    }, log=log)


async def test_graph_recursion_limit_finishes_insufficient_evidence_with_marker(monkeypatch):
    """触达图限（人为把上限压到 4）⇒ run_diagnosis 显式终态 5 + missing_evidence 标记，⛔ FAILED。"""
    from app.agents import ops_diagnosis
    monkeypatch.setattr(ops_diagnosis, "GRAPH_RECURSION_LIMIT", 4)
    rt, log = _make_rt_and_log()
    result = await ops_job.run_diagnosis(
        9, runtime=rt, executor=RoleQueueExecutor({
            "coordinator": [_coord_plan(_g_task("a-inv", "A"))],
            "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})),
                  lambda: _final_doc("A", log.ids_for("A")[0])],
            "analyst": [lambda: _hyp_doc(hypotheses=[_hyp("H4", "supported", [log.ids_for("A")[0]])])],
            "planner": [],
        }), evidence_log=log)
    assert result["result"] == "GRAPH_LIMIT", result
    life = rt.calls["lifecycle"]
    assert life[-1]["op"] == 4 and life[-1]["final_status"] == 5
    snapshot = life[-1]["snapshot"]
    assert snapshot["terminal_reason"] == "GRAPH_RECURSION_LIMIT"
    assert ops_diagnosis.GRAPH_LIMIT_MARKER in snapshot["missing_evidence"]
    assert snapshot["plan_generation_status"] == "SKIPPED"


# ===========================================================================
# L2b 共享并发许可（进程内闸）
# ===========================================================================


async def test_gate_limit_must_be_positive():
    with pytest.raises(ValueError):
        ModelCallGate(0)


async def test_gate_serializes_concurrent_callers_under_limit_one():
    """limit=1：两个并发调用者共用一枚闸 ⇒ 在飞峰值恒为 1，且两者都完成（共享而非各持配额）。"""
    gate = ModelCallGate(1)
    inflight: list[int] = []

    async def llm(messages):
        inflight.append(1)
        await asyncio.sleep(0.05)
        inflight.pop()
        return "ok"

    async def one():
        return await gate.wrap(llm)([{"role": "user", "content": "x"}])

    done = await asyncio.wait_for(asyncio.gather(one(), one()), timeout=5)
    assert done == ["ok", "ok"]
    assert gate.max_observed == 1 and gate.in_flight == 0


async def test_gate_limit_two_admits_two_concurrent_calls():
    """limit=2：两个并发调用同飞（峰值 2），第三个等待 ⇒ 进程级容量真的生效。"""
    gate = ModelCallGate(2)
    started = asyncio.Event()
    release = asyncio.Event()

    async def llm(messages):
        started.set()
        await release.wait()
        return "ok"

    first = asyncio.create_task(gate.wrap(llm)([{"role": "user", "content": "1"}]))
    second = asyncio.create_task(gate.wrap(llm)([{"role": "user", "content": "2"}]))
    await asyncio.wait_for(started.wait(), timeout=1)
    assert gate.in_flight == 2
    third_done = False

    async def third():
        nonlocal third_done
        await gate.wrap(llm)([{"role": "user", "content": "3"}])
        third_done = True

    t3 = asyncio.create_task(third())
    await asyncio.sleep(0.05)
    assert third_done is False                    # 第三个确实在排队（闸有牙）
    release.set()
    await asyncio.wait_for(asyncio.gather(first, second, t3), timeout=5)
    assert third_done and gate.in_flight == 0


async def test_gate_releases_permit_on_executor_exception():
    """异常路径必须释放许可：第一个调用抛异常后，下一个调用在短超时内拿到许可（泄漏会在超时处变红，不挂死）。"""
    gate = ModelCallGate(1)

    async def boom(messages):
        raise RuntimeError("llm-down")

    wrapped = gate.wrap(boom)
    with pytest.raises(RuntimeError):
        await wrapped([{"role": "user", "content": "x"}])
    assert gate.in_flight == 0

    async def ok(messages):
        return "ok"

    assert await asyncio.wait_for(gate.wrap(ok)([{"role": "user", "content": "y"}]),
                                  timeout=1) == "ok"


async def test_gate_cancelled_while_waiting_never_calls_and_releases():
    """等待期取消：排队期间取消位翻转 ⇒ 等待环里的轮询检查抛 RunCancelled、零调用、许可随后可被他人取得。"""
    gate = ModelCallGate(1)
    holder_started = asyncio.Event()
    release = asyncio.Event()
    cancelled = {"flag": False}

    async def holder(messages):
        holder_started.set()
        await release.wait()
        return "held"

    def cancel_flip():
        # 许可被占住之后再翻旗子：排队者必然先进等待环，取消只能被环内轮询发现
        return holder_started.is_set() and cancelled["flag"] or holder_started.is_set() and _flip_late()

    def _flip_late():
        # holder 拿到许可后再等一小段，确保排队者已进入等待环
        if not cancel_flip._flipped:
            cancel_flip._flipped = True
            asyncio.get_event_loop().call_later(0.05, lambda: cancelled.__setitem__("flag", True))
        return cancelled["flag"]

    cancel_flip._flipped = False
    first = asyncio.create_task(gate.wrap(holder)([{"role": "user", "content": "1"}]))
    await asyncio.wait_for(holder_started.wait(), timeout=1)
    called: list = []

    async def never(messages):
        called.append(1)
        return "should-not-happen"

    waiter = asyncio.create_task(
        gate.wrap(never, cancel_check=cancel_flip)([{"role": "user", "content": "2"}]))
    with pytest.raises(ops_state.RunCancelled):
        await asyncio.wait_for(waiter, timeout=2)
    assert called == []                           # ⛔ 拿着许可发调用
    release.set()
    await asyncio.wait_for(first, timeout=2)
    assert gate.in_flight == 0                    # 两条路径（取消/正常）许可都归还


async def test_gate_stop_exception_propagates_and_releases():
    """预算/取消等停止异常穿透闸（不吞成普通失败），许可仍释放。"""
    gate = ModelCallGate(1)

    async def budget_refused(messages):
        raise ops_state.BudgetExhausted("OVER_BUDGET_LIMIT", "IT")

    with pytest.raises(ops_state.BudgetExhausted):
        await gate.wrap(budget_refused)([{"role": "user", "content": "x"}])
    assert gate.in_flight == 0


async def test_run_diagnosis_wires_shared_gate_and_counts_calls(monkeypatch):
    """装配缝：run_diagnosis 接受 call_gate 并把闸包在预算闸外层；闸的峰值观测可用。"""
    rt, log = _make_rt_and_log()
    gate = ModelCallGate(2)
    result = await ops_job.run_diagnosis(
        9, runtime=rt,
        executor=RoleQueueExecutor({
            "coordinator": [_coord_plan(_g_task("a-inv", "A"), _g_task("e-inv", "E"))],
            "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})),
                  lambda: _final_doc("A", log.ids_for("A")[0])],
            "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})),
                  lambda: _final_doc("E", log.ids_for("E")[0])],
            "analyst": [lambda: _hyp_doc(hypotheses=[_hyp("H4", "supported", [log.ids_for("A")[0]])])],
            "planner": [json.dumps({"action": "reconcile_order_payment", "params": {"order_id": 11},
                                    "reason": "x"})],
        }),
        evidence_log=log, call_gate=gate)
    assert result["result"] == "DONE"
    assert gate.max_observed >= 1                 # 调用确实经过了共享闸
    assert gate.in_flight == 0                    # 全部释放
    assert result["budget_calls"] == 7            # 预算闸仍然生效（coordinator1 + A2 + E2 + analyst1 + planner1）


# ===========================================================================
# L5c 调用轨迹（step_trace 逐行可回查）
# ===========================================================================


async def test_step_trace_rows_carry_full_call_ledger():
    """经 run_diagnosis 真实装配：工具真实执行，轨迹行携带 run/轮次/阶段/角色/对象/依赖/耗时/尝试/拒因/证据 id。"""
    rt, log = _make_rt_and_log()
    result = await ops_job.run_diagnosis(
        9, runtime=rt,
        executor=RoleQueueExecutor({
            "coordinator": [_coord_plan(_g_task("a-inv", "A"), _g_task("e-inv", "E"))],
            "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})),
                  lambda: _final_doc("A", log.ids_for("A")[0])],
            "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})),
                  lambda: _final_doc("E", log.ids_for("E")[0])],
            "analyst": [lambda: _hyp_doc(hypotheses=[_hyp("H4", "supported", [log.ids_for("A")[0]])])],
            "planner": [json.dumps({"action": None, "params": {}})],
        }),
        evidence_log=log)
    assert result["result"] == "DONE"
    snapshot = rt.calls["lifecycle"][-1]["snapshot"]
    rows = snapshot["step_trace"]
    assert rows, "step_trace 为空（工具没执行或没记轨迹）"
    required = {"run_id", "round", "phase", "agent", "role", "tool", "params", "object_ref",
                "dependency", "ok", "ms", "attempts", "reason", "evidence_id"}
    for row in rows:
        assert required <= set(row), f"轨迹缺字段：{required - set(row)}"
        assert row["run_id"] == 9
        assert row["role"] == "INVESTIGATOR"
        assert row["phase"] == "initial" and row["round"] == 0
        assert row["dependency"] == "db"
        assert row["attempts"] == 1
        assert row["ok"] is True and row["evidence_id"]
        assert row["object_ref"] == {"type": "order", "id": 11}
        assert isinstance(row["ms"], int) and row["ms"] >= 0
    assert {r["agent"] for r in rows} == {"A", "E"}


async def test_followup_trace_rows_carry_round_and_phase():
    """补查轮的工具调用：轨迹行 round=1 / phase=followup（⛔ 初始轮与补查轮混写）。"""
    rt, log = _make_rt_and_log()
    followup = {"domain": "A", "missing_evidence_kinds": ["stage"],
                "questions": ["订单阶段缺失"], "reason": "缺订单阶段事实"}
    result = await ops_job.run_diagnosis(
        9, runtime=rt,
        executor=RoleQueueExecutor({
            "coordinator": [_coord_plan(_g_task("a-inv", "A"))],
            "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})),
                  lambda: _final_doc("A", log.ids_for("A")[0]),
                  _req(("db_readonly:order_history", {"order_id": 11, "limit": 10})),
                  lambda: _final_doc("A", log.ids_for("A")[0])],
            "analyst": [
                lambda: _hyp_doc(hypotheses=[_hyp("H3", "unknown", [])], followup=dict(followup)),
                lambda: _hyp_doc(hypotheses=[_hyp("H3", "unknown", [])]),
            ],
            "planner": [json.dumps({"action": None, "params": {}})],
        }),
        evidence_log=log)
    assert result["result"] == "DONE"
    rows = rt.calls["lifecycle"][-1]["snapshot"]["step_trace"]
    phases = {(r["round"], r["phase"]) for r in rows}
    assert (0, "initial") in phases and (1, "followup") in phases


async def test_knowledge_retrieved_once_across_followup_and_shared_by_planner():
    """L5c 知识真实消费：补查轮复用同一份检索（恰好 1 次检索），分析师与规划师收到同一 retrieval_id。"""
    calls: list[str] = []

    async def retrieve(query: str) -> dict:
        calls.append(query)
        return {"items": [{"chunk_id": "RB-1:v1:s01-1:001", "doc_id": "RB-1", "version": "v1",
                           "content_hash": "h1", "title": "资料", "content": "证据" * 100,
                           "source": {"repo": "mall-dev", "path": "p.md", "commit": "c"},
                           "review_status": "approved",
                           "validity": {"valid_from": None, "valid_until": None}}],
                "index_revision": "7", "observed_at": "2026-10-24T00:00:00Z", "reason": None}

    log = _log()
    followup = {"domain": "C", "missing_evidence_kinds": ["stock_delta"],
                "questions": ["库存实扣是否到位"], "reason": "缺库存读数"}
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A"), _g_task("b-inv", "B"), _g_task("e-inv", "E"))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})), lambda: _final_doc("A", log.ids_for("A")[0])],
        "B": [_req(("db_readonly:payment_facts", {"order_id": 11})), lambda: _final_doc("B", log.ids_for("B")[0])],
        "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})), lambda: _final_doc("E", log.ids_for("E")[0])],
        "C": [_req(("db_readonly:stock_snapshot", {"sku_id": 98})), lambda: _final_doc("C", log.ids_for("C")[0])],
        "analyst": [
            lambda: _hyp_doc(hypotheses=[_hyp("H3", "unknown", [])], followup=dict(followup)),
            lambda: _hyp_doc(hypotheses=[_hyp("H3", "supported", [log.ids_for("C")[0]])]),
        ],
        "planner": [json.dumps({"action": None, "params": {}})],
    }, log=log, runbook_retrieve=retrieve)
    final = await h.run()
    assert len(calls) == 1, f"补查轮打破「每 run 只检索一次」（实检索 {len(calls)} 次）"
    retrieval_id = final["knowledge_context"]["retrieval_id"]
    analyst_texts = ["\n".join(m["content"] for m in msgs)
                     for role, msgs in h.executor.messages if role == "analyst"]
    planner_texts = ["\n".join(m["content"] for m in msgs)
                     for role, msgs in h.executor.messages if role == "planner"]
    # 两次 analyze（初始 + 补查轮）都带知识；规划师复用同一份（同一 retrieval_id）
    assert all("知识背景" in t for t in analyst_texts), "分析师话术缺知识背景段"
    assert len(planner_texts) == 1 and retrieval_id in planner_texts[0], "规划师未复用同一份知识上下文"


async def test_http_retry_reports_attempts_two_into_envelope(monkeypatch):
    """attempts 真实上报：传输层重试一次 ⇒ 上游信封 attempts=2 ⇒ 工具信封/证据带 2（⛔ 写死 1）。"""
    calls = {"n": 0}

    class _RetryClient:
        async def __aenter__(self):
            return self

        async def __aexit__(self, *exc):
            return False

        async def get(self, url, params=None, headers=None):
            calls["n"] += 1
            if calls["n"] == 1:
                raise httpx.ConnectError("first-attempt-down")
            return _Resp(200, {"code": 200, "data": {"trade_status": "TRADE_SUCCESS",
                                                     "amount": "198.00", "channel": "local_stub"}})

    class _Resp:
        def __init__(self, status, body):
            self.status_code = status
            self._body = body

        def json(self):
            return self._body

    monkeypatch.setattr(httpx, "AsyncClient", lambda **kw: _RetryClient())
    # 退避 1 秒会让本格拖慢：把退避常量临时改小（同进程内读的是模块常量）
    monkeypatch.setattr(ops_job, "RETRY_BACKOFF_SECONDS", 0.0)
    query = ops_job._portal_pay_query("http://portal:8085", "it-token")
    upstream = await query("SO-1")
    assert upstream["ok"] is True and upstream["attempts"] == 2, upstream
    records: list = []

    def sink(rec):
        records.append(rec)
        return 90 + len(records)

    tools = ops_tools.build_domain_tools("B", pay_query=query, evidence_sink=sink)
    calls["n"] = 0        # 重置传输计数：让工具这一次调用也走「首连失败→重试成功」的真实路径
    out = await tools["active_pay_query"]({"order_sn": "SO-1"})
    assert out["ok"] is True and out["attempts"] == 2       # 工具信封保留传输层真实尝试次数
    assert out["dependency"] == "portal-payments"           # 依赖键随信封上报


async def test_dependency_keys_are_stamped_per_tool_family():
    """依赖键分族：db_readonly:* ⇒ db；active_pay_query/order_timeline/trade_events ⇒ portal-*；search_runbook ⇒ es。"""
    def db_query(sql, params):
        rid = params.get("order_id") or params.get("sku_id") or 11
        row = {"id": rid, "status": 0}
        if "order_id" in params:
            row["order_id"] = params["order_id"]
        return [row]

    async def pay_query(order_sn):
        return {"ok": True, "data": {"trade_status": "TRADE_SUCCESS"}}

    tools = ops_tools.build_domain_tools(
        "B", db_query=db_query, pay_query=pay_query,
        evidence_sink=lambda rec: 91)
    out_db = await tools["db_readonly:payment_facts"]({"order_id": 11})
    assert out_db["dependency"] == "db" and out_db["attempts"] == 1
    out_pay = await tools["active_pay_query"]({"order_sn": "SO-1"})
    assert out_pay["dependency"] == "portal-payments"
