# -*- coding: utf-8 -*-
"""AG-P2 任务派生骨架（AG-P3 完整体：场景/证据需求/实体范围 → 动态任务规格与工具白名单）。

AG-P2 只冻结接口与最小可用返回，供兼容门面/读口调用；AG-P3 在这里扩成动态任务推导，
`agents/ops_registry_tasks.py` 不另建（唯一落点见 `01` §1）。
"""

from __future__ import annotations

from app.ops_registry.models import Registry


def derive_task_plan(registry: Registry | None, scenario_id: str) -> dict:
    """按场景返回最小派生形状：场景证据种类与可覆盖这些种类的能力 id（无注册表返回空）。"""
    if registry is None:
        return {"scenario_id": scenario_id, "evidence_kinds": [], "capability_ids": [],
                "registry_degraded": True}
    scenario = registry.get_scenario(scenario_id)
    if scenario is None:
        return {"scenario_id": scenario_id, "evidence_kinds": [], "capability_ids": [],
                "registry_degraded": False}
    kinds = list(dict.fromkeys(e.kind for e in scenario.evidence_requirements))
    caps = [
        cap.id for cap in registry.capabilities
        if cap.enabled and (cap.output.evidence_kind in kinds or cap.output.evidence_kind is None)
        and (not cap.legacy_domains or set(cap.legacy_domains)
             & (set(scenario.required_domains) | set(scenario.allowed_expansion_domains)))
    ]
    return {"scenario_id": scenario_id, "evidence_kinds": kinds,
            "capability_ids": sorted(set(caps)), "registry_degraded": False}
