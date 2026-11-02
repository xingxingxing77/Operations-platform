# -*- coding: utf-8 -*-
"""单图工作流实验臂：确定性采集 + 单次分析，用来与多 Agent 协同路径做对比。

拓扑对照（单图 vs 多 Agent）：
- 多 Agent 协同 = `load → coordinate → investigate`（5 域 Send 扇出，各域一个 LLM 调查员）`→ analyze → plan_draft`
- 本臂（单图）  = `load → 确定性采集`（普通 async 函数按域固定调用工具，无 LLM 决策）`→ analyze`（复用同一条 `ANALYST_SYSTEM`，单次调用）`→ plan_draft`（复用同一条 `PLANNER_SYSTEM`）

两条硬边界：
  1. 零新增提示词——分析师/规划师的提示词全部从 `ops_diagnosis` 复用，本模块不定义任何系统提示词；
  2. 多 Agent 主路径一行不动——本模块只被实验工装与评测脚本调用，不被 `jobs/ops_diagnose` 或主图引用。
"""

from __future__ import annotations

import json
from typing import Any, Callable, Mapping

from app import ops_scenarios, ops_state
from app.agents import ops_diagnosis
from app.tools import ops_tools

#: 单图臂的默认采集面：A/B/E 常驻（旧口径），C/D 由场景的必派域追加。
SINGLE_DOMAINS: tuple[str, ...] = ("A", "B", "E")

#: 域 → 固定调用的工具名（每个工具都在该域 `TOOL_WHITELIST` 内；参数形状见 `_params_for`）。
SINGLE_TOOLS: dict[str, tuple[str, ...]] = {
    "A": ("db_readonly:order_snapshot", "db_readonly:order_history"),
    "B": ("active_pay_query", "db_readonly:payment_facts"),
    "C": ("db_readonly:order_stock_items", "redis_stock_mismatch"),
    "D": ("db_readonly:coupon_state", "db_readonly:return_apply_state",
          "db_readonly:points_snapshot", "db_readonly:points_history"),
    "E": ("db_readonly:order_history", "trade_events"),
}

#: C 域按订单明细补查库存快照（与多 Agent 的 `_auto_follow_stock` 同一条固定链路）
_STOCK_TOOL = "db_readonly:stock_snapshot"
_MAX_AUTO_FOLLOW_SKUS = 2

#: 行读数随提示词下发时的单行截断，防止数据库大行把提示词撑爆；
#: 这只是展示层截断，源数据仍完整记录在证据日志（EvidenceLog）里
_ROW_DUMP_LIMIT = 4
#: `db_readonly:order_history` 的固定 limit（参数缺 `limit` 会被工具层拒绝）
_HISTORY_LIMIT = 10


def _params_for(tool: str, *, order_id: int, order_sn: str,
                incident: Mapping[str, Any] | None = None,
                object_ids: Mapping[str, Any] | None = None) -> dict | None:
    """按工具名给出固定参数；参数键集必须与工具层 `_validate_params` 的要求完全一致。

    缺少对象 id 时返回 None（采集层记为 `missing-param:*`，不拿别的 id 冒充）。
    """
    incident = incident or {}
    object_ids = object_ids or {}
    if tool == "active_pay_query":
        return {"order_sn": order_sn}
    if tool == "db_readonly:order_history":
        return {"order_id": order_id, "limit": _HISTORY_LIMIT}
    if tool == "db_readonly:order_stock_items":
        return {"order_id": order_id, "limit": _HISTORY_LIMIT}
    if tool == "db_readonly:coupon_state":
        return {"order_id": order_id, "limit": _HISTORY_LIMIT}
    if tool in ("db_readonly:points_snapshot", "db_readonly:points_history"):
        return {"order_id": order_id}
    if tool == "db_readonly:return_apply_state":
        apply_id = incident.get("apply_id") or object_ids.get("apply_id")
        return ({"apply_id": apply_id}
                if isinstance(apply_id, int) and not isinstance(apply_id, bool) and apply_id > 0
                else None)
    if tool == "redis_stock_mismatch":
        sid = incident.get("seckill_goods_id")
        return ({"seckill_goods_id": sid}
                if isinstance(sid, int) and not isinstance(sid, bool) and sid > 0
                else None)
    return {"order_id": order_id}


def _collection_domains(resolution) -> tuple[str, ...]:
    """采集域 = 场景必派域 + 常驻 A/B/E；未解析场景退回常驻集。

    只加必派域、不加扩派域：单图臂是确定性采集，扩派是协调器的判断；C/D 场景要覆盖，
    A/B/E 场景保持旧口径（避免平白多查两域制造噪声）。
    """
    if not getattr(resolution, "resolved", False):
        return SINGLE_DOMAINS
    spec = ops_scenarios.get_scenario(resolution.scenario_id or "")
    if spec is None:
        return SINGLE_DOMAINS
    return tuple(dict.fromkeys(spec.required_domains + SINGLE_DOMAINS))


async def _collect_one(out: list[dict], domain: str, tools: Mapping[str, Callable],
                       name: str, params: dict | None, missing_key: str | None = None) -> dict | None:
    if params is None:
        out.append({"domain": domain, "tool": name, "params": {},
                    "ok": False, "reason": f"missing-param:{missing_key or name}", "data": None})
        return None
    if name not in tools:   # 域白名单不含这个工具：如实记录原因，不静默跳过
        out.append({"domain": domain, "tool": name, "params": params,
                    "ok": False, "reason": "tool-not-in-whitelist", "data": None})
        return None
    env = await tools[name](params)
    row = {"domain": domain, "tool": name, "params": params,
           "ok": bool(env.get("ok")), "reason": env.get("reason"),
           "data": env.get("data"), "evidence_id": env.get("evidence_id")}
    out.append(row)
    return row


async def collect_evidence(incident: Mapping[str, Any], *,
                           tools_for: Callable[[str], dict],
                           domains: tuple[str, ...] | None = None,
                           object_ids: Mapping[str, Any] | None = None) -> list[dict]:
    """确定性采集：逐域逐工具固定调用一次，返回逐条行读数（结果信封原样保留，不改变形状）。

    成功信封会把证据记入 `EvidenceLog`（由工具层内联的 `evidence_sink` 承担）；
    失败信封如实保留 `reason`——不把"读不到"写成"没有"，与多 Agent 路径的做法一致。
    `domains` 默认 A/B/E；传场景域集时追加 C/D，但不改变既有域的顺序。
    """
    order_id = int(incident.get("order_id") or 0)
    order_sn = str(incident.get("order_sn") or "")
    out: list[dict] = []
    for domain in tuple(domains or SINGLE_DOMAINS):
        tools = tools_for(domain)
        for name in SINGLE_TOOLS.get(domain, ()):
            params = _params_for(name, order_id=order_id, order_sn=order_sn,
                                 incident=incident, object_ids=object_ids)
            missing = "seckill_goods_id" if name == "redis_stock_mismatch" else "apply_id"
            row = await _collect_one(out, domain, tools, name, params, missing_key=missing)
            if (domain == "C" and name == "db_readonly:order_stock_items"
                    and row and row["ok"]):
                data = row.get("data")
                skus = [item.get("product_sku_id")
                        for item in (data if isinstance(data, list) else [])
                        if isinstance(item.get("product_sku_id"), int)
                        and not isinstance(item.get("product_sku_id"), bool)
                        and item.get("product_sku_id") > 0]
                for sku in list(dict.fromkeys(skus))[:_MAX_AUTO_FOLLOW_SKUS]:
                    await _collect_one(out, domain, tools, _STOCK_TOOL, {"sku_id": sku})
    return out


def _rows_digest(collected: list[dict]) -> list[dict]:
    """行读数摘要（拼进用户提示词用）：保留工具名/参数/ok/reason/证据 id + 数据的前几行。"""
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
                          allowed: frozenset, action_params, *,
                          scenario_id: str | None = None,
                          scenario_hypotheses=()) -> str:
    """构造分析师的用户提示词：复用多 Agent 路径 `analyze_node` 的同款段落，
    只把"各域 Agent 调查结果"换成"确定性采集行读数"（本臂没有 LLM 调查员）。"""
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
        + ops_diagnosis._forbidden_actions_note(scenario_id)
        + ops_diagnosis._scenario_guidance(scenario_id)
        + "\n假设清单（场景注册表；id → 域 + 陈述 + 支持/反证证据）："
        + json.dumps({h.hypothesis_id: {"domain": h.domain, "statement": h.statement,
                                        "supporting": list(h.supporting_evidence),
                                        "refuting": list(h.refuting_evidence)}
                      for h in scenario_hypotheses}, ensure_ascii=False)
        + "\n知识背景：[]（单图臂不检索；多 Agent 臂的 RAG 不在本臂）"
        + "\n当前补查轮次：0/0（单图臂无补查轮）")


async def run_single_case(*, incident: Mapping[str, Any], tools_for: Callable[[str], dict],
                          evidence_log: ops_diagnosis.EvidenceLog, executor: Callable,
                          allowed_actions: frozenset,
                          action_params: Mapping[str, Any] | None = None,
                          object_ids: Mapping[str, Any] | None = None) -> dict:
    """跑一条场景的单图臂：确定性采集 → 一次分析师调用（同一提示词）→ 一次规划师调用。

    返回 `{collected, hypotheses, diagnosis, plan_draft}`；形状与多 Agent 路径 `analyze`/`plan_draft`
    两节点的产出同构，可以由同一个评分器 `score_*` 消费。
    """
    resolution = ops_scenarios.resolve_scenario(incident.get("type"))
    scenario_id = resolution.scenario_id
    scenario_hypotheses = ops_scenarios.hypotheses_for(scenario_id or "")
    collected = await collect_evidence(incident, tools_for=tools_for,
                                       domains=_collection_domains(resolution),
                                       object_ids=object_ids)
    if not resolution.resolved:
        missing = [f"scenario_{resolution.status}:{resolution.reason}"]
        return {
            "collected": collected, "hypotheses": [],
            "diagnosis": {"incident_type": incident.get("type") or "UNKNOWN",
                          "hypotheses": [], "missing_evidence": missing,
                          "recommended_action": None, "recommended_params": {},
                          "risk_hint": "L0", "confidence": 0.0},
            "plan_draft": None,
            "tool_domains": sorted({row["domain"] for row in collected}),
        }

    # L3a 同族：单图臂补齐多 Agent 臂已有的两层解析容错（回喂重试 + statement 回填）。
    # ⛔ 实验三两臂必须同尺——单图臂缺这两层会在真模型档直接炸校验（10-26 三枪现证，
    # analyst 省略 statement ⇒ OpsDiagnosis 校验 5 处 missing，整枪崩）。
    payload = await ops_diagnosis._call_analyst_with_retry(
        executor, ops_diagnosis._llm_messages(
            ops_diagnosis.ANALYST_SYSTEM,
            _analyst_user_message(incident, collected, evidence_log, allowed_actions, action_params,
                                  scenario_id=scenario_id,
                                  scenario_hypotheses=scenario_hypotheses)))
    if payload is None:
        raise RuntimeError("单图臂分析师输出无法解析（缺 hypotheses）")
    payload.pop("followup_request", None)   # 单图臂没有补查轮：采集面固定，不接受补查请求
    allowed_hypothesis_ids = {h.hypothesis_id for h in scenario_hypotheses}
    if isinstance(payload.get("hypotheses"), list):
        payload["hypotheses"] = [h for h in payload["hypotheses"]
                                 if isinstance(h, dict) and h.get("id") in allowed_hypothesis_ids]
    ops_diagnosis._fill_hypothesis_statements(payload, scenario_hypotheses)
    ops_diagnosis._ensure_scenario_hypotheses(payload, scenario_hypotheses)
    ops_diagnosis._apply_evidence_rules(payload, evidence_log, scenario_id)
    payload = ops_diagnosis._normalize_diagnosis_payload(
        payload, scenario_hypotheses, incident.get("type"))
    diagnosis = ops_state.OpsDiagnosis.model_validate(payload)
    incident_id = int(incident.get("id") or 0)
    gated = [ops_diagnosis._gate_verdict(v, index=evidence_log.index, incident_id=incident_id)
             for v in diagnosis.hypotheses]
    gated = ops_diagnosis._apply_rules_and_regate(gated, evidence_log, scenario_id, incident_id)
    gated = ops_diagnosis._downgrade_missing_required_evidence(gated, evidence_log, scenario_id)
    diagnosis = diagnosis.model_copy(update={"hypotheses": gated})
    diagnosis, cleared_action = ops_diagnosis._clear_forbidden_action(diagnosis, scenario_id)
    if cleared_action:
        diagnosis = diagnosis.model_copy(update={"missing_evidence": [
            *diagnosis.missing_evidence, f"forbidden_action_cleared:{cleared_action}"]})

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
                       redis_query=None, evidence_sink=None,
                       scope=None) -> Callable[[str], dict]:
    """返回按域装配白名单工具的 `tools_for`，与多 Agent 路径同形，单图臂直接复用同一工具层。"""
    def tools_for(domain: str) -> dict:
        return ops_tools.build_domain_tools(
            domain, db_query=db_query, pay_query=pay_query, order_timeline=order_timeline,
            trade_events=trade_events, redis_query=redis_query,
            evidence_sink=evidence_sink, scope=scope)
    return tools_for
