# -*- coding: utf-8 -*-
"""运维诊断 LangGraph 图的装配。

拓扑：`load_incident → coordinate →（Send 并行扇出五个调查域）→ analyze →（补查 rounds≤3 时回到 coordinate）→ plan_draft → END`。

三道确定性校验由代码完成，不交给模型：
- 分派校验：coordinate 产出的 TaskPlan 先过 `ops_state.decide_dispatch`（域必须在注册集内、
  `tool_hints` 必须是该域白名单的子集）；解析失败、超时、任务重名或列表为空时，
  降级为默认的 A/B/E 三分派并记录 note，降级原因可审计；
- 证据校验：分析师的每条假设裁决都过 `ops_state.validate_hypothesis_verdict`；
  引用不存在、属于其他 incident 或越出域范围的证据会让该裁决降级为 unknown，并在 why 里记录拒绝原因；
- 动作白名单：plan_draft 产出的 `action` 必须在注入的 `allowed_actions` 内（由调用方从动作注册表传入），
  否则 `plan_draft=None`。

所有依赖通过参数注入（与 `run_investigator` 的用法一致）：executor（LLM 调用缝）、load_incident、tools_for、
allowed_actions、evidence_log、events（可选）。本模块不直接连数据库、不发 HTTP、不使用全局状态；每次运行装配一个独立的图。
"""

from __future__ import annotations

import itertools
import json
from typing import Any, Callable, Iterable, Mapping

from langgraph.graph import END, StateGraph
from langgraph.types import Command, Send
from pydantic import ValidationError

from app import json_extract, ops_events, ops_state
from app.agents import ops_investigators
from app.tools import ops_tools

#: 补查轮次达到上限被拒绝时，写进 `missing_evidence` 的标记（补查轮次硬上限为 3）
FOLLOWUP_CAP_MARKER = "followup_rejected_rounds_cap"

#: 补查轮次的硬上限（超过后不再派补查）
MAX_FOLLOWUP_ROUNDS = 3

#: 域 → 工具名白名单；直接取自 ops_tools 的唯一定义，不再维护第二份副本
DOMAIN_TOOLS: dict[str, frozenset[str]] = {
    domain: ops_tools.TOOL_WHITELIST[domain]
    for domain in ops_investigators.INVESTIGATOR_DOMAINS
}

COORDINATOR_SYSTEM = (
    "你是 MallOps 的诊断协调器。阅读 incident 摘要后，决定派哪些调查域（五域字母：A 订单/B 支付/C 库存/"
    "D 售后/E 消息）并只输出 TaskPlan JSON。\n"
    "分派规则（产品口径）：A 订单/B 支付/E 消息是支付回调链路的主域 ⇒ **默认三域 A/B/E 全派**；"
    "只有 incident 摘要明确指向库存（如库存对账不符/超卖）或售后（如退款/退货纠纷）特征时才扩派 C/D；"
    "拿不准就按默认三域派。\n"
    "输出契约（🔴 严格：只输出 JSON 本体，⛔ 不要 markdown 代码块、⛔ 不要任何解释文字）：\n"
    "{\"tasks\":[{\"task_id\":\"A-1\",\"domain\":\"A\",\"objective\":\"一句话目标\",\"tool_hints\":[]}]}\n"
    "- tasks 的元素**只许这四个键**（task_id/domain/objective/tool_hints），多一个键整份被拒；\n"
    "- domain 只能是 A/B/C/D/E **之一**（单值字符串，⛔ 不是数组），每个域最多一条任务；\n"
    "- tool_hints 只能取该域**白名单里真实存在的**工具名（拿不准就给空数组 []），⛔ 不要自造工具名。"
)

ANALYST_SYSTEM = (
    "你是 MallOps 的根因分析师。依据各域调查结果与假设清单（H1–H5）做定稿判断。\n"
    "输出契约（🔴 严格：只输出 JSON 本体，⛔ 不要 markdown 代码块、⛔ 不要任何解释文字）：\n"
    "{\"incident_type\":\"…\",\"hypotheses\":[{\"id\":\"H1\",\"statement\":\"…\",\"owner\":\"order\","
    "\"state\":\"unknown\",\"supporting_evidence_ids\":[],\"contradicting_evidence_ids\":[],\"why\":\"…\"}],"
    "\"missing_evidence\":[\"…\"],\"recommended_action\":null,\"recommended_params\":{},"
    "\"risk_hint\":\"L0\",\"confidence\":0.0}\n"
    "- hypotheses 每条**只许这七个键**（id/statement/owner/state/supporting_evidence_ids/"
    "contradicting_evidence_ids/why）；owner 只能是 order/payment/message/analyst（单值）；\n"
    "- state 只能是 **supported / refuted / unknown** 三个字面量之一（⛔ 不许写 excluded/unverified 之类的自造词）；\n"
    "- risk_hint 只能是 **L0 / L1 / L2 / L3** 四个字面量之一（⛔ 不许写一整句中文说明）；\n"
    "- confidence 是 **0 到 1 的小数**（如 0.4），⛔ 不是文字描述；\n"
    "- recommended_action 只能取给定白名单里的动作名，或 **null**（⛔ 不许写一句中文建议）；\n"
    "- supporting/contradicting_evidence_ids 必须是**给定证据里真实存在的整数 id**（⛔ 不编造，证据不足就留空并标 unknown）；\n"
    "- ⛔ 顶层只许出现上面这七个键，多一个键整份被拒。\n"
    "若确需补查，**另行附加**一个顶层字段 \"followup_request\"："
    "{\"domain\":\"A\",\"missing_evidence_kinds\":[\"…\"],\"questions\":[\"…\"],\"reason\":\"…\"}"
    "（domain 是**单值**字符串，⛔ 不是数组；不确定就别加这个字段）。"
)

PLANNER_SYSTEM = (
    "你是 MallOps 的修复规划师。只对已核验的结论产计划，只输出 {\"action\":\"…\",\"params\":{…},"
    "\"reason\":\"…\"}；action 只能取给定白名单里的名字，产不出就输出 {\"action\": null}。⛔ 不改风险档位的生效值。")


class EvidenceLog:
    """单次运行内的证据账本。sink 记一条证据：注入了 persist 回调就用数据库返回的 id，
    否则本地自增编号（供测试和未接库的场景使用）。"""

    def __init__(self, incident_id: int, persist: Callable[[dict], int] | None = None) -> None:
        self.incident_id = incident_id
        self._persist = persist
        self._rows: dict[int, dict] = {}
        self._next = itertools.count(1)

    def sink(self, record: dict) -> int:
        """记录一条证据并返回其 id（接数据库时 persist 返回 `ops_incident_evidence` 的 lastrowid）。"""
        if self._persist is not None:
            row_id = int(self._persist({**record, "incident_id": self.incident_id}))
        else:
            row_id = next(self._next)
        self._rows[row_id] = {"id": row_id, "incident_id": self.incident_id, **record}
        return row_id

    def index(self) -> dict[int, ops_state.EvidenceRef]:
        """供证据校验用的 `{id: EvidenceRef}` 快照——每次调用时现算，保证本轮刚写入的证据也在可见集合里。"""
        return {row_id: ops_state.EvidenceRef(id=row_id, incident_id=self.incident_id, domain=row["domain"])
                for row_id, row in self._rows.items()}

    def rows_by_id(self) -> dict[int, dict]:
        """返回全量证据行，供终态快照和测试断言使用。"""
        return dict(self._rows)

    def ids_for(self, domain: str) -> list[int]:
        """某个域已记录证据的 id 列表（升序），供测试断言和调试使用。"""
        return sorted(row_id for row_id, row in self._rows.items() if row["domain"] == domain)


def _resolve_index(index) -> Mapping[int, ops_state.EvidenceRef]:
    """index 参数既可以是映射也可以是可调用对象（图里传的是 `EvidenceLog.index`，校验时现算）。"""
    return index() if callable(index) else index


def _emit(events, event: dict) -> None:
    """事件写者存在时才发送（events 可以是 `OpsEventWriter` 或列表——测试里传列表收集事件）。"""
    if events is not None:
        events.append(event)


def _msg(from_: str, to: str, task_id: str, kind: str, summary: str) -> dict:
    """构造一条交接消息（JSON 键为 `from`，与 `ops_state.HandoffMessage` 的序列化格式一致）。"""
    return ops_state.HandoffMessage(from_=from_, to=to, task_id=task_id, kind=kind,
                                    summary=summary).model_dump(mode="json", by_alias=True)


def _msg_evt(events, run_id: int, from_: str, to: str, task_id: str, kind: str, summary: str) -> dict:
    """构造交接消息，并同步发出内容相同的 `agent.message` 事件（`/messages` 接口读取时的数据来源）。

    注意：dispatch 消息不在这里发射——它们在 /messages 里由 `agent.handoff` 事件代表，
    两边都发会产生重复行（测试断言保证不存在 kind=dispatch 的 agent.message 事件）。
    """
    _emit(events, ops_events.agent_message(run_id, from_, to, task_id, kind, summary))
    return _msg(from_, to, task_id, kind, summary)


def _llm_messages(system: str, user: str) -> list[dict]:
    return [{"role": "system", "content": system}, {"role": "user", "content": user}]


def _incident_facts(incident: Mapping[str, Any]) -> dict:
    """只保留允许进入提示词的 incident 字段（与调查员使用同一份字段白名单）。"""
    return {key: incident.get(key) for key in ops_investigators.PROMPT_INCIDENT_FIELDS
            if incident.get(key) is not None}


#: 进入分析提示词的证据摘要行数上限（防止提示词上下文无界膨胀）
ANALYST_EVIDENCE_MAX_ROWS = 40


def _evidence_digest(evidence_log) -> list[dict]:
    """把证据账本转成分析节点可见的 `{id: 事实}` 摘要列表。

    背景：分析节点此前只收到各域 findings 里的整数 `evidence_ids`，看不到证据内容，
    导致像支付通道 `TRADE_SUCCESS` 这样的事实无法支撑任何假设，输出只能是 `recommended_action=null`。
    本函数把证据行的 `domain/source_type/reference_id/payload` 一并带进提示词；
    分析师的输出契约与提示词语义本身不变。
    """
    rows = evidence_log.rows_by_id()
    return [{"evidence_id": eid, "domain": rows[eid].get("domain"),
             "source_type": rows[eid].get("source_type"),
             "reference_id": rows[eid].get("reference_id"),
             "fact": rows[eid].get("payload")}
            for eid in sorted(rows)[:ANALYST_EVIDENCE_MAX_ROWS]]


#: 证据 `source_type` 整数与事件面字面量的对应关系（1 DB_SNAPSHOT / 2 EXTERNAL_API / 3 RAG / 4 AUDIT）
_EVIDENCE_SOURCE_TYPE_NAMES: dict[int, str] = {1: "DB_SNAPSHOT", 2: "EXTERNAL_API", 3: "RAG", 4: "AUDIT"}


def _tool_digest(row: Mapping[str, Any]) -> str:
    """生成一次工具调用的简短摘要（用于 `tool.completed` 事件的 digest 字段；只记规模，不放完整 payload）。"""
    if not row.get("ok"):
        return f"failed:{row.get('reason')}"
    data = row.get("data")
    size = len(data) if isinstance(data, (list, dict)) else (1 if data is not None else 0)
    return f"ok rows={size}"


def _render_actions(allowed, action_params) -> str:
    """渲染动作白名单及各动作的 `params` 契约，供规划师/分析师按契约填写 `params`。

    契约来自动作注册表的 `params_schema.fields`（例如 `reconcile_order_payment` 需要 `order_id`）；
    拿不到契约时退回只列动作名，不凭空发明参数。
    """
    parts = []
    for name in sorted(allowed):
        fields = list((action_params or {}).get(name) or [])
        if not fields:
            parts.append(name)
            continue
        desc = ", ".join(f"{f.get('name')}[{f.get('type')}{'，必填' if f.get('required') else ''}]"
                         for f in fields)
        parts.append(f"{name}（params: {desc}）")
    return "; ".join(parts)


def _parse_task_plan(raw: str) -> ops_state.TaskPlan | None:
    """从模型原始输出里逐个尝试 JSON 候选，取第一个能通过 TaskPlan 校验的（解析策略见 json_extract）。"""
    for candidate in json_extract.iter_candidates(raw or ""):
        try:
            payload = json.loads(candidate)
        except (ValueError, TypeError):
            continue
        try:
            # 先剥掉契约之外的多余键（宽松归一）：只删键，不改已有值、不补缺失键；
            # 若值本身不合法（枚举/类型）或缺少必需键，下面这句仍会抛 ValidationError，照常拒绝该候选
            payload = ops_state.strip_extra_keys(payload, ops_state.TaskPlan,
                                                 list_fields={"tasks": ops_state.TaskSpec})
            return ops_state.TaskPlan.model_validate(payload)
        except ValidationError:
            continue
    return None


def _parse_diagnosis_payload(raw: str) -> dict | None:
    """从分析师的原始产出里找第一个包含 `hypotheses` 键的对象（补查请求是它的可选附加字段）。"""
    for candidate in json_extract.iter_candidates(raw or ""):
        try:
            payload = json.loads(candidate)
        except (ValueError, TypeError):
            continue
        if isinstance(payload, dict) and "hypotheses" in payload:
            # 剥掉契约之外的多余键；`followup_request` 是允许保留的附加字段，显式列入 keep
            return ops_state.strip_extra_keys(payload, ops_state.OpsDiagnosis,
                                              list_fields={"hypotheses": ops_state.HypothesisVerdict},
                                              keep=frozenset({"followup_request"}))
    return None


def _parse_plan_draft(raw: str) -> dict | None:
    for candidate in json_extract.iter_candidates(raw or ""):
        try:
            payload = json.loads(candidate)
        except (ValueError, TypeError):
            continue
        if isinstance(payload, dict):
            return payload
    return None


def _evidence_gate_error(verdict: ops_state.HypothesisVerdict, *, index, incident_id: int) -> str | None:
    """校验一条假设裁决引用的证据；不通过时返回拒绝原因字符串（分析师可见全部域的引用证据）。"""
    try:
        ops_state.validate_hypothesis_verdict(
            verdict, index=_resolve_index(index), incident_id=incident_id,
            visible_domains=frozenset(ops_investigators.INVESTIGATOR_DOMAINS))
        return None
    except ops_state.EvidenceGateViolation as exc:
        return str(exc)


def _gate_verdict(verdict: ops_state.HypothesisVerdict, *, index, incident_id: int) -> ops_state.HypothesisVerdict:
    """证据校验不通过时把裁决降级为 unknown 并在 why 里记录原因，避免引用了不存在证据的裁决被保留为 supported。"""
    gate_error = _evidence_gate_error(verdict, index=index, incident_id=incident_id)
    if gate_error is None:
        return verdict
    return verdict.model_copy(update={"state": "unknown", "why": f"证据闸拒绝：{gate_error}"})


class RunCancelled(RuntimeError):
    """协作式取消信号：节点边界检测到取消标志后抛出，用于停止后续工作；
    调用方（作业侧）捕获后把运行状态收敛为 CANCELLING→CANCELLED。"""


def _check_cancelled(cancel_check: Callable[[], bool] | None) -> None:
    """在节点入口处检查取消标志（协作式取消；节点执行中途不会检查）。"""
    if cancel_check is not None and cancel_check():
        raise RunCancelled("协作式取消：节点边界观测到取消位")


def build_diagnosis_graph(*, run_id: int, incident_id: int, executor: Callable,
                          load_incident: Callable[[int], dict | None],
                          tools_for: Callable[[str], dict],
                          allowed_actions: Iterable[str],
                          evidence_log: EvidenceLog,
                          action_params: Mapping[str, Any] | None = None,
                          events=None,
                          cancel_check: Callable[[], bool] | None = None):
    """装配并编译诊断图（每次运行构造一个独立的图，依赖全部通过闭包绑定）。

    `action_params` 是 `action_id → params 契约字段表`，由调用方从动作注册表装配传入；
    缺少它时规划师/分析师拿不到参数契约，只会给出空 `params`，导致命令摘要不可复算。
    """
    allowed = frozenset(allowed_actions)

    async def load_node(state: dict) -> dict:
        _emit(events, ops_events.node_started(run_id, "load_incident"))
        incident = load_incident(run_id)
        if not isinstance(incident, dict) or incident.get("id") is None:
            raise RuntimeError(f"load_incident 失败：run_id={run_id}")
        _emit(events, ops_events.node_completed(run_id, "load_incident"))
        return {"incident": incident}

    async def coordinate_node(state: dict) -> Command:
        _emit(events, ops_events.node_started(run_id, "coordinate"))
        notes: list = []
        if (state.get("task_plan") or {}).get("kind") == "followup":
            plan_kind = "followup"
            tasks = []
            for request_doc in (state.get("task_plan") or {}).get("requests") or []:
                try:
                    request = ops_state.FollowupRequest.model_validate(request_doc)
                    ops_state.validate_followup_request(request, allowed_tools=DOMAIN_TOOLS)
                except (ValidationError, ops_state.FollowupViolation):
                    continue   # 非法补查请求直接丢弃，域和工具范围在这一步就收敛，不允许扩大工具授权
                task = ops_state.TaskSpec(
                    task_id=f"followup-{state.get('rounds', 1)}-{request.domain}", domain=request.domain,
                    objective="补查：" + "；".join(request.missing_evidence_kinds), tool_hints=[])
                tasks.append(task)
                notes.append(_msg_evt(events, run_id, "coordinator", request.domain, task.task_id, "note",
                                      f"补查派单（{request.domain}）：{request.reason}"))
        else:
            plan_kind = "dispatch"
            failure = None
            raw = None
            try:
                raw = await executor(_llm_messages(COORDINATOR_SYSTEM, (
                    "Incident（最小化）：" + json.dumps(_incident_facts(state.get("incident") or {}),
                                                       ensure_ascii=False, default=str)
                    + "\n域→工具白名单：" + json.dumps({d: sorted(DOMAIN_TOOLS[d]) for d in DOMAIN_TOOLS},
                                                      ensure_ascii=False))))
            except Exception:
                failure = "timeout"
            plan = None if failure else _parse_task_plan(raw)
            if plan is None and failure is None:
                failure = "parse_failed"
            decision = ops_state.decide_dispatch(plan, failure=failure, allowed_tools=DOMAIN_TOOLS)
            tasks = decision.tasks
            if decision.degraded:
                notes.append(_msg_evt(events, run_id, "coordinator", "all", "dispatch", "note",
                                      f"分派降级（{decision.reason}）：默认三分派 A/B/E"))
        sends = [Send("investigate", {"task": task.model_dump(mode="json"), "incident": state["incident"]})
                 for task in tasks]
        _emit(events, ops_events.node_completed(run_id, "coordinate"))
        return Command(goto=sends, update={
            "task_plan": {"kind": plan_kind, "tasks": [t.model_dump(mode="json") for t in tasks]},
            "tasks": [{"task_id": t.task_id, "domain": t.domain, "status": "running"} for t in tasks],
            "messages": notes})

    async def investigate_node(payload: dict) -> dict:
        _check_cancelled(cancel_check)
        task = ops_state.TaskSpec.model_validate(payload["task"])
        domain = task.domain
        tools = tools_for(domain)
        _emit(events, ops_events.agent_started(run_id, domain, "INVESTIGATOR", task.task_id))
        _emit(events, ops_events.agent_handoff(run_id, "coordinator", domain, task.task_id, task.objective))
        messages = [_msg("coordinator", domain, task.task_id, "dispatch", f"派单：{task.objective}")]
        result = await ops_investigators.run_investigator(
            domain, incident=payload["incident"], task=task, executor=executor, tools=tools,
            index=evidence_log.index, incident_id=incident_id)
        tool_calls = [{"agent": domain, "tool": row["tool"], "params": row.get("params"),
                       "ok": row["ok"], "evidence_id": row.get("evidence_id")}
                      for row in result.get("tool_results", [])]
        # 把「工具真实调用过」和「证据真实入库」发成事件：`/agents` 接口的 `tool_calls`
        # 统计 `tool.completed` 事件数、`evidence_ids` 收集 `evidence.added` 事件；
        # 此前这两个事件只有构造器、没有发射点，导致两个字段恒为 0。这里是唯一的发射点。
        evidence_rows = evidence_log.rows_by_id()
        for row in result.get("tool_results", []):
            _emit(events, ops_events.tool_completed(run_id, domain, row["tool"],
                                                    _tool_digest(row), int(row.get("ms") or 0)))
            evidence_id = row.get("evidence_id")
            if evidence_id:
                evidence_row = evidence_rows.get(evidence_id) or {}
                _emit(events, ops_events.evidence_added(
                    run_id, domain, int(evidence_id),
                    _EVIDENCE_SOURCE_TYPE_NAMES.get(evidence_row.get("source_type"), "DB_SNAPSHOT"),
                    str(evidence_row.get("reference_id") or ""), "AUTHORITATIVE"))
        agent_row = {"agent_id": domain, "role": "INVESTIGATOR", "objective": task.objective}
        if result["ok"]:
            messages.append(_msg_evt(events, run_id, domain, "coordinator", task.task_id, "result",
                                     f"完成：findings={len(result['result'].findings)}"))
            _emit(events, ops_events.agent_completed(run_id, domain, "DONE", "核验完成"))
            return {"investigations": [result["result"].model_dump(mode="json")],
                    "tasks": [{"task_id": task.task_id, "status": "done"}],
                    "messages": messages, "tool_calls": tool_calls,
                    "agents": [{**agent_row, "status": "DONE"}]}
        messages.append(_msg_evt(events, run_id, domain, "coordinator", task.task_id, "note",
                                 f"失败：{result['reason']}"))
        _emit(events, ops_events.agent_failed(run_id, domain, result["reason"]))
        return {"tasks": [{"task_id": task.task_id, "status": "failed"}],
                "messages": messages, "tool_calls": tool_calls,
                "agents": [{**agent_row, "status": "FAILED"}]}

    async def analyze_node(state: dict) -> dict:
        _check_cancelled(cancel_check)
        _emit(events, ops_events.node_started(run_id, "analyze"))
        rounds = state.get("rounds", 0)
        try:
            raw = await executor(_llm_messages(ANALYST_SYSTEM, (
                "Incident（最小化）：" + json.dumps(_incident_facts(state.get("incident") or {}),
                                                   ensure_ascii=False, default=str)
                + "\n各域调查结果：" + json.dumps(state.get("investigations", []), ensure_ascii=False,
                                                 default=str)
                # 把证据内容一并写进提示词（此前只给整数 evidence_ids，分析师看不到证据本身）
                + "\n可用证据（id → 事实；findings 只能引用这些 id）："
                + json.dumps(_evidence_digest(evidence_log), ensure_ascii=False, default=str)
                # 把动作白名单也下发给分析师：提示词要求 recommended_action 只能取白名单内的动作，
                # 但此前只有规划师那段拿到白名单、分析师这段没给，模型只能输出 null
                + "\n可用动作（白名单 + params 契约，recommended_action 只能取其中之一或 null）："
                + _render_actions(allowed, action_params)
                # 把每条假设的陈述原文也写进提示词：此前只有 id→域映射，
                # 模型无法把证据对应到具体假设，导致所有假设都只能标为 unknown
                + "\n假设清单（05 §4；id → 域 + 陈述）："
                + json.dumps({hid: {"domain": dom,
                                    "statement": ops_state.SCENARIO_A_HYPOTHESIS_STATEMENTS.get(hid, "")}
                              for hid, dom in ops_state.SCENARIO_A_HYPOTHESES.items()},
                             ensure_ascii=False)
                + f"\n当前补查轮次：{rounds}/{MAX_FOLLOWUP_ROUNDS}")))
        except ops_state.BudgetExhausted:
            raise   # 预算耗尽异常原样向上传递给作业侧，不转成分析师节点的普通失败
        except Exception as exc:
            raise RuntimeError(f"analyst 调用失败：{type(exc).__name__}") from exc
        payload = _parse_diagnosis_payload(raw)
        if payload is None:
            raise RuntimeError("analyst 输出无法解析（缺 hypotheses）")
        followup = None
        followup_doc = payload.pop("followup_request", None)
        if isinstance(followup_doc, dict):
            try:
                followup = ops_state.FollowupRequest.model_validate(followup_doc)
                ops_state.validate_followup_request(followup, allowed_tools=DOMAIN_TOOLS)
            except (ValidationError, ops_state.FollowupViolation):
                followup = None   # 非法补查请求丢弃，不允许借补查扩大工具授权
        try:
            diagnosis = ops_state.OpsDiagnosis.model_validate(payload)
        except ValidationError as exc:
            raise RuntimeError(f"analyst 输出不合 OpsDiagnosis 形状：{exc.error_count()} 处") from exc
        if followup is not None and rounds < MAX_FOLLOWUP_ROUNDS:
            _emit(events, ops_events.node_completed(run_id, "analyze"))
            return {"rounds": rounds + 1,
                    "task_plan": {"kind": "followup", "requests": [followup.model_dump(mode="json")]},
                    "messages": [_msg_evt(events, run_id, "analyst", followup.domain, "followup", "followup",
                                          f"请求补查（{followup.domain}）：{followup.reason}")]}

        notes: list = []
        gated = [_gate_verdict(v, index=evidence_log.index, incident_id=incident_id)
                 for v in diagnosis.hypotheses]
        missing = list(diagnosis.missing_evidence)
        if followup is not None:   # 只有轮次已达上限才会走到这里：如实记录上限标记，不再派补查
            missing.append(FOLLOWUP_CAP_MARKER)
            notes.append(_msg_evt(events, run_id, "analyst", followup.domain, "followup", "note",
                                  f"补查超轮次上限（{MAX_FOLLOWUP_ROUNDS}）被拒：{followup.reason}"))
        diagnosis = diagnosis.model_copy(update={"hypotheses": gated, "missing_evidence": missing})
        for verdict in gated:
            _emit(events, ops_events.hypothesis_updated(run_id, verdict.id, verdict.state, verdict.why))
        _emit(events, ops_events.diagnosis_completed(run_id, diagnosis.confidence,
                                                     [v.id for v in gated], missing))
        _emit(events, ops_events.node_completed(run_id, "analyze"))
        return {"diagnosis": diagnosis.model_dump(mode="json"),
                "hypotheses": [v.model_dump(mode="json") for v in gated],
                "task_plan": {"kind": "final", "tasks": (state.get("task_plan") or {}).get("tasks") or []},
                "messages": notes}

    async def plan_draft_node(state: dict) -> dict:
        _check_cancelled(cancel_check)
        _emit(events, ops_events.node_started(run_id, "plan_draft"))
        diagnosis = state.get("diagnosis") or {}
        action = diagnosis.get("recommended_action")
        outcome: dict = {"plan_draft": None}
        if action is not None:
            try:
                raw = await executor(_llm_messages(PLANNER_SYSTEM, (
                    "诊断结论：" + json.dumps(diagnosis, ensure_ascii=False, default=str)
                    + "\n可用动作（白名单 + params 契约）：" + _render_actions(allowed, action_params))))
            except ops_state.BudgetExhausted:
                raise   # 同 analyze 节点：预算耗尽异常原样上抛
            except Exception as exc:
                raise RuntimeError(f"planner 调用失败：{type(exc).__name__}") from exc
            draft = _parse_plan_draft(raw)
            if isinstance(draft, dict) and isinstance(draft.get("action"), str) \
                    and draft["action"] in allowed:
                outcome = {"plan_draft": {"action": draft["action"], "params": draft.get("params") or {},
                                          "reason": draft.get("reason") or "",
                                          "risk_hint": diagnosis.get("risk_hint")}}
        _emit(events, ops_events.node_completed(run_id, "plan_draft"))
        return outcome

    graph = StateGraph(ops_state.OpsDiagnosisState)
    graph.add_node("load_incident", load_node)
    graph.add_node("coordinate", coordinate_node)
    graph.add_node("investigate", investigate_node)
    graph.add_node("analyze", analyze_node)
    graph.add_node("plan_draft", plan_draft_node)
    graph.set_entry_point("load_incident")
    graph.add_edge("load_incident", "coordinate")
    graph.add_edge("investigate", "analyze")
    graph.add_conditional_edges(
        "analyze",
        lambda s: "coordinate" if (s.get("task_plan") or {}).get("kind") == "followup" else "plan_draft",
        {"coordinate": "coordinate", "plan_draft": "plan_draft"})
    graph.add_edge("plan_draft", END)
    return graph.compile()
