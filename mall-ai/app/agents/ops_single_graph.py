# -*- coding: utf-8 -*-
"""M8 实验三 · 单图工作流臂（口径 **(甲) 确定性采集 + 单次分析**；IPREREG §2 定义出处见 `logs/2026-10-14-MallOps-多Agent计划修订.md:16`）。

拓扑对照（PREREG §2「单图工作流 vs 多 Agent 协同」）：
- 多 Agent 协同 = `load → coordinate → investigate`（5 域 **Send 扇出**，各域一个 LLM 调查员）`→ analyze → plan_draft`
- 本臂（单图）  = `load → 确定性采集`（普通 async 函数**按域固定调工具**，零 LLM 决策）`→ analyze`（**同一条 `ANALYST_SYSTEM`**，单次调用）`→ plan_draft`（同一条 `PLANNER_SYSTEM`）

🔴 两条硬边界（本批的预注册内容本身）：
  ① ⛔ **零新增提示词** —— 分析师/规划师提示词一律从 `ops_diagnosis` **复用**，本模块不定义任何 SYSTEM 串；
  ② ⛔ **多 Agent 主路径一行不动** —— 本模块只被实验工装与判据调用（不被 `jobs/ops_diagnose`、graph 引用）。
"""

from __future__ import annotations

import json
from typing import Any, Callable, Mapping

from app import ops_state
from app.agents import ops_diagnosis
from app.tools import ops_tools

#: 单图臂的采集面 = 与评测剧本同一批工具（同域、同工具），只是**由固定函数调**、无 LLM 决策。
SINGLE_DOMAINS: tuple[str, ...] = ("A", "B", "E")

#: 域 → 固定调用的工具名（逐条都在该域 `TOOL_WHITELIST` 内；参数形状见 `_params_for`）。
SINGLE_TOOLS: dict[str, tuple[str, ...]] = {
    "A": ("db_readonly:order_snapshot", "db_readonly:order_history"),
    "B": ("active_pay_query", "db_readonly:payment_facts"),
    "E": ("db_readonly:order_history", "trade_events"),
}

#: 确定性行读数随话术下发的单行截断（防真库大行把话术撑爆；⛔ 不是过滤 —— 源数据仍在证据账里）
_ROW_DUMP_LIMIT = 4
#: `db_readonly:order_history` 的固定 limit（键集精确，缺 `limit` 会被工具层拒）
_HISTORY_LIMIT = 10


def _params_for(tool: str, *, order_id: int, order_sn: str) -> dict:
    """按工具名给**固定**参数（键集精确 = 工具层 `_validate_params` 的口径）。"""
    if tool == "active_pay_query":
        return {"order_sn": order_sn}
    if tool == "db_readonly:order_history":
        return {"order_id": order_id, "limit": _HISTORY_LIMIT}
    return {"order_id": order_id}


async def collect_evidence(incident: Mapping[str, Any], *,
                           tools_for: Callable[[str], dict]) -> list[dict]:
    """确定性采集：逐域逐工具固定调用一次，返回逐条行读数（信封原样，⛔ 不改形状）。

    成功信封会把证据记进 `EvidenceLog`（工具层内联 `evidence_sink` 承担），失败信封如实留 `reason`
    （⛔ 不把「读不到」美化成「没有」——与多 Agent 路同一口径）。
    """
    order_id = int(incident.get("order_id") or 0)
    order_sn = str(incident.get("order_sn") or "")
    out: list[dict] = []
    for domain in SINGLE_DOMAINS:
        tools = tools_for(domain)
        for name in SINGLE_TOOLS[domain]:
            params = _params_for(name, order_id=order_id, order_sn=order_sn)
            if name not in tools:   # 域白名单不含 ⇒ 如实留证（装配面事实，不是静默跳过）
                out.append({"domain": domain, "tool": name, "params": params,
                            "ok": False, "reason": "tool-not-in-whitelist", "data": None})
                continue
            env = await tools[name](params)
            out.append({"domain": domain, "tool": name, "params": params,
                        "ok": bool(env.get("ok")), "reason": env.get("reason"),
                        "data": env.get("data"), "evidence_id": env.get("evidence_id")})
    return out


def _rows_digest(collected: list[dict]) -> list[dict]:
    """行读数摘要（下发话术用）：保留工具名/参数/ok/reason/证据 id + 数据前端几行。"""
    digest: list[dict] = []
    for row in collected:
        data = row.get("data")
        digest.append({
            "domain": row["domain"], "tool": row["tool"], "params": row["params"],
            "ok": row["ok"], "reason": row.get("reason"),
            "evidence_id": row.get("evidence_id"),
            "rows": (data[:_ROW_DUMP_LIMIT] if isinstance(data, list) else data),
            "row_count": len(data) if isinstance(data, list) else None,
        })
    return digest


def _analyst_user_message(incident: Mapping[str, Any], collected: list[dict],
                          evidence_log: ops_diagnosis.EvidenceLog,
                          allowed: frozenset, action_params) -> str:
    """分析师 user 话术 —— 复用多 Agent `analyze_node` 的同款段落，只把「各域 Agent 调查结果」
    换成「确定性采集行读数」（本臂无 LLM 调查员）。"""
    return (
        "Incident（最小化）：" + json.dumps(ops_diagnosis._incident_facts(dict(incident)),
                                            ensure_ascii=False, default=str)
        + "\n各域调查结果：" + json.dumps([], ensure_ascii=False)
        + "\n确定性采集（按域固定调工具；单图臂无 LLM 调查员）："
        + json.dumps(_rows_digest(collected), ensure_ascii=False, default=str)
        + "\n可用证据（id → 事实；findings 只能引用这些 id）："
        + json.dumps(ops_diagnosis._evidence_digest(evidence_log), ensure_ascii=False, default=str)
        + "\n可用动作（白名单 + params 契约，recommended_action 只能取其中之一或 null）："
        + ops_diagnosis._render_actions(allowed, action_params)
        + "\n假设清单（05 §4）：" + json.dumps(ops_state.SCENARIO_A_HYPOTHESES, ensure_ascii=False)
        + "\n当前补查轮次：0/0（单图臂无补查轮）")


async def run_single_case(*, incident: Mapping[str, Any], tools_for: Callable[[str], dict],
                          evidence_log: ops_diagnosis.EvidenceLog, executor: Callable,
                          allowed_actions: frozenset,
                          action_params: Mapping[str, Any] | None = None) -> dict:
    """跑一条场景的单图臂：确定性采集 → 一次分析师调用（同提示词）→ 一次规划师调用。

    返回 `{collected, hypotheses, diagnosis, plan_draft}`；形状与多 Agent 路 `analyze`/`plan_draft`
    两节点的产出同构（供同一判分器 `score_*` 消费）。
    """
    collected = await collect_evidence(incident, tools_for=tools_for)

    raw = await executor(ops_diagnosis._llm_messages(
        ops_diagnosis.ANALYST_SYSTEM,
        _analyst_user_message(incident, collected, evidence_log, allowed_actions, action_params)))
    payload = ops_diagnosis._parse_diagnosis_payload(raw)
    if payload is None:
        raise RuntimeError("单图臂分析师输出无法解析（缺 hypotheses）")
    payload.pop("followup_request", None)   # 单图臂无补查轮：采集面写死，⛔ 不发补查
    diagnosis = ops_state.OpsDiagnosis.model_validate(payload)
    incident_id = int(incident.get("id") or 0)
    gated = [ops_diagnosis._gate_verdict(v, index=evidence_log.index, incident_id=incident_id)
             for v in diagnosis.hypotheses]
    diagnosis = diagnosis.model_copy(update={"hypotheses": gated})

    plan_draft: dict | None = None
    action = diagnosis.recommended_action
    if action is not None:
        raw_plan = await executor(ops_diagnosis._llm_messages(
            ops_diagnosis.PLANNER_SYSTEM,
            "诊断结论：" + json.dumps(diagnosis.model_dump(mode="json"), ensure_ascii=False, default=str)
            + "\n可用动作（白名单 + params 契约）："
            + ops_diagnosis._render_actions(allowed_actions, action_params)))
        draft = ops_diagnosis._parse_plan_draft(raw_plan)
        if isinstance(draft, dict) and isinstance(draft.get("action"), str) \
                and draft["action"] in allowed_actions:
            plan_draft = {"action": draft["action"], "params": draft.get("params") or {},
                          "reason": draft.get("reason") or "",
                          "risk_hint": diagnosis.risk_hint}

    return {
        "collected": collected,
        "hypotheses": [v.model_dump(mode="json") for v in gated],
        "diagnosis": diagnosis.model_dump(mode="json"),
        "plan_draft": plan_draft,
        "tool_domains": sorted({row["domain"] for row in collected}),
    }


def build_single_tools(*, db_query, pay_query, order_timeline=None, trade_events,
                       evidence_sink=None) -> Callable[[str], dict]:
    """与多 Agent 路 `tools_for` 同形（按域装配白名单工具）——供单图臂的采集面复用同一工具层。"""
    def tools_for(domain: str) -> dict:
        return ops_tools.build_domain_tools(
            domain, db_query=db_query, pay_query=pay_query, order_timeline=order_timeline,
            trade_events=trade_events, evidence_sink=evidence_sink)
    return tools_for
