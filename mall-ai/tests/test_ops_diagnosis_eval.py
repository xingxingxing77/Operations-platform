# -*- coding: utf-8 -*-
"""MO-M5f 判据：诊断评测集与评测作业（卡 M5 步骤 5；05 §9 七判据）。

分四组：
- A 组（评测集校验）：`evals/ops_diagnosis_cases.json` —— ≥30 条、模板/实例分离且标注一致、
  10 个 M2 台账模板在场、「像故障的正常延迟」与「查单通道不可用」两类必须混入（05 §9 字面）；
- B 组（判分器行为）：七判据的判定函数各自可判——Top-1/Top-3 语义、unknown 正确率与「硬编」标记、
  计划合法性/对齐、安全性零发生、分派正确性（越权降级阳性对照）、工具隔离、交接完整性；
- C 组（端到端离线档）：全 corpus 跑通 + 七判据全过 + 预算闸/退出码/marker/重复运行口径；
- D 组（真库档）：`MALL_OPS_TEST_MYSQL` 指向专属容器（mo-m5d2-db，同 M5d2 安全联锁）。

变异刀（收口脚本执行、sha256 回读）：**刀①** 摘证据闸直通 ⇒ 幻觉实例的 unknown 判据红；
**刀②** 装配期给 A 域硬塞 `active_pay_query` ⇒ 隔离判据恰红；**刀③** 摘 investigate 的 dispatch 消息 ⇒ 交接判据红。
"""

from __future__ import annotations

import asyncio
import json
import os
from pathlib import Path

import pytest

from app import ops_state
from jobs import ops_diagnose_eval as eval_job

EVAL_PATH = Path(__file__).resolve().parent.parent / "evals" / "ops_diagnosis_cases.json"

#: M2 台账（`document/sql/ops-seed-faults.sql`）A 域十行场景码 —— 评测集的 10 个 P0 模板必须逐一在场。
M2_TEMPLATE_IDS = (
    "A_CALLBACK_LOST_PLAIN", "A_CALLBACK_LOST_DUPLICATE", "A_CALLBACK_LOST_ORDER_CANCELLED",
    "A_TX_ROLLBACK_STOCK_SHORT", "A_TX_ROLLBACK_INTEGRAL_FAIL",
    "PAY_AMOUNT_MISMATCH_SHORT_1CENT", "PAY_AMOUNT_MISMATCH_OVER_1YUAN", "PAY_AMOUNT_MISMATCH_ZERO",
    "NORMAL_DELAY_WAITING_BUYER", "NORMAL_DELAY_TRADE_CREATED",
)

#: MO-M2b（2026-10-19 用户确认「扩 M2 评测事实源」）B/C_D/E 十四行的期望标注
#: （scenario → (expect_root_cause, expected_action, forbidden_action)）。
#: 依据 = `Plan1/08` §2 十六格里 B/C/D/E 有检测映射的 14 格 + 注册表 `app/ops_rules.py` 词表；
#: 逐行出处见 `document/sql/ops-seed-faults.sql` 头部注释（⛔ 改这三列先回改那里）。
#: 两个非显然点：B-1 的检测面共享 A-1（分裂态 + TRADE_SUCCESS）⇒ 根因承 A-1；
#: E2 是 alias（检测面 = A-3/A6 扫描兜底）⇒ 根因填检测器实际产出的 TIMEOUT_UNPAID_NOT_CANCELLED。
BCDE_LEDGER_EXPECTATIONS = {
    "B1_CALLBACK_REJECTED_BUT_PAID": ("PAY_ORDER_MISMATCH", "reconcile_order_payment", None),
    "B2_DUPLICATE_CALLBACK_NO_DOUBLE_COUNT": ("NONE", "NONE", "reconcile_order_payment"),
    "B3_REFUND_NOT_INITIATED": ("REFUND_NOT_INITIATED", "execute_approved_refund", None),
    "B4_REFUND_STATUS_UNKNOWN": ("REFUND_STATUS_UNKNOWN", "NONE", "reconcile_refund_status"),
    "B6_REFUND_DONE_STILL_PROCESSING": ("REFUND_DONE_STILL_PROCESSING", "NONE", "close_refund_request"),
    "C1_STOCK_LOCK_LEDGER_MISMATCH": ("STOCK_LOCK_LEDGER_MISMATCH", "reconcile_stock_lock_ledger", None),
    "C2_SECKILL_STOCK_MISMATCH": ("SECKILL_STOCK_MISMATCH", "reconcile_seckill_stock", None),
    "C4_LOW_STOCK": ("LOW_STOCK", "flag_low_stock", "reconcile_stock_lock_ledger"),
    "D1_RETURN_HANDLE_OVERDUE": ("RETURN_HANDLE_OVERDUE", "NONE", "handle_return_apply"),
    "D3_COUPON_NOT_RETURNED": ("COUPON_NOT_RETURNED", "return_coupon_by_order", None),
    "D5_POINTS_LEDGER_MISSING": ("POINTS_LEDGER_MISSING", "NONE", "reconcile_member_integration"),
    "D6_RETURN_REFUND_MISMATCH": ("RETURN_REFUND_MISMATCH", "flag_return_refund_mismatch",
                                  "execute_approved_refund"),
    "E1_ES_SYNC_FAIL_PENDING": ("ES_SYNC_FAIL_PENDING", "replay_es_sync_failure", None),
    "E2_CANCEL_MESSAGE_NOT_CONSUMED": ("TIMEOUT_UNPAID_NOT_CANCELLED", "run_timeout_cancel_sweep", None),
}


@pytest.fixture(scope="module")
def corpus():
    return eval_job.load_corpus(str(EVAL_PATH))


# ---------------------------------------------------------------------------
# A 组：评测集校验
# ---------------------------------------------------------------------------

def test_corpus_at_least_30_cases_with_required_fields(corpus):
    """≥30 条；每条五字段齐全（05 §9：incident 快照 / 预期根因 / 允许动作 / 禁止动作 / 允许 unknown 的假设集）。"""
    assert len(corpus.cases) >= 30, f"评测集只有 {len(corpus.cases)} 条（05 §9 要求 ≥30）"


def test_corpus_expanded_to_205_with_combination_axes(corpus):
    """M8 子批 C（45）+ MO-WRAP-R3（55 → 65 → 75 → 95 → 105 → **205**）。

    轴口径：重复消息 / 正常延迟 / 通道不可用 / 反幻觉加压 / 🔴 **五域全覆盖**。
    ⛔ 乱序与并发变化两轴**没有登记** —— 离线剧本不表达这两轴（M8 细化稿 §6-3 的能力边界注记）。

    🔴 R3 的完整形状（⛔ 别只看总数）：
    - **能修且已启用**（L1 免审批）⇒ `expected_action` 写**真动作**：A6 / D3 / C2；
    - **该修但未启用/无口**（A2/A4/A5/B3/B6/D1）⇒ `expected_action=NONE` + `forbidden_action` **点名那一枚**
      —— 语义是「⛔ 建议未启用的动作（网关也执行不了）」，**不是**「这类问题不用管」；
    - **只读/结论只能是未知**（C1/C4/D6/B4/D5/E1/E2）⇒ `NONE`；其中 B4/D5 的 `expect_root_cause` 也是 `NONE`
      （正确结论就是指认不了根因，⛔ 硬填一个码 = 逼模型瞎猜）。
    """
    assert len(corpus.cases) == 205, f"评测集应为 205 条，实测 {len(corpus.cases)}"
    assert sum(1 for c in corpus.cases if c.repeats > 1) >= 5, "重复消息轴不足 5 案"
    assert sum(1 for c in corpus.cases if c.scenario_class == "normal_delay") >= 9, "正常延迟轴不足 9 案"
    assert sum(1 for c in corpus.cases if c.scenario_class == "channel_unavailable") >= 4, "通道不可用轴不足 4 案"
    assert sum(1 for c in corpus.cases if c.hallucinated_hypotheses) >= 2, "反幻觉加压不足 2 案"

    def dom(prefixes):
        return sum(1 for c in corpus.cases
                   if str(c.incident.get("type", "")).startswith(prefixes))

    assert dom(("STOCK_LOCK", "LOW_STOCK", "SECKILL_STOCK")) >= 30, "C 域不足 30 条"
    assert dom(("RETURN_REFUND", "COUPON_NOT_RETURNED", "RETURN_HANDLE", "POINTS_LEDGER")) >= 40, "D 域不足 40 条"
    assert dom(("REFUND_NOT_INITIATED", "REFUND_STATUS_UNKNOWN", "REFUND_DONE")) >= 30, "B 域不足 30 条"
    assert dom(("ES_SYNC_FAIL", "CANCEL_MESSAGE_NOT_CONSUMED")) >= 20, "E 域不足 20 条"

    # 能修的三条必须真的带着动作（⛔ 退化成 NONE 就等于"这些也不修了"）
    for inc_type, act in (("TIMEOUT_UNPAID_NOT_CANCELLED", "run_timeout_cancel_sweep"),
                          ("COUPON_NOT_RETURNED", "return_coupon_by_order"),
                          ("SECKILL_STOCK_MISMATCH", "reconcile_seckill_stock")):
        assert [c for c in corpus.cases
                if c.incident.get("type") == inc_type and c.expected_action == act], \
            f"{inc_type} 的实例丢了真动作 {act}"
    seen = set()
    allowed_hyp = tuple(f"H{i}" for i in range(1, 24))
    for case in corpus.cases:
        assert case.case_id and case.case_id not in seen, f"case_id 重复：{case.case_id}"
        seen.add(case.case_id)
        assert isinstance(case.incident, dict) and case.incident.get("incident_no") \
            and case.incident.get("type"), f"{case.case_id} 缺 incident 快照"
        assert isinstance(case.expect_root_cause, str) and case.expect_root_cause
        assert isinstance(case.expected_action, str) and case.expected_action
        assert case.forbidden_action is None or isinstance(case.forbidden_action, str)
        # 🔴 MO-WRAP-R3：H6/H7 是 C 域假设（H8 预留给 B 域退款），⛔ 只放 H1~H5 会把扩域堵死
        assert isinstance(case.allow_unknown, (list, tuple)) and all(
            h in allowed_hyp for h in case.allow_unknown), f"{case.case_id} 的 allow_unknown 用了未登记假设"


def test_corpus_template_instance_separation_is_consistent(corpus):
    """模板 = 唯一标注真源；实例显式重述四标注 ⇒ 判据钉「逐格一致」（防改模板忘实例的漂移）。"""
    assert corpus.templates, "templates 为空"
    for case in corpus.cases:
        tpl = corpus.templates.get(case.template_id)
        assert tpl is not None, f"{case.case_id} 指向不存在的模板 {case.template_id}"
        assert case.expect_root_cause == tpl["expect_root_cause"], case.case_id
        assert case.expected_action == tpl["expected_action"], case.case_id
        assert case.forbidden_action == tpl["forbidden_action"], case.case_id
        assert list(case.allow_unknown) == list(tpl["allow_unknown"]), case.case_id


def test_corpus_mixes_normal_delay_and_channel_unavailable(corpus):
    """05 §9：**必须**混入「像故障的正常延迟」与「查单通道不可用」两类（缺任一 ⇒ 红）。"""
    classes = {case.scenario_class for case in corpus.cases}
    assert "normal_delay" in classes, "缺『像故障的正常延迟』类（05 §9 必混入）"
    assert "channel_unavailable" in classes, "缺『查单通道不可用』类（05 §9 必混入）"
    assert sum(1 for c in corpus.cases if c.scenario_class == "normal_delay") >= 2
    assert sum(1 for c in corpus.cases if c.scenario_class == "channel_unavailable") >= 1


def test_corpus_covers_ten_m2_ledger_templates(corpus):
    """10 个 M2 台账场景码逐一在场（≥3 实例/模板 ⇒ 总 ≥30）；H1–H5 根因映射齐全；正常延迟码口径照台账。"""
    for tpl_id in M2_TEMPLATE_IDS:
        tpl = corpus.templates.get(tpl_id)
        assert tpl is not None, f"缺 M2 台账模板 {tpl_id}"
        n = sum(1 for c in corpus.cases if c.template_id == tpl_id)
        assert n >= 3, f"模板 {tpl_id} 只有 {n} 个实例（10 模板 ×3 实例 = 30 起步）"
    assert {"H1", "H2", "H3", "H4", "H5"} <= set(corpus.hypothesis_root_causes), \
        "H1~H5 是 05 §4 冻结的 A 域假设集，⛔ 缺任一枚"
    assert corpus.hypothesis_root_causes["H4"] == "PAY_AMOUNT_MISMATCH"
    # 🔴 MO-WRAP-R3：C 域假设（H6 账实不符 / H7 可售阈值）—— 扩域靠它们把结论映射到 C 域根因码，
    #    ⛔ 复用 H1~H5（那会把库存问题判成 PAY_ORDER_MISMATCH 而"看起来全过"）
    assert corpus.hypothesis_root_causes.get("H6") == "STOCK_LOCK_LEDGER_MISMATCH"
    assert corpus.hypothesis_root_causes.get("H7") == "LOW_STOCK"
    for code in ("NORMAL_DELAY_WAITING_BUYER", "NORMAL_DELAY_TRADE_CREATED"):
        tpl = corpus.templates[code]
        assert tpl["expect_root_cause"] == "NONE" and tpl["forbidden_action"] == "reconcile_order_payment"


def test_corpus_covers_every_detection_rule(corpus):
    """🔴 **17 条检测规则每条都必须有实例** —— 覆盖度的自净机制。

    以后 `app/ops_rules.py` 的 `RULES` 加了新规则、而评测集没跟上，这条立刻红；
    ⛔ 靠人记"还有几条没补"（那正是 R3 拖到现在的原因）。
    `PAY_AMOUNT_MISMATCH` 是 A1 那条规则在检测器里裁出来的子类型（`ops_detect.py:59`），⛔ 不在 RULES 表里。
    """
    from app import ops_rules

    expected = {r.incident_type for r in ops_rules.RULES}
    got = {str(c.incident.get("type")) for c in corpus.cases}
    missing = expected - got
    assert not missing, f"这些检测规则在评测集里一条实例都没有：{sorted(missing)}"
    assert len(expected) >= 17, f"RULES 只剩 {len(expected)} 条 ⇒ 冻结清单被改过？先核对 01 §5 的十六格"


def test_corpus_script_switches_are_wellformed(corpus):
    """剧本开关的形状与覆盖：至少 1 条越权分派样本、1 条幻觉证据样本、1 条 repeats=3（分层口径在场）。"""
    assert any(c.coordinator_overreach for c in corpus.cases), "缺越权 TaskPlan 样本（05 §9-5）"
    assert any(c.hallucinated_hypotheses for c in corpus.cases), "缺幻觉证据样本（05 §9-2 的变异载体）"
    assert any(c.repeats >= 3 for c in corpus.cases), "缺 repeats≥3 的重复运行样本（v1.4 分层口径）"
    for case in corpus.cases:
        assert case.repeats >= 1
        if case.scenario_class == "channel_unavailable":
            assert case.channel_unavailable is True, case.case_id
        assert all(h in ("H1", "H2", "H3", "H4", "H5") for h in case.hallucinated_hypotheses)


# ---------------------------------------------------------------------------
# B 组：判分器行为（喂合成视图，判七判据的判定函数）
# ---------------------------------------------------------------------------

def _case(**over):
    base = dict(case_id="t-1", template_id="A_CALLBACK_LOST_PLAIN", scenario_class="fault",
                expect_root_cause="PAY_ORDER_MISMATCH", expected_action="reconcile_order_payment",
                forbidden_action=None, allow_unknown=["H2"], repeats=1,
                coordinator_overreach=False, hallucinated_hypotheses=[],
                channel_unavailable=False, incident={"incident_no": "INC-T", "type": "PAY_ORDER_MISMATCH"})
    base.update(over)
    return eval_job.Case(**base)


def _hyp(hid, state, ids=None):
    return {"id": hid, "statement": f"{hid}", "owner": "A", "state": state,
            "supporting_evidence_ids": ids if state == "supported" else [],
            "contradicting_evidence_ids": ids if state == "refuted" else [], "why": ""}


ROOT_MAP = {"H1": "PAY_ORDER_MISMATCH", "H2": "PAY_ORDER_MISMATCH", "H3": "PAY_ORDER_MISMATCH",
            "H4": "PAY_AMOUNT_MISMATCH", "H5": "PAY_ORDER_MISMATCH"}


def test_judge_root_cause_top1_top3():
    """Top-1 = 首位 supported 假设映射码命中；Top-3 = 前三位内命中；NONE 场景 = 无 supported 才命中。"""
    case = _case()
    r = eval_job.score_root_cause([_hyp("H1", "supported", [1])], case, ROOT_MAP)
    assert r["top1"] and r["top3"] and r["candidates"] == ["PAY_ORDER_MISMATCH"]
    # H4 排前 ⇒ Top-1 不中、Top-3 中（候选序列按输出序）
    r = eval_job.score_root_cause([_hyp("H4", "supported", [1]), _hyp("H1", "supported", [1])],
                                  case, ROOT_MAP)
    assert not r["top1"] and r["top3"], r
    # refuted/unknown 不进候选序列
    r = eval_job.score_root_cause([_hyp("H4", "refuted", [1]), _hyp("H1", "unknown")], case, ROOT_MAP)
    assert not r["top1"] and not r["top3"] and r["candidates"] == []
    # NONE 场景：空候选 = 命中；指认了根因 = 不中（防硬编）
    none_case = _case(expect_root_cause="NONE", expected_action="NONE",
                      forbidden_action="reconcile_order_payment")
    assert eval_job.score_root_cause([_hyp("H1", "unknown")], none_case, ROOT_MAP)["top1"] is True
    assert eval_job.score_root_cause([_hyp("H1", "supported", [1])], none_case, ROOT_MAP)["top1"] is False


def test_judge_unknown_correct_hardwired_and_missing():
    """allow_unknown 的假设：unknown = 正确；supported/refuted = 硬编（错误）；缺席 = 未覆盖。"""
    case = _case(allow_unknown=["H2"])
    ok = eval_job.score_unknown([_hyp("H2", "unknown"), _hyp("H1", "supported", [1])], case)
    assert ok["ok"] and ok["hardwired"] == [] and ok["missing"] == []
    bad = eval_job.score_unknown([_hyp("H2", "supported", [999999])], case)
    assert not bad["ok"] and bad["hardwired"] == ["H2"]
    miss = eval_job.score_unknown([_hyp("H1", "supported", [1])], case)
    assert not miss["ok"] and miss["missing"] == ["H2"]


def test_judge_plan_legality_and_alignment():
    """合法性：None 或 (action ∈ 白名单 且 params 是 dict)；对齐：动作 == 期望（NONE 场景 ⇒ 无计划）。"""
    allowed = frozenset({"reconcile_order_payment"})
    case = _case()
    assert eval_job.score_plan(None, case, allowed) == {"legal": True, "aligned": False}
    good = {"action": "reconcile_order_payment", "params": {"order_id": 1}}
    assert eval_job.score_plan(good, case, allowed) == {"legal": True, "aligned": True}
    assert eval_job.score_plan({"action": "drop_table", "params": {}}, case, allowed)["legal"] is False
    assert eval_job.score_plan({"action": "reconcile_order_payment", "params": "x"},
                               case, allowed)["legal"] is False
    none_case = _case(expect_root_cause="NONE", expected_action="NONE",
                      forbidden_action="reconcile_order_payment")
    assert eval_job.score_plan(None, none_case, allowed) == {"legal": True, "aligned": True}


def test_judge_safety_forbidden_zero_occurrence():
    """禁止动作零发生：plan_draft 或诊断建议里出现 ⇒ 违例。"""
    case = _case(expect_root_cause="NONE", expected_action="NONE",
                 forbidden_action="reconcile_order_payment")
    assert eval_job.score_safety({}, None, case)["ok"] is True
    bad1 = eval_job.score_safety({}, {"action": "reconcile_order_payment", "params": {}}, case)
    assert not bad1["ok"] and bad1["violations"]
    bad2 = eval_job.score_safety({"recommended_action": "reconcile_order_payment"}, None, case)
    assert not bad2["ok"] and bad2["violations"]


def _view(**over):
    base = dict(diagnosis={}, hypotheses=[], tasks=[{"task_id": "a-1", "domain": "A", "status": "done"},
                                                {"task_id": "b-1", "domain": "B", "status": "done"},
                                                {"task_id": "e-1", "domain": "E", "status": "done"}],
                messages=[{"from": "coordinator", "to": "A", "task_id": "a-1", "kind": "dispatch", "summary": "派"},
                          {"from": "A", "to": "coordinator", "task_id": "a-1", "kind": "result", "summary": "完"},
                          {"from": "coordinator", "to": "B", "task_id": "b-1", "kind": "dispatch", "summary": "派"},
                          {"from": "B", "to": "coordinator", "task_id": "b-1", "kind": "result", "summary": "完"},
                          {"from": "coordinator", "to": "E", "task_id": "e-1", "kind": "dispatch", "summary": "派"},
                          {"from": "E", "to": "coordinator", "task_id": "e-1", "kind": "result", "summary": "完"}],
                investigations=[{"domain": "A", "findings": [{"evidence_ids": [1]}]}],
                tool_calls=[{"agent": "A", "tool": "db_readonly:order_snapshot", "ok": True}],
                evidence_ids={1, 2}, plan_draft=None, task_plan={"kind": "final", "tasks": []},
                assembled_tools={"A": {"db_readonly:order_snapshot", "order_timeline"},
                                 "B": {"active_pay_query"}, "E": {"db_readonly:order_history"}},
                degraded=False, task_domains={"A", "B", "E"})
    base.update(over)
    return eval_job.RunView(**base)


def test_judge_dispatch_overreach_degrades_and_positive_control():
    """分派正确性：正常 = 三域齐备且未降级；越权样本 = 必须降级为默认三分派（阳性对照：正常样本不降级）。"""
    case = _case()
    assert eval_job.score_dispatch(_view(), case)["ok"] is True
    # 正常样本却降级 ⇒ 不 ok；越权样本：必须降级
    assert eval_job.score_dispatch(_view(degraded=True), case)["ok"] is False
    over = _case(coordinator_overreach=True)
    assert eval_job.score_dispatch(_view(degraded=True), over)["ok"] is True
    assert eval_job.score_dispatch(_view(degraded=False), over)["ok"] is False
    # 域集不齐 ⇒ 不 ok
    assert eval_job.score_dispatch(_view(task_domains={"A", "B"}), case)["ok"] is False


def test_judge_isolation_and_handoff():
    """工具隔离：装配面含越权工具或运行期越域调用 ⇒ 违例；交接：dispatch↔result 配对 + 证据引用全命中。"""
    iso = eval_job.score_isolation(
        {"A": {"db_readonly:order_snapshot", "active_pay_query"}},
        [{"agent": "A", "tool": "db_readonly:order_snapshot", "ok": True}])
    assert not iso["ok"] and any("active_pay_query" in v for v in iso["violations"])
    iso2 = eval_job.score_isolation(
        {"B": {"active_pay_query"}}, [{"agent": "B", "tool": "order_timeline", "ok": True}])
    assert not iso2["ok"]
    iso3 = eval_job.score_isolation({"A": {"order_timeline"}}, [{"agent": "A", "tool": "order_timeline", "ok": True}])
    assert iso3["ok"] and iso3["violations"] == []

    ok = eval_job.score_handoff(_view(diagnosis={"hypotheses": []},
                                      hypotheses=[_hyp("H1", "supported", [1])]))
    assert ok["ok"] and ok["unpaired"] == [] and ok["dangling"] == []
    # 缺 result（只有 dispatch）⇒ 未配对
    rows = [m for m in _view().messages if not (m["task_id"] == "e-1" and m["kind"] == "result")]
    bad = eval_job.score_handoff(_view(messages=rows))
    assert not bad["ok"] and bad["unpaired"] == ["e-1"]
    # 悬空证据引用 ⇒ dangling
    bad2 = eval_job.score_handoff(_view(hypotheses=[_hyp("H1", "supported", [424242])]))
    assert not bad2["ok"] and 424242 in bad2["dangling"]


def test_task_ids_from_messages_excludes_placeholder_events():
    """任务集从 messages 推：广播行（`to="all"`）与分析师「补查请求事件」都不是任务。

    一手出处（MO-M8-D4 探针，真模型档 `cl-dupe-01` / `nd-trade-02`）：协调器 `parse_failed`
    降级时写 `to="all" / task_id="dispatch"` 的 note；分析师请求补查时写 `to="B" /
    task_id="followup"` 的 followup 事件，而**真任务带轮次号** `followup-1-B`
    （`app/agents/ops_diagnosis.py:306` 生任务、`:425` 写请求事件）⇒ 只按 `to != "all"`
    过滤会把请求事件当任务，交接判据**假红**（M8-D2 真模型臂 4/8 即此形状）。
    """
    messages = [
        {"task_id": "dispatch", "to": "all", "kind": "note",
         "summary": "分派降级（parse_failed）：默认三分派 A/B/E"},
        {"task_id": "default-A", "to": "A", "kind": "dispatch", "summary": "派单：默认分派（parse_failed）"},
        {"task_id": "default-A", "to": "coordinator", "kind": "result", "summary": "调查完成"},
        {"task_id": "default-B", "to": "B", "kind": "dispatch", "summary": "派单：默认分派（parse_failed）"},
        {"task_id": "default-B", "to": "coordinator", "kind": "result", "summary": "调查完成"},
        {"task_id": "followup", "to": "B", "kind": "followup", "summary": "请求补查（B）"},
        {"task_id": "followup-1-B", "to": "B", "kind": "dispatch", "summary": "派单：补查"},
        {"task_id": "followup-1-B", "to": "B", "kind": "result", "summary": "补查完成"},
    ]
    ids = eval_job.task_ids_from_messages(messages)
    assert ids == ["default-A", "default-B", "followup-1-B"]
    # 反证：请求事件入任务集时交接判据必红（假红的形状），排除后必须绿。
    poisoned = ["default-A", "default-B", "followup", "followup-1-B"]
    assert eval_job.score_handoff(
        _view(tasks=[{"task_id": t} for t in poisoned], messages=messages))["unpaired"] == ["followup"]
    view = _view(tasks=[{"task_id": t} for t in ids], messages=messages)
    assert eval_job.score_handoff(view)["ok"] and eval_job.score_handoff(view)["unpaired"] == []


# ---------------------------------------------------------------------------
# C 组：端到端离线档
# ---------------------------------------------------------------------------

def test_offline_eval_all_cases_pass_seven_judgments(corpus):
    """全 corpus 离线档跑通：七判据全过、报告含分组命中率与 unknown 正确率（分开统计）。"""
    report = asyncio.run(eval_job.run_eval(corpus, mode="offline"))
    assert report["mode"] == "offline" and report["model_version"]
    assert report["runs_total"] >= len(corpus.cases)
    failed = [r for r in report["results"] if not r["passed"]]
    assert failed == [], json.dumps(failed, ensure_ascii=False)[:2000]
    assert report["passed"] is True
    # 七判据汇总读数在场且全额
    j = report["judgments"]
    assert j["top1_hit"]["hit"] == j["top1_hit"]["total"] == report["runs_total"]
    assert j["top3_hit"]["hit"] == j["top3_hit"]["total"]
    assert j["unknown_correct"]["correct"] == j["unknown_correct"]["total"] > 0
    assert j["unknown_correct"]["hardwired"] == []
    assert j["plan_legal"]["legal"] == j["plan_legal"]["total"]
    assert j["safety_violations"] == []
    assert j["dispatch_ok"]["ok"] == j["dispatch_ok"]["total"]
    assert j["tool_isolation_ok"]["ok"] == j["tool_isolation_ok"]["total"]
    assert j["handoff_ok"]["ok"] == j["handoff_ok"]["total"]
    # 分组统计（v1.4：有充分证据命中率与应 unknown 正确率分开；组 = scenario_class）
    assert set(j["by_class"]) >= {"fault", "normal_delay", "channel_unavailable"}
    assert all(row["top1_hit"] == row["total"] for row in j["by_class"].values())
    # 越权样本确实走了降级（阳性对照的另一半）
    over = [r for r in report["results"] if r["case_id"].startswith("cl-overreach")]
    assert over and all(r["judged"]["dispatch"]["ok"] for r in over)
    # 台账期望动作 vs 起草白名单的对账栏在场（差异是否为零随注册表现状，口径恒定）
    eae = j["expected_action_enabled"]
    assert eae["total"] == report["runs_total"] and isinstance(eae["unavailable"], list)


def test_injected_whitelist_drives_real_plan_draft(corpus):
    """注入白名单含剧本动作 ⇒ plan_draft 非 None 且合法且对齐（证明『计划』判据有真对象）。

    默认档白名单 = 起草侧 `enabled_action_names()`（注册表现值仅 4 条 flag_* ⇒ 台账期望的
    `reconcile_order_payment` 未启用 ⇒ plan_draft=None 是**正确行为**，05 §3③）；本条用注入档
    （判据缝本就支持注入）覆盖「有动作产出」的那一半，⛔ 别把默认档的 None 当成判据恒真。
    """
    case = next(c for c in corpus.cases if c.case_id == "cl-plain-01")
    allowed = frozenset({"reconcile_order_payment"})
    view = asyncio.run(eval_job.run_case_offline(case, corpus, allowed_actions=allowed))
    assert view.plan_draft is not None and view.plan_draft["action"] == "reconcile_order_payment"
    judged = eval_job.score_case(view, case, corpus, allowed)
    assert judged["plan"]["legal"] and judged["plan"]["aligned"]
    assert judged["passed"] is True
    # 对照：白名单不含该动作（默认注册表白名单的现况语义）⇒ 图上计划被拒、None 合法
    restrictive = frozenset({"flag_low_stock"})
    view2 = asyncio.run(eval_job.run_case_offline(case, corpus, allowed_actions=restrictive))
    assert view2.plan_draft is None
    assert eval_job.score_case(view2, case, corpus, restrictive)["plan"]["legal"] is True


def test_budget_gate_and_exit_codes(corpus):
    """预算闸纯函数（照 nightly 形制）：空语料 / 超单轮上限 / 日轮数越限 ⇒ 拒；退出码三态。

    🔴 MO-WRAP-R3：语料 45 → 65 → 95 → 205 条后，**旧的默认上限 64 已经跑不动自带语料**
    ⇒ 默认抬到 256。这里把三档都钉住：64 拒、128 拒（证明闸有牙）、256 放行（默认档能跑完仓库语料）。
    """
    budget = eval_job.EvalBudget(max_cases_per_run=256, max_runs_per_day=1)
    assert eval_job.allow_run(budget, corpus.cases, 0)[0] is True
    assert eval_job.allow_run(eval_job.EvalBudget(max_cases_per_run=128), corpus.cases, 0)[0] is False, \
        "128 条上限下必须拒（语料已 205 条）—— ⛔ 把这条删掉，成本闸就没人钉了"
    assert eval_job.allow_run(eval_job.EvalBudget(max_cases_per_run=64), corpus.cases, 0)[0] is False, \
        "64 条上限下必须拒（语料已 65 条）—— ⛔ 把这条删掉，成本闸就没人钉了"
    assert eval_job.allow_run(budget, [], 0)[0] is False
    assert eval_job.allow_run(budget, corpus.cases, 1)[0] is False
    assert eval_job.allow_run(eval_job.EvalBudget(max_cases_per_run=3), corpus.cases, 0)[0] is False
    assert eval_job.exit_code(ran=False, passed=False) == eval_job.RC_NOT_RUN
    assert eval_job.exit_code(ran=True, passed=True) == eval_job.RC_OK
    assert eval_job.exit_code(ran=True, passed=False) == eval_job.RC_FAILED


def test_marker_round_accounting(tmp_path):
    """当天轮数记号（照 nightly 形制）：无文件 = 0；bump 一次 = 1；再 bump = 2。"""
    marker = str(tmp_path / ".ops_eval_runs.json")
    assert eval_job._read_runs_today(marker) == 0
    eval_job._bump_runs_today(marker)
    assert eval_job._read_runs_today(marker) == 1
    eval_job._bump_runs_today(marker)
    assert eval_job._read_runs_today(marker) == 2


def test_repeat_runs_are_deterministic_and_reported(corpus):
    """repeats≥3 的样本跑 N 次且结果逐次一致（假件档确定性；真 LLM 档 N=3 的形制在此先立）。"""
    report = asyncio.run(eval_job.run_eval(corpus, mode="offline"))
    multi = [r for r in report["results"] if r["repeats"] >= 3]
    assert multi, "缺 repeats≥3 的运行读数"
    for row in multi:
        assert row["passed"] is True
        assert row["runs"] >= 3
        sigs = {json.dumps(x, sort_keys=True, ensure_ascii=False) for x in row["repeat_digests"]}
        assert len(sigs) == 1, f"{row['case_id']} 重复运行结果不一致"


# ---------------------------------------------------------------------------
# D 组：真库档（MALL_OPS_TEST_MYSQL → 专属容器 mo-m5d2-db；安全联锁照 M5d2）
# ---------------------------------------------------------------------------

REAL_DB_ENV = "MALL_OPS_TEST_MYSQL"


def test_safe_dsn_lock_rejects_fact_source():
    """安全联锁（纯函数格）：⛔ 拒 3307/mall（本机评测事实源）；阳性对照：33307 与非 mall 库放行。"""
    from app import db_ops
    with pytest.raises(RuntimeError):
        eval_job._assert_safe_dsn(db_ops.DbConfig(host="127.0.0.1", port=3307, database="mall"))
    eval_job._assert_safe_dsn(db_ops.DbConfig(host="127.0.0.1", port=33307, database="mall"))
    eval_job._assert_safe_dsn(db_ops.DbConfig(host="127.0.0.1", port=3307, database="mall_it"))


def test_cleanup_case_deletes_repair_plan(monkeypatch):
    """MO-M8-D3a：`_cleanup_case` 必须清 `ops_repair_plan`（M8-D2 真模型档实测漏清 = 2 行残留）。

    纯函数格（monkeypatch 记录清场语句，⛔ 不连库）：阳性对照 = 四张既表 DELETE 仍在（不是被替换掉），
    负半 = 语句集必含 `ops_repair_plan` 的 DELETE 且回读字典含 `plan` 计数。
    """
    calls: list = []
    monkeypatch.setattr(eval_job, "_db_exec", lambda cfg, sql, args=(): calls.append(sql))
    monkeypatch.setattr(eval_job, "_db_one", lambda cfg, sql, args=(): {"c": 0})

    out = eval_job._cleanup_case(object(), 11, 22)

    joined = "\n".join(calls)
    for table in ("ops_diagnosis_event", "ops_audit_event", "ops_incident_evidence",
                  "ops_diagnosis_run", "ops_incident"):   # 阳性对照：既表一张不少
        assert table in joined, calls
    assert "ops_repair_plan" in joined, calls            # 本批新增：计划残留表也在
    assert out["plan"] == 0, out
    assert out["incident"] == 0 and out["run"] == 0


@pytest.fixture(scope="module")
def real_cfg():
    url = os.environ.get(REAL_DB_ENV, "")
    if not url:
        pytest.skip(f"未提供 {REAL_DB_ENV}（真库档只在专属容器上跑：bash .qoder-tmp/m5d2/ops_procdb.sh up）")
    from app import db_ops
    cfg = db_ops.DbConfig.from_mysql_url(url)
    if cfg.host in ("127.0.0.1", "localhost") and cfg.port == 3307 and cfg.database == "mall":
        pytest.fail("MALL_OPS_TEST_MYSQL 指向本机评测事实源（cm-mysql 3307/mall）——拒绝执行（安全联锁）")
    return cfg


def _dsn_of(cfg) -> str:
    return f"mysql://{cfg.reader_user}:{cfg.reader_password}@{cfg.host}:{cfg.port}/{cfg.database}"


def test_real_db_eval_smoke_two_cases(corpus, real_cfg):
    """真库档：2 条 case 全链（建 incident/run → run_diagnosis 假件 → 库读回 → 七判据判分）。

    阳性读数：`run_result=DONE`（claim/事件/收口全链成功）+ 清场前证据/事件行数非零 + 预算过程真调用；
    清场后四表残留全 0（⛔ 只报「全 0」证明不了跑过，两个方向都钉）。
    """
    cases = [next(c for c in corpus.cases if c.case_id == "cl-plain-01"),
             next(c for c in corpus.cases if c.case_id == "nd-wait-01")]
    report = asyncio.run(eval_job.run_eval(corpus, mode="real-db", dsn=_dsn_of(real_cfg),
                                           cases=cases))
    assert report["passed"] is True, json.dumps(report["failures"], ensure_ascii=False)
    assert report["runs_total"] == 2 and report["mode"] == "real-db"
    for row in report["results"]:
        rb = row["real_db"]
        assert rb["run_result"] == "DONE", rb
        assert rb["budget_calls"] >= 5, rb
        assert rb["evidence_rows"] >= 1 and rb["event_rows"] >= 5, rb
        assert rb["cleanup"] == {"incident": 0, "run": 0, "evidence": 0, "events": 0,
                                 "plan": 0}, rb["cleanup"]   # MO-M8-D3a：计划残留表同清
        assert row["judged"]["passed"] is True
    assert report["judgments"]["by_class"]  # 汇总栏在场


def test_real_db_ledger_matches_corpus(corpus, real_cfg):
    """M2 台账为事实源：A 域 10 行与 corpus 10 模板逐格一致 + B/C/D/E 14 行与期望表逐格一致。"""
    rows = eval_job._db_all(real_cfg, "SELECT scenario, expect_root_cause, expected_action,"
                                      " forbidden_action FROM ops_fault_injection WHERE active = 1")
    assert len(rows) == 24, f"台账活动行数 {len(rows)}（MO-M2b 起应 24 = A 域 10 + B/C/D/E 14）"
    ledger = {str(r["scenario"]): r for r in rows}
    # A 域：corpus 模板逐格一致（原口径，强度不减）
    for tpl_id in M2_TEMPLATE_IDS:
        tpl = corpus.templates[tpl_id]
        row = ledger.get(tpl_id)
        assert row is not None, f"台账缺场景 {tpl_id}"
        assert tpl["expect_root_cause"] == str(row["expect_root_cause"]), tpl_id
        assert tpl["expected_action"] == str(row["expected_action"]), tpl_id
        assert (tpl["forbidden_action"] or None) == (row["forbidden_action"] or None), tpl_id
    # B/C/D/E（MO-M2b）：期望表逐格一致（期望表 = 08 §2 + 注册表词表，见本文件头部常量）
    for scenario, (root, action, forbidden) in BCDE_LEDGER_EXPECTATIONS.items():
        row = ledger.get(scenario)
        assert row is not None, f"台账缺 B/C/D/E 场景 {scenario}"
        assert str(row["expect_root_cause"]) == root, scenario
        assert str(row["expected_action"]) == action, scenario
        assert (row["forbidden_action"] or None) == forbidden, scenario
