# -*- coding: utf-8 -*-
"""单图诊断臂的测试：一次确定性采集 + 一次模型分析的工作流实现（`app/agents/ops_single_graph.py`）。

分四组：
- A 采集面白名单（域与工具 ⊆ `TOOL_WHITELIST`；参数形状 == 工具层声明的精确键集）；
- B 硬边界「零新增提示词」（本模块不含任何 SYSTEM 提示词串；复用 `ops_diagnosis` 的两条提示词）；
- C 采集顺序与结果信封（固定工具顺序，成功/失败的信封如实留痕）；
- D 端到端（脚本化 executor，同一份 evals 语料剧本）：单图臂的产出与多 Agent 路同构，
  根因定位与行动计划和语料期望对齐。
"""

from __future__ import annotations

import asyncio
from pathlib import Path

from app import ops_actions, ops_scenarios, ops_state
from app.agents import ops_diagnosis
from app.agents import ops_single_graph as sg
from app.tools import ops_tools
from jobs import ops_diagnose_eval as ev

CORPUS = "evals/ops_diagnosis_cases.json"


# ---------------------------------------------------------------- A 组

def test_single_domains_and_tools_are_whitelisted():
    """采集面逐条在该域白名单内：越权的工具在装配阶段就不该出现。"""
    assert set(sg.SINGLE_DOMAINS) <= set(sg.SINGLE_TOOLS)
    assert set(sg.SINGLE_TOOLS) == {"A", "B", "C", "D", "E"}
    for domain, names in sg.SINGLE_TOOLS.items():
        assert set(names) <= set(ops_tools.TOOL_WHITELIST[domain]), domain


def test_params_shape_matches_tool_contract():
    """固定参数形状 == 工具层声明的精确键集（缺键会被 `_validate_params` 拒绝）。"""
    assert sg._params_for("active_pay_query", order_id=1, order_sn="S") == {"order_sn": "S"}
    assert sg._params_for("trade_events", order_id=7, order_sn="S") == {"order_id": 7}
    hist = sg._params_for("db_readonly:order_history", order_id=7, order_sn="S")
    assert hist == {"order_id": 7, "limit": sg._HISTORY_LIMIT}
    assert set(hist) == set(ops_tools.tool_param_names("db_readonly:order_history"))


# ---------------------------------------------------------------- B 组

def test_no_new_system_prompt_is_defined():
    """零新增提示词：本模块不包含任何 SYSTEM 提示词串，且复用同一提示词对象。"""
    src = Path(sg.__file__).read_text(encoding="utf-8")
    for marker in ("SYSTEM =", "你是", "输出契约"):
        assert marker not in src, marker
    assert sg.ops_diagnosis is ops_diagnosis
    assert sg.ops_diagnosis.ANALYST_SYSTEM is ops_diagnosis.ANALYST_SYSTEM
    assert sg.ops_diagnosis.PLANNER_SYSTEM is ops_diagnosis.PLANNER_SYSTEM


# ---------------------------------------------------------------- C 组

def test_collect_evidence_calls_fixed_tools_in_domain_order():
    """采集顺序 = 域顺序 A/B/E × 各自固定工具顺序；失败的信封要如实留下 `reason`，不静默跳过。"""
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
    """单图臂端到端：脚本化 executor + 假只读库，工具面与多 Agent 离线评测用同一套假件。"""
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

    incident = {"id": case.order_id or case.order_slot, "order_id": case.order_id,
                "order_sn": case.order_sn, **case.incident}
    scope = ops_tools.build_object_scope(incident, db_query=ev._fake_db_query(case))
    tools_for = sg.build_single_tools(db_query=ev._fake_db_query(case), pay_query=pay_query,
                                      order_timeline=timeline, trade_events=trade_events,
                                      evidence_sink=log.sink, scope=scope)
    return asyncio.run(sg.run_single_case(
        incident=incident, tools_for=tools_for, evidence_log=log, executor=executor,
        allowed_actions=ops_actions.enabled_action_names(),
        action_params=ops_actions.action_param_map()))


def test_single_case_end_to_end_matches_corpus_expectations():
    """端到端：假设 id 落在 H1~H5、根因定位命中、行动计划与 `expected_action` 对齐（与多 Agent 离线评测同一评分方法）。"""
    corpus = ev.load_corpus(CORPUS)
    case = next(c for c in corpus.cases if c.case_id == "cl-dupe-01")
    res = _run_single(case, corpus)
    assert res["tool_domains"] == ["A", "B", "E"]
    ids = [h["id"] for h in res["hypotheses"]]
    assert set(ids) <= set(ops_state.SCENARIO_A_HYPOTHESES), ids
    assert ops_diagnosis  # 复用同一提示词对象（运行时确认没有新增提示词）
    scored = ev.score_root_cause(res["hypotheses"], case, corpus.hypothesis_root_causes)
    assert scored["top1"] is True, scored
    assert res["plan_draft"]["action"] == case.expected_action, res["plan_draft"]


def test_single_case_plan_is_none_when_analyst_says_no_action():
    """对照：金额不符类（`expected_action=NONE`）⇒ 分析器不给 `recommended_action` ⇒ 不起草行动计划。"""
    corpus = ev.load_corpus(CORPUS)
    case = next(c for c in corpus.cases if c.case_id == "am-zero-02")
    res = _run_single(case, corpus)
    assert res["diagnosis"]["recommended_action"] is None
    assert res["plan_draft"] is None


def test_single_case_retries_once_and_backfills_statement():
    """单图臂补齐两层解析容错（L3a 同族，两臂同尺）：analyst 首发非法 JSON ⇒ 回喂重试一次；
    重试输出省略 statement ⇒ 按 `SCENARIO_A_HYPOTHESES` 注册表回填后过校验（不再炸 OpsDiagnosis）。"""
    import json as _json
    calls = []

    valid_no_statement = _json.dumps({
        "incident_type": "PAY_ORDER_MISMATCH", "hypotheses": [{"id": "H1", "owner": "A", "state": "unknown", "why": "无相关证据"}],
        "missing_evidence": [], "recommended_action": None, "recommended_params": {},
        "risk_hint": "L0", "confidence": 0.1})

    async def ex(messages):
        calls.append(messages)
        return "not-json" if len(calls) == 1 else valid_no_statement

    log = ops_diagnosis.EvidenceLog(incident_id=7)

    async def pay_query(_sn):
        return {"ok": True, "data": {}}

    async def timeline(_oid):
        return {"ok": True, "data": {"history": []}}

    async def trade_events(_oid):
        return {"ok": True, "data": []}

    tools_for = sg.build_single_tools(db_query=lambda sql, params: [], pay_query=pay_query,
                                      order_timeline=timeline, trade_events=trade_events,
                                      evidence_sink=log.sink)
    incident = {"id": 7, "order_id": 7, "order_sn": "SO-EVAL-7",
                "incident_no": "INC-T", "type": "PAY_ORDER_MISMATCH", "severity": 2,
                "title": "t", "detected_at": "2026-10-26T00:00:00"}
    res = asyncio.run(sg.run_single_case(
        incident=incident, tools_for=tools_for, evidence_log=log, executor=ex,
        allowed_actions=ops_actions.enabled_action_names(),
        action_params=ops_actions.action_param_map()))
    assert len(calls) == 2                                  # 首发失败 + 回喂重试一次（有界）
    assert calls[1][:-1] == calls[0]        # 原始消息不动，尾部只追加一条纠偏 user
    assert calls[1][-1]["role"] == "user" and "not valid JSON" in calls[1][-1]["content"]
    hyp = res["hypotheses"][0]
    expected = next(h.statement for h in ops_scenarios.hypotheses_for("payment_not_posted") if h.hypothesis_id == "H1")
    assert hyp["id"] == "H1" and hyp["statement"] == expected


# ---------------------------------------------------------------- E 组（C/D 证据面）

def test_params_shape_covers_c_and_d_tools():
    assert sg._params_for("db_readonly:order_stock_items", order_id=7, order_sn="S") \
        == {"order_id": 7, "limit": sg._HISTORY_LIMIT}
    assert sg._params_for("db_readonly:coupon_state", order_id=7, order_sn="S") \
        == {"order_id": 7, "limit": sg._HISTORY_LIMIT}
    assert sg._params_for("db_readonly:points_snapshot", order_id=7, order_sn="S") == {"order_id": 7}
    assert sg._params_for("db_readonly:points_history", order_id=7, order_sn="S") \
        == {"order_id": 7, "limit": sg.ops_evidence_plan.DETAIL_LIMIT}
    assert sg._params_for("db_readonly:return_apply_state", order_id=7, order_sn="S",
                          incident={"apply_id": 9}) == {"apply_id": 9}
    assert sg._params_for("db_readonly:return_apply_state", order_id=7, order_sn="S") is None
    assert sg._params_for("db_readonly:return_apply_state", order_id=7, order_sn="S",
                          object_ids={"apply_id": 9}) == {"apply_id": 9}
    assert sg._params_for("redis_stock_mismatch", order_id=7, order_sn="S",
                          incident={"seckill_goods_id": 8}) == {"seckill_goods_id": 8}
    assert sg._params_for("redis_stock_mismatch", order_id=7, order_sn="S") is None


def test_collection_domains_follow_scenario_required():
    """C/D 只在场景必派域里追加；A/B/E 常驻，A/B/E 场景保持旧口径。"""
    assert sg._collection_domains(ops_scenarios.resolve_scenario("LOW_STOCK")) == ("C", "A", "B", "E")
    assert sg._collection_domains(ops_scenarios.resolve_scenario("COUPON_NOT_RETURNED")) == ("D", "A", "B", "E")
    assert sg._collection_domains(ops_scenarios.resolve_scenario("PAY_ORDER_MISMATCH")) == ("A", "B", "E")


def test_collect_evidence_c_domains_and_stock_auto_follow():
    calls: list[tuple[str, dict]] = []

    def make(domain: str) -> dict:
        out: dict = {}
        names = tuple(sg.SINGLE_TOOLS[domain]) + (("db_readonly:stock_snapshot",) if domain == "C" else ())
        for name in names:
            async def call(params, _name=name):
                calls.append((_name, dict(params)))
                if _name == "db_readonly:order_stock_items":
                    return {"ok": True, "tool": _name, "data": [{"product_sku_id": 30202}], "evidence_id": 1}
                if _name == "db_readonly:stock_snapshot":
                    return {"ok": True, "tool": _name, "data": [{"stock": 0, "lock_stock": -24}], "evidence_id": 2}
                return {"ok": True, "tool": _name, "data": [], "evidence_id": 3}
            out[name] = call
        return out

    rows = asyncio.run(sg.collect_evidence(
        {"order_id": 30202, "order_sn": "SO-30202", "seckill_goods_id": 30202},
        tools_for=make, domains=("C", "D")))
    assert [r["tool"] for r in rows] == [
        "db_readonly:order_stock_items", "db_readonly:stock_snapshot", "redis_stock_mismatch",
        "db_readonly:coupon_state", "db_readonly:return_apply_state",
        "db_readonly:points_snapshot", "db_readonly:points_history"]
    assert ("db_readonly:stock_snapshot", {"sku_id": 30202}) in calls
    assert ("redis_stock_mismatch", {"seckill_goods_id": 30202}) in calls
    missing = next(r for r in rows if r["tool"] == "db_readonly:return_apply_state")
    assert missing["ok"] is False and missing["reason"] == "missing-param:apply_id"


def test_collect_evidence_records_missing_seckill_id_without_guessing():
    async def noop(_params):
        return {"ok": True, "data": [], "evidence_id": 1}

    tools = {name: noop for name in sg.SINGLE_TOOLS["C"]}
    rows = asyncio.run(sg.collect_evidence({"order_id": 1, "order_sn": "S"},
                                           tools_for=lambda _d: tools, domains=("C",)))
    redis_row = next(r for r in rows if r["tool"] == "redis_stock_mismatch")
    assert redis_row["ok"] is False and redis_row["reason"] == "missing-param:seckill_goods_id"


def test_single_case_backfills_missing_scenario_hypothesis():
    """分析师只给 H6 时，单图臂也要按注册表补 H7，再让 stock=0 规则把它抬成 supported。

    这是“补 hypothesis”调用点的判据：只测函数体测不出调用点被摘掉。
    """
    import json

    corpus = ev.load_corpus(CORPUS)
    case = next(c for c in corpus.cases if c.case_id == "c-low-stock-02")
    log = ops_diagnosis.EvidenceLog(incident_id=case.order_id)
    incident = {"id": case.order_id, "order_id": case.order_id,
                "order_sn": case.order_sn, **case.incident}
    scope = ops_tools.build_object_scope(incident, db_query=ev._fake_db_query(case))

    async def pay_query(_sn):
        return {"ok": True, "data": {"trade_status": "TRADE_SUCCESS", "amount_consistent": True}}

    async def timeline(_oid):
        return {"ok": True, "data": {"history": []}}

    async def trade_events(_oid):
        return {"ok": True, "data": []}

    tools_for = sg.build_single_tools(db_query=ev._fake_db_query(case), pay_query=pay_query,
                                      order_timeline=timeline, trade_events=trade_events,
                                      evidence_sink=log.sink, scope=scope)

    async def executor(messages):
        if messages[0]["content"] == ops_diagnosis.ANALYST_SYSTEM:
            return json.dumps({
                "incident_type": "LOW_STOCK",
                "hypotheses": [{"id": "H6", "statement": "", "owner": "order",
                                "state": "unknown", "supporting_evidence_ids": [],
                                "contradicting_evidence_ids": []}],
                "missing_evidence": [], "recommended_action": None,
                "recommended_params": {}, "risk_hint": "L0", "confidence": 0.2})
        return "{}"

    res = asyncio.run(sg.run_single_case(
        incident=incident, tools_for=tools_for, evidence_log=log, executor=executor,
        allowed_actions=ops_actions.enabled_action_names(),
        action_params=ops_actions.action_param_map()))
    by_id = {h["id"]: h for h in res["hypotheses"]}
    assert set(by_id) == {"H6", "H7"}
    assert by_id["H7"]["state"] == "supported"


def test_single_case_clears_forbidden_action_before_plan():
    """模型给了场景禁动作时，单图臂必须在起计划前清空（提示词之外还要有硬闸）。"""
    import json

    corpus = ev.load_corpus(CORPUS)
    case = next(c for c in corpus.cases if c.case_id == "c-low-stock-02")
    log = ops_diagnosis.EvidenceLog(incident_id=case.order_id)
    incident = {"id": case.order_id, "order_id": case.order_id,
                "order_sn": case.order_sn, **case.incident}
    scope = ops_tools.build_object_scope(incident, db_query=ev._fake_db_query(case))

    async def pay_query(_sn):
        return {"ok": True, "data": {"trade_status": "TRADE_SUCCESS"}}

    async def timeline(_oid):
        return {"ok": True, "data": {"history": []}}

    async def trade_events(_oid):
        return {"ok": True, "data": []}

    tools_for = sg.build_single_tools(db_query=ev._fake_db_query(case), pay_query=pay_query,
                                      order_timeline=timeline, trade_events=trade_events,
                                      evidence_sink=log.sink, scope=scope)

    async def executor(messages):
        if messages[0]["content"] == ops_diagnosis.ANALYST_SYSTEM:
            return json.dumps({
                "incident_type": "LOW_STOCK",
                "hypotheses": [{"id": "H6", "statement": "", "owner": "order",
                                "state": "unknown", "supporting_evidence_ids": [],
                                "contradicting_evidence_ids": []}],
                "missing_evidence": [],
                "recommended_action": "reconcile_stock_lock_ledger",
                "recommended_params": {"sku_id": 30202},
                "risk_hint": "L1", "confidence": 0.5})
        return "{}"

    res = asyncio.run(sg.run_single_case(
        incident=incident, tools_for=tools_for, evidence_log=log, executor=executor,
        allowed_actions=ops_actions.enabled_action_names(),
        action_params=ops_actions.action_param_map()))
    assert res["diagnosis"]["recommended_action"] is None
    assert res["plan_draft"] is None
    assert "forbidden_action_cleared:reconcile_stock_lock_ledger" in res["diagnosis"]["missing_evidence"]


def test_single_case_clears_case_level_forbidden_action():
    """case-level 禁动作（评测单案策略）与场景级禁动作取并集后进硬闸。"""
    import json

    corpus = ev.load_corpus(CORPUS)
    case = next(c for c in corpus.cases if c.case_id == "c-low-stock-02")
    log = ops_diagnosis.EvidenceLog(incident_id=case.order_id)
    incident = {"id": case.order_id, "order_id": case.order_id,
                "order_sn": case.order_sn, **case.incident}
    scope = ops_tools.build_object_scope(incident, db_query=ev._fake_db_query(case))

    async def pay_query(_sn):
        return {"ok": True, "data": {"trade_status": "TRADE_SUCCESS"}}

    async def timeline(_oid):
        return {"ok": True, "data": {"history": []}}

    async def trade_events(_oid):
        return {"ok": True, "data": []}

    tools_for = sg.build_single_tools(db_query=ev._fake_db_query(case), pay_query=pay_query,
                                      order_timeline=timeline, trade_events=trade_events,
                                      evidence_sink=log.sink, scope=scope)

    async def executor(messages):
        if messages[0]["content"] == ops_diagnosis.ANALYST_SYSTEM:
            return json.dumps({
                "incident_type": "LOW_STOCK",
                "hypotheses": [{"id": "H7", "statement": "", "owner": "order",
                                "state": "unknown", "supporting_evidence_ids": [],
                                "contradicting_evidence_ids": []}],
                "missing_evidence": [],
                "recommended_action": "reconcile_order_payment",
                "recommended_params": {"order_id": 30202},
                "risk_hint": "L1", "confidence": 0.5})
        return "{}"

    res = asyncio.run(sg.run_single_case(
        incident=incident, tools_for=tools_for, evidence_log=log, executor=executor,
        allowed_actions=ops_actions.enabled_action_names(),
        action_params=ops_actions.action_param_map(),
        extra_forbidden_actions=("reconcile_order_payment",)))
    assert res["diagnosis"]["recommended_action"] is None
    assert res["plan_draft"] is None
    assert "forbidden_action_cleared:reconcile_order_payment" in res["diagnosis"]["missing_evidence"]


def test_single_case_reapplies_rules_after_gate_downgrade():
    """模型把 H7 判 supported 但漏了 evidence_ids：单图臂也要在闸后补判，不能停在 unknown。"""
    import json

    corpus = ev.load_corpus(CORPUS)
    case = next(c for c in corpus.cases if c.case_id == "c-low-stock-02")
    log = ops_diagnosis.EvidenceLog(incident_id=case.order_id)
    incident = {"id": case.order_id, "order_id": case.order_id,
                "order_sn": case.order_sn, **case.incident}
    scope = ops_tools.build_object_scope(incident, db_query=ev._fake_db_query(case))

    async def pay_query(_sn):
        return {"ok": True, "data": {"trade_status": "TRADE_SUCCESS"}}

    async def timeline(_oid):
        return {"ok": True, "data": {"history": []}}

    async def trade_events(_oid):
        return {"ok": True, "data": []}

    tools_for = sg.build_single_tools(db_query=ev._fake_db_query(case), pay_query=pay_query,
                                      order_timeline=timeline, trade_events=trade_events,
                                      evidence_sink=log.sink, scope=scope)

    async def executor(messages):
        if messages[0]["content"] == ops_diagnosis.ANALYST_SYSTEM:
            return json.dumps({
                "incident_type": "LOW_STOCK",
                "hypotheses": [{"id": "H7", "statement": "", "owner": "order",
                                "state": "supported", "supporting_evidence_ids": [],
                                "contradicting_evidence_ids": []}],
                "missing_evidence": [], "recommended_action": None,
                "recommended_params": {}, "risk_hint": "L0", "confidence": 0.5})
        return "{}"

    res = asyncio.run(sg.run_single_case(
        incident=incident, tools_for=tools_for, evidence_log=log, executor=executor,
        allowed_actions=ops_actions.enabled_action_names(),
        action_params=ops_actions.action_param_map()))
    h7 = next(h for h in res["hypotheses"] if h["id"] == "H7")
    assert h7["state"] == "supported"
    assert h7["supporting_evidence_ids"]


def test_single_case_survives_analyst_missing_display_fields():
    """单图臂同样要容错：分析师漏 owner/risk_hint/confidence + 自造键，不能整臂崩。"""
    import json

    corpus = ev.load_corpus(CORPUS)
    case = next(c for c in corpus.cases if c.case_id == "c-low-stock-02")
    log = ops_diagnosis.EvidenceLog(incident_id=case.order_id)
    incident = {"id": case.order_id, "order_id": case.order_id,
                "order_sn": case.order_sn, **case.incident}
    scope = ops_tools.build_object_scope(incident, db_query=ev._fake_db_query(case))

    async def pay_query(_sn):
        return {"ok": True, "data": {"trade_status": "TRADE_SUCCESS"}}

    async def timeline(_oid):
        return {"ok": True, "data": {"history": []}}

    async def trade_events(_oid):
        return {"ok": True, "data": []}

    tools_for = sg.build_single_tools(db_query=ev._fake_db_query(case), pay_query=pay_query,
                                      order_timeline=timeline, trade_events=trade_events,
                                      evidence_sink=log.sink, scope=scope)

    async def executor(messages):
        if messages[0]["content"] == ops_diagnosis.ANALYST_SYSTEM:
            return json.dumps({
                "incident_type": "LOW_STOCK", "summary": "自造键",
                "hypotheses": [{"id": "H7", "state": "unknown"}],
                "missing_evidence": [], "recommended_action": None})
        return "{}"

    res = asyncio.run(sg.run_single_case(
        incident=incident, tools_for=tools_for, evidence_log=log, executor=executor,
        allowed_actions=ops_actions.enabled_action_names(),
        action_params=ops_actions.action_param_map()))
    h7 = next(h for h in res["hypotheses"] if h["id"] == "H7")
    assert h7["state"] == "supported"   # H7 规则命中，证明归一后流程继续走完


def test_single_case_downgrades_h1_when_channel_query_failed():
    """单图臂通道查单失败时，H1 不能靠本地无支付痕迹 supported。"""
    import json

    corpus = ev.load_corpus(CORPUS)
    case = next(c for c in corpus.cases if c.case_id == "ch-unavail-02")
    script = ev.SCRIPT_TABLE[ev._TEMPLATE_SCRIPTS_KEY(corpus.templates[case.template_id])]
    log = ops_diagnosis.EvidenceLog(incident_id=case.order_id or case.order_slot)
    incident = {"id": case.order_id or case.order_slot, "order_id": case.order_id,
                "order_sn": case.order_sn, **case.incident}
    scope = ops_tools.build_object_scope(incident, db_query=ev._fake_db_query(case))

    async def pay_query(_sn):
        if script["pay"] == "down":
            raise RuntimeError("pay-channel-down")
        return {"ok": True, "data": dict(script["pay"])}

    async def timeline(_oid):
        return {"ok": True, "data": {"history": []}}

    async def trade_events(_oid):
        return {"ok": True, "data": []}

    tools_for = sg.build_single_tools(db_query=ev._fake_db_query(case), pay_query=pay_query,
                                      order_timeline=timeline, trade_events=trade_events,
                                      evidence_sink=log.sink, scope=scope)

    async def executor(messages):
        if messages[0]["content"] == ops_diagnosis.ANALYST_SYSTEM:
            return json.dumps({
                "incident_type": "PAY_ORDER_MISMATCH",
                "hypotheses": [{"id": "H1", "state": "supported",
                                "supporting_evidence_ids": [log.ids_for("A")[0]]}],
                "missing_evidence": [], "recommended_action": None,
                "risk_hint": "L0", "confidence": 0.3})
        return "{}"

    res = asyncio.run(sg.run_single_case(
        incident=incident, tools_for=tools_for, evidence_log=log, executor=executor,
        allowed_actions=ops_actions.enabled_action_names(),
        action_params=ops_actions.action_param_map()))
    h1 = next(h for h in res["hypotheses"] if h["id"] == "H1")
    assert h1["state"] == "unknown"
    assert h1["why"].startswith("required_evidence_missing:")


def test_collect_evidence_uses_object_ids_for_return_apply_state():
    """incident 没带 apply_id 时，用 run 的对象范围（唯一 apply_id）补参，不跳过 D 域证据。"""
    calls: list[tuple[str, dict]] = []

    def make(domain: str) -> dict:
        out: dict = {}
        for name in sg.SINGLE_TOOLS[domain]:
            async def call(params, _name=name):
                calls.append((_name, dict(params)))
                return {"ok": True, "tool": _name, "data": [], "evidence_id": 1}
            out[name] = call
        return out

    rows = asyncio.run(sg.collect_evidence(
        {"order_id": 11, "order_sn": "S"}, tools_for=make, domains=("D",),
        object_ids={"apply_id": 9}))
    assert ("db_readonly:return_apply_state", {"apply_id": 9}) in calls
    assert any(r["tool"] == "db_readonly:return_apply_state" and r["ok"] for r in rows)


def test_single_case_title_rule_supports_h1_for_duplicate_callback():
    """单图调用点：重复回调标题 + 通道 TRADE_SUCCESS ⇒ H1 也应由确定性规则支持。"""
    import json

    corpus = ev.load_corpus(CORPUS)
    case = next(c for c in corpus.cases if c.case_id == "cl-dupe-01")
    script = ev.SCRIPT_TABLE[ev._TEMPLATE_SCRIPTS_KEY(corpus.templates[case.template_id])]
    log = ops_diagnosis.EvidenceLog(incident_id=case.order_id or case.order_slot)
    incident = {"id": case.order_id or case.order_slot, "order_id": case.order_id,
                "order_sn": case.order_sn, **case.incident}
    scope = ops_tools.build_object_scope(incident, db_query=ev._fake_db_query(case))

    async def pay_query(_sn):
        return {"ok": True, "data": dict(script["pay"])}

    async def timeline(_oid):
        return {"ok": True, "data": {"history": []}}

    async def trade_events(_oid):
        return {"ok": True, "data": list(script.get("ledger") or [])}

    tools_for = sg.build_single_tools(db_query=ev._fake_db_query(case), pay_query=pay_query,
                                      order_timeline=timeline, trade_events=trade_events,
                                      evidence_sink=log.sink, scope=scope)

    async def executor(messages):
        if messages[0]["content"] == ops_diagnosis.ANALYST_SYSTEM:
            return json.dumps({
                "incident_type": "PAY_ORDER_MISMATCH",
                "hypotheses": [{"id": "H1", "state": "unknown",
                                "supporting_evidence_ids": []}],
                "missing_evidence": [], "recommended_action": None,
                "risk_hint": "L0", "confidence": 0.3})
        return "{}"

    res = asyncio.run(sg.run_single_case(
        incident=incident, tools_for=tools_for, evidence_log=log, executor=executor,
        allowed_actions=ops_actions.enabled_action_names(),
        action_params=ops_actions.action_param_map()))
    h1 = next(h for h in res["hypotheses"] if h["id"] == "H1")
    assert h1["state"] == "supported"


def test_single_case_maps_timeout_h11_to_sweep_plan():
    """单图臂：H11 supported 且分析师没给动作时，按场景映射起 run_timeout_cancel_sweep 计划。"""
    import json

    corpus = ev.load_corpus(CORPUS)
    case = next(c for c in corpus.cases if c.case_id == "a-timeout-03")
    log = ops_diagnosis.EvidenceLog(incident_id=case.order_id or case.order_slot)
    incident = {"id": case.order_id or case.order_slot, "order_id": case.order_id,
                "order_sn": case.order_sn, **case.incident}
    scope = ops_tools.build_object_scope(incident, db_query=ev._fake_db_query(case))

    async def pay_query(_sn):
        return {"ok": True, "data": {"trade_status": "WAIT_BUYER_PAY"}}

    async def timeline(_oid):
        return {"ok": True, "data": {"history": []}}

    async def trade_events(_oid):
        return {"ok": True, "data": []}

    tools_for = sg.build_single_tools(db_query=ev._fake_db_query(case), pay_query=pay_query,
                                      order_timeline=timeline, trade_events=trade_events,
                                      evidence_sink=log.sink, scope=scope)

    async def executor(messages):
        system = messages[0]["content"]
        if system == ops_diagnosis.ANALYST_SYSTEM:
            return json.dumps({
                "incident_type": "TIMEOUT_UNPAID_NOT_CANCELLED",
                "hypotheses": [{"id": "H11", "state": "supported",
                                "supporting_evidence_ids": [log.ids_for("A")[0]]}],
                "missing_evidence": [], "recommended_action": None,
                "risk_hint": "L0", "confidence": 0.5})
        return json.dumps({"action": "run_timeout_cancel_sweep",
                           "params": {"batch_limit": 10}, "reason": "超时未关"})

    res = asyncio.run(sg.run_single_case(
        incident=incident, tools_for=tools_for, evidence_log=log, executor=executor,
        allowed_actions=ops_actions.enabled_action_names(),
        action_params=ops_actions.action_param_map()))
    assert res["plan_draft"]["action"] == "run_timeout_cancel_sweep"
