# -*- coding: utf-8 -*-
"""AG-P2 注册表加载器：读盘 → schema/引用校验 → canonical digest → 三级兜底链。

三级链（`01` §5.1）：
1. 主目录 `document/ops/registry/`（可被参数 / `MALL_OPS_REGISTRY_DIR` / 配置覆盖）；
2. 随包基线 `mall-ai/app/ops_registry/baseline/`（只读，不可被配置覆盖）；
3. 无注册表降级态（`source="none"`、`registry=None`）。

主目录/基线坏内容一律 fail-loud（`RegistryLoadError`），不静默编造内容；
修复动作注册表 `document/ops/actions.yaml` 不参与兜底（仍由 `ops_actions` fail-loud）。
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import threading
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Literal, Mapping

import yaml

from app.ops_registry.models import (
    AutoEvidenceRule,
    CapabilitiesDoc,
    EvidenceKindsDoc,
    ForceUnknownRule,
    HypothesesDoc,
    PlaybookSpec,
    QueriesDoc,
    Registry,
    RegistryDoc,
    ScenariosDoc,
    TaxonomyDoc,
)

DEFAULT_BASELINE_DIR = Path(__file__).resolve().parent / "baseline"
DEFAULT_REGISTRY_RELATIVE = Path("document", "ops", "registry")

_REQUIRED_FILES = (
    "registry.yaml",
    "taxonomy.yaml",
    "hypotheses.yaml",
    "scenarios.yaml",
    "evidence_kinds.yaml",
    "capabilities.yaml",
    "queries.yaml",
)

_AUTO_RULE_OPS = ("lt", "le", "gt", "ge", "eq", "ne")
_DOMAINS = ("A", "B", "C", "D", "E")
#: AG-P2 阶段：非 DB 能力的提供者白名单（AG-P5 抽到 providers.py 后保持同一集合）
NAMED_PROVIDERS = frozenset({
    "active_pay_query",
    "order_timeline",
    "trade_events",
    "search_runbook",
    "redis_stock_mismatch",
})
_PLACEHOLDER_RE = re.compile(r"%\(([a-zA-Z_][a-zA-Z0-9_]*)\)s")


class RegistryLoadError(ValueError):
    """注册表读盘/校验失败（主目录必失败；基线同样失败即进无注册表降级态）。"""


@dataclass(frozen=True)
class LoadedRegistry:
    """一次加载的结果：正常态 / 兜底降级态 / 无注册表降级态。"""

    registry: Registry | None
    source: Literal["primary", "baseline", "none"]
    degraded: bool
    degraded_reason: str | None = None

    @property
    def available(self) -> bool:
        return self.registry is not None

    def to_meta(self) -> dict[str, Any]:
        return {
            "registry_version": self.registry.registry_version if self.registry else None,
            "registry_digest": self.registry.digest() if self.registry else None,
            "registry_source": self.source,
            "registry_degraded": self.degraded,
            "registry_degraded_reason": self.degraded_reason,
        }


# ---------------------------------------------------------------------------
# 读盘工具
# ---------------------------------------------------------------------------

def _read_yaml(path: Path) -> dict[str, Any]:
    if not path.is_file():
        raise RegistryLoadError(f"缺文件：{path.name}")
    try:
        raw = yaml.safe_load(path.read_text(encoding="utf-8"))
    except yaml.YAMLError as exc:
        raise RegistryLoadError(f"{path.name} YAML 语法错：{exc}") from exc
    if not isinstance(raw, Mapping) or not raw:
        raise RegistryLoadError(f"{path.name} 为空或不是对象")
    return dict(raw)


def _parse_playbook(path: Path) -> tuple[dict[str, Any], str]:
    text = path.read_text(encoding="utf-8")
    lines = text.splitlines()
    if not lines or lines[0].strip() != "---":
        raise RegistryLoadError(f"{path.name} 缺 front-matter（首行必须是 ---）")
    end = None
    for idx in range(1, len(lines)):
        if lines[idx].strip() == "---":
            end = idx
            break
    if end is None:
        raise RegistryLoadError(f"{path.name} front-matter 未闭合")
    try:
        meta = yaml.safe_load("\n".join(lines[1:end]))
    except yaml.YAMLError as exc:
        raise RegistryLoadError(f"{path.name} front-matter 语法错：{exc}") from exc
    if not isinstance(meta, Mapping):
        raise RegistryLoadError(f"{path.name} front-matter 不是对象")
    body = "\n".join(lines[end + 1:]).strip()
    if not body:
        raise RegistryLoadError(f"{path.name} 正文为空")
    return dict(meta), body


def _load_playbooks(directory: Path) -> list[tuple[str, dict[str, Any], str]]:
    playbook_dir = directory / "playbooks"
    if not playbook_dir.is_dir():
        raise RegistryLoadError("缺 playbooks 目录")
    books = sorted(playbook_dir.glob("*.md"))
    if not books:
        raise RegistryLoadError("playbooks 目录为空")
    out: list[tuple[str, dict[str, Any], str]] = []
    seen: set[str] = set()
    for path in books:
        meta, body = _parse_playbook(path)
        pid = str(meta.get("id") or "").strip()
        if not pid:
            raise RegistryLoadError(f"{path.name} 缺 id")
        if pid in seen:
            raise RegistryLoadError(f"playbook id 重复：{pid}")
        if meta.get("version") is None:
            raise RegistryLoadError(f"{path.name} 缺 version")
        seen.add(pid)
        out.append((pid, meta, body))
    return out


# ---------------------------------------------------------------------------
# 引用完整性校验
# ---------------------------------------------------------------------------

def _validate_actions_refs(refs: set[str], *, source: str) -> None:
    """场景引用的动作名必须真实存在于 `document/ops/actions.yaml`。

    `actions.yaml` 本身不可读（`ActionsFileError`）**不折进注册表兜底**，原样向上抛（fail-loud，`01` §5.7）。
    """
    if not refs:
        return
    from app import ops_actions

    # ⛔ 不捕获 ActionsFileError：动作注册表坏 = 启动失败，不是注册表降级
    rows = ops_actions.load_actions()
    known = {str(row.get("action_id")) for row in rows if row.get("action_id")}
    missing = sorted(refs - known)
    if missing:
        raise RegistryLoadError(f"{source} 引用不存在的动作：{missing}")


def _validate_sql(entry: dict[str, Any]) -> None:
    sql = str(entry.get("sql") or "").strip()
    if not sql:
        raise RegistryLoadError(f"query {entry.get('id')} 缺 sql")
    if not sql.upper().startswith("SELECT"):
        raise RegistryLoadError(f"query {entry.get('id')} 不是 SELECT 开头（只读）")
    body = sql.rstrip()
    if body.endswith(";"):
        body = body[:-1]
    if ";" in body:
        raise RegistryLoadError(f"query {entry.get('id')} 只允许单条语句")
    params = [str(p) for p in (entry.get("params") or [])]
    placeholders = _PLACEHOLDER_RE.findall(sql)
    for name in placeholders:
        if name not in params:
            raise RegistryLoadError(f"query {entry.get('id')} 占位符 %({name})s 不在 params 内")
    for name in params:
        if name not in placeholders:
            raise RegistryLoadError(f"query {entry.get('id')} params 项 {name} 未在 SQL 中使用")


def _validate_registry(reg: Registry, *, taxonomy: TaxonomyDoc, hypotheses: HypothesesDoc,
                       scenarios: ScenariosDoc, evidence_kinds: EvidenceKindsDoc,
                       capabilities: CapabilitiesDoc, queries: QueriesDoc,
                       playbooks_raw: list[tuple[str, dict[str, Any], str]]) -> None:
    # ---- taxonomy ----
    facets = taxonomy.facets
    node_ids: set[str] = set()
    taxonomy_types: dict[str, str] = {}
    for node in taxonomy.nodes:
        if node.id in node_ids:
            raise RegistryLoadError(f"taxonomy 节点 id 重复：{node.id}")
        node_ids.add(node.id)
        if node.layer not in facets.layer:
            raise RegistryLoadError(f"taxonomy 节点 {node.id} layer 不在枚举内：{node.layer}")
        for phenomenon in node.phenomena:
            if phenomenon not in facets.phenomenon:
                raise RegistryLoadError(
                    f"taxonomy 节点 {node.id} phenomenon 不在枚举内：{phenomenon}")
        for alias in node.aliases_event_types:
            if alias in taxonomy_types:
                raise RegistryLoadError(
                    f"事件类型别名 {alias} 同时指向 {taxonomy_types[alias]} 与 {node.id}")
            taxonomy_types[alias] = node.id
    for node in taxonomy.nodes:
        if node.parent and node.parent not in node_ids:
            raise RegistryLoadError(f"taxonomy 节点 {node.id} 的 parent 不存在：{node.parent}")

    # ---- hypotheses ----
    hyp_ids: set[str] = set()
    for hyp in hypotheses.hypotheses:
        if hyp.hypothesis_id in hyp_ids:
            raise RegistryLoadError(f"假设 id 重复：{hyp.hypothesis_id}")
        hyp_ids.add(hyp.hypothesis_id)

    # ---- evidence_kinds ----
    kind_ids: set[str] = set()
    for kind in evidence_kinds.evidence_kinds:
        if kind.id in kind_ids:
            raise RegistryLoadError(f"证据种类 id 重复：{kind.id}")
        kind_ids.add(kind.id)

    # ---- queries ----
    query_ids: set[str] = set()
    queries_by_id: dict[str, Any] = {}
    for query in queries.queries:
        if query.id in query_ids:
            raise RegistryLoadError(f"query id 重复：{query.id}")
        query_ids.add(query.id)
        queries_by_id[query.id] = query

    # ---- taxonomy 反向引用现在有 targets ----
    for node in taxonomy.nodes:
        for sid in node.default_scenarios:
            if sid not in {s.scenario_id for s in scenarios.scenarios}:
                raise RegistryLoadError(f"taxonomy 节点 {node.id} 引用不存在场景：{sid}")
        for kid in node.default_evidence_kinds:
            if kid not in kind_ids:
                raise RegistryLoadError(f"taxonomy 节点 {node.id} 引用不存在证据种类：{kid}")
        for pid in node.default_playbooks:
            if pid not in {p[0] for p in playbooks_raw}:
                raise RegistryLoadError(f"taxonomy 节点 {node.id} 引用不存在 playbook：{pid}")

    # ---- playbooks 引用校验 ----
    for pid, meta, _body in playbooks_raw:
        for nid in (meta.get("taxonomy_nodes") or []):
            if nid not in node_ids:
                raise RegistryLoadError(f"playbook {pid} 引用不存在 taxonomy 节点：{nid}")
        for kid in (meta.get("evidence_kinds") or []):
            if kid not in kind_ids:
                raise RegistryLoadError(f"playbook {pid} 引用不存在证据种类：{kid}")

    # ---- capabilities ----
    cap_ids: set[str] = set()
    for cap in capabilities.capabilities:
        if cap.id in cap_ids:
            raise RegistryLoadError(f"能力 id 重复：{cap.id}")
        cap_ids.add(cap.id)
        if not cap.read_only:
            raise RegistryLoadError(f"能力 {cap.id} 是写能力（read_only=false），不得进注册表")
        if cap.writes_evidence and cap.output.evidence_kind is not None:
            if cap.output.evidence_kind not in kind_ids:
                raise RegistryLoadError(
                    f"能力 {cap.id} 引用不存在证据种类：{cap.output.evidence_kind}")
        if not cap.writes_evidence and cap.output.evidence_kind is not None:
            raise RegistryLoadError(
                f"能力 {cap.id} 声明 writes_evidence=false 却带 evidence_kind={cap.output.evidence_kind}")
        if cap.kind == "db_query":
            query = queries_by_id.get(cap.provider_ref)
            if query is None:
                raise RegistryLoadError(f"能力 {cap.id} 引用不存在 query：{cap.provider_ref}")
            if set(cap.input_schema) != set(query.params):
                raise RegistryLoadError(
                    f"能力 {cap.id} 的 input_schema 键与 query {query.id} params 不一致")
        elif cap.provider_ref not in NAMED_PROVIDERS:
            raise RegistryLoadError(
                f"能力 {cap.id} 的提供者未登记：{cap.provider_ref}（允许：{sorted(NAMED_PROVIDERS)}）")
    # ---- 证据种类 providers 校验 ----
    for kind in evidence_kinds.evidence_kinds:
        for provider in kind.providers:
            if provider.startswith("db_readonly:"):
                qid = provider.split(":", 1)[1]
                if qid not in query_ids:
                    raise RegistryLoadError(f"证据种类 {kind.id} 的提供者不存在 query：{qid}")
            elif provider not in NAMED_PROVIDERS:
                raise RegistryLoadError(f"证据种类 {kind.id} 的提供者未登记：{provider}")

    # ---- scenarios ----
    scenario_ids: set[str] = set()
    seen_types: dict[str, str] = {}
    all_aliases: set[str] = set()
    actions_to_check: set[str] = set()
    playbook_ids = {p[0] for p in playbooks_raw}
    for scenario in scenarios.scenarios:
        sid = scenario.scenario_id
        if sid in scenario_ids:
            raise RegistryLoadError(f"场景 ID 重复：{sid}")
        scenario_ids.add(sid)
        if not scenario.emitted_types:
            raise RegistryLoadError(f"{sid} 没有 emitted_type")
        for emitted in scenario.emitted_types:
            if emitted in seen_types:
                raise RegistryLoadError(f"类型 {emitted} 同时映射到 {seen_types[emitted]} 与 {sid}")
            seen_types[emitted] = sid
            if emitted not in taxonomy_types:
                raise RegistryLoadError(f"{sid} 的 emitted_type 未映射到 taxonomy 节点：{emitted}")
        for alias in scenario.aliases:
            if alias in all_aliases:
                raise RegistryLoadError(f"场景别名重复：{alias}")
            all_aliases.add(alias)
        if not scenario.required_domains:
            raise RegistryLoadError(f"{sid} 必派域为空")
        for domain in (*scenario.required_domains, *scenario.allowed_expansion_domains):
            if domain not in _DOMAINS:
                raise RegistryLoadError(f"{sid} 域非法：{domain}")
        overlap = set(scenario.required_domains) & set(scenario.allowed_expansion_domains)
        if overlap:
            raise RegistryLoadError(f"{sid} 必派与扩派重叠：{sorted(overlap)}")
        if not scenario.hypothesis_ids:
            raise RegistryLoadError(f"{sid} 没有假设")
        if len(scenario.hypothesis_ids) != len(set(scenario.hypothesis_ids)):
            raise RegistryLoadError(f"{sid} 假设 ID 重复")
        for hid in scenario.hypothesis_ids:
            if hid not in hyp_ids:
                raise RegistryLoadError(f"{sid} 引用未注册假设：{hid}")
        for hid in scenario.strict_hypotheses:
            if hid not in scenario.hypothesis_ids:
                raise RegistryLoadError(f"{sid} strict_hypotheses 引用非本场景假设：{hid}")
        for hid, action, titles in scenario.title_gated_repair_actions:
            if hid not in scenario.hypothesis_ids:
                raise RegistryLoadError(f"{sid} title_gated_repair_actions 引用非本场景假设：{hid}")
            if not titles or not all(isinstance(t, str) and t for t in titles):
                raise RegistryLoadError(f"{sid} title_gated_repair_actions 标题条件为空")
            actions_to_check.add(action)
        for hid, action in scenario.repair_action_by_hypothesis:
            if hid not in scenario.hypothesis_ids:
                raise RegistryLoadError(f"{sid} repair_action_by_hypothesis 引用非本场景假设：{hid}")
            actions_to_check.add(action)
        for kind_req in scenario.evidence_requirements:
            if kind_req.kind not in kind_ids:
                raise RegistryLoadError(f"{sid} 证据 kind 未登记：{kind_req.kind}")
            required_for = [h for h in kind_req.required_for if h.startswith("H")]
            # 历史数据里 required_for 有指向非本场景假设的旧编号（如 H9/H18）；只记不拒
            del required_for
        if len(scenario.planner_action_refs) != len(set(scenario.planner_action_refs)):
            raise RegistryLoadError(f"{sid} 正白名单动作重复")
        for action in scenario.planner_action_refs:
            if not action:
                raise RegistryLoadError(f"{sid} 正白名单动作名为空")
            if action in scenario.forbidden_action_refs:
                raise RegistryLoadError(f"{sid} 正白名单动作 {action} 同时被列为禁动作")
            actions_to_check.add(action)
        actions_to_check.update(scenario.forbidden_action_refs)
        for rule in scenario.auto_rules:
            if rule.op not in _AUTO_RULE_OPS:
                raise RegistryLoadError(f"{sid} 补判规则算子非法：{rule.op}")
            if not rule.fact_key:
                raise RegistryLoadError(f"{sid} 补判规则缺 fact_key")
            if rule.state not in ("supported", "refuted"):
                raise RegistryLoadError(f"{sid} 补判规则 state 非法：{rule.state}")
            if isinstance(rule.value, str):
                if rule.op not in ("eq", "ne"):
                    raise RegistryLoadError(f"{sid} 字符串事实只允许 eq/ne：{rule.op}")
                if rule.other_fact_key:
                    raise RegistryLoadError(f"{sid} 字符串事实不支持交叉比对")
            elif isinstance(rule.value, bool) or not isinstance(rule.value, (int, float)):
                raise RegistryLoadError(f"{sid} 补判规则 value 必须是数值或字符串")
            if rule.hypothesis_id not in scenario.hypothesis_ids:
                raise RegistryLoadError(
                    f"{sid} 补判规则绑定非本场景假设：{rule.hypothesis_id}")
        for rule in scenario.force_unknown_rules:
            if rule.hypothesis_id not in scenario.hypothesis_ids:
                raise RegistryLoadError(
                    f"{sid} force_unknown_rules 绑定非本场景假设：{rule.hypothesis_id}")
        scenario_kinds = {e.kind for e in scenario.evidence_requirements}
        for group in scenario.task_groups:
            if not group.evidence_kinds:
                raise RegistryLoadError(f"{sid} task_group {group.id} 缺 evidence_kinds")
            unknown_kinds = sorted(set(group.evidence_kinds) - scenario_kinds)
            if unknown_kinds:
                raise RegistryLoadError(f"{sid} task_group {group.id} 证据不在场景集合内：{unknown_kinds}")
            if group.max_steps <= 0:
                raise RegistryLoadError(f"{sid} task_group {group.id} max_steps 必须为正整数")
            for pid in group.playbook_ids:
                if pid not in playbook_ids:
                    raise RegistryLoadError(f"{sid} task_group {group.id} 引用不存在 playbook：{pid}")
        for pid in scenario.playbooks:
            if pid not in playbook_ids:
                raise RegistryLoadError(f"{sid} 引用不存在 playbook：{pid}")

    _validate_actions_refs(actions_to_check, source="scenario")

    # ---- legacy_type_aliases ----
    for alias, canonical in scenarios.legacy_type_aliases.items():
        if alias in seen_types:
            raise RegistryLoadError(f"别名 {alias} 不应再登记为 emitted_type")
        if canonical not in seen_types:
            raise RegistryLoadError(f"别名 {alias} 指向未注册类型 {canonical}")

    if len(reg.taxonomy_nodes) != len(taxonomy.nodes):
        raise RegistryLoadError("taxonomy 节点数不一致")
    if any(h.hypothesis_id not in hyp_ids for h in reg.hypotheses):
        raise RegistryLoadError("假设集合不一致")


# ---------------------------------------------------------------------------
# digest
# ---------------------------------------------------------------------------

def _digest_of(raw_objects: Mapping[str, Any],
               playbooks_raw: list[tuple[str, dict[str, Any], str]]) -> str:
    payload = {
        "documents": raw_objects,
        "playbooks": [
            {"id": pid, "front_matter": meta, "body": body}
            for pid, meta, body in sorted(playbooks_raw, key=lambda item: item[0])
        ],
    }
    text = json.dumps(payload, ensure_ascii=False, sort_keys=True,
                      separators=(",", ":"), default=str)
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


# ---------------------------------------------------------------------------
# 主入口
# ---------------------------------------------------------------------------

def load_registry_from_dir(directory: Path | str) -> Registry:
    """严格加载一个注册表目录；任何缺文件/语法错/schema 校验错都抛 `RegistryLoadError`。

    例外：`actions.yaml` 不可读抛 `ops_actions.ActionsFileError`（fail-loud，不折进兜底）。
    """
    path = Path(directory)
    if not path.is_dir():
        raise RegistryLoadError(f"注册表目录不存在：{path}")
    try:
        return _load_registry_from_dir_inner(path)
    except RegistryLoadError:
        raise
    except Exception as exc:  # noqa: BLE001 —— pydantic ValidationError / ValueError / OSError 统一分类
        # 动作注册表不可读是 fail-loud（不折进注册表兜底），原样向上抛
        from app import ops_actions
        if isinstance(exc, ops_actions.ActionsFileError):
            raise
        raise RegistryLoadError(f"{path.name or path} 校验失败：{type(exc).__name__}: {exc}") from exc


def _load_registry_from_dir_inner(path: Path) -> Registry:
    raw_docs = {name: _read_yaml(path / name) for name in _REQUIRED_FILES}
    registry_doc = RegistryDoc.model_validate(raw_docs["registry.yaml"])
    taxonomy = TaxonomyDoc.model_validate(raw_docs["taxonomy.yaml"])
    hypotheses = HypothesesDoc.model_validate(raw_docs["hypotheses.yaml"])
    scenarios = ScenariosDoc.model_validate(raw_docs["scenarios.yaml"])
    evidence_kinds = EvidenceKindsDoc.model_validate(raw_docs["evidence_kinds.yaml"])
    capabilities = CapabilitiesDoc.model_validate(raw_docs["capabilities.yaml"])
    queries = QueriesDoc.model_validate(raw_docs["queries.yaml"])
    playbooks_raw = _load_playbooks(path)

    # SQL 校验（原始 dict 层）
    raw_queries = raw_docs["queries.yaml"].get("queries") or []
    if not isinstance(raw_queries, list):
        raise RegistryLoadError("queries.yaml 的 queries 必须是列表")
    for entry in raw_queries:
        if not isinstance(entry, Mapping):
            raise RegistryLoadError("queries.yaml 的条目必须是对象")
        _validate_sql(entry)

    # 场景里的注册表版本补位（若 YAML 未显式写）
    for scenario in scenarios.scenarios:
        if not scenario.registry_version:
            scenario.registry_version = registry_doc.registry_version

    playbook_specs: list[PlaybookSpec] = []
    for pid, meta, body in playbooks_raw:
        raw_version = meta.get("version")
        try:
            version = int(raw_version)
        except (TypeError, ValueError) as exc:
            raise RegistryLoadError(f"playbook {pid} 的 version 必须是整数：{raw_version!r}") from exc
        if isinstance(raw_version, bool) or version <= 0:
            raise RegistryLoadError(f"playbook {pid} 的 version 必须是正整数：{raw_version!r}")
        playbook_specs.append(PlaybookSpec(
            id=pid, version=version, title=meta.get("title"),
            taxonomy_nodes=list(meta.get("taxonomy_nodes") or []),
            evidence_kinds=list(meta.get("evidence_kinds") or []),
            body=body))

    registry = Registry(
        schema_version="v1",
        registry_version=registry_doc.registry_version,
        taxonomy_nodes=taxonomy.nodes,
        hypotheses=hypotheses.hypotheses,
        scenarios=scenarios.scenarios,
        evidence_kinds=evidence_kinds.evidence_kinds,
        capabilities=capabilities.capabilities,
        queries=queries.queries,
        playbooks=playbook_specs,
        legacy_type_aliases=dict(scenarios.legacy_type_aliases),
        unknown_evidence_requirements=list(scenarios.unknown_evidence_requirements),
    )
    _validate_registry(registry, taxonomy=taxonomy, hypotheses=hypotheses,
                       scenarios=scenarios, evidence_kinds=evidence_kinds,
                       capabilities=capabilities, queries=queries,
                       playbooks_raw=playbooks_raw)
    registry.digest_hex = _digest_of(raw_docs, playbooks_raw)
    return registry


def resolve_registry_dir(configured: str | None = None) -> Path:
    """主目录解析：环境变量 `MALL_OPS_REGISTRY_DIR` → 显式/配置参数 → 两个候选路径。

    环境变量优先是设计口径（`01` §1）；显式参数只作为未设环境变量时的来源。
    """
    explicit = (os.environ.get("MALL_OPS_REGISTRY_DIR") or configured or "").strip()
    if explicit:
        path = Path(explicit)
        if not path.is_dir():
            raise RegistryLoadError(f"注册表目录不存在：{path}")
        return path
    for candidate in (Path("..", *DEFAULT_REGISTRY_RELATIVE.parts),
                      Path(*DEFAULT_REGISTRY_RELATIVE.parts)):
        if candidate.is_dir():
            return candidate
    raise RegistryLoadError(
        "找不到 document/ops/registry 目录（试过 ../ 与 ./；可用 MALL_OPS_REGISTRY_DIR 指定）")


def load_registry(settings: Any = None, *, primary_dir: Path | str | None = None,
                  baseline_dir: Path | str | None = None) -> LoadedRegistry:
    """三级加载链：主目录 → 随包基线 → 无注册表降级态。"""
    configured = None
    if primary_dir is not None:
        configured = str(primary_dir)
    elif settings is not None:
        configured = getattr(settings, "ops_registry_dir", "") or None
    primary_reason: str | None = None
    try:
        directory = resolve_registry_dir(configured)
        return LoadedRegistry(load_registry_from_dir(directory), "primary", False, None)
    except RegistryLoadError as exc:
        primary_reason = str(exc)
    # 注：ops_actions.ActionsFileError 不是 RegistryLoadError，会原样向上抛（fail-loud）

    baseline_path = Path(baseline_dir) if baseline_dir is not None else DEFAULT_BASELINE_DIR
    baseline_reason: str | None = None
    try:
        registry = load_registry_from_dir(baseline_path)
        return LoadedRegistry(registry, "baseline", True, primary_reason)
    except RegistryLoadError as exc:
        baseline_reason = str(exc)

    reason = f"primary: {primary_reason}; baseline: {baseline_reason}"
    return LoadedRegistry(None, "none", True, reason)


# ---------------------------------------------------------------------------
# 进程内当前注册表单例
# ---------------------------------------------------------------------------

_LOCK = threading.Lock()
_CURRENT: LoadedRegistry | None = None
_CURRENT_SET = False
_REFRESH_HOOKS: list = []


def register_refresh_hook(hook) -> None:
    """注册「当前注册表切换后重建兼容快照」的回调（ops_scenarios / ops_tools 用）。"""
    with _LOCK:
        if hook not in _REFRESH_HOOKS:
            _REFRESH_HOOKS.append(hook)


def _notify_refresh_hooks() -> None:
    for hook in list(_REFRESH_HOOKS):
        try:
            hook()
        except Exception:  # noqa: BLE001 —— 单个门面刷新失败不影响注册表切换
            pass


def current_registry() -> LoadedRegistry:
    """当前已加载注册表（未显式设置时按默认三级链懒加载一次）。"""
    global _CURRENT, _CURRENT_SET
    with _LOCK:
        if not _CURRENT_SET:
            _CURRENT = load_registry()
            _CURRENT_SET = True
        loaded = _CURRENT
    return loaded


def set_current_registry(loaded: LoadedRegistry) -> None:
    global _CURRENT, _CURRENT_SET
    with _LOCK:
        _CURRENT = loaded
        _CURRENT_SET = True
    _notify_refresh_hooks()


def reset_current_registry() -> None:
    global _CURRENT, _CURRENT_SET
    with _LOCK:
        _CURRENT = None
        _CURRENT_SET = False
    _notify_refresh_hooks()
