# -*- coding: utf-8 -*-
"""L3 事件类型 → 场景 → 必派域/假设 的兼容门面（AG-P2 起真源为 document/ops/registry/）。

AG-P2 迁移说明：数据真源已改为 `document/ops/registry/*.yaml`（加载与校验在
`app/ops_registry/`）；本模块保留旧 dataclass 与全部对外名字，内部从当前已加载注册表
构造兼容对象，旧调用方无需改动。

为什么要有这一层：检测器落库的是 `ops_incident.type`（例如 `PAY_ORDER_MISMATCH`），
而诊断图此前只认识一个写死的「场景 A + H1~H5」。于是：
- 支付关闭、库存偏差、售后纠纷等事件都被塞进 A 场景的五条假设里；
- 未知类型没有显式出口，模型会拿"类型前缀相近"的场景凑假设；
- 评测替身与生产提示词各有一份假设，版本漂移无人能查。

本模块把「类型 → 场景 → 必派域 / 允许扩派域 / 假设 / 必需证据 / 禁动作 / 场景正白名单」做成**同一份代码注册表**，
生产提示词、派单校验、评测与读面都从这里取；`registry_version` + 摘要绑定到 start 时的 run。

三条硬口径（`plan1/补课线/L3-意图识别与场景注册表.md` §4~§6）：
1. 未知类型返回显式 `unknown` 与原因，⛔ 回退到 A 场景，⛔ 拿标题/前缀猜场景。
2. 别名只能指向同一规范场景（E2 → A6），保留来源别名，⛔ 登记成第二个冲突场景。
3. 必派域 = 注册表给出的最小集；模型只能在「必派 ∪ 允许扩派」内派单；未知场景不派模型调查任务。
"""

from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass, field
from typing import Iterable, Mapping

SCHEMA_VERSION = "v1"


def _current_registry_version() -> str:
    """当前已加载注册表的版本标签；注册表不可用时为空串（不编造）。"""
    try:
        from app.ops_registry import current_registry
        loaded = current_registry()
        if loaded.registry is not None:
            return loaded.registry.registry_version
    except Exception:  # noqa: BLE001 —— 兼容门面导入不得因注册表问题崩
        pass
    return ""


REGISTRY_VERSION = _current_registry_version()

ALL_DOMAINS: tuple[str, ...] = ("A", "B", "C", "D", "E")
DOMAIN_NAMES: dict[str, str] = {
    "A": "订单", "B": "支付", "C": "库存", "D": "售后", "E": "消息",
}

RESOLVED = "resolved"
UNKNOWN = "unknown"
CONFLICT = "conflict"
REGISTRY_UNAVAILABLE = "registry_unavailable"

REVIEW_APPROVED = "approved"
REVIEW_DRAFT = "draft"


@dataclass(frozen=True)
class EvidenceRequirement:
    """一条必需证据（不是"建议查一下"，缺失要写进 missing_evidence）。"""

    kind: str
    source: str
    query_window: str
    correlation_keys: tuple[str, ...]
    freshness: str
    required_for: tuple[str, ...]
    absence_policy: str


@dataclass(frozen=True)
class HypothesisSpec:
    """一条可解释假设；ID 稳定，不等于根因类别，也不等于确诊结果。"""

    hypothesis_id: str
    domain: str
    statement: str
    supporting_evidence: tuple[str, ...]
    refuting_evidence: tuple[str, ...]
    required_evidence: tuple[str, ...]
    applicable_conditions: tuple[str, ...]
    confounders: tuple[str, ...]
    source_refs: tuple[str, ...]


_AUTO_RULE_OPS = ("lt", "le", "gt", "ge", "eq", "ne")


@dataclass(frozen=True)
class AutoEvidenceRule:
    """一条证据驱动的确定性补判规则。

    - `state="supported"`（默认）：只补 unknown，不覆盖模型已给的 supported/refuted；
    - `state="refuted"`：命中时把 unknown/supported 改成 refuted（确定性反证），
      用于“通道明确返回未付款/交易刚创建 ⇒ 回调丢失不成立”这类可一票否决的事实。

    语义：证据账行 payload.data/facts（字典或字典列表）里存在条目，其 `fact_key` 的值
    与 `value` 按 `op` 比较成立 ⇒ 把该证据 id 绑进对应证据列表并写 `why`。
    数值用 `_AUTO_RULE_OPS` 全集；字符串只允许 `eq`/`ne`（枚举事实）。算子是封闭小集合，
    ⛔ 数据里放代码/eval——新场景复用算子集即可，零图码改动；确需新算子才动引擎。
    """

    hypothesis_id: str
    fact_key: str
    op: str
    value: float | str
    why: str
    #: 交叉比对（可选）：与另一条证据里的 other_fact_key 做 |a-b| op value；
    #: 只用于同一场景需要两条证据相减的确定性判断（如支付金额 vs 通道金额）。
    other_fact_key: str | None = None
    #: supported（补 unknown）| refuted（确定性反证；可覆盖 unknown/supported）
    state: str = "supported"
    #: supported 规则命中时是否连 refuted 一起翻成 supported（默认 False = 尊重模型的反面裁决）。
    #: 只配在「判别事实一票确立」的场景主假设上（如 PAID_ORDER_CLOSED 的 status=4）：
    #: 2026-11-09 云端真模型现证，模型会拿「事件缺失」当 refuted 理由把主假设翻掉，而判别事实
    #: 已直接在场——事实一票确立时反面裁决不获保留。⛔ 滥用会杀掉模型有理有据的反驳。
    override_refuted: bool = False
    #: 可选：incident.title 必须包含其中任一子串才生效（给“重复回调/幂等”这类标题可辨的故障用）
    incident_title_contains: tuple[str, ...] = ()


@dataclass(frozen=True)
class ForceUnknownRule:
    """场景级无条件存疑规则：命中的假设终态一律拉回 unknown（supported/refuted 都覆盖）。

    与 `strict_hypotheses` 的区别：strict 只在「缺注册表必需证据种类」时把 supported 降级，
    有证据引用的 supported 不动；本规则是**场景口径的终态裁决**——该场景声明"这些假设的
    读数在本案无权威性（缺权威通道/是伴生读数/属并存解释），无论模型引了什么证据，
    诊断终态都必须存疑"。来源是评测判据 allow_unknown 的对称语义：题库把这些假设留作
    存疑，生产装置在场景注册表里声明同一条口径（单一真值源，⛔ 两处各写一份）。

    - `incident_title_contains` 可选：标题含其中任一子串才生效。同一场景 spec 下两个
      故障族共用假设集但 allow 口径不同时用它区分（如 A6 超时族 vs E2 取消消息族）。
    - 执行顺序：在 auto_rules 与证据闸降级**之后**（终态优先级最高），只改 state 与 why，
      ⛔ 不增删假设、不动其它假设的证据引用。
    """

    hypothesis_id: str
    why: str
    incident_title_contains: tuple[str, ...] = ()


@dataclass(frozen=True)
class ScenarioSpec:
    """一个规范场景。`emitted_types` 是检测器真实会写进 `ops_incident.type` 的字面量。"""

    scenario_id: str
    emitted_types: tuple[str, ...]
    rule_refs: tuple[str, ...]
    aliases: tuple[str, ...]
    required_domains: tuple[str, ...]
    allowed_expansion_domains: tuple[str, ...]
    hypothesis_ids: tuple[str, ...]
    evidence_requirements: tuple[EvidenceRequirement, ...]
    planning_constraints: tuple[str, ...]
    forbidden_action_refs: tuple[str, ...]
    unknown_policy: str
    business_evidence_refs: tuple[str, ...]
    review_status: str = REVIEW_APPROVED
    schema_version: str = SCHEMA_VERSION
    registry_version: str = REGISTRY_VERSION
    guidance: str = ""   # 场景级判定指引（进分析师提示词；空串 = 无指引）
    auto_rules: tuple[AutoEvidenceRule, ...] = ()   # 证据补判规则（确定性，非模型裁决）
    force_unknown_rules: tuple[ForceUnknownRule, ...] = ()   # 场景口径的无条件存疑（终态裁决，见类注释）
    #: 必须拿到注册表 required_evidence 全部种类才允许 supported 的假设（缺证据降 unknown）；
    #: 只给“结论本身要求某条外部读数”的假设用（如 H1 要求通道查单成功），⛔ 不要全场景一刀切。
    strict_hypotheses: tuple[str, ...] = ()
    #: 支持的假设 → 确定性修复动作（只在场景所有样本都期望同一动作、且动作 enabled 时填）
    repair_action_by_hypothesis: tuple[tuple[str, str], ...] = ()
    #: 带标题条件的动作映射：(假设 id, 动作, 标题必须包含的任一子串)
    title_gated_repair_actions: tuple[tuple[str, str, tuple[str, ...]], ...] = ()
    #: 场景正白名单：分析师/规划师只能从这里选动作（与全局 enabled 白名单取交集，再减禁动作）。
    #: 空 = 本场景只诊断、不自动起草修复；修复走人工建计划口（P1-1）。
    planner_action_refs: tuple[str, ...] = ()


@dataclass(frozen=True)
class ScenarioResolution:
    """一次类型解析的结果：四种 status 互相不可合并。"""

    raw_type: str | None
    canonical_type: str | None
    scenario_id: str | None
    registry_version: str
    status: str
    reason: str
    matched_rule_refs: tuple[str, ...] = ()
    required_domains: tuple[str, ...] = ()
    allowed_expansion_domains: tuple[str, ...] = ()
    hypothesis_ids: tuple[str, ...] = ()
    needs_human: bool = False
    registry_digest: str | None = None

    @property
    def resolved(self) -> bool:
        return self.status == RESOLVED


# ---------------------------------------------------------------------------
# 假设目录（跨场景共享；同一 ID 只有一条陈述）
# ---------------------------------------------------------------------------

# ---------------------------------------------------------------------------
# 从已加载注册表构造旧 dataclass 兼容对象（AG-P2 起唯一数据来源）
# ---------------------------------------------------------------------------

def _to_legacy_hypothesis(row) -> HypothesisSpec:
    return HypothesisSpec(
        hypothesis_id=row.hypothesis_id, domain=row.domain, statement=row.statement,
        supporting_evidence=tuple(row.supporting_evidence),
        refuting_evidence=tuple(row.refuting_evidence),
        required_evidence=tuple(row.required_evidence),
        applicable_conditions=tuple(row.applicable_conditions),
        confounders=tuple(row.confounders), source_refs=tuple(row.source_refs))


def _to_legacy_evidence(row) -> EvidenceRequirement:
    return EvidenceRequirement(
        kind=row.kind, source=row.source, query_window=row.query_window,
        correlation_keys=tuple(row.correlation_keys), freshness=row.freshness,
        required_for=tuple(row.required_for), absence_policy=row.absence_policy)


def _to_legacy_auto_rule(row) -> AutoEvidenceRule:
    return AutoEvidenceRule(
        hypothesis_id=row.hypothesis_id, fact_key=row.fact_key, op=row.op,
        value=row.value, why=row.why, other_fact_key=row.other_fact_key,
        state=row.state, override_refuted=row.override_refuted,
        incident_title_contains=tuple(row.incident_title_contains))


def _to_legacy_force_rule(row) -> ForceUnknownRule:
    return ForceUnknownRule(
        hypothesis_id=row.hypothesis_id, why=row.why,
        incident_title_contains=tuple(row.incident_title_contains))


def _to_legacy_scenario(row) -> ScenarioSpec:
    return ScenarioSpec(
        scenario_id=row.scenario_id,
        emitted_types=tuple(row.emitted_types), rule_refs=tuple(row.rule_refs),
        aliases=tuple(row.aliases), required_domains=tuple(row.required_domains),
        allowed_expansion_domains=tuple(row.allowed_expansion_domains),
        hypothesis_ids=tuple(row.hypothesis_ids),
        evidence_requirements=tuple(_to_legacy_evidence(e) for e in row.evidence_requirements),
        planning_constraints=tuple(row.planning_constraints),
        forbidden_action_refs=tuple(row.forbidden_action_refs),
        unknown_policy=row.unknown_policy,
        business_evidence_refs=tuple(row.business_evidence_refs),
        review_status=row.review_status, schema_version=row.schema_version,
        registry_version=row.registry_version or REGISTRY_VERSION,
        guidance=row.guidance,
        auto_rules=tuple(_to_legacy_auto_rule(r) for r in row.auto_rules),
        force_unknown_rules=tuple(_to_legacy_force_rule(r) for r in row.force_unknown_rules),
        strict_hypotheses=tuple(row.strict_hypotheses),
        repair_action_by_hypothesis=tuple(tuple(pair) for pair in row.repair_action_by_hypothesis),
        title_gated_repair_actions=tuple(
            (hid, action, tuple(titles)) for hid, action, titles in row.title_gated_repair_actions),
        planner_action_refs=tuple(row.planner_action_refs))


def _build_legacy_constants():
    """按当前已加载注册表构造兼容常量；无注册表降级态/加载异常返回空集合（不编造、不炸 import）。"""
    empty = (), {}, (), {}, {}, {}, ()
    try:
        from app.ops_registry import current_registry

        loaded = current_registry()
        registry = loaded.registry
    except Exception:  # noqa: BLE001 —— 导入安全：注册表异常不得阻断 import
        return empty
    if registry is None:
        return empty
    hyps = tuple(_to_legacy_hypothesis(h) for h in registry.hypotheses)
    hyp_by_id = {h.hypothesis_id: h for h in hyps}
    scenarios = tuple(_to_legacy_scenario(s) for s in registry.scenarios)
    scenario_by_id = {s.scenario_id: s for s in scenarios}
    type_index: dict[str, list[ScenarioSpec]] = {}
    for spec in scenarios:
        for emitted in spec.emitted_types:
            type_index.setdefault(emitted, []).append(spec)
    requirements = tuple(_to_legacy_evidence(e) for e in registry.unknown_evidence_requirements)
    return (hyps, hyp_by_id, scenarios, scenario_by_id, type_index,
            dict(registry.legacy_type_aliases), requirements)


(HYPOTHESES, HYPOTHESIS_BY_ID, SCENARIOS, SCENARIO_BY_ID, _TYPE_INDEX,
 LEGACY_TYPE_ALIASES, UNKNOWN_EVIDENCE_REQUIREMENTS) = _build_legacy_constants()


def _refresh_legacy_constants() -> None:
    """`set_current_registry` 后重建模块级兼容常量（旧调用方与测试都读这些名字）。"""
    global HYPOTHESES, HYPOTHESIS_BY_ID, SCENARIOS, SCENARIO_BY_ID, _TYPE_INDEX
    global LEGACY_TYPE_ALIASES, UNKNOWN_EVIDENCE_REQUIREMENTS, REGISTRY_VERSION
    (HYPOTHESES, HYPOTHESIS_BY_ID, SCENARIOS, SCENARIO_BY_ID, _TYPE_INDEX,
     LEGACY_TYPE_ALIASES, UNKNOWN_EVIDENCE_REQUIREMENTS) = _build_legacy_constants()
    REGISTRY_VERSION = _current_registry_version()


try:
    from app.ops_registry import register_refresh_hook as _register_refresh_hook
    _register_refresh_hook(_refresh_legacy_constants)
except Exception:  # noqa: BLE001
    pass

class ScenarioRegistryError(ValueError):
    """注册表自检失败（类型冲突、别名指向不存在、假设引用缺失、必派域非法）。"""


def validate_registry(registry: Iterable[ScenarioSpec] | None = None) -> None:
    scenarios = list(SCENARIOS if registry is None else registry)
    if not scenarios:
        raise ScenarioRegistryError("注册表不可用（无场景可校验）")
    ids = [s.scenario_id for s in scenarios]
    if len(ids) != len(set(ids)):
        raise ScenarioRegistryError("场景 ID 重复")
    seen_types: dict[str, str] = {}
    for s in scenarios:
        if not s.emitted_types:
            raise ScenarioRegistryError(f"{s.scenario_id} 没有 emitted_type")
        if not s.required_domains:
            raise ScenarioRegistryError(f"{s.scenario_id} 必派域为空")
        for d in (*s.required_domains, *s.allowed_expansion_domains):
            if d not in ALL_DOMAINS:
                raise ScenarioRegistryError(f"{s.scenario_id} 域非法：{d}")
        overlap = set(s.required_domains) & set(s.allowed_expansion_domains)
        if overlap:
            raise ScenarioRegistryError(f"{s.scenario_id} 必派与扩派重叠：{sorted(overlap)}")
        if not s.hypothesis_ids:
            raise ScenarioRegistryError(f"{s.scenario_id} 没有假设")
        if len(s.hypothesis_ids) != len(set(s.hypothesis_ids)):
            raise ScenarioRegistryError(f"{s.scenario_id} 假设 ID 重复")
        for hid in s.hypothesis_ids:
            if hid not in HYPOTHESIS_BY_ID:
                raise ScenarioRegistryError(f"{s.scenario_id} 引用未注册假设：{hid}")
        for hid in s.strict_hypotheses:
            if hid not in s.hypothesis_ids:
                raise ScenarioRegistryError(
                    f"{s.scenario_id} strict_hypotheses 引用非本场景假设：{hid}")
        for hid, _action, titles in s.title_gated_repair_actions:
            if hid not in s.hypothesis_ids:
                raise ScenarioRegistryError(
                    f"{s.scenario_id} title_gated_repair_actions 引用非本场景假设：{hid}")
            if not titles or not all(isinstance(t, str) and t for t in titles):
                raise ScenarioRegistryError(
                    f"{s.scenario_id} title_gated_repair_actions 标题条件为空")
        if len(s.planner_action_refs) != len(set(s.planner_action_refs)):
            raise ScenarioRegistryError(f"{s.scenario_id} 正白名单动作重复")
        for action in s.planner_action_refs:
            if not action:
                raise ScenarioRegistryError(f"{s.scenario_id} 正白名单动作名为空")
            if action in s.forbidden_action_refs:
                raise ScenarioRegistryError(
                    f"{s.scenario_id} 正白名单动作 {action} 同时被列为禁动作")
        for r in s.auto_rules:
            if r.op not in _AUTO_RULE_OPS:
                raise ScenarioRegistryError(f"{s.scenario_id} 补判规则算子非法：{r.op}")
            if not r.fact_key:
                raise ScenarioRegistryError(f"{s.scenario_id} 补判规则缺 fact_key")
            if r.state not in ("supported", "refuted"):
                raise ScenarioRegistryError(f"{s.scenario_id} 补判规则 state 非法：{r.state}")
            if isinstance(r.value, str):
                if r.op not in ("eq", "ne"):
                    raise ScenarioRegistryError(
                        f"{s.scenario_id} 字符串事实只允许 eq/ne：{r.op}")
                if r.other_fact_key:
                    raise ScenarioRegistryError(
                        f"{s.scenario_id} 字符串事实不支持交叉比对")
            elif not isinstance(r.value, (int, float)) or isinstance(r.value, bool):
                raise ScenarioRegistryError(f"{s.scenario_id} 补判规则 value 必须是数值或字符串")
            if r.hypothesis_id not in s.hypothesis_ids:
                raise ScenarioRegistryError(
                    f"{s.scenario_id} 补判规则绑定非本场景假设：{r.hypothesis_id}")
        for t in s.emitted_types:
            if t in seen_types:
                raise ScenarioRegistryError(f"类型 {t} 同时映射到 {seen_types[t]} 与 {s.scenario_id}")
            seen_types[t] = s.scenario_id
    for alias, canonical in LEGACY_TYPE_ALIASES.items():
        if alias in seen_types:
            raise ScenarioRegistryError(f"别名 {alias} 不应再登记为 emitted_type")
        if canonical not in seen_types:
            raise ScenarioRegistryError(f"别名 {alias} 指向未注册类型 {canonical}")


def _registry_digest(scenarios: Iterable[ScenarioSpec] | None = None) -> str:
    scenarios = SCENARIOS if scenarios is None else scenarios
    payload = [
        {
            "scenario_id": s.scenario_id, "types": s.emitted_types, "aliases": s.aliases,
            "required": s.required_domains, "expansion": s.allowed_expansion_domains,
            "hypotheses": s.hypothesis_ids,
            "evidence": [e.kind for e in s.evidence_requirements],
            "planner_actions": s.planner_action_refs,
        }
        for s in sorted(scenarios, key=lambda x: x.scenario_id)
    ]
    raw = json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def registry_digest(scenarios: Iterable[ScenarioSpec] | None = None) -> str:
    """注册表摘要（读面/run 绑版用）。

    不传参数或传的就是当前 `SCENARIOS` ⇒ 当前已加载注册表的 canonical digest（覆盖七类文件内容，
    `01` §5.6）；显式传入别的场景集合时退回旧口径摘要（兼容旧测试对给定集合算摘要）。
    ⚠️ 默认值必须用 None：`_refresh_legacy_constants()` 会重绑 `SCENARIOS`，def 期默认参数是旧 tuple。
    """
    if scenarios is None or scenarios is SCENARIOS:
        try:
            from app.ops_registry import current_registry
            loaded = current_registry()
            if loaded.registry is not None:
                return loaded.registry.digest()
        except Exception:  # noqa: BLE001
            pass
    return _registry_digest(scenarios)


def registry_summary() -> dict:
    """读面/启动日志用的稳定摘要（无正文、无凭据）。"""
    try:
        from app.ops_registry import current_registry
        loaded = current_registry()
        if loaded.registry is not None:
            summary = loaded.registry.summary()
            summary.update({
                "registry_source": loaded.source,
                "registry_degraded": loaded.degraded,
                "registry_degraded_reason": loaded.degraded_reason,
            })
            return summary
    except Exception:  # noqa: BLE001
        pass
    return {
        "schema_version": SCHEMA_VERSION,
        "registry_version": REGISTRY_VERSION,
        "digest": _registry_digest(),
        "scenario_count": len(SCENARIOS),
        "emitted_type_count": len(_TYPE_INDEX),
        "alias_count": len(LEGACY_TYPE_ALIASES),
        "hypothesis_count": len(HYPOTHESES),
        "planner_action_scenario_count": sum(1 for s in SCENARIOS if s.planner_action_refs),
    }


def get_scenario(scenario_id: str) -> ScenarioSpec | None:
    return SCENARIO_BY_ID.get(scenario_id)


def hypotheses_for(scenario_id: str) -> tuple[HypothesisSpec, ...]:
    scenario = SCENARIO_BY_ID.get(scenario_id)
    if scenario is None:
        return ()
    return tuple(HYPOTHESIS_BY_ID[h] for h in scenario.hypothesis_ids)


def _resolve_from_legacy(raw_type: str | None, scenarios: Iterable[ScenarioSpec],
                         *, reason_prefix: str = "") -> ScenarioResolution:
    """旧逻辑解析（显式传入场景集合/冲突测试用）。"""
    if raw_type is None or not str(raw_type).strip():
        return ScenarioResolution(raw_type=raw_type, canonical_type=None, scenario_id=None,
                                  registry_version=REGISTRY_VERSION, status=UNKNOWN,
                                  reason="empty_type", needs_human=True)
    raw = str(raw_type).strip()
    index: dict[str, list[ScenarioSpec]] = {}
    for s in scenarios:
        for t in s.emitted_types:
            index.setdefault(t, []).append(s)
    matches = index.get(raw, [])
    if len(matches) > 1:
        return ScenarioResolution(raw_type=raw, canonical_type=raw, scenario_id=None,
                                  registry_version=REGISTRY_VERSION, status=CONFLICT,
                                  reason="multiple_scenarios", needs_human=True)
    if len(matches) == 1:
        s = matches[0]
        return ScenarioResolution(raw_type=raw, canonical_type=raw, scenario_id=s.scenario_id,
                                  registry_version=REGISTRY_VERSION, status=RESOLVED,
                                  reason="exact_type", matched_rule_refs=s.rule_refs,
                                  required_domains=s.required_domains,
                                  allowed_expansion_domains=s.allowed_expansion_domains,
                                  hypothesis_ids=s.hypothesis_ids)
    canonical = LEGACY_TYPE_ALIASES.get(raw)
    if canonical is not None and index.get(canonical):
        s = index[canonical][0]
        return ScenarioResolution(raw_type=raw, canonical_type=canonical, scenario_id=s.scenario_id,
                                  registry_version=REGISTRY_VERSION, status=RESOLVED,
                                  reason="legacy_alias", matched_rule_refs=tuple(sorted(set(s.rule_refs))),
                                  required_domains=s.required_domains,
                                  allowed_expansion_domains=s.allowed_expansion_domains,
                                  hypothesis_ids=s.hypothesis_ids)
    return ScenarioResolution(raw_type=raw, canonical_type=None, scenario_id=None,
                              registry_version=REGISTRY_VERSION, status=UNKNOWN,
                              reason="unregistered_type", needs_human=True)


def resolve_scenario(raw_type: str | None, *, registry: Iterable[ScenarioSpec] | None = None,
                     failure: str | None = None) -> ScenarioResolution:
    """精确类型解析：返回 resolved / unknown / conflict / registry_unavailable 四种之一。

    默认走当前已加载注册表（数据真源 `document/ops/registry/`）；显式 `registry=`
    走旧逻辑（兼容冲突测试）。无注册表降级态返回 `registry_unavailable`（不进通用分诊）。
    """
    if failure is not None:
        return ScenarioResolution(raw_type=raw_type, canonical_type=None, scenario_id=None,
                                  registry_version=REGISTRY_VERSION, status=REGISTRY_UNAVAILABLE,
                                  reason=failure, needs_human=True)
    if registry is not None:
        return _resolve_from_legacy(raw_type, registry)
    try:
        from app.ops_registry import current_registry
        loaded = current_registry()
    except Exception:  # noqa: BLE001 —— 显式 failure 之外的加载异常按不可用收口
        return ScenarioResolution(raw_type=raw_type, canonical_type=None, scenario_id=None,
                                  registry_version=REGISTRY_VERSION, status=REGISTRY_UNAVAILABLE,
                                  reason="registry_unavailable", needs_human=True)
    if loaded.registry is None:
        return ScenarioResolution(raw_type=raw_type, canonical_type=None, scenario_id=None,
                                  registry_version=REGISTRY_VERSION, status=REGISTRY_UNAVAILABLE,
                                  reason="registry_unavailable", needs_human=True)
    model_res = loaded.registry.resolve_scenario(raw_type)
    return ScenarioResolution(
        raw_type=model_res.raw_type, canonical_type=model_res.canonical_type,
        scenario_id=model_res.scenario_id, registry_version=model_res.registry_version,
        status=model_res.status, reason=model_res.reason,
        matched_rule_refs=tuple(model_res.matched_rule_refs),
        required_domains=tuple(model_res.required_domains),
        allowed_expansion_domains=tuple(model_res.allowed_expansion_domains),
        hypothesis_ids=tuple(model_res.hypothesis_ids),
        needs_human=bool(model_res.needs_human),
        registry_digest=model_res.registry_digest)


def allowed_domains(resolution: ScenarioResolution) -> frozenset[str]:
    """派单允许域 = 必派 ∪ 允许扩派；未知/冲突场景为空集（⛔ 派模型任务）。"""
    if not resolution.resolved:
        return frozenset()
    return frozenset((*resolution.required_domains, *resolution.allowed_expansion_domains))
