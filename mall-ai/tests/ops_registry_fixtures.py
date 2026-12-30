# -*- coding: utf-8 -*-
"""AG-P2 单测用最小合法注册表目录工厂（tmp_path 复制/改坏用）。"""

from __future__ import annotations

import shutil
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
REPO_REGISTRY = REPO_ROOT / "document" / "ops" / "registry"


def write_minimal_registry(directory: Path, *, version: str = "2026-12-30.1") -> Path:
    """写一份七类齐全的最小合法注册表（1 场景 / 1 假设 / 1 证据 / 1 能力 / 1 查询 / 1 手册）。"""
    directory.mkdir(parents=True, exist_ok=True)
    docs = {
        "registry.yaml": {
            "schema_version": 1,
            "registry_version": version,
        },
        "taxonomy.yaml": {
            "schema_version": 1,
            "facets": {
                "layer": ["business"],
                "phenomenon": ["state_inconsistent"],
            },
            "nodes": [{
                "id": "biz.order.test",
                "parent": "",
                "name": "测试节点",
                "layer": "business",
                "objects": ["order"],
                "phenomena": ["state_inconsistent"],
                "aliases_event_types": ["TEST_EVENT"],
                "legacy_domain": "A",
                "default_scenarios": ["demo_scenario"],
                "default_evidence_kinds": ["demo_evidence"],
                "default_playbooks": ["demo_playbook"],
                "severity_hint": 1,
                "enabled": True,
            }],
        },
        "hypotheses.yaml": {
            "schema_version": 1,
            "hypotheses": [{
                "hypothesis_id": "H1",
                "domain": "A",
                "statement": "测试假设",
                "supporting_evidence": ["支持"],
                "refuting_evidence": ["反证"],
                "required_evidence": ["demo_evidence"],
                "applicable_conditions": ["条件"],
                "confounders": ["干扰"],
                "source_refs": ["测试"],
            }],
        },
        "evidence_kinds.yaml": {
            "schema_version": 1,
            "evidence_kinds": [{
                "id": "demo_evidence",
                "name": "测试证据",
                "family": "order",
                "entities": ["order"],
                "authority": "authoritative",
                "freshness_seconds": None,
                "shape": {"id": "integer"},
                "providers": ["db_readonly:demo_evidence"],
                "redaction": "default",
            }],
        },
        "scenarios.yaml": {
            "schema_version": 1,
            "scenarios": [{
                "scenario_id": "demo_scenario",
                "emitted_types": ["TEST_EVENT"],
                "rule_refs": ["T1"],
                "aliases": [],
                "required_domains": ["A"],
                "allowed_expansion_domains": [],
                "hypothesis_ids": ["H1"],
                "evidence_requirements": [{
                    "kind": "demo_evidence",
                    "source": "测试表",
                    "query_window": "event_window",
                    "correlation_keys": ["order_id"],
                    "freshness": "<=60s",
                    "required_for": ["H1"],
                    "absence_policy": "unknown",
                }],
                "planning_constraints": [],
                "forbidden_action_refs": [],
                "unknown_policy": "manual_classification",
                "business_evidence_refs": [],
                "guidance": "",
                "auto_rules": [],
                "force_unknown_rules": [],
                "strict_hypotheses": [],
                "repair_action_by_hypothesis": [],
                "title_gated_repair_actions": [],
                "planner_action_refs": ["reconcile_order_payment"],
            }],
            "legacy_type_aliases": {},
            "unknown_evidence_requirements": [],
        },
        "capabilities.yaml": {
            "schema_version": 1,
            "capabilities": [{
                "id": "db_readonly:demo_evidence",
                "kind": "db_query",
                "provider_ref": "demo_evidence",
                "description": "测试查询",
                "input_schema": {
                    "order_id": {"type": "integer", "required": True, "min": 1},
                },
                "entity_scope": "order_id",
                "output": {"evidence_kind": "demo_evidence", "facts": ["id"], "source_type": 1},
                "writes_evidence": True,
                "read_only": True,
                "timeout_ms": 5000,
                "retry": {"max_attempts": 2, "transient_only": True, "backoff_ms": 50},
                "cost_class": "low",
                "cache_ttl_seconds": 0,
                "redaction": "default",
                "tags": ["order"],
                "legacy_domains": ["A"],
                "mcp_exposed": False,
                "version": 1,
                "enabled": True,
            }],
        },
        "queries.yaml": {
            "schema_version": 1,
            "queries": [{
                "id": "demo_evidence",
                "sql": "SELECT id FROM oms_order WHERE id = %(order_id)s",
                "params": ["order_id"],
                "max_rows": 1,
                "entities": ["order"],
            }],
        },
    }
    for name, doc in docs.items():
        (directory / name).write_text(
            yaml.safe_dump(doc, allow_unicode=True, sort_keys=False), encoding="utf-8")
    playbooks = directory / "playbooks"
    playbooks.mkdir(exist_ok=True)
    (playbooks / "demo_playbook.md").write_text(
        "---\n"
        "id: demo_playbook\n"
        "version: 1\n"
        "title: 测试手册\n"
        "taxonomy_nodes: [biz.order.test]\n"
        "evidence_kinds: [demo_evidence]\n"
        "---\n"
        "## 查证顺序\n"
        "1. 测试\n",
        encoding="utf-8",
    )
    return directory


def copy_minimal_registry(tmp_path: Path, name: str = "registry") -> Path:
    target = tmp_path / name
    write_minimal_registry(target)
    return target


def copy_repo_registry(tmp_path: Path, name: str = "registry") -> Path:
    """把仓库主注册表复制到临时目录（仓库主目录尚未建立时回退到最小注册表）。"""
    target = tmp_path / name
    if REPO_REGISTRY.is_dir():
        shutil.copytree(REPO_REGISTRY, target)
    else:
        write_minimal_registry(target)
    return target
