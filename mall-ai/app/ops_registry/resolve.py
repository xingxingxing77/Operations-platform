# -*- coding: utf-8 -*-
"""AG-P2 注册表解析：类型 → taxonomy 节点 → 场景（四态），统一走 `Registry` 方法。"""

from __future__ import annotations

from app.ops_registry.models import Registry, ScenarioResolution, TaxonomyNode


def resolve_taxonomy(registry: Registry | None,
                     raw_type: str | None) -> tuple[TaxonomyNode | None, str]:
    """事件类型 → 分类节点；`registry` 为 None（无注册表降级态）返回 `(None, "registry_unavailable")`。"""
    if registry is None:
        return None, "registry_unavailable"
    return registry.resolve_taxonomy(raw_type)


def resolve_scenario(registry: Registry | None, raw_type: str | None, *,
                     failure: str | None = None) -> ScenarioResolution:
    """事件类型 → 场景解析；无注册表时返回 `status="registry_unavailable"`（不进通用分诊）。"""
    if failure is not None:
        return ScenarioResolution(
            raw_type=raw_type, canonical_type=None, scenario_id=None,
            registry_version="", status="registry_unavailable", reason=failure,
            needs_human=True)
    if registry is None:
        return ScenarioResolution(
            raw_type=raw_type, canonical_type=None, scenario_id=None,
            registry_version="", status="registry_unavailable",
            reason="registry_unavailable", needs_human=True)
    return registry.resolve_scenario(raw_type)
