# -*- coding: utf-8 -*-
"""L3 场景注册表判据：类型覆盖、别名、未知、冲突、必派域与评测同版本。

每条都对应 L3 卡的一句硬要求：
- §5-1 全部真实 emitted type（含 A1 的金额变体）都有场景；
- §5-3 别名只指向同一规范对象，冲突别名/重复映射启动即拒；
- §6-7 未知 type 返回 unknown，不回退 A 场景；
- §6-5 + §8 生产与评测同版本：评测模板的 expect_domains / allow_unknown 必须与注册表一致；
- §4 禁动作只引用既有动作注册表，不复制风险等级。
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest
import yaml

from app import ops_rules, ops_scenarios


def test_registry_self_check_passes():
    ops_scenarios.validate_registry()


def test_summary_counts_and_digest_are_stable():
    summary = ops_scenarios.registry_summary()
    assert summary["scenario_count"] == 17
    assert summary["emitted_type_count"] == 17
    assert summary["alias_count"] == 1
    assert summary["hypothesis_count"] == 22          # H8 保留空号，不重排
    assert len(summary["digest"]) == 64
    assert summary["digest"] == ops_scenarios.registry_digest()


def test_every_emitted_rule_type_resolves_exactly():
    """逐条扫非别名规则：所有真实落库 type 都能精确解析（⛔ 靠前缀）。"""
    for rule in ops_rules.RULES:
        if rule.source == "alias":
            continue
        resolution = ops_scenarios.resolve_scenario(rule.incident_type)
        assert resolution.status == ops_scenarios.RESOLVED, rule.incident_type
        assert resolution.reason == "exact_type"
        assert rule.rule_id in resolution.matched_rule_refs


def test_a1_amount_variant_is_registered():
    """A1 除 PAY_ORDER_MISMATCH 外还会落 PAY_AMOUNT_MISMATCH（ops_detect.classify）——两个都要在册。"""
    for emitted in ("PAY_ORDER_MISMATCH", "PAY_AMOUNT_MISMATCH"):
        resolution = ops_scenarios.resolve_scenario(emitted)
        assert resolution.resolved
        assert resolution.scenario_id in ("payment_not_posted", "payment_amount_mismatch")


def test_e2_is_an_alias_not_a_second_scenario():
    resolution = ops_scenarios.resolve_scenario("CANCEL_MESSAGE_NOT_CONSUMED")
    assert resolution.resolved
    assert resolution.reason == "legacy_alias"
    assert resolution.canonical_type == "TIMEOUT_UNPAID_NOT_CANCELLED"
    assert resolution.scenario_id == "timeout_cancel_missing"
    # 别名不能再被登记成 emitted_type（validate_registry 会拒）
    assert "CANCEL_MESSAGE_NOT_CONSUMED" not in {
        t for s in ops_scenarios.SCENARIOS for t in s.emitted_types}


def test_unknown_type_is_explicit_and_gets_no_tasks():
    for raw in (None, "", "   ", "SOMETHING_NEW"):
        resolution = ops_scenarios.resolve_scenario(raw)
        assert resolution.status == ops_scenarios.UNKNOWN
        assert resolution.needs_human is True
        assert ops_scenarios.allowed_domains(resolution) == frozenset()


def test_duplicate_type_mapping_is_conflict_and_fails_validation():
    a = ops_scenarios.SCENARIO_BY_ID["low_stock"]
    b = ops_scenarios.SCENARIO_BY_ID["stock_lock_mismatch"]
    clash = ops_scenarios.ScenarioSpec(
        scenario_id="clash", emitted_types=a.emitted_types, rule_refs=("X",), aliases=(),
        required_domains=("C",), allowed_expansion_domains=(), hypothesis_ids=("H7",),
        evidence_requirements=(), planning_constraints=(), forbidden_action_refs=(),
        unknown_policy="manual_classification", business_evidence_refs=())
    with pytest.raises(ops_scenarios.ScenarioRegistryError):
        ops_scenarios.validate_registry((a, b, clash))
    resolution = ops_scenarios.resolve_scenario("LOW_STOCK", registry=(a, clash))
    assert resolution.status == ops_scenarios.CONFLICT
    assert resolution.needs_human is True


def test_required_and_expansion_are_disjoint_and_known():
    for spec in ops_scenarios.SCENARIOS:
        assert not (set(spec.required_domains) & set(spec.allowed_expansion_domains))
        assert set(spec.required_domains) <= set(ops_scenarios.ALL_DOMAINS)
        assert set(spec.allowed_expansion_domains) <= set(ops_scenarios.ALL_DOMAINS)


def test_hypothesis_ids_are_unique_and_known():
    ids = [h.hypothesis_id for h in ops_scenarios.HYPOTHESES]
    assert len(ids) == len(set(ids))
    assert "H8" not in ids                       # 空号保留，不把后面的编号前移
    for spec in ops_scenarios.SCENARIOS:
        for hid in spec.hypothesis_ids:
            assert hid in ops_scenarios.HYPOTHESIS_BY_ID


def test_forbidden_actions_only_reference_existing_registry():
    """禁动作只存名字，⛔ 不复制风险等级；名字必须真实存在于动作注册表。"""
    root = Path(__file__).resolve().parents[2]      # 仓库根（mall-dev）
    actions = yaml.safe_load((root / "document/ops/actions.yaml").read_text(encoding="utf-8"))
    known = {row["action_id"] for row in actions["actions"]}
    for spec in ops_scenarios.SCENARIOS:
        for ref in spec.forbidden_action_refs:
            assert ref in known, f"{spec.scenario_id} 引用了不存在动作 {ref}"


def test_eval_corpus_uses_the_same_registry_version():
    """生产/评测同版本：模板期望域与 allow_unknown 必须能从注册表复算出来。"""
    root = Path(__file__).resolve().parents[1]
    corpus = json.loads((root / "evals/ops_diagnosis_cases.json").read_text(encoding="utf-8"))
    template_scenario = {
        "A_CALLBACK_LOST_PLAIN": "payment_not_posted",
        "A_CALLBACK_LOST_DUPLICATE": "payment_not_posted",
        "A_CALLBACK_LOST_ORDER_CANCELLED": "payment_not_posted",
        "A_TX_ROLLBACK_STOCK_SHORT": "payment_not_posted",
        "A_TX_ROLLBACK_INTEGRAL_FAIL": "payment_not_posted",
        "PAY_AMOUNT_MISMATCH_SHORT_1CENT": "payment_amount_mismatch",
        "PAY_AMOUNT_MISMATCH_OVER_1YUAN": "payment_amount_mismatch",
        "PAY_AMOUNT_MISMATCH_ZERO": "payment_amount_mismatch",
        "NORMAL_DELAY_WAITING_BUYER": "payment_not_posted",
        "NORMAL_DELAY_TRADE_CREATED": "payment_not_posted",
        "CHANNEL_UNAVAILABLE_LOCAL_EVIDENCE": "payment_not_posted",
        "C_STOCK_LOCK_NEGATIVE": "stock_lock_mismatch",
        "C_LOW_STOCK": "low_stock",
        "D_RETURN_REFUND_MISMATCH": "return_refund_mismatch",
        "A_TIMEOUT_NOT_CANCELLED": "timeout_cancel_missing",
        "D_COUPON_NOT_RETURNED": "coupon_not_returned",
        "C_SECKILL_STOCK_MISMATCH": "seckill_stock_mismatch",
        "A_PAID_ORDER_CLOSED": "paid_order_closed",
        "A_RECEIVE_STATE_CONFLICT": "receive_state_conflict",
        "A_SOFT_DELETED_ACTIVE": "soft_deleted_active_order",
        "B_REFUND_NOT_INITIATED": "refund_not_initiated",
        "B_REFUND_STATUS_UNKNOWN": "refund_status_unknown",
        "B_REFUND_DONE_STILL_PROCESSING": "refund_done_still_processing",
        "D_RETURN_HANDLE_OVERDUE": "return_handle_overdue",
        "D_POINTS_LEDGER_MISSING": "points_ledger_missing",
        "E_ES_SYNC_FAIL_PENDING": "es_sync_failure",
        "E_CANCEL_MESSAGE_NOT_CONSUMED": "timeout_cancel_missing",
    }
    for tpl in corpus["templates"]:
        spec = ops_scenarios.SCENARIO_BY_ID[template_scenario[tpl["template_id"]]]
        assert list(tpl["expect_domains"]) == list(spec.required_domains), tpl["template_id"]
        for hid in tpl.get("allow_unknown") or []:
            assert hid in spec.hypothesis_ids, (tpl["template_id"], hid)
        if tpl.get("expect_root_cause") and tpl["expect_root_cause"] != "NONE":
            expected_type = tpl["expect_root_cause"]
            assert (expected_type in spec.emitted_types
                    or ops_scenarios.resolve_scenario(expected_type).scenario_id == spec.scenario_id)
