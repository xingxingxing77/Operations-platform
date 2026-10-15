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
真库档（`MALL_OPS_TEST_MYSQL`）与图/CLI/事件判据按卡分给 MO-M5b~e，本文件后续子批追加。
"""

from __future__ import annotations

import pytest
from pydantic import ValidationError

from app import ops_state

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
