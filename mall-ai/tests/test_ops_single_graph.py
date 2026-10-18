# -*- coding: utf-8 -*-
"""MO-M8-D3d 判据：单图工作流臂（口径 (甲) 确定性采集 + 单次分析；PREREG §2）。

分四格：
- A 采集面白名单（域 ⊆ `TOOL_WHITELIST`；参数形状 == 工具层精确键集）；
- B 硬边界①「零新增提示词」（本模块不含任何 SYSTEM 串；复用 `ops_diagnosis` 的两条提示词）；
- C 采集顺序与信封（固定工具序、成功/失败信封如实留证）；
- D 端到端（脚本 executor，同 corpus 剧本）：单图臂产出与多 Agent 路同构 + 定位/计划对齐。
"""

from __future__ import annotations

import asyncio
from pathlib import Path

from app import ops_actions, ops_state
from app.agents import ops_diagnosis
from app.agents import ops_single_graph as sg
from app.tools import ops_tools
from jobs import ops_diagnose_eval as ev

CORPUS = "evals/ops_diagnosis_cases.json"


# ---------------------------------------------------------------- A 组

def test_single_domains_and_tools_are_whitelisted():
    """采集面逐条在该域白名单内（⛔ 越权工具在装配期就不该出现）。"""
    assert set(sg.SINGLE_DOMAINS) == set(sg.SINGLE_TOOLS)
    for domain, names in sg.SINGLE_TOOLS.items():
        assert set(names) <= set(ops_tools.TOOL_WHITELIST[domain]), domain


def test_params_shape_matches_tool_contract():
    """固定参数形状 == 工具层的精确键集（缺键会被 `_validate_params` 拒）。"""
    assert sg._params_for("active_pay_query", order_id=1, order_sn="S") == {"order_sn": "S"}
    assert sg._params_for("trade_events", order_id=7, order_sn="S") == {"order_id": 7}
    hist = sg._params_for("db_readonly:order_history", order_id=7, order_sn="S")
    assert hist == {"order_id": 7, "limit": sg._HISTORY_LIMIT}
    assert set(hist) == set(ops_tools.tool_param_names("db_readonly:order_history"))


# ---------------------------------------------------------------- B 组

def test_no_new_system_prompt_is_defined():
    """硬边界①：本模块零新增提示词 —— 不含任何 SYSTEM 串，且复用同一对象。"""
    src = Path(sg.__file__).read_text(encoding="utf-8")
    for marker in ("SYSTEM =", "你是", "输出契约"):
        assert marker not in src, marker
    assert sg.ops_diagnosis is ops_diagnosis
    assert sg.ops_diagnosis.ANALYST_SYSTEM is ops_diagnosis.ANALYST_SYSTEM
    assert sg.ops_diagnosis.PLANNER_SYSTEM is ops_diagnosis.PLANNER_SYSTEM


# ---------------------------------------------------------------- C 组

def test_collect_evidence_calls_fixed_tools_in_domain_order():
    """采集序 = 域序 A/B/E × 各自固定工具序；失败信封如实留 `reason`（⛔ 不静默跳过）。"""
    calls: list[tuple[str, dict]] = []

    def make(domain: str) -> dict:
        out: dict = {}
        for name in sg.SINGLE_TOOLS[domain]:
            async def call(params, _name=name, _domain=domain):
                calls.append((_name, dict(params)))
                if _name == "active_pay_query":
                    return {"ok": False, "tool": _name, "reason": "channel-not-configured"}
                return {"ok": True, "tool": _name, "data": [], "evidence_id": 1}
            out[name] = call
        return out

    rows = asyncio.run(sg.collect_evidence({"order_id": 10017, "order_sn": "SO-EVAL-10017"},
                                           tools_for=make))
    assert [r["tool"] for r in rows] == [
        "db_readonly:order_snapshot", "db_readonly:order_history",
        "active_pay_query", "db_readonly:payment_facts",
        "db_readonly:order_history", "trade_events"]
    assert [r["domain"] for r in rows] == ["A", "A", "B", "B", "E", "E"]
    pay_row = next(r for r in rows if r["tool"] == "active_pay_query")
    assert pay_row["ok"] is False and pay_row["reason"] == "channel-not-configured"
    assert calls[2] == ("active_pay_query", {"order_sn": "SO-EVAL-10017"})


# ---------------------------------------------------------------- D 组

def _run_single(case, corpus) -> dict:
    """单图臂端到端（脚本 executor + 假只读库；工具面与多 Agent 离线档同一套假件）。"""
    script = ev.SCRIPT_TABLE[ev._TEMPLATE_SCRIPTS_KEY(corpus.templates[case.template_id])]
    log = ops_diagnosis.EvidenceLog(incident_id=case.order_id or case.order_slot)
    executor = ev.ScriptedExecutor(ev._script_queues(case, script, {"log": log}))
    pay_spec = script["pay"]

    async def pay_query(_sn):
        if pay_spec == "down":
            raise RuntimeError("pay-channel-down")
        return {"ok": True, "data": dict(pay_spec)}

    async def timeline(_oid):
        return {"ok": True, "data": {"history": []}}

    async def trade_events(_oid):
        return {"ok": True, "data": list(script.get("ledger") or [])}

    tools_for = sg.build_single_tools(db_query=ev._fake_db_query(case), pay_query=pay_query,
                                      order_timeline=timeline, trade_events=trade_events,
                                      evidence_sink=log.sink)
    incident = {"id": case.order_id or case.order_slot, "order_id": case.order_id,
                "order_sn": case.order_sn, **case.incident}
    return asyncio.run(sg.run_single_case(
        incident=incident, tools_for=tools_for, evidence_log=log, executor=executor,
        allowed_actions=ops_actions.enabled_action_names(),
        action_params=ops_actions.action_param_map()))


def test_single_case_end_to_end_matches_corpus_expectations():
    """端到端：id 落 H1~H5、定位命中、计划与 `expected_action` 对齐（与多 Agent 离线档同判分口径）。"""
    corpus = ev.load_corpus(CORPUS)
    case = next(c for c in corpus.cases if c.case_id == "cl-dupe-01")
    res = _run_single(case, corpus)
    assert res["tool_domains"] == ["A", "B", "E"]
    ids = [h["id"] for h in res["hypotheses"]]
    assert set(ids) <= set(ops_state.SCENARIO_A_HYPOTHESES), ids
    assert ops_diagnosis  # 复用同一提示词对象（硬边界①的运行时旁证）
    scored = ev.score_root_cause(res["hypotheses"], case, corpus.hypothesis_root_causes)
    assert scored["top1"] is True, scored
    assert res["plan_draft"]["action"] == case.expected_action, res["plan_draft"]


def test_single_case_plan_is_none_when_analyst_says_no_action():
    """对照：金额不符类（`expected_action=NONE`）⇒ 无 `recommended_action` ⇒ 不起草计划。"""
    corpus = ev.load_corpus(CORPUS)
    case = next(c for c in corpus.cases if c.case_id == "am-zero-02")
    res = _run_single(case, corpus)
    assert res["diagnosis"]["recommended_action"] is None
    assert res["plan_draft"] is None
