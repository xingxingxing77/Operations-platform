# -*- coding: utf-8 -*-
"""MallOps 诊断图的状态与输出契约层（卡 M5 · ops_state）。

内容 = 05 §2 的 `OpsDiagnosisState` + 05 §5 结构化输出全家族（Pydantic `extra='forbid'`）+ 三层确定性校验：
- **证据闸**（05 §6）：证据 id 必须存在、属于本 incident、且在 Agent 可见域内 —— 任一不过即拒；
- **分派校验**（05 §3）：TaskPlan 域 ∈ 注册集、`tool_hints ⊆ 域白名单`；违规或四类结构故障 ⇒ 降级默认三分派；
- **补查校验**（v1.4）：`FollowupRequest` 结构上放不下工具（⛔ 无工具扩张），域/缺口清单再校验。

🔴 归属归位（卡白名单无独立"模型/校验"文件）：§5 模型与三组校验放本模块——它们是"State 承载的词汇表"本身
（05 §2 的 state 列里就列着 InvestigationResult/HypothesisVerdict 等）。真注册表（域→工具白名单）在 MO-M5b 的
`tools/ops_tools.py`，本层一律**注入** `allowed_tools` 映射，⛔ 不内置第二份清单。

域码 = 五域字母（A 订单/B 支付/C 库存/D 售后/E 消息），与检测器 `ops_rules` 及 `actions.yaml` 同一套码。
"""

from __future__ import annotations

import operator
from dataclasses import dataclass
from typing import Annotated, Literal, Mapping, TypedDict

from pydantic import BaseModel, ConfigDict, Field

# ---------------------------------------------------------------------------
# 域与冻结清单
# ---------------------------------------------------------------------------

Domain = Literal["A", "B", "C", "D", "E"]

DOMAIN_ORDER = "A"
DOMAIN_PAYMENT = "B"
DOMAIN_STOCK = "C"
DOMAIN_AFTERSALE = "D"
DOMAIN_MESSAGE = "E"

ALL_DOMAINS: tuple[str, ...] = ("A", "B", "C", "D", "E")

#: 默认分派 = v1.4 判据的"默认三分派"（订单/支付/消息链路）；v1.17 五域是正常 planner 路径的能力口径。
DEFAULT_DISPATCH_DOMAINS: tuple[str, ...] = (DOMAIN_ORDER, DOMAIN_PAYMENT, DOMAIN_MESSAGE)

#: 四类结构故障：Coordinator 超时 / TaskPlan 解析失败 / 重复 task_id / 空任务列表（v1.4 判据逐枪）。
DEGRADE_REASONS: tuple[str, ...] = ("timeout", "parse_failed", "duplicate_task_id", "empty_tasks")

#: 场景 A 的 H1–H5 归属（05 §4 逐格冻结：H1/H2 消息链路、H3/H5 订单、H4 支付）。
SCENARIO_A_HYPOTHESES: dict[str, str] = {
    "H1": DOMAIN_MESSAGE, "H2": DOMAIN_MESSAGE, "H3": DOMAIN_ORDER,
    "H4": DOMAIN_PAYMENT, "H5": DOMAIN_ORDER,
}

#: 场景 A 假设陈述（05 §4 :75-79 原文第 2 列 + 第 4 列「证据判据」；🔴 拍板件③ 7f-G(乙)，2026-10-19 用户授权过黄线）。
#: 分析话术此前只渲染 id→域映射，模型拿不到「H4 = 金额不一致被拒更新」这类语义
#: ⇒ 证据无从对应假设 ⇒ 五条全 unknown ⇒ recommended_action=null ⇒ 草稿空（run 11 一手）。
#: 二次迭代（MO-PD3 端到端复跑现证）：只给陈述不配判据 ⇒ H1 该支持而不支持（run 42：
#: 模型把「通道 SUCCESS + 本地待付」读成了 H1 的「投递异常记录缺失」而非配对判据）⇒ 判据列一并进话术。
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
    """模型调用被钱闸拒（预留失败/结算失败）：⛔ 该次调用不得发出；调查员与图上节点都必须**重抛**。"""

    def __init__(self, code: str, reason: str) -> None:
        super().__init__(f"{code}: {reason}")
        self.code = code
        self.reason = reason


# ---------------------------------------------------------------------------
# 结构化输出（05 §5；extra='forbid' 照 text2sql 形制）
# ---------------------------------------------------------------------------

class TaskSpec(BaseModel):
    """Coordinator 派单里的一条调查任务。"""

    model_config = ConfigDict(extra="forbid")

    task_id: str = Field(min_length=1)
    domain: Domain
    objective: str
    tool_hints: list[str] = []


class TaskPlan(BaseModel):
    """Coordinator 的结构化分派产出（确定性代码校验后方可扇出）。"""

    model_config = ConfigDict(extra="forbid")

    tasks: list[TaskSpec]
    #: 🔴 `rationale` 只是展示/审计用的自由文本，**不是派单正确性的载荷** ⇒ 缺省允许为空串。
    #: 一手缺陷（MO-M8-D4b 探针，2026-10-18）：`COORDINATOR_SYSTEM` 的输出契约只示范
    #: `{"tasks":[...]}`、从不要求 `rationale`，而本字段原为**必需** ⇒ 真模型照提示词输出反而
    #: 10/10 判 `parse_failed`、整单降级默认三分派（M8-D2/D3d 的「多 Agent」读数名不副实）。
    #: 修法选**解析层容错**（⛔ 不改提示词语义）：本字段设默认值，缺了不拒、给了照留。
    rationale: str = ""


class Finding(BaseModel):
    """一条带证据的发现（evidence_ids 结构级 ≥1——无 id 的断言当场非法，05 §6 证据闸）。"""

    model_config = ConfigDict(extra="forbid")

    statement: str
    evidence_ids: list[int] = Field(min_length=1)
    confidence_note: str = ""


class InvestigationResult(BaseModel):
    """一个调查 Agent 的结构化产出（域码 A~E）。"""

    model_config = ConfigDict(extra="forbid")

    domain: Domain
    findings: list[Finding]
    unresolved: list[str]
    missing_evidence: list[str]


class FollowupRequest(BaseModel):
    """根因分析的补查请求——只许声明缺口类型，结构上放不下工具（⛔ 无工具扩张）。"""

    model_config = ConfigDict(extra="forbid")

    domain: Domain
    missing_evidence_kinds: list[str]
    questions: list[str]
    reason: str


class HandoffMessage(BaseModel):
    """Agent 间交接消息（落 messages + SSE；JSON 键 = `from`，04 §A3）。"""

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
# 证据闸（05 §6：存在 / 属本 incident / 在可见域内）
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class EvidenceRef:
    """证据闸用的最小引用：id → 归属（incident + 采集域）。"""

    id: int
    incident_id: int
    domain: str


#: 枚举字段的**大小写归一方向**（🔴 MO-Q7b：只改大小写、⛔ 不改词；归一后仍非法 ⇒ 照旧拒）
_ENUM_CASE: dict[tuple[type[BaseModel], str], str] = {
    (TaskSpec, "domain"): "upper",
    (InvestigationResult, "domain"): "upper",
    (HypothesisVerdict, "state"): "lower",
    (OpsDiagnosis, "risk_hint"): "upper",
}


def _field_variants(model: type[BaseModel]) -> dict[str, str]:
    """字段名的**写法变体**索引（去掉下划线后小写 ⇒ 真字段名）；一变体命中多字段 ⇒ 弃（⛔ 不猜）。"""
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
    """只对字符串做大小写归一（⛔ 不改词、⛔ 不换词）。"""
    if direction is None or not isinstance(value, str):
        return value
    return value.upper() if direction == "upper" else value.lower()


def strip_extra_keys(payload: dict, model: type[BaseModel], *,
                     list_fields: Mapping[str, type[BaseModel]] | None = None,
                     keep: frozenset[str] = frozenset()) -> dict:
    """**保守版归一（MO-Q7 的 (乙) → MO-Q7b 补齐余半）**：① 剥掉契约外的键；② 把**同一字段的写法变体**
    认回来（键名去下划线后大小写无关：`taskId`→`task_id`、`supportingEvidenceIds`→`supporting_evidence_ids`）；
    ③ 按 `_ENUM_CASE` 对枚举字段做**大小写**归一（`SUPPORTED`→`supported`、`l2`→`L2`）。

    🔴 为什么：真模型偶尔多带自造键（本仓模型全是 `extra="forbid"` ⇒ 整份被拒），也偶尔把键名写成驼峰、
    枚举写成大小写变体 —— 后两者是**同一个字段的写法变体**，认回来即可保住"必需字段齐全"的输出。
    ⛔ **边界（照旧 —— 离 Q7 明否的 (丙) 只差一步的那条线）**：不做**同义/语义映射**（`excluded` 这类非法枚举
    归一后仍非法 ⇒ **仍拒**，⛔ 不把产品缺陷伪装成正常）、⛔ 不替模型补缺失的必需键（补=猜）。

    :param model: 顶层契约模型（以其字段名做白名单 + 写法变体索引）
    :param list_fields: `{字段名: 元素模型}` —— 只对**列表元素**再走一层同一规则
    :param keep: 额外允许保留的键（如 analyst 准许附加的 `followup_request`；⛔ 不走变体索引）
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
        out[name] = _case_normalize(v, enum_case.get(name))
    for field, item_model in (list_fields or {}).items():
        rows = out.get(field)
        if isinstance(rows, list):
            out[field] = [strip_extra_keys(row, item_model) if isinstance(row, dict) else row
                          for row in rows]
    return out


def assert_evidence_ids(ids: list[int], *, index: Mapping[int, EvidenceRef], incident_id: int,
                        visible_domains: frozenset[str]) -> None:
    """三拒绝：不存在 / 跨 incident / 越出可见域——任一不过即抛（正向：合法 id 静默放行）。"""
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
    """整份调查结果逐条 finding 过证据闸（任一条不过 ⇒ 整份拒，不混入 State）。"""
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
# 分派校验与降级（05 §3；v1.4 四类故障）
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class DispatchDecision:
    """分派结论：tasks=要跑的任务；degraded=是否降级默认三分派；reason=可审计原因。"""

    tasks: list[TaskSpec]
    degraded: bool
    reason: str | None


def _default_dispatch(reason: str) -> DispatchDecision:
    """默认三分派（A/B/E，tool_hints 为空——各 Agent 用本域全白名单）。"""
    tasks = [TaskSpec(task_id=f"default-{domain}", domain=domain,
                      objective=f"默认分派（{reason}）", tool_hints=[])
             for domain in DEFAULT_DISPATCH_DOMAINS]
    return DispatchDecision(tasks=tasks, degraded=True, reason=reason)


def decide_dispatch(plan: TaskPlan | None, *, failure: str | None = None,
                    allowed_tools: Mapping[str, frozenset[str]]) -> DispatchDecision:
    """确定性校验：域 ∈ 注册集、tool_hints ⊆ 域白名单、task_id 唯一；违规/故障 ⇒ 整单拒 + 默认三分派。"""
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


def validate_followup_request(request: FollowupRequest, *,
                              allowed_tools: Mapping[str, frozenset[str]]) -> None:
    """补查经 Coordinator 校验（v1.4）：域 ∈ 注册集、缺口清单非空；工具面结构上不存在。"""
    if request.domain not in allowed_tools:
        raise FollowupViolation(f"补查域未注册：{request.domain}（注册集 {sorted(allowed_tools)}）")
    if not request.missing_evidence_kinds:
        raise FollowupViolation("补查必须声明 missing_evidence_kinds（缺口清单为空）")


# ---------------------------------------------------------------------------
# 状态（05 §2；并行扇出字段带 reducer）
# ---------------------------------------------------------------------------

def merge_tasks(left: list, right: list) -> list:
    """tasks 的合并 reducer：按 task_id 只更新各自那条，⛔ 不覆盖兄弟任务（保持首现顺序）。"""
    merged: dict[str, dict] = {}
    for row in list(left or []) + list(right or []):
        key = row["task_id"]
        merged[key] = {**merged.get(key, {}), **row}
    return list(merged.values())


class OpsDiagnosisState(TypedDict, total=False):
    """多 Agent 诊断图状态（05 §2 的 13 字段）。并行扇出字段：list 追加、tasks 按 id 合并。"""

    incident: dict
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
    run_id: int
