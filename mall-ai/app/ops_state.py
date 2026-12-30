# -*- coding: utf-8 -*-
"""MallOps 诊断图的状态与输出契约层。

内容 = `OpsDiagnosisState` 状态定义 + 结构化输出模型（Pydantic，全部 `extra='forbid'`）+ 三层确定性校验：
- 证据闸：证据 id 必须存在、属于本 incident、且在当前 Agent 的可见域内 —— 任一不满足即拒绝；
- 分派校验：TaskPlan 的域必须属于注册集、`tool_hints` 必须是域白名单的子集；
  违规或发生四类结构性故障时，降级为默认三分派；
- 补查校验：`FollowupRequest` 在结构上不含工具字段（不允许借补查扩张工具面），域与缺口清单另行校验。

模型与校验放在本模块，是因为它们属于"State 承载的词汇表"本身（State 字段里就列着
InvestigationResult/HypothesisVerdict 等）。真正的注册表（域 → 工具白名单）在 `tools/ops_tools.py`，
本层一律通过参数注入 `allowed_tools` 映射，不内置第二份清单。

域码 = 五个大写字母（A 订单 / B 支付 / C 库存 / D 售后 / E 消息），
与检测器 `ops_rules` 及 `actions.yaml` 使用同一套编码。
"""

from __future__ import annotations

import asyncio
import inspect
import operator
from dataclasses import dataclass, field
from typing import Annotated, Literal, Mapping, TypedDict

from pydantic import BaseModel, ConfigDict, Field, PrivateAttr, model_validator

# ---------------------------------------------------------------------------
# 域与固定清单
# ---------------------------------------------------------------------------

Domain = Literal["A", "B", "C", "D", "E"]

DOMAIN_ORDER = "A"
DOMAIN_PAYMENT = "B"
DOMAIN_STOCK = "C"
DOMAIN_AFTERSALE = "D"
DOMAIN_MESSAGE = "E"

ALL_DOMAINS: tuple[str, ...] = ("A", "B", "C", "D", "E")

#: 默认分派覆盖订单/支付/消息三条链路；五域完整分派由 planner 在正常路径上给出。
DEFAULT_DISPATCH_DOMAINS: tuple[str, ...] = (DOMAIN_ORDER, DOMAIN_PAYMENT, DOMAIN_MESSAGE)

#: 四类结构性故障：Coordinator 超时 / TaskPlan 解析失败 / 重复 task_id / 空任务列表。
DEGRADE_REASONS: tuple[str, ...] = ("timeout", "parse_failed", "duplicate_task_id", "empty_tasks")

#: 场景 A 的 H1–H5 归属：H1/H2 消息链路、H3/H5 订单、H4 支付。
SCENARIO_A_HYPOTHESES: dict[str, str] = {
    "H1": DOMAIN_MESSAGE, "H2": DOMAIN_MESSAGE, "H3": DOMAIN_ORDER,
    "H4": DOMAIN_PAYMENT, "H5": DOMAIN_ORDER,
}

#: 场景 A 各假设的陈述与对应证据说明（随提示词进入分析话术）。
#: 为什么要带陈述：此前只给 id→域 映射，模型拿不到「H4 = 金额不一致被拒更新」这类语义，
#: 证据就无从对应假设，五条全被判 unknown、recommended_action 为空，最后产不出草稿。
#: 为什么要连证据说明一起给：端到端复跑发现，只给陈述时模型会把配对的证据读错对象
#: （例如把「通道 SUCCESS + 本地待付」当成 H1 的「投递异常记录缺失」）。
SCENARIO_A_HYPOTHESIS_STATEMENTS: dict[str, str] = {
    "H1": "支付宝回调未送达（通知丢失）。判据：通道查单 SUCCESS + 本地订单仍待支付且无任何支付痕迹 ⇒ 支持本假设",
    "H2": "回调到达但被验签/校验拒绝。判据：结构化日志/错误码（v1 证据弱，允许标 unknown）",
    "H3": "回调处理事务回滚（如库存守卫抛异常）。判据：deductSkuStockForPayment 失败痕迹；库存读数异常",
    "H4": "金额不一致被拒更新。判据：通道查单金额 ≠ 订单金额",
    "H5": "状态被并发流程覆盖/回拨。判据：operate_history 有异常轨迹（无异常轨迹则证伪）",
}


class EvidenceGateViolation(RuntimeError):
    """证据闸不过：id 不存在 / 跨 incident / 越出 Agent 可见域。"""


class FollowupViolation(RuntimeError):
    """补查请求不过：域未注册 / 缺口清单为空。"""


class BudgetExhausted(RuntimeError):
    """模型调用被费用预算闸门拒绝（预留失败/结算失败）。被拒的这次调用不得发出；
    调查员与图上各节点捕获后必须继续向上抛出，不允许静默降级。"""

    def __init__(self, code: str, reason: str) -> None:
        super().__init__(f"{code}: {reason}")
        self.code = code
        self.reason = reason


class RunCancelled(RuntimeError):
    """协作式停止；图与工具共享，避免循环导入。"""


STOP_EXCEPTIONS = (BudgetExhausted, RunCancelled, asyncio.CancelledError)


def check_cancelled(cancel_check=None) -> None:
    if cancel_check is not None and cancel_check():
        raise RunCancelled("协作式取消：调用边界观测到取消位")


async def checked_call(call, *args, cancel_check=None, offload=False, **kwargs):
    """调用前后检查停止位；同步装配可卸载，停止异常不降级。"""
    check_cancelled(cancel_check)
    try:
        if offload and not inspect.iscoroutinefunction(call):
            result = await asyncio.to_thread(call, *args, **kwargs)
        else:
            result = call(*args, **kwargs)
        if inspect.isawaitable(result):
            result = await result
    except STOP_EXCEPTIONS:
        raise
    except Exception:
        check_cancelled(cancel_check)
        raise
    check_cancelled(cancel_check)
    return result


# ---------------------------------------------------------------------------
# 结构化输出（Pydantic，extra='forbid'）
# ---------------------------------------------------------------------------

class TaskSpec(BaseModel):
    """一条调查任务：场景/证据族派生后冻结的任务规格（AG-P3 起为动态任务，旧域字段仅兼容保留）。"""

    model_config = ConfigDict(extra="forbid")

    task_id: str = Field(min_length=1)
    kind: Literal["investigate", "baseline_probe"] = "investigate"
    title: str = ""
    objective: str = ""
    questions: list[str] = []
    evidence_kinds: list[str] = []
    playbook_ids: list[str] = []
    allowed_tools: list[str] = []
    entity_scope: dict = {}
    max_steps: int = 4
    max_tool_calls: int = 12
    # 兼容旧字段
    domain: Domain | None = None
    tool_hints: list[str] = []


class TaskPlan(BaseModel):
    """结构化任务计划（经确定性代码校验/派生后方可扇出）。"""

    model_config = ConfigDict(extra="forbid")

    kind: Literal["scenario", "followup", "generic", "unknown"] = "scenario"
    tasks: list[TaskSpec]
    #: `rationale` 只是展示/审计用的自由文本，不是派单正确性的依据，缺省允许为空串。
    #: 曾把它设为必填：而 `COORDINATOR_SYSTEM` 的输出契约只示范 `{"tasks":[...]}`、从不要求
    #: `rationale`，真实模型照提示词输出反而每次都判 `parse_failed`、整单降级默认三分派。
    #: 修法选在解析层容错（不改提示词语义）：本字段给默认值，缺了不拒、给了照留。
    rationale: str = ""


class TriageDecision(BaseModel):
    """分诊结论：事件类型 → 分类节点/场景（命中注册表时纯确定性）。"""

    model_config = ConfigDict(extra="forbid")

    raw_type: str | None = None
    status: Literal["resolved", "unknown", "conflict", "registry_unavailable"]
    taxonomy_node: str | None = None
    scenario_id: str | None = None
    reason: str = ""
    needs_human: bool = False
    manual_reason: str | None = None


class VerificationResult(BaseModel):
    """确定性校验结论：是否通过、违规列表、是否回喂修复过、是否转人工。"""

    model_config = ConfigDict(extra="forbid")

    passed: bool
    errors: list[dict] = []
    repaired: bool = False
    needs_human: bool = False


class Finding(BaseModel):
    """一条带证据的发现（evidence_ids 结构上至少 1 个 —— 没有 id 的断言无法通过校验，配合证据闸使用）。"""

    model_config = ConfigDict(extra="forbid")

    statement: str
    evidence_ids: list[int] = Field(min_length=1)
    confidence_note: str = ""


class InvestigationResult(BaseModel):
    """一个通用调查任务的结构化产出（`domain` 仅旧域兼容保留，可省）。"""

    model_config = ConfigDict(extra="forbid")

    task_id: str | None = None
    domain: Domain | None = None
    findings: list[Finding]
    unresolved: list[str] = []
    missing_evidence: list[str] = []
    stop_reason: str | None = None


class FollowupRequest(BaseModel):
    """根因分析的补查请求——只允许声明缺口证据种类，结构上没有工具字段（不允许借补查扩张工具面）。"""

    model_config = ConfigDict(extra="forbid")

    evidence_kinds: list[str] = []
    questions: list[str] = []
    reason: str = ""
    # 旧字段兼容（旧形状只有 domain + missing_evidence_kinds）
    domain: Domain | None = None
    missing_evidence_kinds: list[str] = []
    #: 这一份请求是否按旧形状构造（只有旧字段、没给新字段）：旧形状仍按旧缺口清单规则校验。
    _legacy_shape: bool = PrivateAttr(default=False)

    @model_validator(mode="after")
    def _compat_legacy_fields(self) -> "FollowupRequest":
        """旧形状把 `missing_evidence_kinds` 回填进 `evidence_kinds`；新旧并存以新字段为准。"""
        if not self.evidence_kinds and self.missing_evidence_kinds:
            self.evidence_kinds = list(self.missing_evidence_kinds)
            self._legacy_shape = True
        return self


class HandoffMessage(BaseModel):
    """Agent 间交接消息（写入 messages 并推送 SSE；JSON 键名为 `from`）。"""

    model_config = ConfigDict(extra="forbid", populate_by_name=True)

    from_: str = Field(alias="from")
    to: str
    task_id: str
    kind: Literal["dispatch", "result", "followup", "note"]
    summary: str


class HypothesisVerdict(BaseModel):
    """一条假设的裁决（supported/refuted 必带证据 id；unknown 是合法终态）。"""

    model_config = ConfigDict(extra="forbid")

    id: str
    statement: str
    owner: str
    state: Literal["supported", "refuted", "unknown"]
    supporting_evidence_ids: list[int] = []
    contradicting_evidence_ids: list[int] = []
    why: str = ""


class OpsDiagnosis(BaseModel):
    """根因分析的定稿输出（risk_hint 仅建议——生效档位由 mall-admin 按动作名映射）。"""

    model_config = ConfigDict(extra="forbid")

    incident_type: str
    hypotheses: list[HypothesisVerdict]
    missing_evidence: list[str]
    recommended_action: str | None = None
    recommended_params: dict = {}
    risk_hint: Literal["L0", "L1", "L2", "L3"]
    confidence: float = Field(ge=0.0, le=1.0)


# ---------------------------------------------------------------------------
# 证据闸：存在 / 属本 incident / 在可见域内
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class EvidenceRef:
    """证据闸用的最小引用：id → 归属（incident + 采集域）。"""

    id: int
    incident_id: int
    domain: str
    task_id: str | None = None


#: 枚举字段的大小写归一方向（只调大小写、不改词；归一后仍不合法就照常拒绝）
_ENUM_CASE: dict[tuple[type[BaseModel], str], str] = {
    (TaskSpec, "domain"): "upper",
    (InvestigationResult, "domain"): "upper",
    (HypothesisVerdict, "state"): "lower",
    (OpsDiagnosis, "risk_hint"): "upper",
}


def _field_variants(model: type[BaseModel]) -> dict[str, str]:
    """字段名写法变体的索引（去掉下划线后小写 → 真实字段名）；一个变体命中多个字段时放弃该变体（不做猜测）。"""
    idx: dict[str, str] = {}
    dup: set[str] = set()
    for name in model.model_fields:
        key = name.replace("_", "").lower()
        if key in idx and idx[key] != name:
            dup.add(key)
        idx.setdefault(key, name)
    for key in dup:
        idx.pop(key, None)
    return idx


def _case_normalize(value, direction: str | None):
    """只对字符串做大小写归一（不改词、不换词）。"""
    if direction is None or not isinstance(value, str):
        return value
    return value.upper() if direction == "upper" else value.lower()


def strip_extra_keys(payload: dict, model: type[BaseModel], *,
                     list_fields: Mapping[str, type[BaseModel]] | None = None,
                     keep: frozenset[str] = frozenset()) -> dict:
    """对模型输出做保守归一：① 剥掉契约之外的键；② 认出同一字段的写法变体
    （键名去掉下划线后大小写无关：`taskId`→`task_id`、`supportingEvidenceIds`→`supporting_evidence_ids`）；
    ③ 按 `_ENUM_CASE` 对枚举字段做大小写归一（`SUPPORTED`→`supported`、`l2`→`L2`）。

    为什么需要：真实模型偶尔多带自造的键（本项目的契约模型全部 `extra="forbid"`，
    多一个键就会导致整份被拒），也偶尔把键名写成驼峰、把枚举值写成大小写变体 ——
    后两类是同一个字段的写法变体，认回来即可保住"必需字段齐全"的输出。
    边界：不做同义/语义映射（像 `excluded` 这种非法枚举值，归一后仍非法，照常拒绝，
    不把问题输出伪装成正常）；也不替模型补缺失的必需键（补就是猜）。

    :param model: 顶层契约模型（以其字段名做白名单 + 写法变体索引）
    :param list_fields: `{字段名: 元素模型}` —— 只对列表元素再走一层同一规则
    :param keep: 额外允许保留的键（如 analyst 准许附加的 `followup_request`；这些键不走变体索引）
    """
    allowed = set(model.model_fields)
    variants = _field_variants(model)
    enum_case = {f: d for (m, f), d in _ENUM_CASE.items() if m is model}
    out: dict = {}
    for k, v in payload.items():
        if k in allowed or k in keep:
            name = k
        else:
            name = variants.get(k.replace("_", "").lower())
            if name is None:
                continue                      # 契约外且不是任何字段的写法变体 ⇒ 剥掉
        value = _case_normalize(v, enum_case.get(name))
        if name in out and out[name] != value:
            raise ValueError(f"conflicting_alias:{name}")
        out[name] = value
    for field, item_model in (list_fields or {}).items():
        rows = out.get(field)
        if isinstance(rows, list):
            out[field] = [strip_extra_keys(row, item_model) if isinstance(row, dict) else row
                          for row in rows]
    return out


def assert_evidence_ids(ids: list[int], *, index: Mapping[int, EvidenceRef], incident_id: int,
                        visible_domains: frozenset[str]) -> None:
    """三种拒绝情形：不存在 / 跨 incident / 越出可见域 —— 任一命中即抛异常；合法 id 静默放行。"""
    for eid in ids:
        ref = index.get(eid)
        if ref is None:
            raise EvidenceGateViolation(f"证据 id 不存在：{eid}")
        if ref.incident_id != incident_id:
            raise EvidenceGateViolation(
                f"证据 id {eid} 属 incident {ref.incident_id}，跨 incident 引用被拒（当前 {incident_id}）")
        if ref.domain not in visible_domains:
            raise EvidenceGateViolation(
                f"证据 id {eid} 属域 {ref.domain}，越出可见域 {sorted(visible_domains)} 被拒")


def validate_investigation_result(result: InvestigationResult, *, index: Mapping[int, EvidenceRef],
                                  incident_id: int, visible_domains: frozenset[str]) -> None:
    """整份调查结果逐条 finding 过证据闸（任何一条不过，整份拒绝，不混入 State）。"""
    for finding in result.findings:
        try:
            assert_evidence_ids(finding.evidence_ids, index=index, incident_id=incident_id,
                                visible_domains=visible_domains)
        except EvidenceGateViolation as e:
            raise EvidenceGateViolation(f"finding「{finding.statement}」不过证据闸：{e}") from e


def validate_hypothesis_verdict(verdict: HypothesisVerdict, *, index: Mapping[int, EvidenceRef],
                                incident_id: int, visible_domains: frozenset[str]) -> None:
    """假设态变更必带证据：supported⇒≥1 支持、refuted⇒≥1 反向；引用的 id 一律过三拒绝。"""
    if verdict.state == "supported" and not verdict.supporting_evidence_ids:
        raise EvidenceGateViolation(f"假设 {verdict.id} 判 supported 必须带 supporting_evidence_ids")
    if verdict.state == "refuted" and not verdict.contradicting_evidence_ids:
        raise EvidenceGateViolation(f"假设 {verdict.id} 判 refuted 必须带 contradicting_evidence_ids")
    assert_evidence_ids(list(verdict.supporting_evidence_ids) + list(verdict.contradicting_evidence_ids),
                        index=index, incident_id=incident_id, visible_domains=visible_domains)


# ---------------------------------------------------------------------------
# 分派校验与降级（四类结构性故障）
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class DispatchDecision:
    """分派结论：tasks=要跑的任务；degraded=是否降级；reason=可审计原因。"""

    tasks: list[TaskSpec]
    degraded: bool
    reason: str | None
    needs_human: bool = False
    raw_domains: tuple[str, ...] = ()
    accepted_domains: tuple[str, ...] = ()
    repaired_domains: tuple[str, ...] = ()
    final_domains: tuple[str, ...] = ()
    source_task_ids: dict[str, list[str]] = field(default_factory=dict)


def _default_dispatch(reason: str) -> DispatchDecision:
    """旧路径的默认三分派（A/B/E）；只在未提供场景必派域时使用。"""
    tasks = [TaskSpec(task_id=f"default-{domain}", domain=domain,
                      objective=f"默认分派（{reason}）", tool_hints=[])
             for domain in DEFAULT_DISPATCH_DOMAINS]
    return DispatchDecision(tasks=tasks, degraded=True, reason=reason)


def _required_dispatch(required_domains: tuple[str, ...], reason: str,
                       *, needs_human: bool = False) -> DispatchDecision:
    """按注册表必派域生成任务；缺失即补，⛔ 回退默认 A/B/E。"""
    tasks = [TaskSpec(task_id=f"required-{domain}", domain=domain,
                      objective=f"注册表必派域（{reason}）", tool_hints=[])
             for domain in required_domains]
    return DispatchDecision(tasks=tasks, degraded=True, reason=reason, needs_human=needs_human)


def _decide_dispatch(plan: TaskPlan | None, *, failure: str | None = None,
                     allowed_tools: Mapping[str, frozenset[str]],
                     required_domains: tuple[str, ...] | None = None,
                     allowed_domains: frozenset[str] | None = None) -> DispatchDecision:
    """确定性校验：域 ∈ 允许集、tool_hints ⊆ 域白名单、task_id 唯一。

    `allowed_domains` 非 None 时按 L3 场景注册表收敛：
    - 允许域 = 必派 ∪ 允许扩派；模型越出允许集 ⇒ 拒绝整单，回退**必派域**（⛔ 默认 A/B/E）；
    - 模型漏掉的必派域由代码补齐（并写明 reason），不因为模型没派就不查；
    - 允许集为空（未知/冲突场景）⇒ 零任务 + needs_human，⛔ 调模型补猜。
    """
    if allowed_domains is not None:
        required = tuple(required_domains or ())
        if not allowed_domains:
            return _required_dispatch(required, "scenario_unresolved", needs_human=True)
        if plan is None or failure is not None:
            return _required_dispatch(required, failure or "parse_failed")
        if not plan.tasks:
            return _required_dispatch(required, "empty_tasks")
        seen: set[str] = set()
        for t in plan.tasks:
            if t.task_id in seen:
                return _required_dispatch(required, "duplicate_task_id")
            seen.add(t.task_id)
            if t.domain not in allowed_domains:
                return _required_dispatch(required, f"overreach:domain:{t.domain}")
            allowed = allowed_tools.get(t.domain)
            if allowed is None:
                return _required_dispatch(required, f"overreach:domain:{t.domain}")
            over = [h for h in t.tool_hints if h not in allowed]
            if over:
                return _required_dispatch(required, f"overreach:tool:{','.join(over)}")
        present = {t.domain for t in plan.tasks}
        missing = [d for d in required if d not in present]
        tasks = list(plan.tasks) + [
            TaskSpec(task_id=f"required-{d}", domain=d, objective="注册表必派域（模型未派，代码补齐）",
                     tool_hints=[])
            for d in missing]
        # 补齐必派域是**完成**不是降级：模型仍按自己的任务跑，只是不允许漏掉必查域
        reason = f"required_domains_added:{','.join(missing)}" if missing else None
        return DispatchDecision(tasks=tasks, degraded=False, reason=reason)
    # 旧路径（无场景注入）：保持原行为，供实验臂与旧测试使用
    if plan is None or failure is not None:
        return _default_dispatch(failure or "parse_failed")
    if not plan.tasks:
        return _default_dispatch("empty_tasks")
    seen: set[str] = set()
    for t in plan.tasks:
        if t.task_id in seen:
            return _default_dispatch("duplicate_task_id")
        seen.add(t.task_id)
        allowed = allowed_tools.get(t.domain)
        if allowed is None:
            return _default_dispatch(f"overreach:domain:{t.domain}")
        over = [h for h in t.tool_hints if h not in allowed]
        if over:
            return _default_dispatch(f"overreach:tool:{','.join(over)}")
    return DispatchDecision(tasks=list(plan.tasks), degraded=False, reason=None)


def decide_dispatch(plan: TaskPlan | None, *, failure: str | None = None,
                    allowed_tools: Mapping[str, frozenset[str]],
                    required_domains: tuple[str, ...] | None = None,
                    allowed_domains: frozenset[str] | None = None) -> DispatchDecision:
    """公开入口：在 `_decide_dispatch` 的校验结果上补派单元数据（原始/接受/补齐/最终域）。"""
    decision = _decide_dispatch(plan, failure=failure, allowed_tools=allowed_tools,
                                required_domains=required_domains, allowed_domains=allowed_domains)
    raw = tuple(t.domain for t in (plan.tasks if plan is not None else []))
    accepted = tuple(d for d in raw if allowed_domains is None or d in allowed_domains)
    final = tuple(t.domain for t in decision.tasks)
    repaired = tuple(d for d in final if d not in raw)
    source_ids: dict[str, list[str]] = {}
    for domain in raw:
        source_ids[domain] = [t.task_id for t in plan.tasks if t.domain == domain]
    return DispatchDecision(tasks=decision.tasks, degraded=decision.degraded,
                            reason=decision.reason, needs_human=decision.needs_human,
                            raw_domains=raw, accepted_domains=accepted,
                            repaired_domains=repaired, final_domains=final,
                            source_task_ids=source_ids)


def validate_followup_request(request: FollowupRequest, *,
                              allowed_tools: Mapping[str, frozenset[str]] | None = None) -> None:
    """补查请求校验：缺口清单非空；带旧 `domain` 时仍须 ∈ 注册集；结构上不存在可扩张的工具字段。"""
    if request.domain is not None and allowed_tools is not None and request.domain not in allowed_tools:
        raise FollowupViolation(f"补查域未注册：{request.domain}（注册集 {sorted(allowed_tools)}）")
    if request._legacy_shape:
        if not request.missing_evidence_kinds:
            raise FollowupViolation("补查必须声明 missing_evidence_kinds（缺口清单为空）")
        return
    if not request.evidence_kinds:
        raise FollowupViolation("补查必须声明证据缺口（缺口清单为空）")


# ---------------------------------------------------------------------------
# 状态（并行扇出字段带 reducer）
# ---------------------------------------------------------------------------

def merge_tasks(left: list, right: list) -> list:
    """tasks 的合并 reducer：按 task_id 只更新各自那条，不覆盖兄弟任务（保持首次出现顺序）。"""
    merged: dict[str, dict] = {}
    for row in list(left or []) + list(right or []):
        key = row["task_id"]
        merged[key] = {**merged.get(key, {}), **row}
    return list(merged.values())


class OpsDiagnosisState(TypedDict, total=False):
    """多 Agent 诊断图的状态字典。并行扇出的字段：list 用追加合并，tasks 按 task_id 合并。"""

    incident: dict
    scenario: dict
    knowledge_context: dict
    task_plan: dict
    tasks: Annotated[list, merge_tasks]
    investigations: Annotated[list, operator.add]
    evidence: Annotated[list, operator.add]
    hypotheses: list
    messages: Annotated[list, operator.add]
    agents: Annotated[list, operator.add]
    rounds: int
    diagnosis: dict
    plan_draft: dict
    tool_calls: Annotated[list, operator.add]
    #: 补查历史：每轮 {domain, kinds, evidence_count}，供“同缺口且无新证据”的无进展停止线判断
    followup_history: Annotated[list, operator.add]
    triage: dict
    verification: dict
    run_id: int
