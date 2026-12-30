# -*- coding: utf-8 -*-
"""AG-P2 Task 3 判据：document/ops/registry/ 与旧 ops_scenarios / ops_tools 逐字段等价。

数据从旧常量生成后，本文件锁定：
- 24 场景 / 29 假设 / 17 工具 / 12 查询 / 19 证据种类（17 场景 + order_timeline + comment_ai_fail_list）；
- 每个场景的业务字段与 legacy 夹具逐项相等；
- 类型解析（含别名）与旧实现同结果；未知类型不回落；
- 场景引用的动作名真实存在于 document/ops/actions.yaml。
"""

from __future__ import annotations

import json
from pathlib import Path

import yaml

from app import ops_scenarios
from app.ops_registry.loader import load_registry
from app.tools import ops_tools

ROOT = Path(__file__).resolve().parents[2]
FIXTURE = Path(__file__).resolve().parent / "fixtures" / "ops_registry_legacy.json"

_SCENARIO_FIELDS = (
    "emitted_types", "rule_refs", "aliases", "required_domains", "allowed_expansion_domains",
    "hypothesis_ids", "evidence_requirements", "planning_constraints", "forbidden_action_refs",
    "unknown_policy", "business_evidence_refs", "review_status", "guidance", "auto_rules",
    "force_unknown_rules", "strict_hypotheses", "repair_action_by_hypothesis",
    "title_gated_repair_actions", "planner_action_refs",
)


def _norm(value):
    """与 JSON 夹具同形归一：pydantic 模型转 dict，tuple→list，递归。"""
    if hasattr(value, "model_dump"):
        return _norm(value.model_dump())
    if isinstance(value, (list, tuple)):
        return [_norm(v) for v in value]
    if isinstance(value, dict):
        return {k: _norm(v) for k, v in value.items()}
    return value


def _registry():
    loaded = load_registry(primary_dir=ROOT / "document" / "ops" / "registry")
    assert loaded.source == "primary", loaded.degraded_reason
    assert loaded.registry is not None
    return loaded.registry


def test_repository_registry_loads_and_counts():
    registry = _registry()
    fixture = json.loads(FIXTURE.read_text(encoding="utf-8"))

    assert len(registry.scenarios) == 24
    assert len(registry.hypotheses) == 29
    assert len(registry.capabilities) == 17
    assert len(registry.queries) == 12
    assert len(registry.evidence_kinds) == 19
    assert len(registry.playbooks) >= 3
    assert registry.registry_version == "2026-12-30.1"
    assert len(registry.digest()) == 64
    assert len(registry.taxonomy_nodes) >= 26
    assert registry.summary()["scenario_count"] == fixture["summary"]["scenario_count"]
    assert registry.summary()["hypothesis_count"] == fixture["summary"]["hypothesis_count"]
    assert registry.summary()["alias_count"] == 1
    assert registry.summary()["planner_action_scenario_count"] == 9


def test_every_scenario_field_matches_legacy_fixture():
    registry = _registry()
    fixture = json.loads(FIXTURE.read_text(encoding="utf-8"))
    legacy_by_id = {row["scenario_id"]: row for row in fixture["scenarios"]}
    new_by_id = {s.scenario_id: s for s in registry.scenarios}
    assert set(new_by_id) == set(legacy_by_id)

    for sid, legacy in legacy_by_id.items():
        scenario = new_by_id[sid]
        for field in _SCENARIO_FIELDS:
            actual = _norm(getattr(scenario, field))
            expected = _norm(legacy[field])
            assert actual == expected, f"{sid}.{field} 与旧注册表不一致"


def test_every_hypothesis_matches_legacy_fixture():
    registry = _registry()
    fixture = json.loads(FIXTURE.read_text(encoding="utf-8"))
    legacy_by_id = {row["hypothesis_id"]: row for row in fixture["hypotheses"]}
    new_by_id = {h.hypothesis_id: h for h in registry.hypotheses}
    assert set(new_by_id) == set(legacy_by_id)
    for hid, legacy in legacy_by_id.items():
        actual = _norm(new_by_id[hid].model_dump())
        assert actual == _norm(legacy), f"{hid} 与旧假设不一致"


def test_capabilities_and_queries_match_legacy_fixture():
    registry = _registry()
    fixture = json.loads(FIXTURE.read_text(encoding="utf-8"))

    assert {c.id for c in registry.capabilities} == set(fixture["capabilities"])
    for cap in registry.capabilities:
        legacy_schema = fixture["capabilities"][cap.id]["schema"]
        assert set(cap.input_schema) == set(legacy_schema["properties"]), cap.id
        for name, prop in legacy_schema["properties"].items():
            entry = cap.input_schema[name]
            assert entry.get("type") == prop.get("type"), (cap.id, name)
            if prop.get("type") == "integer":
                assert entry.get("min", entry.get("minimum")) == prop.get("minimum"), (cap.id, name)
                if name == "limit":
                    assert entry.get("max") == prop.get("maximum")
        assert list(cap.input_schema) == list(fixture["capabilities"][cap.id]["params"]), cap.id

    legacy_queries = {q["query_id"]: q for q in fixture["queries"]}
    assert {q.id for q in registry.queries} == set(legacy_queries)
    for query in registry.queries:
        legacy = legacy_queries[query.id]
        assert query.sql == legacy["sql"], query.id
        assert list(query.params) == legacy["params"], query.id


def test_all_emitted_types_resolve_through_taxonomy_and_scenario():
    registry = _registry()
    for scenario in registry.scenarios:
        for emitted in scenario.emitted_types:
            node, reason = registry.resolve_taxonomy(emitted)
            assert node is not None and reason == "exact_type", emitted
            resolution = registry.resolve_scenario(emitted)
            assert resolution.scenario_id == scenario.scenario_id
            assert resolution.status == "resolved"
            legacy = ops_scenarios.resolve_scenario(emitted)
            assert resolution.scenario_id == legacy.scenario_id
            assert resolution.status == legacy.status
            assert resolution.reason == legacy.reason
            assert _norm(resolution.matched_rule_refs) == _norm(legacy.matched_rule_refs)
            assert _norm(resolution.required_domains) == _norm(legacy.required_domains)
            assert _norm(resolution.allowed_expansion_domains) == _norm(legacy.allowed_expansion_domains)
            assert _norm(resolution.hypothesis_ids) == _norm(legacy.hypothesis_ids)


def test_unknown_policy_and_aliases_match_old_behavior():
    registry = _registry()
    assert registry.legacy_type_aliases == ops_scenarios.LEGACY_TYPE_ALIASES

    alias = registry.resolve_scenario("CANCEL_MESSAGE_NOT_CONSUMED")
    legacy_alias = ops_scenarios.resolve_scenario("CANCEL_MESSAGE_NOT_CONSUMED")
    assert alias.status == legacy_alias.status == "resolved"
    assert alias.reason == legacy_alias.reason == "legacy_alias"
    assert alias.canonical_type == legacy_alias.canonical_type
    assert alias.scenario_id == legacy_alias.scenario_id

    for raw in (None, "", "   ", "SOMETHING_NEW"):
        resolution = registry.resolve_scenario(raw)
        assert resolution.status == "unknown"
        assert resolution.needs_human is True


def test_action_refs_exist_in_actions_registry():
    registry = _registry()
    actions = yaml.safe_load(
        (ROOT / "document" / "ops" / "actions.yaml").read_text(encoding="utf-8"))
    known = {row["action_id"] for row in actions["actions"]}
    referenced: set[str] = set()
    for scenario in registry.scenarios:
        referenced.update(scenario.forbidden_action_refs)
        referenced.update(scenario.planner_action_refs)
        referenced.update(a for _h, a in scenario.repair_action_by_hypothesis)
        referenced.update(a for _h, a, _t in scenario.title_gated_repair_actions)
    assert referenced <= known, sorted(referenced - known)


def test_evidence_kinds_keep_real_names_and_providers():
    registry = _registry()
    by_id = {k.id: k for k in registry.evidence_kinds}
    for scenario in registry.scenarios:
        for req in scenario.evidence_requirements:
            assert req.kind in by_id, req.kind
    for no_provider in ("message_attempt", "metric_snapshot", "rabbitmq_queue"):
        assert by_id[no_provider].providers == []
    assert by_id["order_timeline"].providers == ["order_timeline"]
    assert by_id["payment_facts"].providers == ["db_readonly:payment_facts"]


def test_playbooks_have_front_matter_and_required_ids():
    registry = _registry()
    ids = {p.id for p in registry.playbooks}
    assert {"order_payment_consistency", "inventory_consistency", "message_async"} <= ids
    for book in registry.playbooks:
        assert book.version >= 1
        assert book.body.strip()
        assert book.taxonomy_nodes
        assert book.evidence_kinds
        for kind in book.evidence_kinds:
            assert kind in {k.id for k in registry.evidence_kinds}


def test_capability_provider_binding_uses_real_tool_names():
    registry = _registry()
    assert registry.capabilities_by_legacy_domain("A") == ops_tools.TOOL_WHITELIST["A"]
    assert registry.capabilities_by_legacy_domain("B") == ops_tools.TOOL_WHITELIST["B"]
    assert registry.capabilities_by_legacy_domain("C") == ops_tools.TOOL_WHITELIST["C"]
    assert registry.capabilities_by_legacy_domain("D") == ops_tools.TOOL_WHITELIST["D"]
    assert registry.capabilities_by_legacy_domain("E") == ops_tools.TOOL_WHITELIST["E"]


async def test_scenarios_route_projection_adds_taxonomy_evidence_and_registry_meta(build_app):
    """AG-P2 §11.4：GET /ops/scenarios 保留旧字段并新增 taxonomy_nodes/evidence_kinds/registry_*。"""
    import httpx
    from conftest import INTERNAL_TOKEN

    app = build_app()

    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                 base_url="http://ai.invalid") as client:
        resp = await client.get("/ops/scenarios",
                                headers={"X-Mall-Internal-Token": INTERNAL_TOKEN})

    assert resp.status_code == 200
    data = resp.json()["data"]
    assert data["scenario_count"] == 24
    assert data["hypothesis_count"] == 29
    assert data["registry_source"] == "primary"
    assert data["registry_degraded"] is False
    assert "registry_degraded_reason" in data
    assert len(data["registry_digest"]) == 64
    assert len(data["taxonomy_nodes"]) >= 26
    assert len(data["evidence_kinds"]) == 19
    assert len(data["scenarios"]) == 24
    first = data["scenarios"][0]
    assert "name" in first and "hypotheses" in first
    node = next(n for n in data["taxonomy_nodes"] if n["id"] == "biz.order.paid_not_posted")
    assert node["name"] == "支付成功但订单未更新（回调丢失/重复）"
    assert "payment_not_posted" in node["default_scenarios"]
    kind = next(k for k in data["evidence_kinds"] if k["id"] == "payment_facts")
    assert kind["family"] == "payment"
