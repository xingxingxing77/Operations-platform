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
    assert summary["scenario_count"] == 24            # C-P3：+三条指标规则；R-P8 +Redis 内存告警
    assert summary["emitted_type_count"] == 24
    assert summary["alias_count"] == 1
    assert summary["hypothesis_count"] == 29          # H8 保留空号；C-P3 +H27/H28/H29；R-P8 +H30
    assert summary["planner_action_scenario_count"] == 9   # R6b：+es_sync_failure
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


#: P1-3 起允许自动起草的场景（正白名单非空）；其余 9 个场景只诊断/只读。
_PLANNER_SCENARIOS = {
    "payment_not_posted": {"reconcile_order_payment"},
    "receive_state_conflict": {"reconcile_receive_status"},
    "soft_deleted_active_order": {"restore_order_visibility"},
    "timeout_cancel_missing": {"run_timeout_cancel_sweep"},
    "refund_status_unknown": {"reconcile_refund_status"},
    "seckill_stock_mismatch": {"reconcile_seckill_stock"},
    "return_handle_overdue": {"handle_return_apply"},
    "coupon_not_returned": {"return_coupon_by_order"},
    "es_sync_failure": {"replay_es_sync_failure"},
}


def test_planner_whitelist_actions_are_registered_enabled_and_not_forbidden():
    """正白名单只能引用 enabled、非只读、未被本场景禁用的真实动作；只读旗标绝不进规划空间。"""
    root = Path(__file__).resolve().parents[2]
    actions = yaml.safe_load((root / "document/ops/actions.yaml").read_text(encoding="utf-8"))
    by_id = {row["action_id"]: row for row in actions["actions"]}
    actual = {s.scenario_id: set(s.planner_action_refs)
              for s in ops_scenarios.SCENARIOS if s.planner_action_refs}
    assert actual == _PLANNER_SCENARIOS
    readonly = {"flag_stale_unshipped", "flag_refund_amount_mismatch",
                "flag_low_stock", "flag_return_refund_mismatch"}
    for spec in ops_scenarios.SCENARIOS:
        assert not (set(spec.planner_action_refs) & readonly), spec.scenario_id
        for ref in spec.planner_action_refs:
            row = by_id.get(ref)
            assert row is not None, f"{spec.scenario_id} 引用了不存在动作 {ref}"
            assert row.get("enabled") is True, f"{spec.scenario_id} 的正白名单动作 {ref} 未启用"
            assert str(row.get("status") or "") != "readonly", \
                f"{spec.scenario_id} 的正白名单动作 {ref} 是只读档"
            assert ref not in spec.forbidden_action_refs, \
                f"{spec.scenario_id} 的正白名单动作 {ref} 同时被列为禁动作"


def test_strict_hypotheses_cover_unknown_refund_and_points_gaps():
    """通道不可用的退款未知与无明细账的积分缺口：只能 unknown（评测 NONE 口径）。"""
    refund = ops_scenarios.get_scenario("refund_status_unknown")
    assert {"H17", "H18"} <= set(refund.strict_hypotheses)
    points = ops_scenarios.get_scenario("points_ledger_missing")
    assert "H21" in points.strict_hypotheses


def test_deterministic_dispatch_adds_strict_evidence_domains():
    """确定性派单域 = 必派域 + strict 假设必需证据所在域（超时场景要补 B 域通道读数）。"""
    from app import ops_evidence_plan

    timeout = ops_scenarios.get_scenario("timeout_cancel_missing")
    assert ops_evidence_plan.deterministic_domains(timeout) == ("A", "E", "B")
    payment = ops_scenarios.get_scenario("payment_not_posted")
    assert ops_evidence_plan.deterministic_domains(payment) == ("A", "B", "E")
    refund = ops_scenarios.get_scenario("refund_not_initiated")
    assert ops_evidence_plan.deterministic_domains(refund) == ("B", "D")


def test_case_level_forbidden_actions_are_real_and_never_the_expected_action():
    """评测单案的 `forbidden_action` 也是同一套动作名，且不能与本案期望动作自相矛盾。

    场景级禁动作与 case-level 禁动作是两层：同一 PAY_ORDER_MISMATCH 场景里，
    “正常延迟/通道不可用”要禁 `reconcile_order_payment`，而真回调丢失案它正是期望动作。
    因此 case-level 不强制属于场景级集合，只要求名字真实存在且不与期望动作冲突。
    """
    root = Path(__file__).resolve().parents[2]
    actions = yaml.safe_load((root / "document/ops/actions.yaml").read_text(encoding="utf-8"))
    known = {row["action_id"] for row in actions["actions"]}
    corpus = json.loads((root / "mall-ai/evals/ops_diagnosis_cases.json").read_text(encoding="utf-8"))
    checked = 0
    for case in corpus["cases"]:
        forbidden = case.get("forbidden_action")
        if not forbidden:
            continue
        checked += 1
        assert forbidden in known, f"{case['case_id']} 禁用了不存在动作 {forbidden}"
        assert forbidden != case.get("expected_action"), \
            f"{case['case_id']} 同时把 {forbidden} 当期望动作和禁动作"
    assert checked > 0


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
        # P4-1 三条新规则的模板 → 场景映射
        "A_ORDER_IDEMPOTENCY_SUSPECT": "order_idempotency_suspect",
        "A_UNSHIPPED_OVER_SLA": "unshipped_over_sla",
        "E_DLQ_BACKLOG": "dlq_backlog",
        "E_HTTP_5XX_RATE_HIGH": "http_5xx_rate_high",
        "E_HTTP_P99_HIGH": "http_p99_high",
        "E_DATASOURCE_POOL_EXHAUSTED": "datasource_pool_exhausted",
        "E_REDIS_MEMORY_HIGH": "redis_memory_high",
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


# ---------------- 场景证据 ↔ 域工具一致性（2026-10-26 券场景现证补缺） ----------------

#: 由检测/观察上游写入的事件证据，不要求调查员用工具自取（L1d/L1f）
_UPSTREAM_EVIDENCE_KINDS = frozenset({
    "message_attempt", "rabbitmq_queue", "redis_stock_mismatch", "metric_snapshot",
})


def test_every_scenario_evidence_is_reachable_by_a_domain_tool_or_upstream():
    """每个场景声明的证据 kind，必须在必派/允许扩派域的工具白名单里有对应查询，或属观察上游证据。

    反例（2026-10-26 真机）：coupon_not_returned 声明 coupon_state，但 D 域只有 return_apply_state
    ⇒ 模型看不到券历史、H12 永远 unknown。本判据防止同类「场景要证据、工具却没有」再次发生。
    """
    from app.tools import ops_tools

    kind_by_tool: dict[str, str] = {
        f"db_readonly:{spec.query_id}": spec.query_id for spec in ops_tools.QUERY_CATALOG
    }
    for special in ("active_pay_query", "trade_events", "order_timeline", "search_runbook"):
        kind_by_tool[special] = special

    missing: list[tuple[str, str, tuple[str, ...]]] = []
    for spec in ops_scenarios.SCENARIOS:
        domains = set(spec.required_domains) | set(spec.allowed_expansion_domains)
        for ev in spec.evidence_requirements:
            kind = ev.kind
            if kind in _UPSTREAM_EVIDENCE_KINDS:
                continue
            reachable = any(
                kind_by_tool.get(name) == kind
                for domain in domains
                for name in ops_tools.TOOL_WHITELIST.get(domain, ())
            )
            if not reachable:
                missing.append((spec.scenario_id, kind, tuple(sorted(domains))))
    assert not missing, f"场景证据没有域内工具：{missing}"


#: 由观察上游/评测工装注入的事实键（不走 DB 查询列）：秒杀 Redis 对账与 RabbitMQ 队列统计。
_UPSTREAM_FACT_KEYS = frozenset({
    "redis_stock", "db_stock", "consumers",
    "server_error_rate", "window_p99_ms", "pool_utilization", "pool_waiting",
    "redis_memory_utilization",
})


def test_every_auto_rule_fact_key_is_produced_by_a_reachable_query():
    """确定性规则的事实键必须真的由场景可达域的查询产出——否则规则声明得再对也永不触发。

    D4b 现证的同类静默失效：规则键 `return_amount` 只存在于 B 域 refund_state 的 SELECT，
    D 域 return_apply_state 不选它（场景指引却写着两者都有）⇒ 模型按指引查 D 时拿不到金额。
    本条锁「至少有一个可达工具产这个键」；工具契约与指引的逐列对齐仍靠人工复核。
    """
    from app.tools import ops_tools

    field_by_tool: dict[str, set[str]] = {}
    for spec in ops_tools.QUERY_CATALOG:
        field_by_tool[f"db_readonly:{spec.query_id}"] = set(
            ops_tools._FACT_FIELDS.get(spec.query_id, "").split())
    for special in ("active_pay_query", "trade_events"):
        field_by_tool[special] = set(ops_tools._FACT_FIELDS.get(special, "").split())

    missing: list[tuple[str, str, str]] = []
    for spec in ops_scenarios.SCENARIOS:
        domains = set(spec.required_domains) | set(spec.allowed_expansion_domains)
        keys: set[str] = set()
        for domain in domains:
            for tool in ops_tools.TOOL_WHITELIST.get(domain, ()):
                keys |= field_by_tool.get(tool, set())
        for rule in spec.auto_rules:
            for key in (rule.fact_key, rule.other_fact_key):
                if key and key not in keys and key not in _UPSTREAM_FACT_KEYS:
                    missing.append((spec.scenario_id, rule.hypothesis_id, key))
    assert not missing, f"规则事实键没有可达工具产列：{missing}"
