# -*- coding: utf-8 -*-
"""AG-P3 动态任务推导：场景 + 证据需求 + 实体范围 → 动态任务规格与工具白名单。

唯一落点（`agents/ops_registry_tasks.py` 不另建，见 `01` §1）。核心约束（`02` §3 / §0.4）：
- 场景命中时纯确定性派生（零模型调用）；首批 24 场景 `task_groups` 全空 ⇒ 按证据族
  （`evidence_kinds.family`）自动分组兜底；
- 任务工具面只由该任务证据种类的启用/只读提供者推导，模型不能改写；
- 无提供者的证据种类（`message_attempt`/`metric_snapshot`/`rabbitmq_queue`）记 `missing_evidence`，
  ⛔ 不编造工具；
- 未知/冲突 ⇒ 单条 `baseline_probe` 基础取证 + `needs_human`；无注册表 ⇒ 0 任务 + `needs_human`。
"""

from __future__ import annotations

from types import SimpleNamespace
from typing import Any, Mapping, Sequence

from app import ops_state
from app.ops_registry.models import (
    CapabilitySpec,
    EvidenceKind,
    EvidenceRequirement,
    Registry,
    TaskGroupSpec,
)

#: 默认限额（与 `02` §0.4 / §8 同值；调用方传自己的 config 时优先）
_DEFAULT_CONFIG = SimpleNamespace(
    max_tasks_per_run=4, max_task_steps=4, max_step_tool_calls=4,
    max_tool_calls_per_task=12, max_followup_rounds=1,
)

#: 未知事件的通用基础取证证据种类（`02` §3.1）
BASELINE_EVIDENCE_KINDS: tuple[str, ...] = ("order_snapshot", "payment_facts", "order_history")

#: 需要正整数实体的范围键
_POSITIVE_INT_SCOPES = ("order_id", "apply_id", "sku_id", "seckill_goods_id")


def _cfg_value(config: Any, name: str, default: int) -> int:
    value = getattr(config, name, None) if config is not None else None
    try:
        return max(1, int(value)) if value is not None else default
    except (TypeError, ValueError):
        return default


def entity_scope_satisfied(scope: str | None, incident: Mapping[str, Any] | None,
                           entities: Sequence[str] = ()) -> bool:
    """能力的实体范围是否满足：`none` 恒真；`order_id/apply_id/sku_id/seckill_goods_id` 须为正整数；
    `order_sn` 须为非空字符串。缺实体不派任务、不编造（`02` §3.2）。"""
    if not scope or scope == "none":
        return True
    data = incident or {}
    if scope == "order_sn":
        value = data.get("order_sn")
        return isinstance(value, str) and bool(value.strip())
    if scope in _POSITIVE_INT_SCOPES:
        value = data.get(scope)
        return isinstance(value, int) and not isinstance(value, bool) and value > 0
    # 未识别的范围名：保守视为不满足
    return False


def _capability_satisfied(cap: CapabilitySpec, incident: Mapping[str, Any] | None) -> bool:
    if not cap.enabled or not cap.read_only:
        return False
    return entity_scope_satisfied(cap.entity_scope, incident)


def eligible_capabilities(registry: Registry | None, evidence_kinds: Sequence[str],
                          *, incident: Mapping[str, Any] | None = None) -> list[CapabilitySpec]:
    """给定证据种类 → 可覆盖它们的启用/只读能力（按注册表顺序、按 id 去重）。

    提供者来自 `EvidenceKind.providers`（与 `capabilities.yaml` 的真实能力 id 一致）；
    无提供者或提供者未启用/不存在 ⇒ 该证据种类无能力，调用方记 missing。
    """
    if registry is None:
        return []
    kind_by_id: dict[str, EvidenceKind] = {kind.id: kind for kind in registry.evidence_kinds}
    out: list[CapabilitySpec] = []
    seen: set[str] = set()
    for kind_id in evidence_kinds:
        kind = kind_by_id.get(kind_id)
        if kind is None:
            continue
        for provider in kind.providers:
            cap = registry.get_capability(provider)
            if cap is None or cap.id in seen:
                continue
            if not _capability_satisfied(cap, incident):
                continue
            seen.add(cap.id)
            out.append(cap)
    return out


def allowed_tools_for_task(registry: Registry | None, evidence_kinds: Sequence[str],
                           *, incident: Mapping[str, Any] | None = None) -> list[str]:
    """任务工具白名单：只含该任务证据种类对应、实体范围满足的启用只读能力 id。"""
    return sorted({cap.id for cap in eligible_capabilities(
        registry, evidence_kinds, incident=incident)})


def group_by_evidence_family(evidence_requirements: Sequence[EvidenceRequirement],
                             registry: Registry) -> list[TaskGroupSpec]:
    """按 `evidence_kinds.family` 首次出现顺序分组（同族证据合并成一个任务）。"""
    kind_by_id: dict[str, EvidenceKind] = {kind.id: kind for kind in registry.evidence_kinds}
    order: list[str] = []
    kinds_by_family: dict[str, list[str]] = {}
    for req in evidence_requirements:
        kind = kind_by_id.get(req.kind)
        family = kind.family if kind is not None else "other"
        if family not in kinds_by_family:
            kinds_by_family[family] = []
            order.append(family)
        if req.kind not in kinds_by_family[family]:
            kinds_by_family[family].append(req.kind)
    return [TaskGroupSpec(id=f"family-{family}", title=f"{family} 证据",
                          evidence_kinds=kinds_by_family[family], playbook_ids=[], max_steps=0)
            for family in order]


def _questions_for(group: TaskGroupSpec, scenario, registry: Registry) -> list[str]:
    """取与该组证据种类相关的场景假设陈述（最多 4 条）；无则用组标题。"""
    kind_set = set(group.evidence_kinds)
    out: list[str] = []
    for hyp in registry.hypotheses_for(scenario.scenario_id):
        if not kind_set & set(hyp.required_evidence):
            continue
        statement = str(hyp.statement or "").strip()
        if statement and statement not in out:
            out.append(statement)
        if len(out) >= 4:
            break
    return out or ([group.title] if group.title else [])


def _provider_kinds(registry: Registry, kinds: Sequence[str],
                    incident: Mapping[str, Any]) -> tuple[list[str], list[str]]:
    """把 kinds 分成「有可用提供者」与「无提供者（missing）」两份（保序）。"""
    ok: list[str] = []
    missing: list[str] = []
    for kind_id in kinds:
        if eligible_capabilities(registry, [kind_id], incident=incident):
            ok.append(kind_id)
        else:
            missing.append(kind_id)
    return ok, missing


def _derive_scenario_tasks(triage: ops_state.TriageDecision, incident: Mapping[str, Any],
                           registry: Registry, config: Any) -> dict:
    scenario = registry.get_scenario(triage.scenario_id or "")
    if scenario is None:
        return {"kind": "unknown", "tasks": [], "missing_evidence": ["scenario_not_in_registry"],
                "needs_human": True}
    groups = list(scenario.task_groups) if scenario.task_groups else \
        group_by_evidence_family(scenario.evidence_requirements, registry)
    max_tasks = _cfg_value(config, "max_tasks_per_run", 4)
    max_steps = _cfg_value(config, "max_task_steps", 4)
    max_tool_calls = _cfg_value(config, "max_tool_calls_per_task", 12)
    tasks: list[ops_state.TaskSpec] = []
    missing: list[str] = []
    seen_missing: set[str] = set()
    for group in groups:
        if len(tasks) >= max_tasks:
            break
        scenario_kinds = [e.kind for e in scenario.evidence_requirements]
        wanted = [k for k in group.evidence_kinds if k in scenario_kinds] or list(group.evidence_kinds)
        ok_kinds, gap_kinds = _provider_kinds(registry, wanted, incident)
        for kind_id in gap_kinds:
            if kind_id not in seen_missing:
                seen_missing.add(kind_id)
                missing.append(kind_id)
        if not ok_kinds:
            continue
        tools = allowed_tools_for_task(registry, ok_kinds, incident=incident)
        if not tools:
            for kind_id in ok_kinds:
                if kind_id not in seen_missing:
                    seen_missing.add(kind_id)
                    missing.append(kind_id)
            continue
        group_id = group.id or f"g{len(tasks) + 1}"
        tasks.append(ops_state.TaskSpec(
            task_id=f"{scenario.scenario_id}-{group_id}-1",
            kind="investigate",
            title=group.title or f"查证 {group_id}",
            objective=group.title or f"查证 {group_id}",
            questions=_questions_for(group, scenario, registry),
            evidence_kinds=ok_kinds,
            playbook_ids=list(group.playbook_ids or scenario.playbooks),
            allowed_tools=tools,
            entity_scope={k: incident.get(k) for k in _POSITIVE_INT_SCOPES if incident.get(k) is not None},
            max_steps=group.max_steps if group.max_steps and group.max_steps > 0 else max_steps,
            max_tool_calls=max_tool_calls,
        ))
    needs_human = not tasks
    if needs_human and not missing:
        missing.append("no_eligible_capability")
    return {"kind": "scenario", "tasks": tasks, "missing_evidence": missing,
            "needs_human": needs_human}


def _derive_baseline_task(incident: Mapping[str, Any], registry: Registry | None,
                          config: Any) -> dict:
    kinds: list[str] = []
    missing: list[str] = []
    if registry is not None:
        ok_kinds, gap_kinds = _provider_kinds(registry, list(BASELINE_EVIDENCE_KINDS), incident)
        kinds = ok_kinds
        missing.extend(gap_kinds)
    tools = allowed_tools_for_task(registry, kinds, incident=incident) if registry is not None else []
    tasks: list[ops_state.TaskSpec] = []
    if kinds and tools:
        tasks.append(ops_state.TaskSpec(
            task_id="baseline-probe-1",
            kind="baseline_probe",
            title="通用基础取证",
            objective="未知事件类型：按通用基础证据取证（不套场景、不编结论）",
            questions=["核对订单快照、本地支付事实与订单操作历史"],
            evidence_kinds=kinds,
            playbook_ids=["generic_baseline"],
            allowed_tools=tools,
            entity_scope={k: incident.get(k) for k in _POSITIVE_INT_SCOPES if incident.get(k) is not None},
            max_steps=2,
            max_tool_calls=_cfg_value(config, "max_tool_calls_per_task", 12),
        ))
    return {"kind": "generic", "tasks": tasks, "missing_evidence": sorted(set(missing)),
            "needs_human": True}


def derive_tasks(triage: ops_state.TriageDecision, incident: Mapping[str, Any],
                 registry: Registry | None, config: Any = None) -> dict:
    """分诊结论 + 事件 → 动态任务（`{"kind","tasks","missing_evidence","needs_human"}`）。

    `config` 可为对象（读 `max_tasks_per_run`/`max_task_steps`/`max_tool_calls_per_task`）或 None。
    """
    cfg = config if config is not None else _DEFAULT_CONFIG
    if registry is None or triage.status == "registry_unavailable":
        return {"kind": "unknown", "tasks": [], "missing_evidence": ["registry_unavailable"],
                "needs_human": True}
    if triage.status == "resolved":
        return _derive_scenario_tasks(triage, incident or {}, registry, cfg)
    if triage.status in ("unknown", "conflict"):
        return _derive_baseline_task(incident or {}, registry, cfg)
    return {"kind": "unknown", "tasks": [], "missing_evidence": [f"triage:{triage.status}"],
            "needs_human": True}


def derive_task_plan(registry: Registry | None, scenario_id: str) -> dict:
    """兼容读口最小派生形状：场景证据种类与可覆盖这些种类的能力 id（无注册表返回空）。"""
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
