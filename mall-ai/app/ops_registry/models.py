# -*- coding: utf-8 -*-
"""AG-P2 注册表数据模型（Pydantic，全部 `extra="forbid"`）。

字段名与旧 `ops_scenarios` dataclass 逐字段对齐（`hypothesis_id` / `hypothesis_ids` /
`emitted_types` / `auto_rules` / `force_unknown_rules` ...），方便兼容门面直接构造旧对象。
"""

from __future__ import annotations

from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field


class _Strict(BaseModel):
    model_config = ConfigDict(extra="forbid")


# ---------------------------------------------------------------------------
# 分类（taxonomy）
# ---------------------------------------------------------------------------

class FacetSpec(_Strict):
    layer: list[str]
    phenomenon: list[str]


class TaxonomyNode(_Strict):
    id: str
    parent: str | None = None
    name: str
    layer: str
    objects: list[str] = Field(default_factory=list)
    phenomena: list[str] = Field(default_factory=list)
    aliases_event_types: list[str] = Field(default_factory=list)
    legacy_domain: Literal["A", "B", "C", "D", "E"] | None = None
    default_scenarios: list[str] = Field(default_factory=list)
    default_evidence_kinds: list[str] = Field(default_factory=list)
    default_playbooks: list[str] = Field(default_factory=list)
    severity_hint: int | None = None
    enabled: bool = True
    scope: str | None = None
    source: str | None = None


class TaxonomyDoc(_Strict):
    schema_version: int
    facets: FacetSpec
    nodes: list[TaxonomyNode]


# ---------------------------------------------------------------------------
# 假设（hypotheses）
# ---------------------------------------------------------------------------

class HypothesisSpec(_Strict):
    hypothesis_id: str
    domain: Literal["A", "B", "C", "D", "E"]
    statement: str
    supporting_evidence: list[str] = Field(default_factory=list)
    refuting_evidence: list[str] = Field(default_factory=list)
    required_evidence: list[str] = Field(default_factory=list)
    applicable_conditions: list[str] = Field(default_factory=list)
    confounders: list[str] = Field(default_factory=list)
    source_refs: list[str] = Field(default_factory=list)


class HypothesesDoc(_Strict):
    schema_version: int
    hypotheses: list[HypothesisSpec]


# ---------------------------------------------------------------------------
# 场景（scenarios）
# ---------------------------------------------------------------------------

class EvidenceRequirement(_Strict):
    kind: str
    source: str
    query_window: str
    correlation_keys: list[str] = Field(default_factory=list)
    freshness: str
    required_for: list[str] = Field(default_factory=list)
    absence_policy: str


class AutoEvidenceRule(_Strict):
    hypothesis_id: str
    fact_key: str
    op: str
    value: int | float | str
    why: str
    other_fact_key: str | None = None
    state: Literal["supported", "refuted"] = "supported"
    override_refuted: bool = False
    incident_title_contains: list[str] = Field(default_factory=list)


class ForceUnknownRule(_Strict):
    hypothesis_id: str
    why: str
    incident_title_contains: list[str] = Field(default_factory=list)


class TaskGroupSpec(_Strict):
    """可选的显式任务分组（AG-P3 用；首批 24 场景留空走证据族自动分组）。"""

    id: str
    title: str = ""
    evidence_kinds: list[str] = Field(default_factory=list)
    playbook_ids: list[str] = Field(default_factory=list)
    max_steps: int = 1


class ScenarioSpec(_Strict):
    scenario_id: str
    title: str | None = None
    emitted_types: list[str]
    rule_refs: list[str] = Field(default_factory=list)
    aliases: list[str] = Field(default_factory=list)
    required_domains: list[Literal["A", "B", "C", "D", "E"]]
    allowed_expansion_domains: list[Literal["A", "B", "C", "D", "E"]] = Field(default_factory=list)
    hypothesis_ids: list[str]
    evidence_requirements: list[EvidenceRequirement] = Field(default_factory=list)
    planning_constraints: list[str] = Field(default_factory=list)
    forbidden_action_refs: list[str] = Field(default_factory=list)
    unknown_policy: str = "manual_classification"
    business_evidence_refs: list[str] = Field(default_factory=list)
    review_status: str = "approved"
    schema_version: str = "v1"
    registry_version: str = ""
    guidance: str = ""
    auto_rules: list[AutoEvidenceRule] = Field(default_factory=list)
    force_unknown_rules: list[ForceUnknownRule] = Field(default_factory=list)
    strict_hypotheses: list[str] = Field(default_factory=list)
    repair_action_by_hypothesis: list[tuple[str, str]] = Field(default_factory=list)
    title_gated_repair_actions: list[tuple[str, str, tuple[str, ...]]] = Field(default_factory=list)
    planner_action_refs: list[str] = Field(default_factory=list)
    playbooks: list[str] = Field(default_factory=list)
    task_groups: list[TaskGroupSpec] = Field(default_factory=list)
    enabled: bool = True


class ScenariosDoc(_Strict):
    schema_version: int
    scenarios: list[ScenarioSpec]
    legacy_type_aliases: dict[str, str] = Field(default_factory=dict)
    unknown_evidence_requirements: list[EvidenceRequirement] = Field(default_factory=list)


class ScenarioResolution(_Strict):
    raw_type: str | None
    canonical_type: str | None
    scenario_id: str | None
    registry_version: str
    status: Literal["resolved", "unknown", "conflict", "registry_unavailable"]
    reason: str
    matched_rule_refs: list[str] = Field(default_factory=list)
    required_domains: list[str] = Field(default_factory=list)
    allowed_expansion_domains: list[str] = Field(default_factory=list)
    hypothesis_ids: list[str] = Field(default_factory=list)
    needs_human: bool = False
    registry_digest: str | None = None

    @property
    def resolved(self) -> bool:
        return self.status == "resolved"


# ---------------------------------------------------------------------------
# 证据种类（evidence_kinds）
# ---------------------------------------------------------------------------

class EvidenceKind(_Strict):
    id: str
    name: str
    family: str
    entities: list[str] = Field(default_factory=list)
    authority: Literal["authoritative", "corroborating", "reference"] = "reference"
    freshness_seconds: int | None = None
    shape: dict[str, Any] = Field(default_factory=dict)
    providers: list[str] = Field(default_factory=list)
    redaction: str = "default"


class EvidenceKindsDoc(_Strict):
    schema_version: int
    evidence_kinds: list[EvidenceKind]


# ---------------------------------------------------------------------------
# 能力与查询（capabilities / queries）
# ---------------------------------------------------------------------------

class CapabilityOutput(_Strict):
    evidence_kind: str | None = None
    facts: list[str] = Field(default_factory=list)
    source_type: int = 1


class CapabilitySpec(_Strict):
    id: str
    kind: Literal["db_query", "http_read", "redis_read", "es_search", "internal", "mcp_remote"]
    provider_ref: str
    description: str = ""
    input_schema: dict[str, dict[str, Any]] = Field(default_factory=dict)
    entity_scope: Literal["order_id", "order_sn", "apply_id", "sku_id", "seckill_goods_id", "none"] = "none"
    output: CapabilityOutput = Field(default_factory=CapabilityOutput)
    writes_evidence: bool = True
    read_only: bool = True
    timeout_ms: int = 5000
    retry: dict[str, Any] = Field(default_factory=dict)
    cost_class: str = "low"
    cache_ttl_seconds: int = 0
    redaction: str = "default"
    tags: list[str] = Field(default_factory=list)
    legacy_domains: list[str] = Field(default_factory=list)
    mcp_exposed: bool = False
    version: int = 1
    enabled: bool = True


class CapabilitiesDoc(_Strict):
    schema_version: int
    capabilities: list[CapabilitySpec]


class QuerySpec(_Strict):
    id: str
    sql: str
    params: list[str] = Field(default_factory=list)
    max_rows: int = 200
    entities: list[str] = Field(default_factory=list)
    domain: str | None = None


class QueriesDoc(_Strict):
    schema_version: int
    queries: list[QuerySpec]


# ---------------------------------------------------------------------------
# 方法手册（playbooks）
# ---------------------------------------------------------------------------

class PlaybookSpec(_Strict):
    id: str
    version: int
    title: str | None = None
    taxonomy_nodes: list[str] = Field(default_factory=list)
    evidence_kinds: list[str] = Field(default_factory=list)
    body: str = ""


# ---------------------------------------------------------------------------
# 总注册表
# ---------------------------------------------------------------------------

class RegistryDoc(_Strict):
    schema_version: int
    registry_version: str


class Registry(_Strict):
    schema_version: str = "v1"
    registry_version: str
    taxonomy_nodes: list[TaxonomyNode] = Field(default_factory=list)
    hypotheses: list[HypothesisSpec] = Field(default_factory=list)
    scenarios: list[ScenarioSpec] = Field(default_factory=list)
    evidence_kinds: list[EvidenceKind] = Field(default_factory=list)
    capabilities: list[CapabilitySpec] = Field(default_factory=list)
    queries: list[QuerySpec] = Field(default_factory=list)
    playbooks: list[PlaybookSpec] = Field(default_factory=list)
    legacy_type_aliases: dict[str, str] = Field(default_factory=dict)
    unknown_evidence_requirements: list[EvidenceRequirement] = Field(default_factory=list)
    digest_hex: str = ""

    # ---- 索引 ----
    def hypothesis_by_id(self) -> dict[str, HypothesisSpec]:
        return {h.hypothesis_id: h for h in self.hypotheses}

    def scenario_by_id(self) -> dict[str, ScenarioSpec]:
        return {s.scenario_id: s for s in self.scenarios}

    def get_scenario(self, scenario_id: str) -> ScenarioSpec | None:
        return self.scenario_by_id().get(scenario_id)

    def hypotheses_for(self, scenario_id: str) -> tuple[HypothesisSpec, ...]:
        scenario = self.get_scenario(scenario_id)
        if scenario is None:
            return ()
        by_id = self.hypothesis_by_id()
        return tuple(by_id[h] for h in scenario.hypothesis_ids if h in by_id)

    def capabilities_by_legacy_domain(self, domain: str) -> frozenset[str]:
        """旧角色/域 → 能力 id 集合（兼容门面与旧 `TOOL_WHITELIST` 用）。"""
        return frozenset(c.id for c in self.capabilities
                         if domain in c.legacy_domains and c.enabled)

    def get_capability(self, capability_id: str) -> CapabilitySpec | None:
        for cap in self.capabilities:
            if cap.id == capability_id:
                return cap
        return None

    def get_query(self, query_id: str) -> QuerySpec | None:
        for query in self.queries:
            if query.id == query_id:
                return query
        return None

    def get_playbook(self, playbook_id: str) -> PlaybookSpec | None:
        for book in self.playbooks:
            if book.id == playbook_id:
                return book
        return None

    def digest(self) -> str:
        return self.digest_hex

    # ---- 解析 ----
    def resolve_taxonomy(self, raw_type: str | None) -> tuple[TaxonomyNode | None, str]:
        if raw_type is None or not str(raw_type).strip():
            return None, "empty_type"
        raw = str(raw_type).strip()
        for node in self.taxonomy_nodes:
            if raw in node.aliases_event_types and node.enabled:
                return node, "exact_type"
        return None, "unmapped_event_type"

    def _scenario_index(self) -> dict[str, list[ScenarioSpec]]:
        index: dict[str, list[ScenarioSpec]] = {}
        for scenario in self.scenarios:
            for emitted in scenario.emitted_types:
                index.setdefault(emitted, []).append(scenario)
        return index

    def resolve_scenario(self, raw_type: str | None, *,
                         failure: str | None = None) -> ScenarioResolution:
        if failure is not None:
            return ScenarioResolution(
                raw_type=raw_type, canonical_type=None, scenario_id=None,
                registry_version=self.registry_version, status="registry_unavailable",
                reason=failure, needs_human=True, registry_digest=self.digest_hex or None)
        if raw_type is None or not str(raw_type).strip():
            return ScenarioResolution(
                raw_type=raw_type, canonical_type=None, scenario_id=None,
                registry_version=self.registry_version, status="unknown",
                reason="empty_type", needs_human=True, registry_digest=self.digest_hex or None)
        raw = str(raw_type).strip()
        index = self._scenario_index()
        matches = index.get(raw, [])
        if len(matches) > 1:
            return ScenarioResolution(
                raw_type=raw, canonical_type=raw, scenario_id=None,
                registry_version=self.registry_version, status="conflict",
                reason="multiple_scenarios", needs_human=True,
                registry_digest=self.digest_hex or None)
        if len(matches) == 1:
            scenario = matches[0]
            return ScenarioResolution(
                raw_type=raw, canonical_type=raw, scenario_id=scenario.scenario_id,
                registry_version=self.registry_version, status="resolved",
                reason="exact_type", matched_rule_refs=scenario.rule_refs,
                required_domains=scenario.required_domains,
                allowed_expansion_domains=scenario.allowed_expansion_domains,
                hypothesis_ids=scenario.hypothesis_ids,
                registry_digest=self.digest_hex or None)
        canonical = self.legacy_type_aliases.get(raw)
        if canonical is not None:
            hits = index.get(canonical, [])
            if hits:
                scenario = hits[0]
                return ScenarioResolution(
                    raw_type=raw, canonical_type=canonical, scenario_id=scenario.scenario_id,
                    registry_version=self.registry_version, status="resolved",
                    reason="legacy_alias",
                    matched_rule_refs=sorted(set(scenario.rule_refs)),
                    required_domains=scenario.required_domains,
                    allowed_expansion_domains=scenario.allowed_expansion_domains,
                    hypothesis_ids=scenario.hypothesis_ids,
                    registry_digest=self.digest_hex or None)
        return ScenarioResolution(
            raw_type=raw, canonical_type=None, scenario_id=None,
            registry_version=self.registry_version, status="unknown",
            reason="unregistered_type", needs_human=True,
            registry_digest=self.digest_hex or None)

    def registry_unavailable_resolution(self, raw_type: str | None,
                                        failure: str = "registry_unavailable") -> ScenarioResolution:
        return self.resolve_scenario(raw_type, failure=failure)

    def summary(self) -> dict:
        emitted = {t for s in self.scenarios for t in s.emitted_types}
        return {
            "schema_version": self.schema_version,
            "registry_version": self.registry_version,
            "digest": self.digest_hex,
            "scenario_count": len(self.scenarios),
            "emitted_type_count": len(emitted),
            "alias_count": len(self.legacy_type_aliases),
            "hypothesis_count": len(self.hypotheses),
            "planner_action_scenario_count": sum(1 for s in self.scenarios if s.planner_action_refs),
        }
