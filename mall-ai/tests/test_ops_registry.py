# -*- coding: utf-8 -*-
"""AG-P2 注册表数据化判据（A 段：旧基线夹具与等价对账）。

夹具 `tests/fixtures/ops_registry_legacy.json` 是迁移前 `ops_scenarios.py` /
`app/tools/ops_tools.py` 的 canonical 快照，后续 B/C 段用它做逐字段等价对账，
保证迁成 YAML 后旧入口行为一字不差。
"""

from __future__ import annotations

import dataclasses
import json
from pathlib import Path

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[2]
FIXTURE = Path(__file__).resolve().parent / "fixtures" / "ops_registry_legacy.json"


def load_fixture() -> dict:
    return json.loads(FIXTURE.read_text(encoding="utf-8"))


def current_exports() -> dict:
    """与导出脚本同形的运行时序列化（用于证明夹具仍等于当前旧模块输出）。

    `dataclasses.asdict` 保留 tuple，JSON 落盘后变 list ⇒ 这里做一次 canonical JSON 往返归一。
    """
    from app import ops_scenarios
    from app.tools import ops_tools

    tool_names = sorted(set().union(*ops_tools.TOOL_WHITELIST.values()))
    raw = {
        "summary": ops_scenarios.registry_summary(),
        "hypotheses": [dataclasses.asdict(h) for h in ops_scenarios.HYPOTHESES],
        "scenarios": [dataclasses.asdict(s) for s in ops_scenarios.SCENARIOS],
        "evidence_kinds": sorted(
            {e.kind for s in ops_scenarios.SCENARIOS for e in s.evidence_requirements}),
        "capabilities": {
            name: {"params": list(ops_tools.tool_param_names(name)),
                   "schema": ops_tools.tool_schema(name)}
            for name in tool_names
        },
        "queries": [
            {"query_id": q.query_id, "domain": q.domain, "sql": q.sql,
             "params": list(q.params)}
            for q in ops_tools.QUERY_CATALOG
        ],
        "tool_whitelist": {k: sorted(v) for k, v in ops_tools.TOOL_WHITELIST.items()},
        "legacy_type_aliases": dict(ops_scenarios.LEGACY_TYPE_ALIASES),
        "unknown_evidence_requirements": [
            dataclasses.asdict(e) for e in ops_scenarios.UNKNOWN_EVIDENCE_REQUIREMENTS
        ],
    }
    return json.loads(json.dumps(raw, ensure_ascii=False, sort_keys=True))


def test_legacy_fixture_counts():
    fixture = load_fixture()

    assert fixture["summary"]["scenario_count"] == 24
    assert fixture["summary"]["hypothesis_count"] == 29
    assert fixture["summary"]["emitted_type_count"] == 24
    assert fixture["summary"]["alias_count"] == 1
    assert fixture["summary"]["planner_action_scenario_count"] == 9
    assert len(fixture["hypotheses"]) == 29
    assert len(fixture["scenarios"]) == 24
    assert len(fixture["capabilities"]) == 17
    assert len(fixture["queries"]) == 12
    assert len(fixture["evidence_kinds"]) == 17
    assert fixture["legacy_type_aliases"] == {
        "CANCEL_MESSAGE_NOT_CONSUMED": "TIMEOUT_UNPAID_NOT_CANCELLED"}


def test_loader_rejects_missing_file(tmp_path):
    from app.ops_registry.loader import RegistryLoadError, load_registry_from_dir

    directory = tmp_path / "empty"
    directory.mkdir()
    with pytest.raises(RegistryLoadError):
        load_registry_from_dir(directory)


def test_loader_loads_minimal_registry_and_resolves(tmp_path):
    from app.ops_registry.loader import load_registry_from_dir
    from ops_registry_fixtures import write_minimal_registry

    directory = write_minimal_registry(tmp_path / "reg")
    registry = load_registry_from_dir(directory)

    assert registry.registry_version == "2026-12-30.1"
    assert len(registry.digest()) == 64
    assert len(registry.scenarios) == 1
    assert len(registry.hypotheses) == 1
    assert len(registry.evidence_kinds) == 1
    assert len(registry.capabilities) == 1
    assert len(registry.queries) == 1
    node, reason = registry.resolve_taxonomy("TEST_EVENT")
    assert node is not None and node.id == "biz.order.test" and reason == "exact_type"
    resolution = registry.resolve_scenario("TEST_EVENT")
    assert resolution.status == "resolved"
    assert resolution.scenario_id == "demo_scenario"


def test_loader_rejects_empty_yaml(tmp_path):
    from app.ops_registry.loader import RegistryLoadError, load_registry_from_dir
    from ops_registry_fixtures import copy_minimal_registry

    directory = copy_minimal_registry(tmp_path)
    (directory / "scenarios.yaml").write_text("", encoding="utf-8")
    with pytest.raises(RegistryLoadError):
        load_registry_from_dir(directory)


def test_loader_rejects_unknown_hypothesis_reference(tmp_path):
    from app.ops_registry.loader import RegistryLoadError, load_registry_from_dir
    from ops_registry_fixtures import copy_minimal_registry

    directory = copy_minimal_registry(tmp_path)
    scenarios = yaml.safe_load((directory / "scenarios.yaml").read_text(encoding="utf-8"))
    scenarios["scenarios"][0]["hypothesis_ids"] = ["H999"]
    (directory / "scenarios.yaml").write_text(
        yaml.safe_dump(scenarios, allow_unicode=True, sort_keys=False), encoding="utf-8")
    with pytest.raises(RegistryLoadError):
        load_registry_from_dir(directory)


def test_loader_rejects_unknown_evidence_kind_reference(tmp_path):
    from app.ops_registry.loader import RegistryLoadError, load_registry_from_dir
    from ops_registry_fixtures import copy_minimal_registry

    directory = copy_minimal_registry(tmp_path)
    capabilities = yaml.safe_load((directory / "capabilities.yaml").read_text(encoding="utf-8"))
    capabilities["capabilities"][0]["output"]["evidence_kind"] = "not_a_kind"
    (directory / "capabilities.yaml").write_text(
        yaml.safe_dump(capabilities, allow_unicode=True, sort_keys=False), encoding="utf-8")
    with pytest.raises(RegistryLoadError):
        load_registry_from_dir(directory)


def test_loader_rejects_write_capability(tmp_path):
    from app.ops_registry.loader import RegistryLoadError, load_registry_from_dir
    from ops_registry_fixtures import copy_minimal_registry

    directory = copy_minimal_registry(tmp_path)
    capabilities = yaml.safe_load((directory / "capabilities.yaml").read_text(encoding="utf-8"))
    capabilities["capabilities"][0]["read_only"] = False
    (directory / "capabilities.yaml").write_text(
        yaml.safe_dump(capabilities, allow_unicode=True, sort_keys=False), encoding="utf-8")
    with pytest.raises(RegistryLoadError):
        load_registry_from_dir(directory)


def test_loader_rejects_duplicate_alias(tmp_path):
    from app.ops_registry.loader import RegistryLoadError, load_registry_from_dir
    from ops_registry_fixtures import copy_minimal_registry

    directory = copy_minimal_registry(tmp_path)
    taxonomy = yaml.safe_load((directory / "taxonomy.yaml").read_text(encoding="utf-8"))
    second = dict(taxonomy["nodes"][0], id="biz.order.other", default_scenarios=["demo_scenario"],
                  default_evidence_kinds=["demo_evidence"], default_playbooks=["demo_playbook"])
    taxonomy["nodes"].append(second)
    (directory / "taxonomy.yaml").write_text(
        yaml.safe_dump(taxonomy, allow_unicode=True, sort_keys=False), encoding="utf-8")
    with pytest.raises(RegistryLoadError):
        load_registry_from_dir(directory)


def test_digest_changes_when_any_field_changes(tmp_path):
    from app.ops_registry.loader import load_registry_from_dir
    from ops_registry_fixtures import copy_minimal_registry

    directory = copy_minimal_registry(tmp_path)
    before = load_registry_from_dir(directory).digest()

    hypotheses = yaml.safe_load((directory / "hypotheses.yaml").read_text(encoding="utf-8"))
    hypotheses["hypotheses"][0]["statement"] = "改过的假设"
    (directory / "hypotheses.yaml").write_text(
        yaml.safe_dump(hypotheses, allow_unicode=True, sort_keys=False), encoding="utf-8")
    after = load_registry_from_dir(directory).digest()

    assert len(before) == 64
    assert before != after


def test_registry_version_is_label_not_identity(tmp_path):
    from app.ops_registry.loader import load_registry_from_dir
    from ops_registry_fixtures import copy_minimal_registry

    directory = copy_minimal_registry(tmp_path)
    before = load_registry_from_dir(directory).digest()

    # 改 registry_version 必变 digest（digest 覆盖 registry.yaml）
    registry_doc = yaml.safe_load((directory / "registry.yaml").read_text(encoding="utf-8"))
    registry_doc["registry_version"] = "2026-12-30.2"
    (directory / "registry.yaml").write_text(
        yaml.safe_dump(registry_doc, allow_unicode=True, sort_keys=False), encoding="utf-8")
    assert load_registry_from_dir(directory).digest() != before


_REGISTRY_META_KEYS = {"registry_version", "digest", "registry_source",
                        "registry_degraded", "registry_degraded_reason"}


def test_legacy_fixture_matches_runtime_exports():
    """夹具是迁移前快照；注册表版本/digest 随数据迁移会变，其余字段必须仍逐项相等。"""
    fixture = load_fixture()
    runtime = current_exports()

    for key, value in runtime.items():
        if key == "summary":
            assert {k: v for k, v in fixture[key].items() if k not in _REGISTRY_META_KEYS} ==                 {k: v for k, v in value.items() if k not in _REGISTRY_META_KEYS}, key
        elif key == "scenarios":
            for old_row, new_row in zip(fixture[key], value):
                assert {k: v for k, v in old_row.items() if k not in _REGISTRY_META_KEYS} ==                     {k: v for k, v in new_row.items() if k not in _REGISTRY_META_KEYS}, old_row["scenario_id"]
        else:
            assert fixture[key] == value, f"夹具与旧模块导出漂移：{key}"
