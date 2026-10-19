# -*- coding: utf-8 -*-
"""MO-M5 判据：多 Agent 诊断（卡 M5）。随子批生长——MO-M5a 先落**纯逻辑档**（无 LLM、无 DB）：

- 结构化输出（05 §5 全家族：`extra='forbid'` + 五域 Literal + `from` 别名 + risk_hint/confidence 值域）
- 证据闸三拒绝：证据 id 不存在 / 跨 incident / 越域（+ 可见域阳性对照）
- finding 必带 `evidence_id`（结构级）；假设态变更（supported/refuted）必带证据（函数级）
- 分派校验：合法计划通过（阳性对照）/ `tool_hints` 越权降级 / 四类结构故障（超时·解析失败·重复 task_id·空列表）
  降级=**默认三分派 A/B/E**（v1.4 判据字面；v1.17 五域是"正常 planner 路径"的能力口径）
- 补查契约：`FollowupRequest` ⛔ 无工具扩张（extra 字段直接非法）+ 域/缺口校验
- 状态冻结清单：`OpsDiagnosisState` 字段集（05 §2）与 H1–H5 归属（05 §4）

🔴 批级变异（收口脚本执行、留 sha256 回读）：**刀A** 摘证据闸的 incident 归属检查 ⇒ 跨 incident 格恰红；
  **刀B** 摘 `tool_hints` 子集检查 ⇒ 越权降级格恰红。
真库档（`MALL_OPS_TEST_MYSQL`）与图/CLI 判据按卡分给 MO-M5c~e，本文件后续子批追加。
"""

from __future__ import annotations

import asyncio
import datetime as dt
import decimal
import inspect
import json
import os
import re
import threading
import time
import uuid

import pymysql
import pytest
from pydantic import ValidationError

from app import db_ops, ops_events, ops_state
from app.agents import ops_diagnosis, ops_investigators
from app.tools import ops_tools
from jobs import ops_diagnose as ops_job

# ---------------------------------------------------------------------------
# 夹具：证据索引（不可变引用；91/92 属 incident 7，93 属 incident 8=跨 incident 样本）
# ---------------------------------------------------------------------------

INDEX = {
    91: ops_state.EvidenceRef(id=91, incident_id=7, domain="A"),
    92: ops_state.EvidenceRef(id=92, incident_id=7, domain="B"),
    93: ops_state.EvidenceRef(id=93, incident_id=8, domain="A"),
}

#: 测试用域→工具白名单（真注册表在 MO-M5b 的 ops_tools 里；本层只吃"注入的映射"）
TOOLS = {
    "A": frozenset({"db_readonly", "order_timeline"}),
    "B": frozenset({"active_pay_query", "db_readonly"}),
    "E": frozenset({"db_readonly"}),
}


def task(domain: str, *, task_id: str | None = None, hints: list[str] | None = None) -> dict:
    """造一条 TaskSpec 的字段包（给 decide_dispatch 用）。"""
    return {"task_id": task_id or f"{domain.lower()}-investigation", "domain": domain,
            "objective": "核验", "tool_hints": hints or []}


# ---------------------------------------------------------------------------
# 状态与冻结清单
# ---------------------------------------------------------------------------

def test_state_fields_are_frozen():
    """05 §2 的 13 个字段 = 全部且仅有；新增字段必须回写 05（防共享状态长出第二套语义）。"""
    fields = set(ops_state.OpsDiagnosisState.__annotations__)
    assert fields == {
        "incident", "task_plan", "tasks", "investigations", "evidence", "hypotheses",
        "messages", "agents", "rounds", "diagnosis", "plan_draft", "tool_calls", "run_id",
    }


def test_scenario_a_hypothesis_ownership_is_frozen():
    """H1–H5 归属与 05 §4 逐格一致（H1/H2 消息链路、H3/H5 订单、H4 支付）。"""
    assert ops_state.SCENARIO_A_HYPOTHESES == {
        "H1": "E", "H2": "E", "H3": "A", "H4": "B", "H5": "A",
    }
    assert ops_state.ALL_DOMAINS == ("A", "B", "C", "D", "E")
    assert ops_state.DEFAULT_DISPATCH_DOMAINS == ("A", "B", "E")


# ---------------------------------------------------------------------------
# 结构化输出（05 §5）
# ---------------------------------------------------------------------------

def test_coordinator_plan_parses_prompt_shaped_tasks_without_rationale():
    """协调器按**提示词契约**给的形状（只有 `tasks`）必须能解析 —— 不许因缺 `rationale` 整单降级。

    一手（MO-M8-D4b 探针，10/10 案同一错）：`COORDINATOR_SYSTEM`
    （`app/agents/ops_diagnosis.py:43-51`）的输出契约只示范 `{"tasks":[...]}`，从不要求 `rationale`；
    而 `TaskPlan.rationale` 原为**必需** ⇒ 模型老老实实照提示词输出，反而 10/10 `parse_failed`、
    整单降级默认三分派（M8-D2/D3d 的「多 Agent」读数因此名不副实）。
    """
    raw = '{"tasks":[{"task_id":"A-1","domain":"A","objective":"查订单","tool_hints":[]}]}'
    plan = ops_diagnosis._parse_task_plan(raw)
    assert plan is not None, "提示词形状的 TaskPlan 被整份拒了（rationale 缺失不应致拒）"
    assert plan.rationale == "" and [t.task_id for t in plan.tasks] == ["A-1"]
    assert ops_state.decide_dispatch(plan, allowed_tools=TOOLS).degraded is False
    # 给了 rationale 就照留（⛔ 不要把模型写的理由吞掉）
    kept = ops_diagnosis._parse_task_plan('{"tasks":[],"rationale":"已覆盖"}')
    assert kept is not None and kept.rationale == "已覆盖"


def test_structured_outputs_forbid_extra_and_bind_domain_codes():
    """extra='forbid' + 五域 Literal + risk_hint 值域：模型多写字段/写错域，进 State 前当场拒。"""
    with pytest.raises(ValidationError):
        ops_state.TaskPlan(tasks=[task("A")], rationale="r", surprise="x")
    with pytest.raises(ValidationError):
        ops_state.TaskSpec(**task("X"))  # 域必须是 A~E 五码
    with pytest.raises(ValidationError):
        ops_state.OpsDiagnosis(incident_type="PAY_ORDER_MISMATCH", hypotheses=[], missing_evidence=[],
                               recommended_action=None, risk_hint="L9", confidence=0.5)
    with pytest.raises(ValidationError):
        ops_state.OpsDiagnosis(incident_type="PAY_ORDER_MISMATCH", hypotheses=[], missing_evidence=[],
                               recommended_action=None, risk_hint="L2", confidence=1.5)  # 0~1


def test_investigation_result_shape_and_finding_requires_evidence_field():
    """findings 的每一条必须带 evidence_ids（结构级 min_length=1）；unresolved/missing_evidence 在位。"""
    ok = ops_state.InvestigationResult(domain="A", findings=[
        ops_state.Finding(statement="订单仍待支付", evidence_ids=[91], confidence_note="读数为据")],
        unresolved=[], missing_evidence=[])
    assert ok.domain == "A"
    with pytest.raises(ValidationError):
        ops_state.Finding(statement="无据断言", evidence_ids=[])
    with pytest.raises(ValidationError):
        ops_state.InvestigationResult(domain="order", findings=[])  # 域码必须 A~E 五码


def test_handoff_message_serializes_from_alias_and_restricts_kind():
    """`from` 是前端/落库的键（04 §A3）；kind 只许 dispatch/result/followup/note。"""
    msg = ops_state.HandoffMessage(from_="coordinator", to="order", task_id="order-investigation",
                                   kind="dispatch", summary="派单")
    dumped = msg.model_dump(by_alias=True)
    assert dumped["from"] == "coordinator" and "from_" not in dumped
    with pytest.raises(ValidationError):
        ops_state.HandoffMessage(from_="order", to="coordinator", task_id="t", kind="chat", summary="…")


# ---------------------------------------------------------------------------
# 证据闸（三拒绝 + 阳性对照）
# ---------------------------------------------------------------------------

def test_evidence_gate_passes_visible_ids_positive_control():
    """阳性对照：合法与否由"三拒绝"分开证——先证闸对合法输入放行（防三条拒绝恒真）。"""
    ops_state.assert_evidence_ids([91, 92], index=INDEX, incident_id=7,
                                  visible_domains=frozenset({"A", "B"}))
    ops_state.assert_evidence_ids([], index=INDEX, incident_id=7, visible_domains=frozenset({"A"}))


def test_evidence_gate_rejects_unknown_id():
    with pytest.raises(ops_state.EvidenceGateViolation) as e:
        ops_state.assert_evidence_ids([99], index=INDEX, incident_id=7, visible_domains=frozenset({"A"}))
    assert "99" in str(e.value)


def test_evidence_gate_rejects_cross_incident_id():
    """93 存在但属于 incident 8 ⇒ 断言针对 incident 7 时必拒。"""
    with pytest.raises(ops_state.EvidenceGateViolation) as e:
        ops_state.assert_evidence_ids([93], index=INDEX, incident_id=7, visible_domains=frozenset({"A"}))
    assert "incident" in str(e.value)


def test_evidence_gate_rejects_cross_domain_id():
    """92 存在且同 incident，但属支付域（B）——订单 Agent（可见 {A}）引用即越域必拒。"""
    with pytest.raises(ops_state.EvidenceGateViolation) as e:
        ops_state.assert_evidence_ids([92], index=INDEX, incident_id=7, visible_domains=frozenset({"A"}))
    assert "域" in str(e.value)


def test_validate_investigation_result_applies_gate_to_every_finding():
    """逐条 finding 过闸：合法整体通过；任一条引用越域 id ⇒ 整份结果拒。"""
    good = ops_state.InvestigationResult(domain="B", findings=[
        ops_state.Finding(statement="查单 SUCCESS", evidence_ids=[92], confidence_note="")], 
        unresolved=[], missing_evidence=[])
    ops_state.validate_investigation_result(good, index=INDEX, incident_id=7,
                                            visible_domains=frozenset({"B"}))
    bad = good.model_copy(update={"findings": [
        ops_state.Finding(statement="引订单域读数", evidence_ids=[91], confidence_note="")]})
    with pytest.raises(ops_state.EvidenceGateViolation) as e:
        ops_state.validate_investigation_result(bad, index=INDEX, incident_id=7,
                                                visible_domains=frozenset({"B"}))
    assert "finding" in str(e.value)


def test_hypothesis_state_change_requires_evidence():
    """supported⇒≥1 支持证据、refuted⇒≥1 反向证据且一律过三拒绝；unknown 允许空但引用的证据仍须合法。"""
    ok = ops_state.HypothesisVerdict(id="H4", statement="金额不一致", owner="B", state="supported",
                                     supporting_evidence_ids=[92], contradicting_evidence_ids=[], why="")
    ops_state.validate_hypothesis_verdict(ok, index=INDEX, incident_id=7,
                                          visible_domains=frozenset({"A", "B"}))
    with pytest.raises(ops_state.EvidenceGateViolation):
        ops_state.validate_hypothesis_verdict(
            ok.model_copy(update={"supporting_evidence_ids": []}), index=INDEX, incident_id=7,
            visible_domains=frozenset({"A", "B"}))
    with pytest.raises(ops_state.EvidenceGateViolation):
        ops_state.validate_hypothesis_verdict(
            ops_state.HypothesisVerdict(id="H3", statement="回滚", owner="A", state="refuted",
                                        supporting_evidence_ids=[], contradicting_evidence_ids=[], why=""), 
            index=INDEX, incident_id=7, visible_domains=frozenset({"A"}))
    # unknown 允许空清单（证据枯竭是合法终态）
    ops_state.validate_hypothesis_verdict(
        ops_state.HypothesisVerdict(id="H2", statement="验签拒绝", owner="E", state="unknown",
                                    supporting_evidence_ids=[], contradicting_evidence_ids=[], why=""),
        index=INDEX, incident_id=7, visible_domains=frozenset({"E"}))


# ---------------------------------------------------------------------------
# 分派校验与降级（v1.4 四类故障 + 越权）
# ---------------------------------------------------------------------------

def test_dispatch_accepts_legal_planner_plan():
    """阳性对照：合法 TaskPlan（域在注册集、tool_hints ⊆ 域白名单、task_id 唯一）原样通过。"""
    plan = ops_state.TaskPlan(tasks=[
        ops_state.TaskSpec(**task("A", hints=["order_timeline"])),
        ops_state.TaskSpec(**task("B", hints=["active_pay_query"]))], rationale="r")
    decision = ops_state.decide_dispatch(plan, allowed_tools=TOOLS)
    assert decision.degraded is False and decision.reason is None
    assert [t.task_id for t in decision.tasks] == [t.task_id for t in plan.tasks]


def test_dispatch_rejects_tool_overreach_and_degrades_to_default_three():
    """越权 TaskPlan（订单域标了支付工具）⇒ 整单被拒 + 降级默认三分派（A/B/E）+ 记原因。"""
    plan = ops_state.TaskPlan(tasks=[
        ops_state.TaskSpec(**task("A", hints=["active_pay_query"]))], rationale="越权")
    decision = ops_state.decide_dispatch(plan, allowed_tools=TOOLS)
    assert decision.degraded is True
    assert "overreach" in (decision.reason or "")
    assert [t.domain for t in decision.tasks] == ["A", "B", "E"]
    assert all(t.tool_hints == [] for t in decision.tasks)
    # 域不在注册集同样拒（"C" 是合法域码但不在本表）
    decision2 = ops_state.decide_dispatch(
        ops_state.TaskPlan(tasks=[ops_state.TaskSpec(**task("C"))], rationale="r"), allowed_tools=TOOLS)
    assert decision2.degraded is True


def test_four_structural_failures_degrade_to_default_three():
    """四类结构故障（超时/解析失败/重复 task_id/空列表）⇒ 一律默认三分派且可审计（原因带出）。"""
    assert len(ops_state.DEGRADE_REASONS) == 4
    for reason in ops_state.DEGRADE_REASONS:
        decision = ops_state.decide_dispatch(None, failure=reason, allowed_tools=TOOLS)
        assert decision.degraded is True and decision.reason == reason
        assert [t.domain for t in decision.tasks] == ["A", "B", "E"]
        assert [t.task_id for t in decision.tasks] == ["default-A", "default-B", "default-E"]
    dup = ops_state.TaskPlan(tasks=[
        ops_state.TaskSpec(**task("A", task_id="same")),
        ops_state.TaskSpec(**task("B", task_id="same"))], rationale="r")
    assert ops_state.decide_dispatch(dup, allowed_tools=TOOLS).degraded is True
    empty = ops_state.TaskPlan(tasks=[], rationale="r")
    assert ops_state.decide_dispatch(empty, allowed_tools=TOOLS).degraded is True


def test_followup_request_cannot_carry_tools_and_validates_domain():
    """补查契约：FollowupRequest 结构上放不下工具（⛔ 无工具扩张）；域未注册/缺口清单空 ⇒ 拒。"""
    with pytest.raises(ValidationError):
        ops_state.FollowupRequest(domain="B", missing_evidence_kinds=["channel_query"], questions=[],
                                  reason="r", tools=["db_readonly"])  # 多写 tools 当场非法
    ok = ops_state.FollowupRequest(domain="B", missing_evidence_kinds=["channel_query"],
                                   questions=["查单结果？"], reason="需要通道读数")
    ops_state.validate_followup_request(ok, allowed_tools=TOOLS)
    with pytest.raises(ops_state.FollowupViolation):
        ops_state.validate_followup_request(
            ok.model_copy(update={"domain": "D"}), allowed_tools=TOOLS)  # 未注册域
    with pytest.raises(ops_state.FollowupViolation):
        ops_state.validate_followup_request(
            ok.model_copy(update={"missing_evidence_kinds": []}), allowed_tools=TOOLS)


# ---------------------------------------------------------------------------
# 并行分支的状态合并（Send 扇出：各调查节点只更新自己那条任务）
# ---------------------------------------------------------------------------

def test_merge_tasks_keeps_sibling_updates_from_parallel_branches():
    """并行扇出语义：两调查节点各自把 status 推向 done 时，⛔ 不得互相覆盖另一条任务。"""
    left = [{"task_id": "order-investigation", "status": "running"},
            {"task_id": "payment-investigation", "status": "pending"}]
    right = [{"task_id": "payment-investigation", "status": "done"}]
    merged = ops_state.merge_tasks(left, right)
    assert merged == [{"task_id": "order-investigation", "status": "running"},
                      {"task_id": "payment-investigation", "status": "done"}]
    assert ops_state.merge_tasks([], [{"task_id": "x", "status": "running"}]) == \
        [{"task_id": "x", "status": "running"}]


# ===========================================================================
# MO-M5b：事件层（ops_events）——04 §C1 词表构造器 + 单写者
# ===========================================================================

C1_EVENT_TYPES = {
    "run_queued", "agent.started", "agent.handoff", "tool.completed", "evidence.added",
    "agent.message", "agent.completed", "agent.failed", "hypothesis_updated",
    "evidence_collected", "node_started", "node_completed", "diagnosis_completed",
    "repair_plan_created", "run_cancelled", "run_failed", "heartbeat",
}


def test_event_constructor_vocabulary_is_frozen_to_c1():
    """§C1 词表逐型都要有构造器，且不多不少（新增事件必须回写 §C1 再进注册表）。"""
    built = {
        ops_events.run_queued(7)["event"],
        ops_events.agent_started(7, "order", "INVESTIGATOR", "order-investigation")["event"],
        ops_events.agent_handoff(7, "coordinator", "order", "order-investigation", "核验订单")["event"],
        ops_events.tool_completed(7, "order", "order_timeline", "status=0", 420)["event"],
        ops_events.evidence_added(7, "order", 91, "DB_SNAPSHOT", "订单仍待支付", "AUTHORITATIVE")["event"],
        ops_events.agent_message(7, "order", "coordinator", "order-investigation", "result", "完成")["event"],
        ops_events.agent_completed(7, "order", "DONE", "核验完成")["event"],
        ops_events.agent_failed(7, "payment", "CHANNEL_UNAVAILABLE")["event"],
        ops_events.hypothesis_updated(7, "H1", "refuted", "无消费记录")["event"],
        ops_events.evidence_collected(7, 91, "EXTERNAL_API", "查单 SUCCESS", "AUTHORITATIVE")["event"],
        ops_events.node_started(7, "load_incident")["event"],
        ops_events.node_completed(7, "load_incident")["event"],
        ops_events.diagnosis_completed(7, 0.82, ["H4"], ["channel_query"])["event"],
        ops_events.repair_plan_created(7, 88, "reconcile_order_payment", 2)["event"],
        ops_events.run_cancelled(7, "user")["event"],
        ops_events.run_failed(7, "CHANNEL_UNAVAILABLE")["event"],
        ops_events.heartbeat(7)["event"],
    }
    assert built == C1_EVENT_TYPES
    assert set(ops_events.EVENT_TYPES) == C1_EVENT_TYPES


def test_event_payload_keys_follow_c1_camel_case():
    """data 键名照 §C1 逐字（camelCase）；⛔ seq/ts 不在构造器盖章（单写者统一盖）。"""
    assert ops_events.run_queued(7)["data"] == {"runId": 7}
    assert ops_events.agent_started(7, "order", "INVESTIGATOR", "order-investigation")["data"] == \
        {"runId": 7, "agentId": "order", "role": "INVESTIGATOR", "taskId": "order-investigation"}
    assert ops_events.agent_handoff(7, "coordinator", "order", "t1", "核验")["data"] == \
        {"runId": 7, "from": "coordinator", "to": "order", "taskId": "t1", "objective": "核验"}
    assert ops_events.tool_completed(7, "order", "order_timeline", "status=0", 420)["data"] == \
        {"runId": 7, "agentId": "order", "tool": "order_timeline", "digest": "status=0", "ms": 420}
    assert ops_events.hypothesis_updated(7, "H1", "refuted", "无消费记录")["data"] == \
        {"runId": 7, "id": "H1", "state": "refuted", "why": "无消费记录"}
    assert ops_events.repair_plan_created(7, 88, "reconcile_order_payment", 2)["data"] == \
        {"runId": 7, "planId": 88, "action": "reconcile_order_payment", "riskLevel": 2}
    assert ops_events.diagnosis_completed(7, 0.82, ["H4"], ["channel_query"])["data"] == \
        {"runId": 7, "confidence": 0.82, "rootCauseCandidates": ["H4"], "missingEvidence": ["channel_query"]}
    assert "seq" not in ops_events.run_queued(7)["data"]


FIXED_TS = dt.datetime(2026, 10, 15, 18, 30, 0)


def test_event_writer_stamps_seq_ts_and_replays_by_cursor():
    """单写者：落库给 seq → 盖章（seq/ts）→ 进缓冲；replay(since) 只回游标之后（重连补齐用）。"""
    persisted: list = []

    def persist(event: dict) -> int:
        persisted.append(event)
        return len(persisted)

    writer = ops_events.OpsEventWriter(run_id=7, persist=persist, now=lambda: FIXED_TS)
    e1 = writer.append(ops_events.run_queued(7))
    e2 = writer.append(ops_events.agent_started(7, "order", "INVESTIGATOR", "t1"))
    e3 = writer.append(ops_events.agent_completed(7, "order", "DONE", "x"))
    assert [e1["data"]["seq"], e2["data"]["seq"], e3["data"]["seq"]] == [1, 2, 3]
    assert e1["data"]["ts"] == FIXED_TS.isoformat()
    assert len(persisted) == 3  # 先落库
    assert [e["data"]["seq"] for e in writer.replay()] == [1, 2, 3]
    assert [e["data"]["seq"] for e in writer.replay(since_seq=2)] == [3]
    assert writer.replay(since_seq=99) == []


def test_event_writer_persist_failure_is_not_buffered():
    """落库失败 ⇒ 抛且不进缓冲（先落库再推流）；下一发照常。"""
    calls = {"n": 0}

    def persist(event: dict) -> int:
        calls["n"] += 1
        if calls["n"] == 1:
            raise RuntimeError("db down")
        return 1

    writer = ops_events.OpsEventWriter(run_id=7, persist=persist, now=lambda: FIXED_TS)
    with pytest.raises(RuntimeError):
        writer.append(ops_events.run_queued(7))
    assert writer.replay() == []
    writer.append(ops_events.run_queued(7))
    assert len(writer.replay()) == 1


def test_event_writer_refuses_duplicate_seq_loudly():
    """seq 非严格递增（唯一键冲突形状）⇒ 当场抛（v1.6 ⛔ 不静默忽略）。"""

    def persist(event: dict) -> int:
        return 1

    writer = ops_events.OpsEventWriter(run_id=7, persist=persist, now=lambda: FIXED_TS)
    writer.append(ops_events.run_queued(7))
    with pytest.raises(ops_events.EventSeqViolation):
        writer.append(ops_events.run_queued(7))
    assert len(writer.replay()) == 1


def test_event_writer_push_failure_does_not_lose_persisted_event():
    """推流崩 ⇒ ⛔ 不影响已落库事件（重连按游标从缓冲/库重放）。"""

    def persist(event: dict) -> int:
        return 1

    def push(event: dict) -> None:
        raise RuntimeError("sse broken")

    writer = ops_events.OpsEventWriter(run_id=7, persist=persist, now=lambda: FIXED_TS, on_event=push)
    event = writer.append(ops_events.run_queued(7))
    assert event["data"]["seq"] == 1
    assert [e["data"]["seq"] for e in writer.replay()] == [1]


# ===========================================================================
# MO-M5b：工具层（tools/ops_tools）——按域分权 + 输入边界 + 证据落 sink
# ===========================================================================

def test_domain_tool_whitelist_is_frozen_and_isolated():
    """装配期分权：角色→工具名精确白名单（Δ 任一集合都红）；调查域之间工具⛔ 互借。"""
    assert ops_tools.TOOL_WHITELIST["A"] == frozenset(
        {"db_readonly:order_snapshot", "db_readonly:order_history", "order_timeline"})
    assert ops_tools.TOOL_WHITELIST["B"] == frozenset(
        {"db_readonly:payment_facts", "db_readonly:refund_state", "active_pay_query"})
    assert ops_tools.TOOL_WHITELIST["C"] == frozenset(
        {"db_readonly:stock_snapshot", "db_readonly:order_stock_items"})
    assert ops_tools.TOOL_WHITELIST["D"] == frozenset({"db_readonly:return_apply_state"})
    assert ops_tools.TOOL_WHITELIST["E"] == frozenset(
        {"db_readonly:order_history", "db_readonly:es_sync_fail_list", "db_readonly:comment_ai_fail_list",
         "trade_events"})   # MO-D104-7c：台账只读口挂进 E 域（H2 转实的取数路）
    assert ops_tools.TOOL_WHITELIST["analyst"] == frozenset({"search_runbook"})
    assert ops_tools.TOOL_WHITELIST["planner"] == frozenset({"search_runbook"})
    # 隔离负向（阳性对照 = 上面逐集合精确相等：非空且分权）
    assert "active_pay_query" not in ops_tools.TOOL_WHITELIST["A"]
    assert "order_timeline" not in ops_tools.TOOL_WHITELIST["B"]


def test_registry_tool_names_resolve_in_catalog():
    """白名单里的 db_readonly:* 必须指向真实查询模板；其余名字必须在已知工具集内。"""
    catalog = {q.query_id for q in ops_tools.QUERY_CATALOG}
    for role, names in ops_tools.TOOL_WHITELIST.items():
        for name in names:
            if name.startswith("db_readonly:"):
                assert name.split(":", 1)[1] in catalog, (role, name)
            else:
                assert name in {"active_pay_query", "order_timeline", "search_runbook",
                                "trade_events"}, (role, name)


_GRANTED_TABLES = {
    "ops_incident", "ops_incident_evidence", "ops_diagnosis_run", "ops_fault_injection",
    "oms_order", "oms_order_item", "oms_order_operate_history", "oms_order_return_apply",
    "pms_sku_stock", "pms_es_sync_fail_log", "pms_comment_ai_fail_log",
}


def test_query_catalog_is_select_only_on_granted_tables():
    """查询目录纪律（照 test_ops_detect 的授权表规则）：只 SELECT、只碰 G-01..G-11 十一张、参占位符齐。"""
    import re
    for spec in ops_tools.QUERY_CATALOG:
        assert spec.sql.lstrip().upper().startswith("SELECT"), spec.query_id
        for m in re.finditer(r"\bFROM\s+([a-z_]+)|\bJOIN\s+([a-z_]+)", spec.sql, re.I):
            table = (m.group(1) or m.group(2)).lower()
            assert table in _GRANTED_TABLES, f"{spec.query_id} 引用了未授权表 {table}"
        for p in spec.params:
            assert f"%({p})s" in spec.sql, f"{spec.query_id} 的参 {p} 无占位符"


def _sink() -> tuple[list, object]:
    records: list = []
    return records, records.append


async def test_db_tool_validates_params_and_records_evidence_only_on_success():
    records, sink = _sink()
    calls: list = []

    def db_query(sql: str, params: dict) -> list:
        calls.append((sql, dict(params)))
        return [{"id": 11, "status": 0}]

    tools = ops_tools.build_domain_tools("A", db_query=db_query, evidence_sink=sink)
    snap = tools["db_readonly:order_snapshot"]

    ok = await snap({"order_id": 11})
    assert ok["ok"] is True and ok["data"] == [{"id": 11, "status": 0}]
    assert calls and calls[0][1] == {"order_id": 11}
    assert records == [{"domain": "A", "source_type": 1, "reference_id": "order_snapshot",
                        "payload": {"params": {"order_id": 11}, "row_count": 1}}]

    for bad in ({}, {"order_id": "abc"}, {"order_id": 1, "x": 2}, {"order_id": 0}):
        res = await snap(bad)
        assert res["ok"] is False and res["reason"].startswith("invalid-params"), bad
    assert len(records) == 1  # 失败不落证据

    hist = tools["db_readonly:order_history"]
    assert (await hist({"order_id": 1, "limit": 500}))["ok"] is False
    assert (await hist({"order_id": 1, "limit": 50}))["ok"] is True


async def test_db_tool_fails_soft_when_dep_absent_or_raises():
    def db_query(sql: str, params: dict) -> list:
        raise RuntimeError("boom")

    tools = ops_tools.build_domain_tools("A", db_query=db_query)
    res = await tools["db_readonly:order_snapshot"]({"order_id": 1})
    assert res["ok"] is False and res["reason"] == "db-error:RuntimeError"
    bare = ops_tools.build_domain_tools("A")  # 依赖没配 ⇒ 信封降级（⛔ 不抛）
    res2 = await bare["db_readonly:order_snapshot"]({"order_id": 1})
    assert res2["ok"] is False and res2["reason"] == "db-not-configured"


async def test_pay_query_and_timeline_validate_and_pass_through():
    seen: dict = {}

    async def pay_query(order_sn: str) -> dict:
        seen["sn"] = order_sn
        return {"ok": True, "data": {"trade_status": "TRADE_SUCCESS"}}

    async def timeline(order_id: int) -> dict:
        raise RuntimeError("portal down")

    b = ops_tools.build_domain_tools("B", pay_query=pay_query)
    ok = await b["active_pay_query"]({"order_sn": "SO-1"})
    assert ok["ok"] is True and ok["data"]["trade_status"] == "TRADE_SUCCESS" and seen["sn"] == "SO-1"
    empty = await b["active_pay_query"]({"order_sn": "  "})
    assert empty["ok"] is False and empty["reason"].startswith("invalid-params")

    a = ops_tools.build_domain_tools("A", order_timeline=timeline)
    down = await a["order_timeline"]({"order_id": 11})
    assert down["ok"] is False and down["reason"] == "read-error:RuntimeError"
    bad = await a["order_timeline"]({"order_id": 0})
    assert bad["ok"] is False and bad["reason"].startswith("invalid-params")


async def test_search_runbook_word_overlap_gate():
    """手册检索 = 背景知识；词面证据闸复用 faq 的 has_evidence（无据不许引用）。"""

    class FakeSearch:
        async def search_texts(self, query: str, index: str, top_k: int = 3) -> list:
            assert index == "ai_ops_runbook"
            return [{"id": 1, "text": "支付回调丢失时先查通道状态再核对本地账", "score": 0.9}]

    tools = ops_tools.build_domain_tools("analyst", runbook_search=FakeSearch())
    hit = await tools["search_runbook"]({"query": "支付回调丢失怎么查"})
    assert hit["ok"] is True and hit["data"]["text"].startswith("支付回调丢失")
    miss = await tools["search_runbook"]({"query": "以旧换新政策"})
    assert miss["ok"] is False and miss["reason"] == "no-evidence"
    bare = ops_tools.build_domain_tools("analyst")
    none = await bare["search_runbook"]({"query": "x"})
    assert none["ok"] is False and none["reason"] == "search-not-configured"


def test_build_domain_tools_only_whitelisted_and_rejects_unknown_role():
    tools = ops_tools.build_domain_tools("A", db_query=lambda sql, params: [])
    assert set(tools) == {"db_readonly:order_snapshot", "db_readonly:order_history", "order_timeline"}
    with pytest.raises(ValueError):
        ops_tools.build_domain_tools("X")


# ===========================================================================
# MO-M5c1：五域调查员运行时（ops_investigators）——两相循环：工具请求→注入执行→结构化终稿
# ===========================================================================

def _incident() -> dict:
    return {"incident_no": "INC-20261015-IT", "type": "PAY_ORDER_MISMATCH", "severity": 2,
            "title": "支付迟到", "order_sn": "SO-IT-1", "order_id": 11, "member_phone": "13800000000",
            "raw": {"secret": "不该发给模型"}}


def _task(domain: str = "A") -> ops_state.TaskSpec:
    return ops_state.TaskSpec(task_id="a-investigation", domain=domain, objective="核验订单与支付事实",
                              tool_hints=[])


def _index_with(evid: int = 91, domain: str = "A", incident_id: int = 7) -> dict:
    return {evid: ops_state.EvidenceRef(id=evid, incident_id=incident_id, domain=domain)}


class SeqExecutor:
    """假 LLM 执行器：按序吐响应、记录每次 messages（注入缝=与 LlmStream.stream_text 同形）。"""

    def __init__(self, responses: list[str]) -> None:
        self.responses = list(responses)
        self.calls: list[list[dict]] = []

    async def __call__(self, messages: list[dict]) -> str:
        self.calls.append(messages)
        if not self.responses:
            raise AssertionError("executor 被多调了一次（响应不够）")
        return self.responses.pop(0)


_FINAL_A = (
    '{"domain":"A","findings":[{"statement":"订单仍待支付","evidence_ids":[91],"confidence_note":""}],'
    '"unresolved":[],"missing_evidence":[]}'
)


async def test_investigator_positive_tool_loop():
    """正案：第一相给工具请求 → 注入执行 → 第二相出结构化终稿；工具结果与调用都回到信封。"""
    calls = []

    def db_query(sql: str, params: dict) -> list:
        calls.append(dict(params))
        return [{"id": 11, "status": 0}]

    sink_records: list = []
    tools = ops_tools.build_domain_tools("A", db_query=db_query, evidence_sink=sink_records.append)
    executor = SeqExecutor(['{"tool_requests":[{"tool":"db_readonly:order_snapshot","params":{"order_id":11}}]}',
                            _FINAL_A])
    result = await ops_investigators.run_investigator(
        "A", incident=_incident(), task=_task(), executor=executor, tools=tools,
        index=_index_with(), incident_id=7)
    assert result["ok"] is True and result["result"].domain == "A"
    assert result["result"].findings[0].evidence_ids == [91]
    assert calls == [{"order_id": 11}]                      # 工具真被执行（注入件）
    assert result["tool_results"][0]["tool"] == "db_readonly:order_snapshot"
    assert result["tool_results"][0]["ok"] is True
    assert len(executor.calls) == 2                          # 两相各一发


async def test_investigator_accepts_direct_final_result():
    """第一相直接给终稿（不调工具）⇒ 只一发、照常过闸。"""
    executor = SeqExecutor([_FINAL_A])
    result = await ops_investigators.run_investigator(
        "A", incident=_incident(), task=_task(), executor=executor,
        tools=ops_tools.build_domain_tools("A"), index=_index_with(), incident_id=7)
    assert result["ok"] is True and len(executor.calls) == 1


async def test_investigator_drops_non_whitelisted_tool_requests():
    """越权工具请求**整条丢弃**（⛔ 不执行、不进 tool_results），其余照跑。"""
    seen_tools: list = []

    def db_query(sql: str, params: dict) -> list:
        seen_tools.append("db_readonly:order_snapshot")
        return [{"id": 11}]

    tools = ops_tools.build_domain_tools("A", db_query=db_query)
    executor = SeqExecutor([
        '{"tool_requests":[{"tool":"active_pay_query","params":{"order_sn":"SO-IT-1"}},'
        '{"tool":"db_readonly:order_snapshot","params":{"order_id":11}}]}',
        _FINAL_A])
    result = await ops_investigators.run_investigator(
        "A", incident=_incident(), task=_task(), executor=executor, tools=tools,
        index=_index_with(), incident_id=7)
    assert result["ok"] is True
    names = [r["tool"] for r in result["tool_results"]]
    assert names == ["db_readonly:order_snapshot"]          # 越权那条连尝试都没有
    assert seen_tools == ["db_readonly:order_snapshot"]


async def test_investigator_rejects_out_of_scope_evidence():
    """终稿引用的证据 id 不过三拒绝（越域/不存在/跨 incident）⇒ 该域整体 failed。"""
    executor = SeqExecutor(['{"tool_requests":[]}', _FINAL_A])
    result = await ops_investigators.run_investigator(
        "A", incident=_incident(), task=_task(), executor=executor,
        tools=ops_tools.build_domain_tools("A"),
        index={91: ops_state.EvidenceRef(id=91, incident_id=7, domain="B")}, incident_id=7)
    assert result["ok"] is False and result["reason"].startswith("evidence-gate")


async def test_investigator_rejects_domain_mismatch():
    """终稿的 domain 与运行时域不符（跨域串证据的入口）⇒ 拒。"""
    wrong = _FINAL_A.replace('"domain":"A"', '"domain":"B"')
    executor = SeqExecutor(['{"tool_requests":[]}', wrong])
    result = await ops_investigators.run_investigator(
        "A", incident=_incident(), task=_task(), executor=executor,
        tools=ops_tools.build_domain_tools("A"), index=_index_with(), incident_id=7)
    assert result["ok"] is False and result["reason"].startswith("domain-mismatch")


async def test_investigator_invalid_output_fails_domain():
    """终稿抠不出合法 JSON / 过不了 Pydantic ⇒ 该域 failed（⛔ 不硬编结果）。"""
    executor = SeqExecutor(['{"tool_requests":[]}', "今天天气不错，没有 JSON"])
    result = await ops_investigators.run_investigator(
        "A", incident=_incident(), task=_task(), executor=executor,
        tools=ops_tools.build_domain_tools("A"), index=_index_with(), incident_id=7)
    assert result["ok"] is False and result["reason"].startswith("invalid-output")


async def test_investigator_executor_error_fails_domain():
    """执行器抛错（模型超时等）⇒ 该域 failed（其余域在图上照跑）。"""

    async def boom(messages):
        raise RuntimeError("llm timeout")

    result = await ops_investigators.run_investigator(
        "A", incident=_incident(), task=_task(), executor=boom,
        tools=ops_tools.build_domain_tools("A"), index=_index_with(), incident_id=7)
    assert result["ok"] is False and result["reason"] == "executor-error:RuntimeError"


async def test_investigator_prompt_minimizes_incident_fields():
    """数据最小化（05 §9）：进模型的话术只含白名单字段，敏感/无关字段⛔ 不出门。"""
    executor = SeqExecutor(['{"tool_requests":[]}', _FINAL_A])
    await ops_investigators.run_investigator(
        "A", incident=_incident(), task=_task(), executor=executor,
        tools=ops_tools.build_domain_tools("A"), index=_index_with(), incident_id=7)
    text = "\n".join(m["content"] for m in executor.calls[0])
    assert "PAY_ORDER_MISMATCH" in text and "SO-IT-1" in text and "核验订单与支付事实" in text
    assert "db_readonly:order_snapshot" in text              # 本域工具清单可见
    assert "active_pay_query" not in text                    # 越域工具名⛔ 不出现
    assert "13800000000" not in text and "不该发给模型" not in text


def test_investigator_unknown_domain_raises():
    with pytest.raises(ValueError):
        import asyncio
        asyncio.run(ops_investigators.run_investigator(
            "X", incident=_incident(), task=_task(), executor=SeqExecutor([]),
            tools={}, index={}, incident_id=7))


async def test_investigator_caps_tool_requests():
    """工具请求数硬上限（每域 ≤ MAX_TOOL_REQUESTS 条），超出的丢弃并计数。"""
    req = '{"tool":"db_readonly:order_snapshot","params":{"order_id":11}}'
    many = "{\"tool_requests\":[" + ",".join([req] * 8) + "]}"
    calls: list = []

    def db_query(sql: str, params: dict) -> list:
        calls.append(1)
        return [{"id": 11}]

    executor = SeqExecutor([many, _FINAL_A])
    result = await ops_investigators.run_investigator(
        "A", incident=_incident(), task=_task(), executor=executor,
        tools=ops_tools.build_domain_tools("A", db_query=db_query), index=_index_with(), incident_id=7)
    assert result["ok"] is True
    assert len(calls) == ops_investigators.MAX_TOOL_REQUESTS
    assert len(result["tool_results"]) == ops_investigators.MAX_TOOL_REQUESTS


# ===========================================================================
# MO-M5c2：图装配（ops_diagnosis）——load_incident → coordinate →（Send 扇出）→ analyze → plan_draft
# ===========================================================================

_INC_G1 = {"id": 7, "incident_no": "INC-20261015-G1", "type": "PAY_ORDER_MISMATCH", "severity": 2,
           "title": "支付迟到", "order_sn": "SO-G-1", "order_id": 11, "status": 1}

_ROLE_MARKERS = (
    ("coordinator", "诊断协调器"), ("analyst", "根因分析"), ("planner", "修复规划"),
    ("A", "订单与交易域调查员"), ("B", "支付与资金域调查员"), ("C", "库存与履约域调查员"),
    ("D", "售后与营销域调查员"), ("E", "消息与链路域调查员"),
)


class RoleQueueExecutor:
    """按角色（由系统提示词识别）排队吐响应；条目可为 callable（运行时求值）或 Exception（抛出）。"""

    def __init__(self, queues: dict) -> None:
        self.queues = {k: list(v) for k, v in queues.items()}
        self.calls: list[str] = []
        self.messages: list[tuple[str, list[dict]]] = []   # (角色, 那一发的 messages)；判据查话术内容用

    async def __call__(self, messages):
        system = messages[0]["content"]
        role = next((r for r, marker in _ROLE_MARKERS if marker in system), "?")
        self.calls.append(role)
        self.messages.append((role, messages))
        queue = self.queues.get(role)
        if not queue:
            raise AssertionError(f"角色 {role} 无更多响应（calls={self.calls}）")
        item = queue.pop(0)
        if isinstance(item, Exception):
            raise item
        result = item() if callable(item) else item
        if inspect.isawaitable(result):
            result = await result
        return result


def _coord_plan(*tasks) -> str:
    return json.dumps({"tasks": list(tasks), "rationale": "IT"}, ensure_ascii=False)


def _g_task(task_id: str, domain: str, hints=None) -> dict:
    return {"task_id": task_id, "domain": domain, "objective": f"{domain} 域核验", "tool_hints": hints or []}


def _req(*pairs) -> str:
    return json.dumps({"tool_requests": [{"tool": tool, "params": params} for tool, params in pairs]},
                      ensure_ascii=False)


def _final_doc(domain: str, evid: int) -> str:
    return json.dumps({"domain": domain, "findings": [
        {"statement": f"{domain} 域发现", "evidence_ids": [evid], "confidence_note": ""}],
        "unresolved": [], "missing_evidence": []}, ensure_ascii=False)


def _hyp_doc(*, hypotheses, followup=None, action="reconcile_order_payment", confidence=0.8) -> str:
    doc = {"incident_type": "PAY_ORDER_MISMATCH", "hypotheses": list(hypotheses), "missing_evidence": [],
           "recommended_action": action, "recommended_params": {"order_id": 11} if action else {},
           "risk_hint": "L2", "confidence": confidence}
    if followup is not None:
        doc["followup_request"] = followup
    return json.dumps(doc, ensure_ascii=False)


def _hyp(hid: str, state: str, ids: list, *, why: str = "IT") -> dict:
    return {"id": hid, "statement": f"{hid} 陈述", "owner": "A", "state": state,
            "supporting_evidence_ids": ids if state == "supported" else [],
            "contradicting_evidence_ids": ids if state == "refuted" else [], "why": why}


class _Harness:
    """一套图工装：证据账 + 按角色排队假执行器 + 可观察的 tools_for + 装配好的图。"""

    def __init__(self, queues: dict, *, log=None, allowed_actions=("reconcile_order_payment",),
                 load_incident=None, events=None, incident=None, action_params=None):
        self.incident = dict(incident or _INC_G1)
        self.log = log or ops_diagnosis.EvidenceLog(incident_id=7)
        self.executor = RoleQueueExecutor(queues)
        self.tools_calls: list = []

        async def pay_query(order_sn):
            return {"ok": True, "data": {"trade_status": "TRADE_SUCCESS"}}

        async def timeline(order_id):
            return {"ok": True, "data": {"history": []}}

        def tools_for(domain):
            self.tools_calls.append(domain)
            return ops_tools.build_domain_tools(
                domain, db_query=lambda sql, params: [{"id": 11, "status": 0}],
                pay_query=pay_query, order_timeline=timeline, evidence_sink=self.log.sink)

        self.graph = ops_diagnosis.build_diagnosis_graph(
            run_id=1, incident_id=7, executor=self.executor,
            load_incident=load_incident or (lambda run_id: dict(self.incident)),
            tools_for=tools_for, allowed_actions=allowed_actions,
            evidence_log=self.log, events=events, action_params=action_params)

    async def run(self) -> dict:
        return await self.graph.ainvoke({"run_id": 1})


async def test_graph_happy_path_full_chain():
    """正案全链：派单 A/E → 两域调查 → 根因（带证假设）→ 修复计划（白名单动作）。"""
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A", ["order_timeline"]), _g_task("e-inv", "E"))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})),
              lambda: _final_doc("A", log.ids_for("A")[0])],
        "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})),
              lambda: _final_doc("E", log.ids_for("E")[0])],
        "analyst": [lambda: _hyp_doc(hypotheses=[_hyp("H4", "supported", [log.ids_for("A")[0]])])],
        "planner": [json.dumps({"action": "reconcile_order_payment", "params": {"order_id": 11}, "reason": "补记"})],
    }, log=log)
    final = await h.run()
    assert final["incident"]["id"] == 7
    assert {t["task_id"]: t["status"] for t in final["tasks"]} == {"a-inv": "done", "e-inv": "done"}
    assert {i["domain"] for i in final["investigations"]} == {"A", "E"}
    assert final["diagnosis"]["confidence"] == 0.8
    assert final["plan_draft"]["action"] == "reconcile_order_payment"
    assert final.get("rounds", 0) == 0
    assert not any("分派降级" in m["summary"] for m in final["messages"])   # 阳性对照：没走降级


async def test_graph_overreach_plan_degrades_to_default_three():
    """越权 TaskPlan（订单域标支付工具）⇒ 默认三分派 A/B/E + 可审计 note。"""
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A", ["active_pay_query"]))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})), lambda: _final_doc("A", log.ids_for("A")[0])],
        "B": [_req(("db_readonly:payment_facts", {"order_id": 11})), lambda: _final_doc("B", log.ids_for("B")[0])],
        "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})), lambda: _final_doc("E", log.ids_for("E")[0])],
        "analyst": [_hyp_doc(hypotheses=[])],
        "planner": [json.dumps({"action": None, "params": {}})],
    }, log=log)
    final = await h.run()
    assert sorted(t["task_id"] for t in final["tasks"]) == ["default-A", "default-B", "default-E"]
    notes = [m for m in final["messages"] if m["kind"] == "note" and "分派降级" in m["summary"]]
    assert notes and "overreach" in notes[0]["summary"]


async def test_graph_coordinator_failure_degrades_both_shapes():
    """解析失败与执行器超时两形状 ⇒ 一律默认三分派（原因可审计）。"""
    for queues_coord, expect in ((["黄页目录"], "parse_failed"), ([TimeoutError("llm")], "timeout")):
        log = ops_diagnosis.EvidenceLog(incident_id=7)
        h = _Harness({
            "coordinator": list(queues_coord),
            "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})), lambda: _final_doc("A", log.ids_for("A")[0])],
            "B": [_req(("db_readonly:payment_facts", {"order_id": 11})), lambda: _final_doc("B", log.ids_for("B")[0])],
            "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})), lambda: _final_doc("E", log.ids_for("E")[0])],
            "analyst": [_hyp_doc(hypotheses=[])],
            "planner": [json.dumps({"action": None, "params": {}})],
        }, log=log)
        final = await h.run()
        assert sorted(t["domain"] for t in final["tasks"]) == ["A", "B", "E"]
        assert any(expect in m["summary"] for m in final["messages"] if m["kind"] == "note")


async def test_graph_followup_redispatches_only_missing_domain():
    """补查契约：仅重派缺口域（C），rounds=1；A/B/E 不再被派。"""
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A"), _g_task("b-inv", "B"), _g_task("e-inv", "E"))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})), lambda: _final_doc("A", log.ids_for("A")[0])],
        "B": [_req(("db_readonly:payment_facts", {"order_id": 11})), lambda: _final_doc("B", log.ids_for("B")[0])],
        "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})), lambda: _final_doc("E", log.ids_for("E")[0])],
        "C": [_req(("db_readonly:stock_snapshot", {"sku_id": 98})), lambda: _final_doc("C", log.ids_for("C")[0])],
        "analyst": [
            lambda: _hyp_doc(hypotheses=[_hyp("H3", "unknown", [])],
                             followup={"domain": "C", "missing_evidence_kinds": ["stock_delta"],
                                       "questions": ["库存实扣是否到位"], "reason": "缺库存读数"}),
            lambda: _hyp_doc(hypotheses=[_hyp("H3", "supported", [log.ids_for("C")[0]])]),
        ],
        "planner": [json.dumps({"action": None, "params": {}})],
    }, log=log)
    final = await h.run()
    assert final["rounds"] == 1
    assert sorted(h.tools_calls) == ["A", "B", "C", "E"]      # 缺口域只重派 C
    assert "followup-1-C" in {t["task_id"] for t in final["tasks"]}


async def test_graph_followup_capped_at_three_rounds():
    """补查硬上限 3 轮：第 4 次请求被拒 ⇒ 定稿 + `missing_evidence` 打上限标记。"""
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    followup = {"domain": "C", "missing_evidence_kinds": ["stock_delta"],
                "questions": ["再查"], "reason": "还想查"}
    h = _Harness({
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
    final = await h.run()
    assert final["rounds"] == 3
    assert h.tools_calls.count("C") == 3
    assert "followup_rejected_rounds_cap" in final["diagnosis"]["missing_evidence"]


async def test_graph_handoff_pairs_and_evidence_refs_hit():
    """交接完整性：每个已完成任务 dispatch↔result 各一条；终稿引用的证据 id 全在证据账里。"""
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A"), _g_task("e-inv", "E"))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})), lambda: _final_doc("A", log.ids_for("A")[0])],
        "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})), lambda: _final_doc("E", log.ids_for("E")[0])],
        "analyst": [lambda: _hyp_doc(hypotheses=[_hyp("H4", "supported", [log.ids_for("A")[0]])])],
        "planner": [json.dumps({"action": "reconcile_order_payment", "params": {"order_id": 11}, "reason": "x"})],
    }, log=log)
    final = await h.run()
    for task_id in ("a-inv", "e-inv"):
        kinds = [m["kind"] for m in final["messages"] if m["task_id"] == task_id]
        assert kinds.count("dispatch") == 1 and kinds.count("result") == 1, task_id
    cited = {eid for inv in final["investigations"] for f in inv["findings"] for eid in f["evidence_ids"]}
    assert cited and cited <= set(log.rows_by_id())


async def test_graph_downgrades_hallucinated_evidence_to_unknown():
    """证据闸在图上：引不存在证据的 supported 假设被降级为 unknown（阳性对照=带真证的同轮假设保住）。"""
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A"))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})), lambda: _final_doc("A", log.ids_for("A")[0])],
        "analyst": [lambda: _hyp_doc(hypotheses=[
            _hyp("H4", "supported", [999]),                                    # 幻觉证据
            _hyp("H3", "supported", [log.ids_for("A")[0]]),                    # 真证据（阳性对照）
        ])],
        "planner": [json.dumps({"action": None, "params": {}})],
    }, log=log)
    final = await h.run()
    by_id = {v["id"]: v for v in final["diagnosis"]["hypotheses"]}
    assert by_id["H4"]["state"] == "unknown" and "证据闸" in by_id["H4"]["why"]
    assert by_id["H3"]["state"] == "supported"


async def test_graph_plan_draft_guards():
    """计划环节两道确定性闸：动作不在白名单 ⇒ None；分析师没推荐动作 ⇒ 规划师不被调用。"""
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A"))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})), lambda: _final_doc("A", log.ids_for("A")[0])],
        "analyst": [_hyp_doc(hypotheses=[])],
        "planner": [json.dumps({"action": "not_registered", "params": {}, "reason": "x"})],
    }, log=log)
    final = await h.run()
    assert final["plan_draft"] is None

    log2 = ops_diagnosis.EvidenceLog(incident_id=7)
    h2 = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A"))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})), lambda: _final_doc("A", log2.ids_for("A")[0])],
        "analyst": [_hyp_doc(hypotheses=[], action=None)],
        "planner": [],   # 空队列：规划师若被调用会 AssertionError
    }, log=log2)
    final2 = await h2.run()
    assert final2["plan_draft"] is None
    assert "planner" not in h2.executor.calls


async def test_graph_emits_core_events_when_writer_present():
    """事件面（注入写者时）：handoff/completed 随任务、diagnosis_completed 随定稿。"""
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    collected: list = []

    def persist(evt):
        collected.append(evt)
        return len(collected)

    writer = ops_events.OpsEventWriter(run_id=1, persist=persist, now=lambda: FIXED_TS)
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A"), _g_task("e-inv", "E"))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})), lambda: _final_doc("A", log.ids_for("A")[0])],
        "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})), lambda: _final_doc("E", log.ids_for("E")[0])],
        "analyst": [lambda: _hyp_doc(hypotheses=[_hyp("H4", "supported", [log.ids_for("A")[0]])])],
        "planner": [json.dumps({"action": None, "params": {}})],
    }, log=log, events=writer)
    await h.run()
    names = [e["event"] for e in collected]
    assert names.count("agent.handoff") == 2          # 两个任务各一条派单
    assert names.count("agent.completed") == 2
    assert "diagnosis_completed" in names and "hypothesis_updated" in names
    assert all(e["data"]["seq"] >= 1 for e in collected)


async def test_graph_emits_tool_and_evidence_events():
    """🔴 MO-M5t：图必须发射 `tool.completed` / `evidence.added` —— 这是读侧 `/agents`
    `tool_calls` / `evidence_ids` 的**唯一**数据源（此前构造器在、发射点零 ⇒ 两字段结构性恒 0，run 17 现证）。

    三层断言：① 每条真跑的工具恰发一条 `tool.completed`（agentId=域、tool/digest/ms 齐）；
    ② 每条真落库的证据恰发一条 `evidence.added`（与证据账配平、sourceType/trustLevel 齐）；
    ③ 按读侧口径（数 `tool.completed` + 收 `evidence.added`）复算的 A/E 两枚 agent 两字段**均非零**。
    """
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    collected: list = []

    def persist(evt):
        collected.append(evt)
        return len(collected)

    writer = ops_events.OpsEventWriter(run_id=1, persist=persist, now=lambda: FIXED_TS)
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A"), _g_task("e-inv", "E"))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})), lambda: _final_doc("A", log.ids_for("A")[0])],
        "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})), lambda: _final_doc("E", log.ids_for("E")[0])],
        "analyst": [lambda: _hyp_doc(hypotheses=[_hyp("H4", "supported", [log.ids_for("A")[0]])])],
        "planner": [json.dumps({"action": None, "params": {}})],
    }, log=log, events=writer)
    await h.run()

    tool_evts = [e["data"] for e in collected if e["event"] == "tool.completed"]
    evid_evts = [e["data"] for e in collected if e["event"] == "evidence.added"]

    # ① 工具事件：A/E 各一发（正案每域恰调一个工具）
    assert len(tool_evts) == 2, tool_evts
    assert {d["agentId"] for d in tool_evts} == {"A", "E"}
    assert all(d["tool"] and d["digest"] and isinstance(d["ms"], int) and d["ms"] >= 0 for d in tool_evts)

    # ② 证据事件：与真落库证据账**配平**（数量 + 每条的 evidenceId 是真 id + 字段齐）
    real_ids = set(log.rows_by_id())
    assert real_ids and sorted(d["evidenceId"] for d in evid_evts) == sorted(real_ids)
    assert all(d["agentId"] in ("A", "E") and d["sourceType"] in ("DB_SNAPSHOT", "EXTERNAL_API")
               and d["trustLevel"] for d in evid_evts)

    # ③ 读侧口径复算（Java `/agents` 组装逻辑的等价物）：两字段都必须非零（缺口正是"恒 0"）
    read_agents: dict = {}
    for e in collected:
        d = e["data"]
        if e["event"] == "agent.started":
            read_agents.setdefault(d["agentId"], {"tool_calls": 0, "evidence_ids": []})
        elif e["event"] == "tool.completed" and d["agentId"] in read_agents:
            read_agents[d["agentId"]]["tool_calls"] += 1
        elif e["event"] == "evidence.added" and d["agentId"] in read_agents:
            read_agents[d["agentId"]]["evidence_ids"].append(d["evidenceId"])
    assert read_agents["A"]["tool_calls"] >= 1 and read_agents["E"]["tool_calls"] >= 1
    assert read_agents["A"]["evidence_ids"] and read_agents["E"]["evidence_ids"]


async def test_graph_agent_message_events_pair_with_state_messages():
    """消息与事件同源：状态 messages（kind ∈ {result,note,followup}）逐条有恰一条 agent.message 事件配对，
    且 ⛔ 无 kind=dispatch 的 agent.message（dispatch 由 agent.handoff 代表——双发=重复行，M5e-2 裁定）。"""
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    collected: list = []

    def persist(evt):
        collected.append(evt)
        return len(collected)

    writer = ops_events.OpsEventWriter(run_id=1, persist=persist, now=lambda: FIXED_TS)
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A"), _g_task("e-inv", "E"))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})), lambda: _final_doc("A", log.ids_for("A")[0])],
        "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})), lambda: _final_doc("E", log.ids_for("E")[0])],
        "analyst": [lambda: _hyp_doc(hypotheses=[_hyp("H4", "supported", [log.ids_for("A")[0]])])],
        "planner": [json.dumps({"action": None, "params": {}})],
    }, log=log, events=writer)
    final = await h.run()
    emitted = [e["data"] for e in collected if e["event"] == "agent.message"]
    paired = [m for m in final["messages"] if m["kind"] in ("result", "note", "followup")]
    assert len(paired) >= 2                                   # 阳性下限：两条 result 必在
    state_keys = sorted((m["from"], m["to"], m["task_id"], m["kind"], m["summary"]) for m in paired)
    event_keys = sorted((d.get("from"), d.get("to"), d.get("taskId"), d.get("kind"), d.get("summary"))
                        for d in emitted)
    assert state_keys == event_keys                            # 双向配平（⛔ 不是"至少覆盖"）
    assert not [d for d in emitted if d.get("kind") == "dispatch"]


async def test_graph_degrade_note_also_becomes_agent_message_event():
    """降级 note 也在事件流里：分派降级 ⇒ 状态 note 与事件恰一条配对（from/to/taskId 逐字一致）。"""
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    collected: list = []

    def persist(evt):
        collected.append(evt)
        return len(collected)

    writer = ops_events.OpsEventWriter(run_id=1, persist=persist, now=lambda: FIXED_TS)
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A", ["active_pay_query"]))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})), lambda: _final_doc("A", log.ids_for("A")[0])],
        "B": [_req(("db_readonly:payment_facts", {"order_id": 11})), lambda: _final_doc("B", log.ids_for("B")[0])],
        "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})), lambda: _final_doc("E", log.ids_for("E")[0])],
        "analyst": [_hyp_doc(hypotheses=[])],
        "planner": [json.dumps({"action": None, "params": {}})],
    }, log=log, events=writer)
    final = await h.run()
    degrade = [m for m in final["messages"] if m["kind"] == "note" and "分派降级" in m["summary"]]
    assert degrade, "降级 note 未生成（夹具前提）"
    hits = [e["data"] for e in collected if e["event"] == "agent.message"
            and e["data"].get("kind") == "note" and "分派降级" in e["data"].get("summary", "")]
    assert len(hits) == 1                                      # 恰一条配对（⛔ 无重复行）
    assert (hits[0]["from"], hits[0]["to"], hits[0]["taskId"]) == (
        degrade[0]["from"], degrade[0]["to"], degrade[0]["task_id"])


async def test_graph_investigator_gets_only_its_domain_tools():
    """工具隔离在图上：按域装配（tools_for 的实参域）；订单域即使请求支付工具也被丢弃。"""
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A"), _g_task("e-inv", "E"))],
        "A": [_req(("active_pay_query", {"order_sn": "SO-G-1"}),
                   ("db_readonly:order_snapshot", {"order_id": 11})),
              lambda: _final_doc("A", log.ids_for("A")[0])],
        "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})),
              lambda: _final_doc("E", log.ids_for("E")[0])],
        "analyst": [_hyp_doc(hypotheses=[])],
        "planner": [json.dumps({"action": None, "params": {}})],
    }, log=log)
    final = await h.run()
    assert sorted(set(h.tools_calls)) == ["A", "E"]                    # 只按被派域装配
    assert all(c["tool"] != "active_pay_query" for c in final.get("tool_calls", []))


async def test_graph_load_incident_failure_fails_loud():
    """载入 incident 失败 ⇒ 当场抛（fail-loud，⛔ 不拿空 incident 继续跑）。"""
    h = _Harness({"coordinator": []}, load_incident=lambda run_id: None)
    with pytest.raises(RuntimeError):
        await h.run()


async def test_analyst_receives_evidence_content_digest():
    """🔴 MO-M7o（7f-G 甲）：分析节点必须看到证据**内容**（`id → 事实`）**与动作白名单**。

    缺口（端到端 run 11 首次定位）：分析节点原只吃各域 `investigations`（含整数 `evidence_ids`，
    **不含证据内容**）⇒ 通道 `TRADE_SUCCESS` 那条事实就在证据里、分析师却说「未获取支付回调凭证」
    ⇒ 5 假设全 `unknown` ⇒ `recommended_action=null` ⇒ 草稿空。本格钉住「证据内容 + 动作白名单进分析话术」。
    """
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("b-inv", "B"))],
        "B": [_req(("active_pay_query", {"order_sn": "SO-G-1"})),
              lambda: _final_doc("B", log.ids_for("B")[0])],
        "analyst": [lambda: _hyp_doc(hypotheses=[_hyp("H4", "supported", [log.ids_for("B")[0]])])],
        "planner": [json.dumps({"action": None, "params": {}})],
    }, log=log)
    await h.run()
    analyst = [m for r, m in h.executor.messages if r == "analyst"]
    assert analyst, "分析师未被调用（夹具前提）"
    text = "\n".join(m["content"] for m in analyst[0])
    assert "各域调查结果" in text                        # 阳性对照：原有那半仍在
    assert "可用证据" in text                            # 本批新增的证据内容摘要段
    assert "TRADE_SUCCESS" in text                      # 证据**事实**（pay 查单 payload）；原话术不出现
    assert str(log.ids_for("B")[0]) in text             # 证据 id 也在（供 findings 引用）
    assert "可用动作" in text and "reconcile_order_payment" in text   # 动作白名单也下发（原分析师段没有）


async def test_planner_receives_action_params_contract():
    """🔴 MO-M7p（7f-H）：规划师话术必须带**动作参数契约**（否则给空 `params` ⇒ 摘要不可重算 ⇒ 预检卡住）。

    缺口（端到端 run 13 首次定位）：`POST /precheck` 200 但 `passed=false`，唯 `command_digest_computable=false`
    —— 规划师输出 `params={}`，而 `ops_compute_command_digest(planId)` 对空/缺键 params 回 NULL。
    规划师提示词写「action 只能取白名单」，但**动作的参数契约从未下发**（与 7f-G 同族）。
    """
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A"))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})),
              lambda: _final_doc("A", log.ids_for("A")[0])],
        "analyst": [lambda: _hyp_doc(hypotheses=[_hyp("H4", "supported", [log.ids_for("A")[0]])])],
        "planner": [json.dumps({"action": "reconcile_order_payment",
                                "params": {"order_id": 11}, "reason": "x"})],
    }, log=log, action_params={"reconcile_order_payment": [
        {"name": "order_id", "type": "int", "min": 1, "required": True}]})
    await h.run()
    planner = [m for r, m in h.executor.messages if r == "planner"]
    assert planner, "规划师未被调用（夹具前提）"
    text = "\n".join(m["content"] for m in planner[0])
    seg = text.split("可用动作", 1)[1]              # 只看「可用动作」那一段（诊断结论在它之前）
    assert "order_id" in seg, f"规划师话术未带参数契约：{seg[:220]}"


# ===========================================================================
# MO-M5d1：诊断作业（jobs/ops_diagnose）—— 钱闸 + run 生命周期编排（注入 adapter，纯逻辑档）
# ===========================================================================

class FakeRuntime:
    """判据用假 adapter：与 `DiagnosisRuntime` 同接口；calls 记全部调用供断言。"""

    worker_id = "it-worker-1"
    lease_seconds = 600
    heartbeat_seconds = 0.02
    max_input_tokens = 1000
    max_output_tokens = 200
    price_per_1k_cny = "0.0012"
    price_table_version = "v1"
    fx_rate_version = "v1"
    allowed_actions = frozenset({"reconcile_order_payment"})
    action_params = {"reconcile_order_payment": [
        {"name": "order_id", "type": "int", "min": 1, "required": True}]}

    def __init__(self) -> None:
        self.calls = {"lifecycle": [], "budget": [], "updates": [], "events": [], "evidence": [],
                      "drafts": []}
        self.claim_code = "CLAIMED"
        self.run_status = 1
        self.takeover_code = "TAKEN_OVER"
        self.refuse_at: int | None = None
        self._reservations = 0

    def load_run(self, run_id: int) -> dict:
        return {"id": run_id, "incident_id": 7, "status": self.run_status}

    def load_incident(self, run_id: int) -> dict:
        return dict(_INC_G1)

    def lifecycle(self, *, run_id, op, owner, lease_seconds, expect_fence, final_status, snapshot) -> dict:
        self.calls["lifecycle"].append({"op": op, "owner": owner, "fence": expect_fence,
                                        "final_status": final_status, "snapshot": snapshot})
        if op == 1:
            return {"result_code": self.claim_code, "new_fence": 1, "reason": "IT"}
        if op == 2:
            return {"result_code": "RENEWED"}
        if op == 3:
            return {"result_code": self.takeover_code, "new_fence": 9, "reason": "IT"}
        return {"result_code": "FINISHED", "actual_status": final_status}

    def budget_apply(self, *, run_id, fence, op, reservation_id, amount,
                     price_table_version, fx_rate_version) -> dict:
        self.calls["budget"].append({"op": op, "reservation_id": reservation_id, "amount": amount})
        if op == 1:
            self._reservations += 1
            if self.refuse_at is not None and self._reservations >= self.refuse_at:
                return {"result_code": "OVER_BUDGET_LIMIT", "reason": "IT-refused"}
        return {"result_code": "RESERVED" if op == 1 else "SETTLED"}

    def update_content(self, run_id: int, fields: dict) -> None:
        self.calls["updates"].append(fields)

    def evidence_sink(self, record: dict) -> int:
        self.calls["evidence"].append(record)
        return 500 + len(self.calls["evidence"])

    def tools_for(self, domain: str, *, evidence_sink=None) -> dict:
        return ops_tools.build_domain_tools(domain, db_query=lambda sql, params: [{"id": 11}],
                                            evidence_sink=evidence_sink)

    def event_persist_factory(self, run_id: int, owner: str, fence: int):
        def persist(event: dict) -> int:
            self.calls["events"].append(event)
            return len(self.calls["events"])
        return persist

    def draft_plan(self, *, incident_id, action, preconditions, params, risk_level,
                   risk_hint, reason) -> int:
        """7f-A 起草口（MO-M7j）：记账 + 回一枚假 plan_id（真实件走 G-29 的 9 列 INSERT）。"""
        self.calls["drafts"].append({"incident_id": incident_id, "action": action,
                                     "preconditions": preconditions, "params": params,
                                     "risk_level": risk_level, "risk_hint": risk_hint,
                                     "reason": reason})
        return 88


def _make_rt_and_log() -> tuple:
    rt = FakeRuntime()
    log = ops_diagnosis.EvidenceLog(incident_id=7, persist=rt.evidence_sink)
    return rt, log


def _ae_queues(log, *, slow_s: float | None = None) -> dict:
    """A/E 正案的两域脚本；`slow_s` 让 A 的第二相拖出心跳窗口。"""
    a_final = (lambda: _final_doc("A", log.ids_for("A")[0])) if slow_s is None else None
    if slow_s is not None:
        async def a_final():
            await asyncio.sleep(slow_s)
            return _final_doc("A", log.ids_for("A")[0])
    return {
        "coordinator": [_coord_plan(_g_task("a-inv", "A"), _g_task("e-inv", "E"))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})), a_final],
        "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})),
              lambda: _final_doc("E", log.ids_for("E")[0])],
        "analyst": [lambda: _hyp_doc(hypotheses=[_hyp("H4", "supported", [log.ids_for("A")[0]])])],
        "planner": [json.dumps({"action": "reconcile_order_payment", "params": {"order_id": 11}, "reason": "x"})],
    }


def test_budget_estimate_ceiling_never_underestimates():
    """预留 = CEILING(预估×10⁴)/10⁴：0.00144 ⇒ 0.0015；被拒方向（ROUND_HALF_UP ⇒ 0.0014）并排落盘。"""
    est = ops_job.estimate_call_cost_cny(1000, 200, price_per_1k_cny="0.0012")
    assert str(est) == "0.0015"
    rounded = (decimal.Decimal(1200) / 1000 * decimal.Decimal("0.0012")).quantize(
        decimal.Decimal("0.0001"), rounding=decimal.ROUND_HALF_UP)
    assert str(rounded) == "0.0014" and rounded < est


async def test_budget_gate_reserves_then_settles_same_reservation():
    """每次调用：op=1 预留（保守上界）→ 调模型 → op=2 结算（同一预留记录、实际用量）；序号单调。"""
    rt, _ = _make_rt_and_log()
    gate = ops_job.BudgetGate(run_id=9, fence=1, runtime=rt,
                              usage_getter=lambda: {"prompt_tokens": 100, "completion_tokens": 50})

    async def llm(messages):
        return "OK"

    wrapped = gate.wrap(llm)
    assert await wrapped([{"role": "user", "content": "x"}]) == "OK"
    assert await wrapped([{"role": "user", "content": "y"}]) == "OK"
    applied = rt.calls["budget"]
    assert [c["op"] for c in applied] == [1, 2, 1, 2]
    assert applied[0]["reservation_id"] == "9-1" and applied[2]["reservation_id"] == "9-2"
    assert applied[0]["amount"] == "0.0015"      # 预留 = 保守上界（1000+200 token 上限 × 单价）
    assert applied[1]["amount"] == "0.0002"      # 结算 = 实际 150 token（0.00018 ⇒ CEILING）


async def test_budget_gate_refuses_before_calling_llm():
    """预留被拒 ⇒ BudgetExhausted 且**模型调用不得发出**；只到预留、没有结算。"""
    rt, _ = _make_rt_and_log()
    rt.refuse_at = 1
    called: list = []

    async def llm(messages):
        called.append(1)
        return "OK"

    gate = ops_job.BudgetGate(run_id=9, fence=1, runtime=rt, usage_getter=None)
    with pytest.raises(ops_job.BudgetExhausted) as excinfo:
        await gate.wrap(llm)([{"role": "user", "content": "x"}])
    assert excinfo.value.code == "OVER_BUDGET_LIMIT"
    assert called == []
    assert [c["op"] for c in rt.calls["budget"]] == [1]


async def test_run_diagnosis_happy_path_claims_runs_finishes():
    """正案：claim（owner=进程身份）→ 全链 → 内容四列 → op=4(3) 快照；预算逐发两断。"""
    rt, log = _make_rt_and_log()
    result = await ops_job.run_diagnosis(
        9, runtime=rt, executor=RoleQueueExecutor(_ae_queues(log)),
        usage_getter=lambda: {"prompt_tokens": 10, "completion_tokens": 5},
        evidence_log=log, model_version="it-model")
    assert result["result"] == "DONE" and result["plan_draft"]["action"] == "reconcile_order_payment"
    life = rt.calls["lifecycle"]
    assert life[0]["op"] == 1 and life[0]["owner"] == "it-worker-1" and life[0]["fence"] == 0
    assert life[-1]["op"] == 4 and life[-1]["final_status"] == 3
    snapshot = life[-1]["snapshot"]
    assert set(snapshot) == {"agents", "messages", "step_trace"} and snapshot["messages"]
    updated = rt.calls["updates"][-1]
    assert set(updated) == {"diagnosis", "hypotheses", "missing_evidence", "model_version"}
    assert updated["model_version"] == "it-model"
    assert result["budget_calls"] == 7         # coordinator 1 + A 2 + E 2 + analyst 1 + planner 1
    assert rt.calls["events"] and rt.calls["evidence"]   # 事件与证据都过注入口
    # MO-M7j（7f-A）：草稿非空 ⇒ 起草一行 PLAN_READY；⚠️ 必须排在 op=4 收口**之前**（收口即失权、事件写不进）
    assert result["plan_id"] == 88
    assert [d["incident_id"] for d in rt.calls["drafts"]] == [7]
    assert rt.calls["drafts"][0]["risk_level"] == 2      # 档位来自注册表，⛔ 不是模型给的
    assert [e["event"] for e in rt.calls["events"]][-1] == "repair_plan_created"
    assert life[-1]["op"] == 4 and rt.calls["events"][-1]["event"] == "repair_plan_created"


async def test_run_diagnosis_claim_refused_stops_before_graph():
    """领取失败（ALREADY_CLAIMED）⇒ 不跑图、不花钱、只留下一次 op=1。"""
    rt, log = _make_rt_and_log()
    rt.claim_code = "ALREADY_CLAIMED"
    ran: list = []

    async def llm(messages):
        ran.append(1)
        return "{}"

    result = await ops_job.run_diagnosis(9, runtime=rt, executor=llm, evidence_log=log)
    assert result["result"] == "NOT_CLAIMED" and result["code"] == "ALREADY_CLAIMED"
    assert ran == [] and rt.calls["budget"] == [] and rt.calls["updates"] == []
    assert [c["op"] for c in rt.calls["lifecycle"]] == [1]


async def test_run_diagnosis_graph_error_finishes_failed():
    """图失败（分析师输出不可解析）⇒ op=4 收口 FAILED(4)，⛔ 不留永久 RUNNING。"""
    rt, log = _make_rt_and_log()
    queues = {
        "coordinator": [_coord_plan(_g_task("a-inv", "A"))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})),
              lambda: _final_doc("A", log.ids_for("A")[0])],
        "analyst": ["这不是 JSON"],
        "planner": [],
    }
    result = await ops_job.run_diagnosis(9, runtime=rt, executor=RoleQueueExecutor(queues), evidence_log=log)
    assert result["result"] == "FAILED"
    assert rt.calls["lifecycle"][-1]["op"] == 4 and rt.calls["lifecycle"][-1]["final_status"] == 4


async def test_run_diagnosis_budget_exhaustion_finishes_insufficient_evidence():
    """钱闸拒绝 ⇒ 明确终态 INSUFFICIENT_EVIDENCE(5) + `missing_evidence` 标注「预算耗尽未补查」。"""
    rt, log = _make_rt_and_log()
    rt.refuse_at = 3          # 前两发放行，第 3 发起拒
    result = await ops_job.run_diagnosis(9, runtime=rt, executor=RoleQueueExecutor(_ae_queues(log)),
                                         evidence_log=log)
    assert result["result"] == "BUDGET_EXHAUSTED"
    assert result["code"] == "OVER_BUDGET_LIMIT"
    assert rt.calls["updates"][-1]["missing_evidence"] == [ops_job.BUDGET_EXHAUSTED_MARKER]
    assert rt.calls["lifecycle"][-1]["op"] == 4 and rt.calls["lifecycle"][-1]["final_status"] == 5


async def test_run_diagnosis_cancellation_converges_to_cancelled():
    """协作式取消：节点边界观测 ⇒ CANCELLING(6) 再收敛 CANCELLED(7)（同一 owner/fence 两发 op=4）。"""
    rt, log = _make_rt_and_log()
    result = await ops_job.run_diagnosis(9, runtime=rt, executor=RoleQueueExecutor(_ae_queues(log)),
                                         cancel_check=lambda: True, evidence_log=log)
    assert result["result"] == "CANCELLED" and result["status"] == 7
    finals = [c["final_status"] for c in rt.calls["lifecycle"] if c["op"] == 4]
    assert finals == [6, 7]


def test_db_cancel_check_observes_cancelling_only():
    """MO-M8-D3e：进程侧取消观测 —— 库态 6(CANCELLING) ⇒ True；其余态/读不到 ⇒ False（失败关闭）。

    `run_diagnosis` 与图节点边界的 `_check_cancelled` 早已在位，唯一缺的是 CLI `main()` 不传
    `cancel_check`（MO-D104-5 收口欠账）⇒ 真跑 worker 观测不到库里的 6。本格钉 `_db_cancel_check`：
    ① run_status=6 ⇒ True（阳性对照）；② RUNNING(2)/终态 ⇒ False（⛔ 不把运行态当取消）；
    ③ `load_run` 抛（连不上/行缺）⇒ False（失败关闭，⛔ 不把观测失败当取消）。
    """
    rt, _ = _make_rt_and_log()
    rt.run_status = 6
    assert ops_job._db_cancel_check(rt, 9)() is True       # ① 阳性对照
    rt.run_status = 2
    assert ops_job._db_cancel_check(rt, 9)() is False      # ② 运行态不是取消
    rt.run_status = 7
    assert ops_job._db_cancel_check(rt, 9)() is False

    class _Boom(FakeRuntime):
        def load_run(self, run_id: int) -> dict:
            raise RuntimeError("db down")

    assert ops_job._db_cancel_check(_Boom(), 9)() is False  # ③ 失败关闭


def test_cli_main_wires_cancel_check_into_run_diagnosis(monkeypatch):
    """MO-M8-D3e：CLI `main()` 必须把取消观测缝真传给 `run_diagnosis`（否则 6→7 收敛在进程侧永不触发）。

    装配缝全桩化（`app.main.lifespan` / `_db_runtime` / `run_diagnosis`），⛔ 不连真库、⛔ 不起真 LLM；
    变异（从 `main()` 的 `run_diagnosis(...)` 摘掉 `cancel_check=_db_cancel_check(...)` 那枚实参）⇒ 本格恰红。
    """
    from contextlib import asynccontextmanager

    import types

    import app.main as app_main

    captured: dict = {}
    rt, _ = _make_rt_and_log()

    monkeypatch.setattr(ops_job, "_db_runtime", lambda settings: rt)
    monkeypatch.setattr("app.config.load_settings",
                        lambda: types.SimpleNamespace(llm_model="stub-model"))

    async def fake_run(run_id, *, runtime, executor, usage_getter=None,
                       cancel_check=None, model_version="", evidence_log=None):
        captured["cancel_check"] = cancel_check
        return {"result": "DONE"}

    monkeypatch.setattr(ops_job, "run_diagnosis", fake_run)

    class _State:
        llm = object()

    class _App:
        state = _State()

    @asynccontextmanager
    async def fake_lifespan(_app):
        yield

    monkeypatch.setattr(app_main, "app", _App())
    monkeypatch.setattr(app_main, "lifespan", fake_lifespan)

    rc = ops_job.main(["--run-id", "9"])
    assert rc == 0
    cancel_check = captured.get("cancel_check")
    assert callable(cancel_check), "main() 未把 cancel_check 传给 run_diagnosis"
    rt.run_status = 6          # 传进来的缝确实读该 run 的库状态：6 ⇒ True
    assert cancel_check() is True
    rt.run_status = 2          # 运行态 ⇒ False（阳性对照的另一半）
    assert cancel_check() is False


async def test_recover_expired_run_takes_over_and_finishes():
    """崩溃恢复：RUNNING 且租约过期 ⇒ 夺权(op=3)+收口 FAILED(4)；CANCELLING ⇒ 收敛 CANCELLED(7)；⛔ 不重跑。"""
    rt, _ = _make_rt_and_log()
    rt.run_status = 2
    out = ops_job.recover_expired_run(9, runtime=rt)
    assert out["result"] == "RECOVERED" and out["final_status"] == 4
    assert [c["op"] for c in rt.calls["lifecycle"]] == [3, 4]
    assert rt.calls["lifecycle"][1]["fence"] == 9      # 收口用夺权后的新 fence

    rt2, _ = _make_rt_and_log()
    rt2.run_status = 6
    out2 = ops_job.recover_expired_run(9, runtime=rt2)
    assert out2["final_status"] == 7

    rt3, _ = _make_rt_and_log()
    rt3.run_status = 1
    assert ops_job.recover_expired_run(9, runtime=rt3)["result"] == "SKIPPED"
    assert rt3.calls["lifecycle"] == []                 # 阳性对照：非残留不动手

    rt4, _ = _make_rt_and_log()
    rt4.run_status = 2
    rt4.takeover_code = "TAKEOVER_REFUSED"
    assert ops_job.recover_expired_run(9, runtime=rt4)["result"] == "NOT_RECOVERED"
    assert [c["op"] for c in rt4.calls["lifecycle"]] == [3]


async def test_run_diagnosis_heartbeat_renews_lease():
    """心跳：长调用期间 op=2 续租至少一次（expect_fence = 领取后的 fence）。"""
    rt, log = _make_rt_and_log()
    result = await ops_job.run_diagnosis(
        9, runtime=rt, executor=RoleQueueExecutor(_ae_queues(log, slow_s=0.15)),
        usage_getter=None, evidence_log=log)
    assert result["result"] == "DONE"
    renews = [c for c in rt.calls["lifecycle"] if c["op"] == 2]
    assert renews and all(c["fence"] == 1 and c["owner"] == "it-worker-1" for c in renews)


# ===========================================================================
# MO-M5d2：真库档（六过程 + 真 adapter 端到端；MALL_OPS_TEST_MYSQL 缺省即 skip）
# 判据容器：bash .qoder-tmp/m5d2/ops_procdb.sh up（库名就叫 mall，upgrade-ops-user.sql 逐字整份）
# ===========================================================================

REAL_DB_ENV = "MALL_OPS_TEST_MYSQL"


@pytest.fixture(scope="module")
def real_cfg():
    url = os.environ.get(REAL_DB_ENV, "")
    if not url:
        pytest.skip(f"未提供 {REAL_DB_ENV}（真库档只在专属容器上跑：bash .qoder-tmp/m5d2/ops_procdb.sh up）")
    cfg = db_ops.DbConfig.from_mysql_url(url)
    if cfg.host in ("127.0.0.1", "localhost") and cfg.port == 3307 and cfg.database == "mall":
        pytest.fail("MALL_OPS_TEST_MYSQL 指向本机评测事实源（cm-mysql 3307/mall）——拒绝执行（安全联锁）")
    return cfg


def _db(cfg, sql, args=()):
    # 走 db_ops.open_reader：MySQL8 的 caching_sha2 非 TLS 全量认证要 cryptography（本仓不装）⇒ 必须同 db_ops 走 TLS 分支
    conn = db_ops.open_reader(cfg)
    try:
        with conn.cursor() as cur:
            cur.execute(sql, args)
            return cur.fetchall()
    finally:
        conn.close()


def _db_one(cfg, sql, args=()):
    rows = _db(cfg, sql, args)
    return rows[0] if rows else None


def _seed_run(cfg):
    """造一枚 incident + QUEUED run（自造号段：uuid 后 8 位；清场按 cuptured id 删净）。"""
    token = uuid.uuid4().hex[:8].upper()
    _db(cfg, "INSERT INTO ops_incident (incident_no, fingerprint, type, severity, status, order_id,"
             " order_sn, title, detected_at, last_seen_at, detect_count) VALUES"
             " (%s, %s, 'PAY_ORDER_MISMATCH', 2, 1, 11, %s, 'IT d2', NOW(), NOW(), 1)",
        (f"INC-ITD2-{token}", f"A1:{token}:oms_order", f"SO-ITD2-{token}"))
    incident_id = int(_db_one(cfg, "SELECT id FROM ops_incident WHERE incident_no = %s",
                              (f"INC-ITD2-{token}",))["id"])
    _db(cfg, "INSERT INTO ops_diagnosis_run (incident_id) VALUES (%s)", (incident_id,))
    run_id = int(_db_one(cfg, "SELECT id FROM ops_diagnosis_run WHERE incident_id = %s"
                             " ORDER BY id DESC LIMIT 1", (incident_id,))["id"])
    return incident_id, run_id


def _cleanup(cfg, run_id, incident_id):
    _db(cfg, "DELETE FROM ops_diagnosis_event WHERE run_id = %s", (run_id,))
    _db(cfg, "DELETE FROM ops_audit_event WHERE event_key LIKE %s", (f"run:{run_id}:%",))
    _db(cfg, "DELETE FROM ops_incident_evidence WHERE incident_id = %s", (incident_id,))
    _db(cfg, "DELETE FROM ops_diagnosis_run WHERE id = %s", (run_id,))
    _db(cfg, "DELETE FROM ops_incident WHERE id = %s", (incident_id,))


def _settings_for(cfg, monkeypatch, worker="it-worker-d2"):
    monkeypatch.setenv("MALL_OPS_READER_USER", cfg.reader_user)
    monkeypatch.setenv("MALL_OPS_READER_PASSWORD", cfg.reader_password)
    monkeypatch.setenv("MALL_OPS_WRITER_USER", cfg.writer_user)
    monkeypatch.setenv("MALL_OPS_WRITER_PASSWORD", cfg.writer_password)
    from app.config import Settings
    return Settings(llm_base_url="http://it", llm_model="it-model", llm_api_key="it",
                    internal_token="it", portal_base_url="http://it", ops_worker_id=worker,
                    ops_db_host=cfg.host, ops_db_port=cfg.port, ops_db_name=cfg.database)


async def test_real_chain_diagnosis_end_to_end_without_llm(real_cfg, monkeypatch):
    """真库全链（无 LLM）：claim→调查（真 db 工具 + 真证据行）→分析→内容列→op=4 快照；事件 seq 连续。"""
    settings = _settings_for(real_cfg, monkeypatch)
    incident_id, run_id = _seed_run(real_cfg)
    try:
        runtime = ops_job._db_runtime(settings)
        log = ops_diagnosis.EvidenceLog(incident_id=incident_id, persist=runtime.evidence_sink)
        queues = {
            "coordinator": [_coord_plan(_g_task("a-inv", "A"), _g_task("e-inv", "E"))],
            "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})),
                  lambda: _final_doc("A", log.ids_for("A")[0])],
            "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})),
                  lambda: _final_doc("E", log.ids_for("E")[0])],
            "analyst": [lambda: _hyp_doc(hypotheses=[_hyp("H4", "supported", [log.ids_for("A")[0]])])],
            "planner": [json.dumps({"action": "reconcile_order_payment",
                                    "params": {"order_id": 11}, "reason": "x"})],
        }
        result = await ops_job.run_diagnosis(
            run_id, runtime=runtime, executor=RoleQueueExecutor(queues),
            usage_getter=lambda: {"prompt_tokens": 10, "completion_tokens": 5},
            evidence_log=log, model_version="it-d2")
        assert result["result"] == "DONE"
        row = _db_one(real_cfg, "SELECT status, fence, worker_owner, budget_reserved, budget_settled,"
                                " last_event_seq, diagnosis, hypotheses, missing_evidence, agents,"
                                " messages, step_trace FROM ops_diagnosis_run WHERE id = %s", (run_id,))
        assert row["status"] == 3 and row["fence"] == 1 and row["worker_owner"] == "it-worker-d2"
        assert row["diagnosis"] and row["agents"] and row["messages"] and row["step_trace"]
        assert float(row["budget_reserved"]) == 0.0 and float(row["budget_settled"]) > 0.0
        events = _db(real_cfg, "SELECT seq, event_type FROM ops_diagnosis_event WHERE run_id = %s"
                               " ORDER BY seq", (run_id,))
        seqs = [int(e["seq"]) for e in events]
        assert seqs == list(range(1, len(seqs) + 1))                    # 连续有序（单写者 + 过程分配）
        assert "run_completed" in {e["event_type"] for e in events}     # 终态事件与收口同事务
        assert int(row["last_event_seq"]) == seqs[-1]
        count = _db_one(real_cfg, "SELECT COUNT(*) AS n FROM ops_incident_evidence"
                                  " WHERE incident_id = %s", (incident_id,))["n"]
        assert int(count) >= 2                                          # A/E 两域工具各落一条真证据行
    finally:
        _cleanup(real_cfg, run_id, incident_id)


def test_real_lifecycle_claim_conflict_renew_and_terminal_guard(real_cfg, monkeypatch):
    """过程面：领取唯一、续租要三件套、终态不可覆盖（首个终态转换获胜）。"""
    settings = _settings_for(real_cfg, monkeypatch)
    incident_id, run_id = _seed_run(real_cfg)
    try:
        runtime = ops_job._db_runtime(settings)
        first = runtime.lifecycle(run_id=run_id, op=1, owner="w1", lease_seconds=300,
                                  expect_fence=0, final_status=None, snapshot=None)
        assert first["result_code"] == "CLAIMED" and int(first["new_fence"]) == 1
        second = runtime.lifecycle(run_id=run_id, op=1, owner="w2", lease_seconds=300,
                                   expect_fence=0, final_status=None, snapshot=None)
        assert second["result_code"] == "NOT_CLAIMABLE"     # 已被领走 ⇒ status=RUNNING，非 QUEUED 拒绝再领
        bad_fence = runtime.lifecycle(run_id=run_id, op=2, owner="w1", lease_seconds=300,
                                      expect_fence=99, final_status=None, snapshot=None)
        assert bad_fence["result_code"] == "LEASE_NOT_HELD"
        # 🔴 D-M5d2-1 **已修**（MO-M5d2-1）：op=2 原先用 `ROW_COUNT` 判"改了几行"——**同秒续租**时
        # lease/heartbeat 新值与旧值逐字节相同 ⇒ MySQL 计 0 行 ⇒ 误判 LEASE_NOT_HELD（本格当初为此睡了 1.2s）。
        # 过程已改为**更新后复读三件套**定判 ⇒ 本格**不再需要避开同秒窗**（去掉了 sleep；若过程回退成
        # ROW_COUNT 版，本格在同秒窗内会恰红 —— 这就是它现在承重的那颗牙）。
        renew = runtime.lifecycle(run_id=run_id, op=2, owner="w1", lease_seconds=300,
                                  expect_fence=1, final_status=None, snapshot=None)
        assert renew["result_code"] == "RENEWED"
        done = runtime.lifecycle(run_id=run_id, op=4, owner="w1", lease_seconds=300, expect_fence=1,
                                 final_status=3,
                                 snapshot={"agents": [{"a": 1}], "messages": [], "step_trace": []})
        assert done["result_code"] == "FINISHED" and int(done["actual_status"]) == 3
        replay = runtime.lifecycle(run_id=run_id, op=4, owner="w1", lease_seconds=300, expect_fence=1,
                                   final_status=4, snapshot=None)
        assert replay["result_code"] == "ILLEGAL_EDGE"      # 3 为终态 ⇒ 表外非法边，⛔ 覆盖不了
        row = _db_one(real_cfg, "SELECT status, agents FROM ops_diagnosis_run WHERE id = %s", (run_id,))
        assert row["status"] == 3 and json.loads(row["agents"]) == [{"a": 1}]   # JSON 列经 pymysql 是字符串
    finally:
        _cleanup(real_cfg, run_id, incident_id)


def test_real_budget_overrun_sets_stop_bit_and_survives_new_connection(real_cfg, monkeypatch):
    """超额结算如实入账 + 同事务置持久停止位；**新连接（重启等价）后预留仍被拒**。"""
    settings = _settings_for(real_cfg, monkeypatch)
    incident_id, run_id = _seed_run(real_cfg)
    try:
        runtime = ops_job._db_runtime(settings)
        runtime.lifecycle(run_id=run_id, op=1, owner="w1", lease_seconds=300,
                          expect_fence=0, final_status=None, snapshot=None)
        reserved = runtime.budget_apply(run_id=run_id, fence=1, op=1, reservation_id=f"{run_id}-1",
                                        amount="1.0000", price_table_version="v1", fx_rate_version="v1")
        assert reserved["result_code"] == "RESERVED"
        settled = runtime.budget_apply(run_id=run_id, fence=1, op=2, reservation_id=f"{run_id}-1",
                                       amount="2.5000", price_table_version="v1", fx_rate_version="v1")
        assert settled["result_code"] == "SETTLED" and int(settled["budget_overrun"]) == 1
        row = _db_one(real_cfg, "SELECT budget_overrun, budget_reserved, budget_settled, budget_limit"
                                " FROM ops_diagnosis_run WHERE id = %s", (run_id,))
        assert int(row["budget_overrun"]) == 1 and str(row["budget_settled"]) == "2.5000"
        restart = ops_job._db_runtime(settings)             # 新连接 = 重启等价
        blocked = restart.budget_apply(run_id=run_id, fence=1, op=1, reservation_id=f"{run_id}-2",
                                       amount="0.0010", price_table_version="v1", fx_rate_version="v1")
        assert blocked["result_code"] == "BUDGET_STOPPED"   # 停止位在库里，不靠内存
    finally:
        _cleanup(real_cfg, run_id, incident_id)


def test_real_budget_double_settlement_rejected_and_aggregates_frozen(real_cfg, monkeypatch):
    """同预留二次结算 ⇒ 数据库级拒（ALREADY_SETTLED），且聚合值**逐字节不变**。"""
    settings = _settings_for(real_cfg, monkeypatch)
    incident_id, run_id = _seed_run(real_cfg)
    try:
        runtime = ops_job._db_runtime(settings)
        runtime.lifecycle(run_id=run_id, op=1, owner="w1", lease_seconds=300,
                          expect_fence=0, final_status=None, snapshot=None)
        runtime.budget_apply(run_id=run_id, fence=1, op=1, reservation_id=f"{run_id}-1",
                             amount="0.5000", price_table_version="v1", fx_rate_version="v1")
        first = runtime.budget_apply(run_id=run_id, fence=1, op=2, reservation_id=f"{run_id}-1",
                                     amount="0.4000", price_table_version="v1", fx_rate_version="v1")
        assert first["result_code"] == "SETTLED"
        before = _db_one(real_cfg, "SELECT CAST(budget_reserved AS CHAR) AS r,"
                                   " CAST(budget_settled AS CHAR) AS s FROM ops_diagnosis_run WHERE id = %s",
                         (run_id,))
        again = runtime.budget_apply(run_id=run_id, fence=1, op=2, reservation_id=f"{run_id}-1",
                                     amount="0.4000", price_table_version="v1", fx_rate_version="v1")
        assert again["result_code"] == "ALREADY_SETTLED"
        after = _db_one(real_cfg, "SELECT CAST(budget_reserved AS CHAR) AS r,"
                                  " CAST(budget_settled AS CHAR) AS s FROM ops_diagnosis_run WHERE id = %s",
                        (run_id,))
        assert before["r"] == after["r"] and before["s"] == after["s"]   # 逐字节（字符串形态）
    finally:
        _cleanup(real_cfg, run_id, incident_id)


def test_real_event_append_owned_and_ordered(real_cfg, monkeypatch):
    """事件单写者：seq 由过程分配（1、2 递增）；失权 owner 的 append 落库失败。"""
    settings = _settings_for(real_cfg, monkeypatch)
    incident_id, run_id = _seed_run(real_cfg)
    try:
        runtime = ops_job._db_runtime(settings)
        runtime.lifecycle(run_id=run_id, op=1, owner="w1", lease_seconds=300,
                          expect_fence=0, final_status=None, snapshot=None)
        persist = runtime.event_persist_factory(run_id, "w1", 1)
        assert persist(ops_events.run_queued(run_id)) == 1
        assert persist(ops_events.node_started(run_id, "load_incident")) == 2
        stolen = runtime.event_persist_factory(run_id, "w2", 1)          # 失权旧 worker 的等价形状
        with pytest.raises(RuntimeError) as excinfo:
            stolen(ops_events.run_queued(run_id))
        assert "LEASE_NOT_HELD" in str(excinfo.value)
        rows = _db(real_cfg, "SELECT seq FROM ops_diagnosis_event WHERE run_id = %s ORDER BY seq", (run_id,))
        assert [int(r["seq"]) for r in rows] == [1, 2]
    finally:
        _cleanup(real_cfg, run_id, incident_id)


def test_real_concurrent_claim_single_winner(real_cfg, monkeypatch):
    """并发两路领取 ⇒ 恰一个 CLAIMED、fence 只 +1 一次（条件更新兜底）。"""
    settings = _settings_for(real_cfg, monkeypatch)
    incident_id, run_id = _seed_run(real_cfg)
    try:
        results = []

        def claim(owner):
            runtime = ops_job._db_runtime(settings)
            results.append(runtime.lifecycle(run_id=run_id, op=1, owner=owner, lease_seconds=300,
                                             expect_fence=0, final_status=None, snapshot=None))

        threads = [threading.Thread(target=claim, args=(owner,)) for owner in ("wa", "wb")]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        codes = sorted(r["result_code"] for r in results)
        # 竞态两形状都合法：先读后写交错 ⇒ ALREADY_CLAIMED（条件更新 0 行）；后到者读到 RUNNING ⇒ NOT_CLAIMABLE
        assert codes[0] == "CLAIMED" and codes[1] in ("NOT_CLAIMABLE", "ALREADY_CLAIMED")
        row = _db_one(real_cfg, "SELECT fence, worker_owner FROM ops_diagnosis_run WHERE id = %s", (run_id,))
        assert int(row["fence"]) == 1 and row["worker_owner"] in ("wa", "wb")
    finally:
        _cleanup(real_cfg, run_id, incident_id)


def test_real_recover_expired_run_takes_over_and_fails(real_cfg, monkeypatch):
    """崩溃恢复（真库）：租约过期的 RUNNING ⇒ 夺权审计行 + 收口 FAILED(4)。"""
    settings = _settings_for(real_cfg, monkeypatch)
    incident_id, run_id = _seed_run(real_cfg)
    try:
        runtime = ops_job._db_runtime(settings)
        runtime.lifecycle(run_id=run_id, op=1, owner="w-asleep", lease_seconds=300,
                          expect_fence=0, final_status=None, snapshot=None)
        _db(real_cfg, "UPDATE ops_diagnosis_run SET lease_until = NOW() - INTERVAL 10 SECOND"
                      " WHERE id = %s", (run_id,))           # 夹具面：模拟租约过期（root）
        out = ops_job.recover_expired_run(run_id, runtime=runtime)
        assert out["result"] == "RECOVERED" and out["final_status"] == 4
        row = _db_one(real_cfg, "SELECT status FROM ops_diagnosis_run WHERE id = %s", (run_id,))
        assert row["status"] == 4
        audit = _db_one(real_cfg, "SELECT COUNT(*) AS n FROM ops_audit_event WHERE event_key LIKE %s",
                        (f"run:{run_id}:takeover:%",))
        assert int(audit["n"]) == 1                          # 夺权留审计（唯一授权撤销点）
    finally:
        _cleanup(real_cfg, run_id, incident_id)


# ---------------------------------------------------------------------------
# 🔴 D-M5g-1 回归格（MO-M5g 真跑暴露）：CLI 真跑入口引用的 `app.main` 名字必须存在
# ---------------------------------------------------------------------------

def test_cli_entrypoint_imports_existing_app_main_names() -> None:
    """`jobs.ops_diagnose.main` 里 `from app.main import <X>` 的每个 X 必须在 `app.main` 存在。

    MO-M5g 首次真跑 `python -m jobs.ops_diagnose` 即 ImportError（引用的 `product_app` /
    `product_lifespan` 在 `app.main` 里不存在——产品侧真名是 `app` / `lifespan`）。本格把它钉成
    回归判据；变异（把导入名改回无效名）⇒ 本格恰红。
    """
    import app.main as app_main
    import jobs.ops_diagnose as ops_job

    names = re.findall(r"from app\.main import (\w+)", inspect.getsource(ops_job.main))
    assert names, "main() 里应至少有 `from app.main import …`（CLI 入口装配）"
    missing = [n for n in names if not hasattr(app_main, n)]
    assert not missing, f"app.main 缺这些名字：{missing}"


# ---------------------------------------------------------------------------
# 🔴 MO-Q7 (乙) 保守版归一：`strip_extra_keys` 的边界（只剥键；⛔ 不改值、⛔ 不补缺失）
# ---------------------------------------------------------------------------

def test_strip_extra_keys_removes_only_contract_foreign_keys() -> None:
    """四格：① 多余键被剥且契约内键原样保留 ② 剥键**不掩盖值错误** ③ 必需键缺失**不替模型补** ④ 准许的附加键不被误剥。"""
    # ① 顶层自造键 + tasks 元素里的自造键都被剥；契约内的键逐字保留
    plan = ops_state.strip_extra_keys(
        {"tasks": [{"task_id": "A-1", "domain": "A", "objective": "x", "tool_hints": [], "reason": "自造"}],
         "rationale": "契约内必填", "self_note": "自造"},
        ops_state.TaskPlan, list_fields={"tasks": ops_state.TaskSpec})
    assert plan == {"tasks": [{"task_id": "A-1", "domain": "A", "objective": "x", "tool_hints": []}],
                    "rationale": "契约内必填"}
    assert ops_state.TaskPlan.model_validate(plan).tasks[0].task_id == "A-1"

    # ② 剥键**不掩盖值错误**：state="excluded" 不是合法枚举 ⇒ 剥完仍必须被拒
    bad_state = ops_state.strip_extra_keys(
        {"incident_type": "X",
         "hypotheses": [{"id": "H1", "statement": "s", "owner": "order", "state": "excluded",
                         "why": "w", "self_note": 1}],
         "missing_evidence": [], "risk_hint": "L2", "confidence": 0.1},
        ops_state.OpsDiagnosis, list_fields={"hypotheses": ops_state.HypothesisVerdict})
    assert "self_note" not in bad_state["hypotheses"][0], "多余键应当被剥掉"
    with pytest.raises(ValidationError):
        ops_state.OpsDiagnosis.model_validate(bad_state)

    # ③ 必需键缺失**不替模型补** ⇒ 仍拒（这条防「剥了键就当合规」）
    missing = ops_state.strip_extra_keys(
        {"incident_type": "X", "missing_evidence": [], "risk_hint": "L2", "confidence": 0.1},
        ops_state.OpsDiagnosis, list_fields={"hypotheses": ops_state.HypothesisVerdict})
    with pytest.raises(ValidationError):
        ops_state.OpsDiagnosis.model_validate(missing)

    # ④ `followup_request` 是**准许的附加字段**（不在 OpsDiagnosis 契约里）⇒ 显式 keep 后不被误剥
    kept = ops_state.strip_extra_keys(
        {"incident_type": "X", "hypotheses": [], "missing_evidence": [], "risk_hint": "L2", "confidence": 0.1,
         "followup_request": {"domain": "A", "missing_evidence_kinds": [], "questions": [], "reason": "r"}},
        ops_state.OpsDiagnosis, list_fields={"hypotheses": ops_state.HypothesisVerdict},
        keep=frozenset({"followup_request"}))
    assert "followup_request" in kept, "准许的附加字段不得被剥"
    assert ops_state.OpsDiagnosis.model_validate({k: v for k, v in kept.items() if k != "followup_request"})


def test_normalize_accepts_key_write_variants_and_enum_case() -> None:
    """🔴 MO-Q7b（(乙) 余半）：**只做同一字段的写法变体** —— 驼峰键名（`taskId`→`task_id`）+ 枚举**大小写**；
    ⛔ 边界照旧：**不做同义映射 / 不把非法枚举救回来**（归一后仍非法 ⇒ 仍拒）。
    """
    # ① 驼峰键名 + 小写域码：TaskPlan/TaskSpec
    plan = ops_state.strip_extra_keys(
        {"tasks": [{"taskId": "a-1", "domain": "a", "objective": "x", "toolHints": []}], "rationale": "r"},
        ops_state.TaskPlan, list_fields={"tasks": ops_state.TaskSpec})
    spec = ops_state.TaskPlan.model_validate(plan).tasks[0]
    assert spec.task_id == "a-1", "taskId 应被认成 task_id"
    assert spec.domain == "A", "小写域码应归一成 A"
    assert spec.tool_hints == [], "toolHints 应被认成 tool_hints"

    # ② 枚举大小写：state(SUPPORTED→supported) / risk_hint(l2→L2) + 驼峰键 supportingEvidenceIds
    doc = ops_state.strip_extra_keys(
        {"incidentType": "t", "hypotheses": [{"id": "H1", "statement": "s", "owner": "order",
                                              "state": "SUPPORTED", "supportingEvidenceIds": [7],
                                              "contradicting_evidence_ids": [], "why": "w"}],
         "missing_evidence": [], "recommended_action": None, "recommended_params": {},
         "riskHint": "l2", "confidence": 0.5},
        ops_state.OpsDiagnosis, list_fields={"hypotheses": ops_state.HypothesisVerdict},
        keep=frozenset({"followup_request"}))
    dx = ops_state.OpsDiagnosis.model_validate(doc)
    assert dx.hypotheses[0].state == "supported", "SUPPORTED 应只改大小写成 supported"
    assert dx.hypotheses[0].supporting_evidence_ids == [7], "supportingEvidenceIds 应被认成 supporting_evidence_ids"
    assert dx.risk_hint == "L2", "l2 应归一成 L2"
    assert dx.incident_type == "t", "incidentType 应被认成 incident_type"

    # ③ ⛔ 边界：非法枚举**不救** —— 归一后仍非法 ⇒ 照旧拒（离 (丙) 只差一步的那条线）
    bad = ops_state.strip_extra_keys(
        {"incidentType": "t", "hypotheses": [{"id": "H1", "statement": "s", "owner": "order",
                                              "state": "EXCLUDED", "supporting_evidence_ids": [],
                                              "contradicting_evidence_ids": [], "why": "w"}],
         "missing_evidence": [], "recommended_action": None, "recommended_params": {},
         "risk_hint": "L2", "confidence": 0.5},
        ops_state.OpsDiagnosis, list_fields={"hypotheses": ops_state.HypothesisVerdict})
    with pytest.raises(ValidationError):
        ops_state.OpsDiagnosis.model_validate(bad)

    # ④ ⛔ 边界：缺失的必需键**不替模型补**（写法变体只认「同一个字段」，不认「像另一个字段」）
    missing = ops_state.strip_extra_keys(
        {"tasks": [{"domain": "A", "objective": "x", "tool_hints": []}], "rationale": "r"},
        ops_state.TaskPlan, list_fields={"tasks": ops_state.TaskSpec})
    with pytest.raises(ValidationError):
        ops_state.TaskPlan.model_validate(missing)


# ---------------------------------------------------------------------------
# 拍板件③（7f-G 乙 / Q12 a）提示词迭代 —— 判据先行（2026-10-19 用户授权，黄线已过）
# ---------------------------------------------------------------------------

def test_coordinator_prompt_has_dispatch_rule():
    """Q12(a)：协调器提示词必须带「按什么规则选域」的产品口径。

    一手（Q12，2026-10-18 `.qoder-tmp/m8d4/report_after.json`）：解析修好后真模型仍 6/8 案只派
    A/B、缺 E ⇒ `score_dispatch` 0/8。缺的不是能力是**口径** —— 提示词从未告诉它「默认三域
    A/B/E（= `DEFAULT_DISPATCH_DOMAINS`，与降级路径同源）+ 明确库存/售后特征才扩 C/D」。
    """
    text = ops_diagnosis.COORDINATOR_SYSTEM
    assert "默认三域" in text, "缺「默认三域」规则句"
    assert "A/B/E" in text, "缺默认域集 A/B/E"
    assert "C/D" in text, "缺 C/D 扩派条件"


async def test_analyst_prompt_carries_hypothesis_statements():
    """7f-G(乙)：分析话术必须带 H1–H5 的**陈述原文**（05 §4），不许只有 id→域映射。

    一手（run 11 / M8-D3b）：旧话术只给 `{"H1":"E",...}` ⇒ 模型拿不到「H4 = 金额不一致被拒更新」
    这类语义 ⇒ 证据无从对应假设 ⇒ 五条全 unknown ⇒ recommended_action=null ⇒ 草稿空。
    """
    log = ops_diagnosis.EvidenceLog(incident_id=7)
    h = _Harness({
        "coordinator": [_coord_plan(_g_task("a-inv", "A"), _g_task("e-inv", "E"))],
        "A": [_req(("db_readonly:order_snapshot", {"order_id": 11})), lambda: _final_doc("A", log.ids_for("A")[0])],
        "E": [_req(("db_readonly:order_history", {"order_id": 11, "limit": 10})), lambda: _final_doc("E", log.ids_for("E")[0])],
        "analyst": [lambda: _hyp_doc(hypotheses=[_hyp("H4", "supported", [log.ids_for("A")[0]])])],
        "planner": [json.dumps({"action": "reconcile_order_payment", "params": {"order_id": 11}, "reason": "x"})],
    }, log=log)
    await h.run()
    analyst_msgs = [msgs for role, msgs in h.executor.messages if role == "analyst"]
    assert analyst_msgs, "分析师没被调用"
    text = "\n".join(m["content"] for m in analyst_msgs[-1])
    for hid, stmt in ops_state.SCENARIO_A_HYPOTHESIS_STATEMENTS.items():
        assert stmt in text, f"假设 {hid} 的陈述缺失：{stmt}"
    assert "H4" in text and "金额不一致" in text


def test_hypothesis_statements_match_05_section4():
    """新常量与 05 §4 :75-79 逐格一致（第 2 列陈述 + 第 4 列证据判据；归属仍由 SCENARIO_A_HYPOTHESES 冻结）。

    二次迭代（run 42 现证）：只给陈述不配判据 ⇒ 「通道 SUCCESS + 本地待付」无法配对到 H1
    （模型把它读成 H1 的「投递异常记录缺失」）⇒ 判据列必须一并进话术。
    """
    assert ops_state.SCENARIO_A_HYPOTHESIS_STATEMENTS == {
        "H1": "支付宝回调未送达（通知丢失）。判据：通道查单 SUCCESS + 本地订单仍待支付且无任何支付痕迹 ⇒ 支持本假设",
        "H2": "回调到达但被验签/校验拒绝。判据：结构化日志/错误码（v1 证据弱，允许标 unknown）",
        "H3": "回调处理事务回滚（如库存守卫抛异常）。判据：deductSkuStockForPayment 失败痕迹；库存读数异常",
        "H4": "金额不一致被拒更新。判据：通道查单金额 ≠ 订单金额",
        "H5": "状态被并发流程覆盖/回拨。判据：operate_history 有异常轨迹（无异常轨迹则证伪）",
    }
    assert set(ops_state.SCENARIO_A_HYPOTHESIS_STATEMENTS) == set(ops_state.SCENARIO_A_HYPOTHESES)

