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


def test_legacy_fixture_matches_runtime_exports():
    fixture = load_fixture()
    runtime = current_exports()

    for key, value in runtime.items():
        assert fixture[key] == value, f"夹具与旧模块导出漂移：{key}"
