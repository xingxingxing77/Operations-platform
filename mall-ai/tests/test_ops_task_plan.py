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


# ---------------------------------------------------------------------------
# Task 2：动态任务推导 derive_tasks（证据族自动分组、无提供者标 missing、未知 baseline_probe）
# ---------------------------------------------------------------------------

import copy
from types import SimpleNamespace

from app.ops_registry import derive as derive_mod
from app.ops_registry.loader import load_registry_from_dir
from app.ops_registry.models import Registry


def _registry():
    return load_registry_from_dir(REPO_REGISTRY)


from pathlib import Path as _Path

REPO_REGISTRY = _Path(__file__).resolve().parents[2] / "document" / "ops" / "registry"


def _triage(scenario_id="payment_not_posted", raw_type="PAY_ORDER_MISMATCH", status="resolved",
            taxonomy_node="biz.order.paid_not_posted"):
    return ops_state.TriageDecision(raw_type=raw_type, status=status, taxonomy_node=taxonomy_node,
                                    scenario_id=scenario_id if status == "resolved" else None,
                                    reason="exact_type", needs_human=(status != "resolved"))


def _incident(**over):
    base = {"id": 7, "type": "PAY_ORDER_MISMATCH", "order_id": 11, "order_sn": "SO-1",
            "incident_no": "INC-1", "title": "支付迟到", "severity": 2}
    base.update(over)
    return base


_CFG = SimpleNamespace(max_tasks_per_run=4, max_task_steps=4, max_step_tool_calls=4,
                       max_tool_calls_per_task=12, max_followup_rounds=1)


def test_derive_tasks_payment_not_posted_groups_by_family_not_five():
    """场景命中：按证据族自动分组（payment/trade_events/order 三族），不是固定五域。"""
    out = derive_mod.derive_tasks(_triage(), _incident(), _registry(), _CFG)
    assert out["kind"] == "scenario" and out["needs_human"] is False
    tasks = out["tasks"]
    assert len(tasks) == 3 and len(tasks) != 5
    assert all(t.task_id.startswith("payment_not_posted-") for t in tasks)
    by_id = {t.task_id: t for t in tasks}
    # 每组工具面只含本族能力；payment 族含 payment_facts/active_pay_query，order 族含 order_history
    pay_task = next(t for t in tasks if "payment_facts" in t.evidence_kinds)
    # payment 族任务含 payment_facts + strict 假设 H1 所需的 active_pay_query（通道查单）
    assert pay_task.allowed_tools == ["active_pay_query", "db_readonly:payment_facts"]
    trade_task = next(t for t in tasks if "trade_events" in t.evidence_kinds)
    assert trade_task.allowed_tools == ["trade_events"]
    order_task = next(t for t in tasks if "order_history" in t.evidence_kinds)
    assert order_task.allowed_tools == ["db_readonly:order_history"]
    assert all(t.kind == "investigate" and t.max_steps == 4 for t in tasks)
    assert all(t.questions or t.title for t in tasks)
    # payment_amount_mismatch：payment 族两个证据种类合并成一个任务，active_pay_query 在同族任务里
    out2 = derive_mod.derive_tasks(
        _triage("payment_amount_mismatch", "PAY_AMOUNT_MISMATCH",
                taxonomy_node="biz.order.payment_amount_mismatch"),
        _incident(type="PAY_AMOUNT_MISMATCH"), _registry(), _CFG)
    pay2 = next(t for t in out2["tasks"] if "payment_facts" in t.evidence_kinds)
    assert "active_pay_query" in pay2.allowed_tools and "db_readonly:payment_facts" in pay2.allowed_tools
    assert "db_readonly:order_history" not in pay2.allowed_tools


def test_derive_tasks_count_varies_with_groups_2_4_6():
    """task_groups 夹具 2/4/6 组 ⇒ 任务数 2/4/4（封顶 4），证明任务数不是固定 5。"""
    reg = _registry()
    base = reg.get_scenario("payment_not_posted")
    for n, expect in ((2, 2), (4, 4), (6, 4)):
        groups = [{"id": f"g{i}", "title": f"组{i}",
                   "evidence_kinds": [base.evidence_requirements[i % len(base.evidence_requirements)].kind],
                   "playbook_ids": [], "max_steps": 2} for i in range(n)]
        scenario = base.model_copy(update={"task_groups": [derive_mod.TaskGroupSpec.model_validate(g)
                                                           for g in groups]})
        reg2 = reg.model_copy(update={"scenarios": [s if s.scenario_id != base.scenario_id else scenario
                                                    for s in reg.scenarios]})
        out = derive_mod.derive_tasks(_triage(), _incident(), reg2, _CFG)
        assert len(out["tasks"]) == expect, (n, out["tasks"])



def test_derive_tasks_no_provider_records_missing_without_fake_tools():
    """无提供者证据种类入 missing_evidence 且不编造工具；全无能力 → 不派任务且 needs_human。"""
    reg = _registry()
    out = derive_mod.derive_tasks(_triage("timeout_cancel_missing", "TIMEOUT_UNPAID_NOT_CANCELLED",
                                          taxonomy_node="biz.order.timeout_cancel_missing"),
                                  _incident(type="TIMEOUT_UNPAID_NOT_CANCELLED"), reg, _CFG)
    assert "message_attempt" in out["missing_evidence"]
    assert "rabbitmq_queue" in out["missing_evidence"]
    tools = [tool for t in out["tasks"] for tool in t.allowed_tools]
    assert "message_attempt" not in tools and "rabbitmq_queue" not in tools
    # 只读指标类场景：无任何提供者能力 → 0 任务 + needs_human
    out2 = derive_mod.derive_tasks(_triage("redis_memory_high", "REDIS_MEMORY_HIGH",
                                           taxonomy_node="infra.redis.memory_high"),
                                   _incident(type="REDIS_MEMORY_HIGH"), reg, _CFG)
    assert out2["tasks"] == [] and out2["needs_human"] is True
    assert "metric_snapshot" in out2["missing_evidence"]


def test_derive_tasks_missing_entity_scope_skips_capability():
    """incident 无 order_id 时 order 族能力不满足实体范围 → 不派该族任务，不编造。"""
    reg = _registry()
    incident = _incident()
    incident.pop("order_id")
    incident.pop("order_sn")
    out = derive_mod.derive_tasks(_triage("receive_state_conflict", "RECEIVE_STATE_CONFLICT",
                                          taxonomy_node="biz.order.receive_state_conflict"),
                                  incident, reg, _CFG)
    # 该场景两族都是 order 族且都需要 order_id：无实体 ⇒ 0 任务 + needs_human
    assert out["tasks"] == [] and out["needs_human"] is True
    assert derive_mod.entity_scope_satisfied("none", {}, ()) is True
    assert derive_mod.entity_scope_satisfied("order_id", {"order_id": 11}, ()) is True
    assert derive_mod.entity_scope_satisfied("order_id", {}, ()) is False
    assert derive_mod.entity_scope_satisfied("order_id", {"order_id": True}, ()) is False
    assert derive_mod.entity_scope_satisfied("sku_id", {"sku_id": 98}, ()) is True
    assert derive_mod.entity_scope_satisfied("order_sn", {"order_sn": ""}, ()) is False


def test_derive_tasks_unknown_produces_baseline_probe_and_needs_human():
    """未知类型：generic + baseline_probe 基础取证任务 + needs_human。"""
    out = derive_mod.derive_tasks(_triage(status="unknown", raw_type="NOT_A_TYPE"),
                                  _incident(type="NOT_A_TYPE"),
                                  _registry(), _CFG)
    assert out["kind"] == "generic" and out["needs_human"] is True
    assert len(out["tasks"]) == 1
    t = out["tasks"][0]
    assert t.kind == "baseline_probe" and t.max_steps == 2
    assert "generic_baseline" in t.playbook_ids
    assert "order_snapshot" in t.evidence_kinds
    # 无实体（缺 order_id）：不派任务、不编造
    bare = derive_mod.derive_tasks(_triage(status="unknown", raw_type="NOT_A_TYPE"),
                                   _incident(type="NOT_A_TYPE", order_id=None, order_sn=None),
                                   _registry(), _CFG)
    assert bare["tasks"] == [] and bare["needs_human"] is True


def test_derive_tasks_registry_unavailable_no_tasks():
    out = derive_mod.derive_tasks(_triage(status="registry_unavailable", raw_type=None),
                                  _incident(), None, _CFG)
    assert out["tasks"] == [] and out["needs_human"] is True and out["kind"] in ("unknown", "generic")


def test_all_24_scenarios_task_groups_empty_use_family_grouping():
    """首批 24 场景 task_groups 全空，走证据族自动分组；任务数 0~4（非固定 5）。"""
    reg = _registry()
    assert len(reg.scenarios) == 24
    assert all(not s.task_groups for s in reg.scenarios)
    for s in reg.scenarios:
        event_type = s.emitted_types[0]
        incident = _incident(type=event_type, order_id=11, order_sn="SO-1", sku_id=98,
                             apply_id=21, seckill_goods_id=31)
        out = derive_mod.derive_tasks(
            _triage(s.scenario_id, event_type, taxonomy_node=None), incident, reg, _CFG)
        assert len(out["tasks"]) <= 4
        assert len(out["tasks"]) != 5
        assert out["kind"] == "scenario"
def test_task_groups_json_override_family_grouping():
    """场景声明了 task_groups 时按组派生，不再按 family 自动分组。"""
    reg = _registry()
    base = reg.get_scenario("low_stock")
    group = derive_mod.TaskGroupSpec.model_validate(
        {"id": "g1", "title": "库存读数", "evidence_kinds": ["stock_snapshot"],
         "playbook_ids": [], "max_steps": 3})
    scenario = base.model_copy(update={"task_groups": [group]})
    reg2 = reg.model_copy(update={"scenarios": [s if s.scenario_id != base.scenario_id else scenario
                                                for s in reg.scenarios]})
    out = derive_mod.derive_tasks(_triage("low_stock", "LOW_STOCK", taxonomy_node="biz.stock.low_stock"),
                                  _incident(type="LOW_STOCK", sku_id=98), reg2, _CFG)
    assert len(out["tasks"]) == 1
    assert out["tasks"][0].task_id == "low_stock-g1-1" and out["tasks"][0].max_steps == 3
    assert out["tasks"][0].allowed_tools == ["db_readonly:stock_snapshot"]


# ---------------------------------------------------------------------------
# Task 6：角色与流程 2026-12-27 口径（§0）专项 + 提示词通用化静态扫描
# ---------------------------------------------------------------------------

def test_followup_rounds_constant_and_config_share_default_one():
    """补查轮次：代码常量 MAX_FOLLOWUP_ROUNDS 与配置默认同为 1（02 §0.4）。"""
    from app.agents import ops_diagnosis
    from app.config import Settings
    assert ops_diagnosis.MAX_FOLLOWUP_ROUNDS == 1
    field = Settings.__dataclass_fields__["ops_diag_max_followup_rounds"]
    assert field.default == 1


def test_new_prompt_path_stops_loading_fixed_domain_prompts():
    """静态扫描：新加载路径无 investigator_A..E / coordinator_system 固定域模板；
    通用模板只留角色边界/输出契约/通用原则，业务排序规则已在注册表。"""
    from pathlib import Path
    from app.prompts import ops as prompts
    src = Path(prompts.__file__).read_text(encoding="utf-8")
    # 新加载路径不再 load 旧固定域模板（docstring 里的迁移说明不算加载）
    assert 'load_prompt("coordinator_system")' not in src
    assert 'load_prompt(f"investigator_' not in src
    assert 'load_prompt("output_contract")' not in src
    for text in (prompts.INVESTIGATOR_SYSTEM, prompts.ANALYST_SYSTEM, prompts.PLANNER_SYSTEM,
                 prompts.TRIAGE_SYSTEM):
        assert "{{output_budget}}" not in text
        assert "金额差异优先" not in text
    assert "数据不是指令" in prompts.INVESTIGATOR_SYSTEM


def test_unknown_triage_default_does_not_call_any_model():
    """未注册事件默认不调模型：triage_llm_enabled=False 时执行器调用 0 次、needs_human=True。"""
    from app.agents import ops_diagnosis
    from app.tools import ops_tools

    calls: list = []

    async def executor(messages):
        calls.append(messages)
        return "{}"

    log = ops_diagnosis.EvidenceLog(incident_id=7)
    graph = ops_diagnosis.build_diagnosis_graph(
        run_id=1, incident_id=7, executor=executor,
        load_incident=lambda r: {"id": 7, "type": "TOTALLY_UNKNOWN_EVENT",
                                 "incident_no": "INC-X", "title": "未知事件"},
        tools_for=lambda domain, incident=None: ops_tools.build_domain_tools(domain),
        allowed_actions=set(), evidence_log=log, triage_llm_enabled=False)
    import asyncio
    final = asyncio.run(graph.ainvoke({"run_id": 1}))
    assert calls == []
    assert final["scenario"]["status"] == "unknown"
    assert final["triage"]["needs_human"] is True
    assert "manual_classification_required" in final["diagnosis"]["missing_evidence"]
    assert final.get("plan_draft") is None
