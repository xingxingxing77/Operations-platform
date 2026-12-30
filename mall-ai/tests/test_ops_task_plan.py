# -*- coding: utf-8 -*-
"""AG-P3 状态模型与动态任务推导判据（A 段）。

保护的行为：
- `TaskSpec`/`TaskPlan` 新字段可缺省，旧四参构造不破；新枚举值非法即拒；
- `TriageDecision`/`VerificationResult`/`InvestigationResult` 可选 `domain/task_id/stop_reason`；
- `FollowupRequest` 新旧字段双向兼容（旧形状 `missing_evidence_kinds` 回填 `evidence_kinds`）；
- `EvidenceRef.task_id` 默认 None。
"""

from __future__ import annotations

import pytest
from pydantic import ValidationError

from app import ops_state


def test_task_spec_new_fields_default_and_old_construction():
    """旧四参构造仍合法；新字段默认值逐项断言；未知额外键仍被拒。"""
    old = ops_state.TaskSpec(task_id="a-inv", domain="A", objective="核验", tool_hints=[])
    assert old.kind == "investigate" and old.title == "" and old.questions == []
    assert old.evidence_kinds == [] and old.playbook_ids == [] and old.allowed_tools == []
    assert old.entity_scope == {} and old.max_steps == 4 and old.max_tool_calls == 12
    assert old.domain == "A"
    no_domain = ops_state.TaskSpec(task_id="t1", kind="baseline_probe", title="基础取证",
                                   questions=["查订单"], evidence_kinds=["order_snapshot"],
                                   playbook_ids=["generic_baseline"],
                                   allowed_tools=["db_readonly:order_snapshot"],
                                   entity_scope={"order_id": 11},
                                   max_steps=2, max_tool_calls=6)
    assert no_domain.domain is None and no_domain.kind == "baseline_probe"
    assert no_domain.allowed_tools == ["db_readonly:order_snapshot"]
    with pytest.raises(ValidationError):
        ops_state.TaskSpec(task_id="t1", kind="unknown_kind")
    with pytest.raises(ValidationError):
        ops_state.TaskSpec(task_id="t1", surprise=1)


def test_task_plan_kind_enum_and_default():
    """TaskPlan.kind 默认 scenario；四类枚举外值拒。"""
    plan = ops_state.TaskPlan(tasks=[])
    assert plan.kind == "scenario"
    for kind in ("scenario", "followup", "generic", "unknown"):
        assert ops_state.TaskPlan(tasks=[], kind=kind).kind == kind
    with pytest.raises(ValidationError):
        ops_state.TaskPlan(tasks=[], kind="dispatch")


def test_triage_and_verification_models():
    """TriageDecision 三态与 VerificationResult 形状。"""
    triage = ops_state.TriageDecision(raw_type="PAY_ORDER_MISMATCH", status="resolved",
                                      taxonomy_node="biz.order.paid_not_posted",
                                      scenario_id="payment_not_posted", reason="exact_type",
                                      needs_human=False)
    assert triage.scenario_id == "payment_not_posted"
    assert ops_state.TriageDecision(raw_type=None, status="unknown",
                                    needs_human=True,
                                    manual_reason="no_scenario").needs_human is True
    with pytest.raises(ValidationError):
        ops_state.TriageDecision(raw_type="X", status="weird")
    ok = ops_state.VerificationResult(passed=True)
    assert ok.errors == [] and ok.repaired is False and ok.needs_human is False
    bad = ops_state.VerificationResult(passed=False, errors=[{"code": "evidence_missing"}],
                                       needs_human=True)
    assert bad.passed is False and bad.errors[0]["code"] == "evidence_missing"


def test_investigation_result_optional_domain_and_task_fields():
    """domain 可省，task_id/stop_reason 可选；findings 仍需至少一条证据 id。"""
    res = ops_state.InvestigationResult(task_id="t1", stop_reason="max_steps", findings=[],
                                        unresolved=[], missing_evidence=["x"])
    assert res.domain is None and res.task_id == "t1" and res.stop_reason == "max_steps"
    with pytest.raises(ValidationError):
        ops_state.InvestigationResult(domain="order", findings=[])   # 域码仍只认 A~E
    with pytest.raises(ValidationError):
        ops_state.Finding(statement="无据", evidence_ids=[])


def test_followup_request_old_new_compat():
    """旧形状回填 evidence_kinds；新形状不要求 domain；新旧并存以新为准。"""
    old = ops_state.FollowupRequest(domain="B", missing_evidence_kinds=["channel_query"],
                                    questions=["查单结果？"], reason="需要通道读数")
    assert old.evidence_kinds == ["channel_query"] and old.domain == "B"
    new = ops_state.FollowupRequest(evidence_kinds=["payment_facts"], questions=["金额？"],
                                    reason="缺支付事实")
    assert new.domain is None and new.missing_evidence_kinds == []
    assert new.evidence_kinds == ["payment_facts"]
    both = ops_state.FollowupRequest(domain="B", missing_evidence_kinds=["old_kind"],
                                     evidence_kinds=["new_kind"], questions=[], reason="r")
    assert both.evidence_kinds == ["new_kind"]
    with pytest.raises(ValidationError):
        ops_state.FollowupRequest(domain="B", missing_evidence_kinds=["k"],
                                  questions=[], reason="r", tools=["x"])


def test_followup_validate_legacy_and_new_shape():
    """旧形状按原规则校验（未注册域/缺口空均拒）；新形状按 evidence_kinds 非空校验。"""
    tools = {"A": frozenset({"t"}), "B": frozenset({"t"})}
    old = ops_state.FollowupRequest(domain="B", missing_evidence_kinds=["k"],
                                    questions=[], reason="r")
    ops_state.validate_followup_request(old, allowed_tools=tools)
    with pytest.raises(ops_state.FollowupViolation):
        ops_state.validate_followup_request(
            old.model_copy(update={"domain": "D"}), allowed_tools=tools)
    with pytest.raises(ops_state.FollowupViolation):
        ops_state.validate_followup_request(
            old.model_copy(update={"missing_evidence_kinds": []}), allowed_tools=tools)
    new = ops_state.FollowupRequest(evidence_kinds=["payment_facts"], questions=[], reason="r")
    ops_state.validate_followup_request(new, allowed_tools=tools)
    with pytest.raises(ops_state.FollowupViolation):
        ops_state.validate_followup_request(
            new.model_copy(update={"evidence_kinds": []}), allowed_tools=tools)


def test_evidence_ref_task_id_default_none():
    ref = ops_state.EvidenceRef(id=1, incident_id=7, domain="A")
    assert ref.task_id is None
    assert ops_state.EvidenceRef(id=1, incident_id=7, domain="A", task_id="t1").task_id == "t1"
