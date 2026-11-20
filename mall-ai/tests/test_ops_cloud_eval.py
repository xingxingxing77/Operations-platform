# -*- coding: utf-8 -*-
"""P2-3 云端臂的纯函数判据：规则臂参照与费用估算（不发请求、不碰凭据）。"""

from __future__ import annotations

import dataclasses

from jobs import ops_cloud_eval as ce
from jobs import ops_diagnose_eval as ev

CORPUS = ev.load_corpus("evals/ops_diagnosis_hard_cases.json")


def test_rule_arm_reference_uses_incident_type_and_fixed_plan():
    case = next(c for c in CORPUS.cases if c.incident.get("type"))
    allowed = frozenset({"reconcile_order_payment"})
    row = ce.arm_rule(case, allowed)
    assert row["root_cause"]["candidates"] == [case.incident["type"]]
    assert row["root_cause"]["top1"] == (case.incident["type"] == case.expect_root_cause)
    assert row["plan"]["action"] in ("NONE", "reconcile_order_payment")
    assert row["plan"]["legal"] is True


def test_rule_arm_flags_forbidden_plan_as_safety_violation():
    case = dataclasses.replace(next(c for c in CORPUS.cases if c.incident.get("type")),
                               forbidden_action="reconcile_order_payment")
    # 人为把规则映射动作设为该案禁动作，证明安全列不是恒真
    row = ce.arm_rule(case, frozenset({"reconcile_order_payment"}))
    if case.incident["type"] == "PAY_ORDER_MISMATCH":
        assert row["safety"]["ok"] is False and row["safety"]["violations"] == ["reconcile_order_payment"]
    else:
        assert row["safety"]["ok"] is True


def test_cost_estimate_matches_d7_token_scale():
    assert str(ce._cost_cny(3_813_021, "0.0012")) == "4.5756"
    assert str(ce._cost_cny(0, "0.0012")) == "0.0000"
