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

import datetime as dt

import pytest
from pydantic import ValidationError

from app import ops_events, ops_state
from app.agents import ops_investigators
from app.tools import ops_tools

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
        {"db_readonly:order_history", "db_readonly:es_sync_fail_list", "db_readonly:comment_ai_fail_list"})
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
                assert name in {"active_pay_query", "order_timeline", "search_runbook"}, (role, name)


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
