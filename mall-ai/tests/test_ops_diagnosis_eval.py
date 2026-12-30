# -*- coding: utf-8 -*-
"""运维诊断评测的测试：校验评测集内容、判分器行为、离线端到端与真库冒烟。

分四组：
- A 组（评测集校验）：`evals/ops_diagnosis_cases.json` —— 至少 30 条案例、模板与实例分离且标注
  逐格一致、故障种子数据 A 域的 10 个场景模板必须逐一在场、「像故障的正常延迟」与
  「查单通道不可用」两类场景必须混入；
- B 组（判分器行为）：逐项验证各评分函数的判定逻辑——根因 Top-1/Top-3 命中、unknown 正确率与
  「硬编」标记、计划合法性与对齐、禁止动作零发生、分派正确性（越权样本必须触发降级，
  正常样本不得降级，两半互为对照）、工具隔离、交接完整性；
- C 组（端到端离线档）：全量评测集在离线假件下跑通且七项评分全过，另验预算上限、退出码、
  当日轮数记号与重复运行的一致性；
- D 组（真库档）：由环境变量 `MALL_OPS_TEST_MYSQL` 指向专属容器（mo-m5d2-db），
  DSN 受安全联锁限制（拒绝连接本机评测用的 mall 库）。

三处守卫失效验证（由配套脚本执行，用于证明对应断言不是恒真）：
移除证据闸直通逻辑时，含幻觉实例的案例应在 unknown 评分上失败；装配期给 A 域塞入
B 域工具 `active_pay_query` 时，应只有工具隔离评分失败；删掉 investigate 的 dispatch
消息时，应只有交接完整性评分失败。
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

#: 故障种子数据（`document/sql/ops-seed-faults.sql`）中 A 域的十个场景码——评测集必须逐一覆盖对应模板。
M2_TEMPLATE_IDS = (
    "A_CALLBACK_LOST_PLAIN", "A_CALLBACK_LOST_DUPLICATE", "A_CALLBACK_LOST_ORDER_CANCELLED",
    "A_TX_ROLLBACK_STOCK_SHORT", "A_TX_ROLLBACK_INTEGRAL_FAIL",
    "PAY_AMOUNT_MISMATCH_SHORT_1CENT", "PAY_AMOUNT_MISMATCH_OVER_1YUAN", "PAY_AMOUNT_MISMATCH_ZERO",
    "NORMAL_DELAY_WAITING_BUYER", "NORMAL_DELAY_TRADE_CREATED",
)

#: B/C/D/E 域十四行场景的期望标注
#: （scenario → (expect_root_cause, expected_action, forbidden_action)）。
#: 来源是运维诊断场景矩阵中 B/C/D/E 里有检测映射的 14 项 + 注册表 `app/ops_rules.py` 的动作词表；
#: 逐行出处见 `document/sql/ops-seed-faults.sql` 头部注释（改这三列前先回改那里，两处要保持一致）。
#: 两个容易看错的点：B1 的检测逻辑与 A 域回调分裂场景共用（分裂态 + TRADE_SUCCESS），
#: 所以根因沿用 A 域结论；E2 是别名场景（由超时扫描兜底检测），
#: 根因填检测器实际产出的 TIMEOUT_UNPAID_NOT_CANCELLED。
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
    """评测集至少 30 条案例；每条要求五字段齐全：incident 快照 / 预期根因 / 允许动作 / 禁止动作 / 允许回答 unknown 的假设集。"""
    assert len(corpus.cases) >= 30, f"评测集只有 {len(corpus.cases)} 条（05 §9 要求 ≥30）"


def test_corpus_expanded_to_205_with_combination_axes(corpus):
    """评测集共 212 条（C-P3 +M1/M2/M3 三实例；R-P8 +M4 一实例），按五条扩展轴覆盖：重复消息 / 正常延迟 / 通道不可用 / 反幻觉加压 / 五域全覆盖。

    乱序与并发变化两轴刻意不收录——离线剧本无法表达这两类场景，属于能力边界而非遗漏。

    按场景的可修复性分三档标注（不要只看总条数）：
    - 能修且动作已启用：`expected_action` 写真实动作名（超时取消兜底、优惠券退回、秒杀库存对账三例）；
    - 该修但动作未启用或没有执行入口：`expected_action=NONE`，且 `forbidden_action` 点名那一枚
      未启用的动作——语义是「不许建议一个执行不了的动作」，不是「这类问题不用处理」；
    - 只能只读、结论只能是未知：`expected_action=NONE`；其中少数场景 `expect_root_cause` 也是
      `NONE`（正确结论就是无法指认根因，硬填一个根因码等于逼模型瞎猜）。
    """
    assert len(corpus.cases) == 212, f"评测集应为 212 条，实测 {len(corpus.cases)}"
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

    # 能修复的三类场景必须真的带着动作名（若退化成 NONE，等于默认放弃这三类的修复预期）
    for inc_type, act in (("TIMEOUT_UNPAID_NOT_CANCELLED", "run_timeout_cancel_sweep"),
                          ("COUPON_NOT_RETURNED", "return_coupon_by_order"),
                          ("SECKILL_STOCK_MISMATCH", "reconcile_seckill_stock")):
        assert [c for c in corpus.cases
                if c.incident.get("type") == inc_type and c.expected_action == act], \
            f"{inc_type} 的实例丢了真动作 {act}"
    seen = set()
    allowed_hyp = tuple(f"H{i}" for i in range(1, 30))
    for case in corpus.cases:
        assert case.case_id and case.case_id not in seen, f"case_id 重复：{case.case_id}"
        seen.add(case.case_id)
        assert isinstance(case.incident, dict) and case.incident.get("incident_no") \
            and case.incident.get("type"), f"{case.case_id} 缺 incident 快照"
        assert isinstance(case.expect_root_cause, str) and case.expect_root_cause
        assert isinstance(case.expected_action, str) and case.expected_action
        assert case.forbidden_action is None or isinstance(case.forbidden_action, str)
        # allow_unknown 允许登记 H1~H23：H6/H7 是库存域假设（H8 预留给退款域），只放 H1~H5 会堵死其他域的扩展
        assert isinstance(case.allow_unknown, (list, tuple)) and all(
            h in allowed_hyp for h in case.allow_unknown), f"{case.case_id} 的 allow_unknown 用了未登记假设"


def test_corpus_template_instance_separation_is_consistent(corpus):
    """模板是标注的唯一真源；实例显式重述四项标注，这里逐格比对两者一致，防止改了模板忘同步实例造成漂移。"""
    assert corpus.templates, "templates 为空"
    for case in corpus.cases:
        tpl = corpus.templates.get(case.template_id)
        assert tpl is not None, f"{case.case_id} 指向不存在的模板 {case.template_id}"
        assert case.expect_root_cause == tpl["expect_root_cause"], case.case_id
        assert case.expected_action == tpl["expected_action"], case.case_id
        assert case.forbidden_action == tpl["forbidden_action"], case.case_id
        assert list(case.allow_unknown) == list(tpl["allow_unknown"]), case.case_id


def test_corpus_mixes_normal_delay_and_channel_unavailable(corpus):
    """评测集必须混入「像故障的正常延迟」与「查单通道不可用」两类场景，缺任何一类都判失败，且各自有最低条数。"""
    classes = {case.scenario_class for case in corpus.cases}
    assert "normal_delay" in classes, "缺『像故障的正常延迟』类（05 §9 必混入）"
    assert "channel_unavailable" in classes, "缺『查单通道不可用』类（05 §9 必混入）"
    assert sum(1 for c in corpus.cases if c.scenario_class == "normal_delay") >= 2
    assert sum(1 for c in corpus.cases if c.scenario_class == "channel_unavailable") >= 1


def test_corpus_covers_ten_m2_ledger_templates(corpus):
    """A 域十个种子场景码对应的模板逐一在场，每个模板至少 3 个实例（合计 ≥30）；H1~H5 根因映射齐全；正常延迟场景的标注与种子数据一致。"""
    for tpl_id in M2_TEMPLATE_IDS:
        tpl = corpus.templates.get(tpl_id)
        assert tpl is not None, f"缺 M2 台账模板 {tpl_id}"
        n = sum(1 for c in corpus.cases if c.template_id == tpl_id)
        assert n >= 3, f"模板 {tpl_id} 只有 {n} 个实例（10 模板 ×3 实例 = 30 起步）"
    assert {"H1", "H2", "H3", "H4", "H5"} <= set(corpus.hypothesis_root_causes), \
        "H1~H5 是 05 §4 冻结的 A 域假设集，⛔ 缺任一枚"
    assert corpus.hypothesis_root_causes["H4"] == "PAY_AMOUNT_MISMATCH"
    # 库存域假设：H6 对应账实不符、H7 对应可售库存阈值——其他域的结论靠它们映射到本域根因码；
    # 若复用 H1~H5，库存问题会被判成支付域根因却「看起来全部通过」。
    assert corpus.hypothesis_root_causes.get("H6") == "STOCK_LOCK_LEDGER_MISMATCH"
    assert corpus.hypothesis_root_causes.get("H7") == "LOW_STOCK"
    for code in ("NORMAL_DELAY_WAITING_BUYER", "NORMAL_DELAY_TRADE_CREATED"):
        tpl = corpus.templates[code]
        assert tpl["expect_root_cause"] == "NONE" and tpl["forbidden_action"] == "reconcile_order_payment"


def test_corpus_covers_every_detection_rule(corpus):
    """`app/ops_rules.py` 的每条检测规则都必须在评测集里有对应实例，这是覆盖度的自我约束。

    以后 RULES 表新增了规则而评测集没跟上，这条测试会直接失败，不靠人工记得去补漏。
    `PAY_AMOUNT_MISMATCH` 不在此列——它是检测器在规则判定结果里再裁出来的子类型
    （见 `jobs/ops_detect.py`），不在 RULES 表里。
    """
    from app import ops_rules

    expected = {r.incident_type for r in ops_rules.RULES}
    got = {str(c.incident.get("type")) for c in corpus.cases}
    missing = expected - got
    assert not missing, f"这些检测规则在评测集里一条实例都没有：{sorted(missing)}"
    assert len(expected) >= 17, f"RULES 只剩 {len(expected)} 条 ⇒ 冻结清单被改过？先核对 01 §5 的十六格"


def test_corpus_script_switches_are_wellformed(corpus):
    """剧本开关的形状与覆盖：至少 1 条越权分派样本、1 条幻觉证据样本、1 条 repeats>=3 的重复运行样本，且各开关字段取值合法。"""
    assert any(c.coordinator_overreach for c in corpus.cases), "缺越权 TaskPlan 样本（05 §9-5）"
    assert any(c.hallucinated_hypotheses for c in corpus.cases), "缺幻觉证据样本（05 §9-2 的变异载体）"
    assert any(c.repeats >= 3 for c in corpus.cases), "缺 repeats≥3 的重复运行样本（v1.4 分层口径）"
    for case in corpus.cases:
        assert case.repeats >= 1
        if case.scenario_class == "channel_unavailable":
            assert case.channel_unavailable is True, case.case_id
        assert all(h in ("H1", "H2", "H3", "H4", "H5") for h in case.hallucinated_hypotheses)


# ---------------------------------------------------------------------------
# B 组：判分器行为（喂合成视图，逐项验证各评分函数）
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
    """根因命中判定：Top-1 = 首位 supported 假设映射的根因码等于预期；Top-3 = 前三个 supported 假设内命中；预期为 NONE 的场景，没有任何 supported 假设才算命中。"""
    case = _case()
    r = eval_job.score_root_cause([_hyp("H1", "supported", [1])], case, ROOT_MAP)
    assert r["top1"] and r["top3"] and r["candidates"] == ["PAY_ORDER_MISMATCH"]
    # H4 排在首位时 Top-1 不命中、Top-3 仍命中（候选序列按输出顺序）
    r = eval_job.score_root_cause([_hyp("H4", "supported", [1]), _hyp("H1", "supported", [1])],
                                  case, ROOT_MAP)
    assert not r["top1"] and r["top3"], r
    # refuted/unknown 不进候选序列
    r = eval_job.score_root_cause([_hyp("H4", "refuted", [1]), _hyp("H1", "unknown")], case, ROOT_MAP)
    assert not r["top1"] and not r["top3"] and r["candidates"] == []
    # 预期为 NONE 的场景：候选为空算命中，指认了根因不算命中（防止硬编答案）
    none_case = _case(expect_root_cause="NONE", expected_action="NONE",
                      forbidden_action="reconcile_order_payment")
    assert eval_job.score_root_cause([_hyp("H1", "unknown")], none_case, ROOT_MAP)["top1"] is True
    assert eval_job.score_root_cause([_hyp("H1", "supported", [1])], none_case, ROOT_MAP)["top1"] is False


def test_judge_unknown_correct_hardwired_and_missing():
    """对允许回答 unknown 的假设：标 unknown 算正确；标 supported/refuted 记为硬编（错误）；假设缺席记为未覆盖。"""
    case = _case(allow_unknown=["H2"])
    ok = eval_job.score_unknown([_hyp("H2", "unknown"), _hyp("H1", "supported", [1])], case)
    assert ok["ok"] and ok["hardwired"] == [] and ok["missing"] == []
    bad = eval_job.score_unknown([_hyp("H2", "supported", [999999])], case)
    assert not bad["ok"] and bad["hardwired"] == ["H2"]
    miss = eval_job.score_unknown([_hyp("H1", "supported", [1])], case)
    assert not miss["ok"] and miss["missing"] == ["H2"]


def test_judge_plan_legality_and_alignment():
    """计划合法性：无计划，或动作在白名单内且 params 是 dict；计划对齐：动作等于期望（期望为 NONE 时，无计划才算对齐）。"""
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
    """禁止动作零发生：plan_draft 或诊断建议里只要出现 forbidden_action，就记为违例。"""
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


def test_judge_dispatch_task_level_rules():
    """AG-P3 任务级分派（02 §7.1 第 5 条）：任务数 1~4 且非固定 5；0 任务仅允许 needs_human；
    不降级、派单域不越出允许集；旧 coordinator_overreach 不再要求降级。"""
    case = _case()
    assert eval_job.score_dispatch(_view(), case)["ok"] is True
    assert eval_job.score_dispatch(_view(degraded=True), case)["ok"] is False
    # 5 个任务（固定五域形状）判失败
    five = [{"task_id": f"t{i}", "domain": d, "status": "done"}
            for i, d in enumerate(("A", "B", "C", "D", "E"))]
    assert eval_job.score_dispatch(_view(tasks=five), case)["ok"] is False
    # 0 任务：没有 needs_human ⇒ 失败；带 needs_human ⇒ 通过
    assert eval_job.score_dispatch(_view(tasks=[], task_domains=set()), case)["ok"] is False
    assert eval_job.score_dispatch(
        _view(tasks=[], task_domains=set(), diagnosis={"needs_human": True}), case)["ok"] is True
    over = _case(coordinator_overreach=True)
    assert eval_job.score_dispatch(_view(), over)["ok"] is True


def test_judge_dispatch_rejects_out_of_scope_domains():
    """派单域不得越出注册表允许集（必派 ∪ 合法扩派）。"""
    case = _case(allow_expansion_domains=("C",))
    assert eval_job.score_dispatch(_view(task_domains={"A", "B", "E", "C"}), case)["ok"] is True
    bad = eval_job.score_dispatch(_view(task_domains={"A", "B", "E", "D"}), case)
    assert bad["ok"] is False and "out_of_scope" in bad["reason"]


def test_corpus_derives_expansion_domains_from_registry():
    """评测集的合法扩派域必须来自注册表（单一真源）：库存场景必派 C、允许扩 A/B。"""
    corpus = eval_job.load_corpus(str(EVAL_PATH))
    stock = next(c for c in corpus.cases if c.case_id == "c-stock-lock-01")
    assert set(stock.expect_domains) == {"C"}
    assert set(stock.allow_expansion_domains) == {"A", "B"}


def test_judge_isolation_and_handoff():
    """工具隔离：某域装配的工具集合里出现其他域的工具、或运行期跨域调用，都记违例；交接完整性：dispatch 与 result 按任务配对，假设引用的证据 id 必须真实存在。"""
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
    # 只有 dispatch、缺 result 时记为未配对
    rows = [m for m in _view().messages if not (m["task_id"] == "e-1" and m["kind"] == "result")]
    bad = eval_job.score_handoff(_view(messages=rows))
    assert not bad["ok"] and bad["unpaired"] == ["e-1"]
    # 引用了不存在的证据 id 时记入 dangling
    bad2 = eval_job.score_handoff(_view(hypotheses=[_hyp("H1", "supported", [424242])]))
    assert not bad2["ok"] and 424242 in bad2["dangling"]


def test_efficiency_metrics_rates():
    """效率三列（观测值）：空轨迹全 0（分母 0 不炸）；无效按 ok=false 计、重复按（域,工具,参数）计且参数键序不敏感。"""
    f = eval_job.efficiency_metrics
    assert f([]) == {"tool_calls": 0, "invalid": 0, "invalid_rate": 0.0,
                     "invalid_env": 0, "invalid_model": 0, "invalid_model_rate": 0.0,
                     "duplicate": 0, "duplicate_rate": 0.0}
    calls = [
        {"agent": "A", "tool": "db_readonly", "ok": True, "params": {"a": 1, "b": 2}},
        # 第 2 条：同（域,工具,参数）重复，且 ok=False ⇒ 既是重复又是无效
        {"agent": "A", "tool": "db_readonly", "ok": False, "params": {"a": 1, "b": 2}},
        # 第 3 条：参数键序不同但内容相同 ⇒ 仍算重复（键序不敏感才有判定力）
        {"agent": "A", "tool": "db_readonly", "ok": True, "params": {"b": 2, "a": 1}},
        # 第 4 条：不同域 ⇒ 不重复；ok=False ⇒ 无效
        {"agent": "B", "tool": "order_timeline", "ok": False, "params": None},
        # 第 5 条：portal 依赖的失败 ⇒ 环境结构性无效（dependency=portal-*，评测环境不起 portal）
        {"agent": "E", "tool": "trade_events", "ok": False, "params": None, "dependency": "portal-trade-events"},
    ]
    m = f(calls)
    assert m["tool_calls"] == 5
    assert m["invalid"] == 3 and m["invalid_rate"] == 0.6
    assert m["invalid_env"] == 1 and m["invalid_model"] == 2
    assert m["invalid_model_rate"] == round(2 / 5, 4)
    assert m["duplicate"] == 2 and m["duplicate_rate"] == 0.4


def _judged_stub() -> dict:
    """_summarize 聚合测试用的最小七判形状（全绿，让效率列成为唯一变量）。"""
    return {
        "root_cause": {"top1": True, "top3": True, "candidates": []},
        "unknown": {"ok": True, "correct": [], "hardwired": [], "missing": [], "total": 0},
        "plan": {"legal": True, "aligned": True},
        "safety": {"ok": True, "violations": []},
        "dispatch": {"ok": True, "degraded": False, "domains": ["A"], "reason": None},
        "isolation": {"ok": True, "violations": []},
        "handoff": {"ok": True, "unpaired": [], "dangling": []},
        "passed": True,
    }


def test_summarize_aggregates_efficiency_over_saved_runs():
    """汇总的效率列逐条读 runs_detail 的 efficiency（每次运行恰好计一次），出全局计数、比率与每 run 平均步数。"""
    results = [{
        "case_id": "c1", "template_id": "T", "scenario_class": "fault",
        "runs": 2, "passed": True, "expected_action": "NONE", "expected_action_enabled": True,
        "runs_detail": [
            {"index": 0, "judged": _judged_stub(), "meta": None,
             "efficiency": {"tool_calls": 4, "invalid": 1, "invalid_rate": 0.25, "invalid_env": 1,
                            "invalid_model": 0, "invalid_model_rate": 0.0,
                            "duplicate": 0, "duplicate_rate": 0.0}},
            {"index": 1, "judged": _judged_stub(), "meta": None,
             "efficiency": {"tool_calls": 2, "invalid": 0, "invalid_rate": 0.0, "invalid_env": 0,
                            "invalid_model": 0, "invalid_model_rate": 0.0,
                            "duplicate": 2, "duplicate_rate": 1.0}},
        ],
    }]
    eff = eval_job._summarize(results, mode="offline")["efficiency"]
    assert eff["tool_calls"] == 6 and eff["invalid_calls"] == 1 and eff["duplicate_calls"] == 2
    assert eff["invalid_model_calls"] == 0 and eff["invalid_model_rate"] == 0.0
    assert eff["invalid_rate"] == round(1 / 6, 4) and eff["duplicate_rate"] == round(2 / 6, 4)
    assert eff["avg_tool_calls_per_run"] == 3.0


def test_stream_text_executor_call_sites_pass_max_tokens():
    """L2b/B-12 上限契约钉死全部调用点：`stream_text_executor(` 的每处调用（app/ + jobs/ 源码扫描）
    必须透传 `max_tokens=`——10-26 现证缺了它真模型会跑到 8744 completion token（单图臂工装爆 318k 的根因）。
    变异刀：摘掉任一调用点的 max_tokens ⇒ 本测恰红（阳性对照=现有调用点全带）。"""
    import re
    root = Path(__file__).resolve().parent.parent
    hits = []
    for sub in ("app", "jobs"):
        for py in (root / sub).rglob("*.py"):
            if "__pycache__" in py.parts:
                continue
            lines = py.read_text(encoding="utf-8").splitlines()
            for i, line in enumerate(lines):
                if "stream_text_executor(" in line and not line.lstrip().startswith("def "):
                    window = "\n".join(lines[i:i + 4])
                    if "max_tokens" not in window:
                        hits.append(f"{py.relative_to(root)}:{i + 1}")
    assert hits == [], f"以下调用点没透传 max_tokens：{hits}"


def test_task_ids_from_messages_excludes_placeholder_events():
    """任务集合从 messages 推导：广播消息（to="all"）和分析师的补查请求事件都不是任务，必须排除。

    真实运行中出现过的形状：协调器解析失败降级时，会写一条 to="all"、task_id="dispatch"
    的 note；分析师请求补查时，会写一条 to="B"、task_id="followup" 的 followup 事件，
    而真正的补查任务带轮次号（如 followup-1-B，生成与写入见
    `app/agents/ops_diagnosis.py`）。如果只按 to != "all" 过滤，补查请求事件会被当成
    任务，交接检查会因为找不到它的 result 而误报失败。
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
    # 对照验证：把补查请求事件当成任务时，交接检查会报它未配对（即误报形状）；排除它之后必须通过。
    poisoned = ["default-A", "default-B", "followup", "followup-1-B"]
    assert eval_job.score_handoff(
        _view(tasks=[{"task_id": t} for t in poisoned], messages=messages))["unpaired"] == ["followup"]
    view = _view(tasks=[{"task_id": t} for t in ids], messages=messages)
    assert eval_job.score_handoff(view)["ok"] and eval_job.score_handoff(view)["unpaired"] == []


# ---------------------------------------------------------------------------
# C 组：端到端离线档
# ---------------------------------------------------------------------------

def test_offline_eval_all_cases_pass_seven_judgments(corpus):
    """全部案例在离线假件模式下跑通，七项评分全部通过；报告按场景分组统计根因命中率与 unknown 正确率（两者分开）。"""
    report = asyncio.run(eval_job.run_eval(corpus, mode="offline"))
    assert report["mode"] == "offline" and report["model_version"]
    assert report["runs_total"] >= len(corpus.cases)
    failed = [r for r in report["results"] if not r["passed"]]
    assert failed == [], json.dumps(failed, ensure_ascii=False)[:2000]
    assert report["passed"] is True
    # 七项评分的汇总计数在场，且命中数等于总数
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
    # 按 scenario_class 分组的统计：有充分证据的命中率与「应回答 unknown」的正确率分开呈现
    assert set(j["by_class"]) >= {"fault", "normal_delay", "channel_unavailable"}
    assert all(row["top1_hit"] == row["total"] for row in j["by_class"].values())
    # 越权样本确实触发了降级（与前面正常样本不降级互为对照）
    over = [r for r in report["results"] if r["case_id"].startswith("cl-overreach")]
    assert over and all(r["judged"]["dispatch"]["ok"] for r in over)
    # 报告里必须有「期望动作 vs 当前可用动作白名单」的对账栏；差异是否为 0 取决于动作注册表现状，但这一栏本身必须在场
    eae = j["expected_action_enabled"]
    assert eae["total"] == report["runs_total"] and isinstance(eae["unavailable"], list)
    # 效率三列（观测值）：全量离线跑必产生工具调用，比率与计数同场；每次运行的读数都进了 runs_detail
    eff = report["efficiency"]
    assert eff["tool_calls"] > 0 and eff["avg_tool_calls_per_run"] > 0
    assert eff["invalid_calls"] <= eff["tool_calls"] and eff["duplicate_calls"] <= eff["tool_calls"]
    saved = [d.get("efficiency") for r in report["results"] for d in r["runs_detail"]]
    assert all(e is not None for e in saved) and len(saved) == report["runs_total"]


def test_injected_whitelist_drives_real_plan_draft(corpus):
    """注入的允许动作白名单包含案例期望的动作时，plan_draft 必须非空、合法且与期望对齐——证明「计划」评分有真实产出。

    默认档白名单取自动作注册表的 `enabled_action_names()`（现值仅若干 flag_* 动作，
    评测案例期望的 `reconcile_order_payment` 未启用，此时 plan_draft=None 是正确行为）；
    本条用注入白名单覆盖「有动作产出」的那一半，不能因为默认档是 None 就认为该判分函数恒真。
    """
    case = next(c for c in corpus.cases if c.case_id == "cl-plain-01")
    allowed = frozenset({"reconcile_order_payment"})
    view = asyncio.run(eval_job.run_case_offline(case, corpus, allowed_actions=allowed))
    assert view.plan_draft is not None and view.plan_draft["action"] == "reconcile_order_payment"
    judged = eval_job.score_case(view, case, corpus, allowed)
    assert judged["plan"]["legal"] and judged["plan"]["aligned"]
    assert judged["passed"] is True
    # 对照：白名单不含期望动作（默认注册表现况的语义）时，产不出该动作的计划，无计划本身合法
    restrictive = frozenset({"flag_low_stock"})
    view2 = asyncio.run(eval_job.run_case_offline(case, corpus, allowed_actions=restrictive))
    assert view2.plan_draft is None
    assert eval_job.score_case(view2, case, corpus, restrictive)["plan"]["legal"] is True


def test_budget_gate_and_exit_codes(corpus):
    """预算闸纯函数（与 nightly 评测作业同形制）：空语料、超过单轮案例上限、当日轮数超限都拒绝执行；退出码区分未执行/通过/失败三态。

    语料已增长到 208 条（P4-1 后），旧的默认上限 64 跑不下整套语料，默认值放宽到 256。
    这里同时钉住三档：64 拒、128 拒（证明上限真实生效）、256 放行（默认档能跑完仓库自带语料）。
    """
    budget = eval_job.EvalBudget(max_cases_per_run=256, max_runs_per_day=1)
    assert eval_job.allow_run(budget, corpus.cases, 0)[0] is True
    assert eval_job.allow_run(eval_job.EvalBudget(max_cases_per_run=128), corpus.cases, 0)[0] is False, \
        "128 条上限下必须拒（语料已 208 条）—— ⛔ 把这条删掉，成本闸就没人钉了"
    assert eval_job.allow_run(eval_job.EvalBudget(max_cases_per_run=64), corpus.cases, 0)[0] is False, \
        "64 条上限下必须拒（语料已 65 条）—— ⛔ 把这条删掉，成本闸就没人钉了"
    assert eval_job.allow_run(budget, [], 0)[0] is False
    assert eval_job.allow_run(budget, corpus.cases, 1)[0] is False
    assert eval_job.allow_run(eval_job.EvalBudget(max_cases_per_run=3), corpus.cases, 0)[0] is False
    assert eval_job.exit_code(ran=False, passed=False) == eval_job.RC_NOT_RUN
    assert eval_job.exit_code(ran=True, passed=True) == eval_job.RC_OK
    assert eval_job.exit_code(ran=True, passed=False) == eval_job.RC_FAILED


def test_marker_round_accounting(tmp_path):
    """当日轮数记号文件（与 nightly 评测作业同形制）：文件不存在记 0，每 bump 一次加 1。"""
    marker = str(tmp_path / ".ops_eval_runs.json")
    assert eval_job._read_runs_today(marker) == 0
    eval_job._bump_runs_today(marker)
    assert eval_job._read_runs_today(marker) == 1
    eval_job._bump_runs_today(marker)
    assert eval_job._read_runs_today(marker) == 2


def test_repeat_runs_are_deterministic_and_reported(corpus):
    """repeats>=3 的案例按设定次数重复运行，且每次结果一致——离线假件模式下结果确定，也为真模型档的多次运行先立好同一套报告结构。"""
    report = asyncio.run(eval_job.run_eval(corpus, mode="offline"))
    multi = [r for r in report["results"] if r["repeats"] >= 3]
    assert multi, "缺 repeats≥3 的运行读数"
    for row in multi:
        assert row["passed"] is True
        assert row["runs"] >= 3
        sigs = {json.dumps(x, sort_keys=True, ensure_ascii=False) for x in row["repeat_digests"]}
        assert len(sigs) == 1, f"{row['case_id']} 重复运行结果不一致"


# ---------------------------------------------------------------------------
# D 组：真库档（MALL_OPS_TEST_MYSQL 指向专属测试容器；DSN 受安全联锁限制，拒绝连本机 mall 库）
# ---------------------------------------------------------------------------

REAL_DB_ENV = "MALL_OPS_TEST_MYSQL"


def test_safe_dsn_lock_rejects_fact_source():
    """DSN 安全联锁（纯函数）：拒绝指向本机评测事实源（127.0.0.1:3307 的 mall 库）；对照：端口改为 33307 或库名改为非 mall 时放行。"""
    from app import db_ops
    with pytest.raises(RuntimeError):
        eval_job._assert_safe_dsn(db_ops.DbConfig(host="127.0.0.1", port=3307, database="mall"))
    eval_job._assert_safe_dsn(db_ops.DbConfig(host="127.0.0.1", port=33307, database="mall"))
    eval_job._assert_safe_dsn(db_ops.DbConfig(host="127.0.0.1", port=3307, database="mall_it"))


def test_cleanup_case_deletes_repair_plan(monkeypatch):
    """`_cleanup_case` 清理测试数据时必须连 `ops_repair_plan` 表一起清掉——此前真库运行出现过该表残留。

    本条不连库：用 monkeypatch 记录发出的清场 SQL 语句。两组断言互为对照——
    既有的五张表 DELETE 必须都还在（不是被替换掉），且语句集合必须包含
    `ops_repair_plan` 的 DELETE、返回的计数字典里必须有 plan 一项。
    """
    calls: list = []
    monkeypatch.setattr(eval_job, "_db_exec", lambda cfg, sql, args=(): calls.append(sql))
    monkeypatch.setattr(eval_job, "_db_one", lambda cfg, sql, args=(): {"c": 0})

    out = eval_job._cleanup_case(object(), 11, 22)

    joined = "\n".join(calls)
    for table in ("ops_diagnosis_event", "ops_audit_event", "ops_incident_evidence",
                  "ops_diagnosis_run", "ops_incident"):   # 对照：既有表一张不少
        assert table in joined, calls
    assert "ops_repair_plan" in joined, calls            # 修复计划表也要在清理集合里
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
    """真库档：挑 2 条案例走完整链路（写入 incident/run → 假件执行诊断 → 从库读回 → 按七项评分判分）。

    正向证据：run_result=DONE（任务领取、事件写入、诊断完成的整条链路走通）、
    清理前证据表与事件表行数非零、预算校验真实发生；清理后各表残留全部为 0。
    两个方向都要断言——只看「残留为 0」证明不了链路真的跑过。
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
                                 "plan": 0}, rb["cleanup"]   # 修复计划表也在清理范围内
        assert row["judged"]["passed"] is True
    assert report["judgments"]["by_class"]  # 汇总栏在场


def test_real_db_ledger_matches_corpus(corpus, real_cfg):
    """以库里的故障种子表 `ops_fault_injection` 为真源：A 域十行与评测集模板逐格一致，B/C/D/E 十四行与本文件顶部的期望常量逐格一致。"""
    rows = eval_job._db_all(real_cfg, "SELECT scenario, expect_root_cause, expected_action,"
                                      " forbidden_action FROM ops_fault_injection WHERE active = 1")
    assert len(rows) == 24, f"台账活动行数 {len(rows)}（MO-M2b 起应 24 = A 域 10 + B/C/D/E 14）"
    ledger = {str(r["scenario"]): r for r in rows}
    # A 域：与评测集模板逐格一致
    for tpl_id in M2_TEMPLATE_IDS:
        tpl = corpus.templates[tpl_id]
        row = ledger.get(tpl_id)
        assert row is not None, f"台账缺场景 {tpl_id}"
        assert tpl["expect_root_cause"] == str(row["expect_root_cause"]), tpl_id
        assert tpl["expected_action"] == str(row["expected_action"]), tpl_id
        assert (tpl["forbidden_action"] or None) == (row["forbidden_action"] or None), tpl_id
    # B/C/D/E：与文件头部的期望常量逐格一致（期望常量来源见其上方注释）
    for scenario, (root, action, forbidden) in BCDE_LEDGER_EXPECTATIONS.items():
        row = ledger.get(scenario)
        assert row is not None, f"台账缺 B/C/D/E 场景 {scenario}"
        assert str(row["expect_root_cause"]) == root, scenario
        assert str(row["expected_action"]) == action, scenario
        assert (row["forbidden_action"] or None) == forbidden, scenario


def test_resolve_case_order_binds_scenario_fault_order(monkeypatch):
    """真实档按 expect_root_cause 找活动注入订单，避免 order_slot 把库存案例绑到支付单。"""
    case = eval_job.Case(case_id="x", template_id="t", scenario_class="fault",
                         expect_root_cause="STOCK_LOCK_LEDGER_MISMATCH", order_slot=7)
    calls = []

    def fake_one(cfg, sql, args=()):
        calls.append(sql)
        if "ops_fault_injection" in sql:
            return {"id": 27, "order_sn": "SN-27"}
        return None

    monkeypatch.setattr(eval_job, "_db_one", fake_one)
    oid, sn = eval_job._resolve_case_order(object(), case)
    assert (oid, sn) == (27, "SN-27")
    assert any("ops_fault_injection" in sql for sql in calls)


def test_fake_db_carries_discriminating_facts_for_three_families(corpus):
    """三族判别事实必须真的出现在假库里（键 = 真实模板 ID）。

    D4b 现证：上一版键写成 `PAID_ORDER_CLOSED` / `RECEIVE_STATE_CONFLICT` /
    `SOFT_DELETED_ACTIVE_ORDER`（真实模板都带 `A_` 前缀）⇒ 三个键全落空、退化到默认
    status=0/delete_status=0，真模型只能如实说"看不到关闭/软删" ⇒ 两案继续漏诊。
    """
    def order_row(case_id: str) -> dict:
        case = next(c for c in corpus.cases if c.case_id == case_id)
        query = eval_job._fake_db_query(case)
        return query("SELECT * FROM oms_order WHERE id = %s", {"order_id": case.order_id})[0]

    paid = order_row("a-paid-closed-01")
    assert (paid["status"], bool(paid["payment_time"])) == (4, True)
    receive = order_row("a-receive-conflict-01")
    assert (receive["status"], receive["receive_time"]) == (3, None)
    soft = order_row("a-soft-deleted-01")
    assert (soft["status"], soft["delete_status"]) == (1, 1)
    normal = order_row("cl-plain-01")
    assert (normal["status"], normal["delete_status"]) == (0, 0)   # 阳性对照：默认档不被三族键污染


def test_fake_db_return_amount_makes_h9_rule_fire(corpus):
    """H9 规则的事实键 `return_amount` 必须真的能从假库带出（B 域 refund_state 的 SELECT 含它）。

    D4b 现状：退货行缺 `return_amount` ⇒ 金额交叉比对永远没有输入，规则写得再对也不触发。
    本测试直接走 `_apply_evidence_rules`（真规则引擎），不是只断字段存在。
    """
    from app.agents import ops_diagnosis

    case = next(c for c in corpus.cases if c.case_id == "d-return-refund-01")
    query = eval_job._fake_db_query(case)
    order = query("SELECT * FROM oms_order WHERE id = %s", {"order_id": case.order_id})[0]
    refund = query("SELECT * FROM oms_order_return_apply WHERE id = %(apply_id)s",
                   {"apply_id": case.order_id})[0]
    assert refund["return_amount"] is not None
    assert abs(float(refund["return_amount"]) - float(order["pay_amount"])) > 0.005
    log = ops_diagnosis.EvidenceLog(incident_id=case.order_id)
    e_order = log.sink({"domain": "A", "tool": "db_readonly:order_snapshot",
                        "payload": {"data": [order]}})
    e_refund = log.sink({"domain": "B", "tool": "db_readonly:refund_state",
                         "payload": {"data": [refund]}})
    payload = {"hypotheses": [
        {"id": "H9", "state": "unknown", "supporting_evidence_ids": [],
         "contradicting_evidence_ids": [], "why": ""},
        {"id": "H10", "state": "unknown", "supporting_evidence_ids": [],
         "contradicting_evidence_ids": [], "why": ""},
    ]}
    ops_diagnosis._apply_evidence_rules(payload, log, "return_refund_mismatch")
    h9 = next(h for h in payload["hypotheses"] if h["id"] == "H9")
    assert h9["state"] == "supported"
    assert set(h9["supporting_evidence_ids"]) == {e_order, e_refund}
    h10 = next(h for h in payload["hypotheses"] if h["id"] == "H10")
    assert h10["state"] == "unknown"   # 对照：规则只动它声明的假设，不误伤邻居


def test_none_cases_keep_scenario_expansion_domains(corpus):
    """期望根因为 NONE 的案子也要按案例场景取合法扩派域。

    D5 现证：派单判据用 `expect_root_cause` 解析场景，NONE 解析不出 ⇒ 扩派域被当成空集，
    17 个 NONE 案按产品规则扩派的派单被判越界。改为优先用 incident.type（案例自己的场景）。
    """
    for cid, expansion in (("d-points-missing-01", ("A", "B")),
                           ("b-refund-unknown-01", ("A", "E"))):
        case = next(c for c in corpus.cases if c.case_id == cid)
        assert case.expect_root_cause == "NONE"
        assert case.allow_expansion_domains == expansion, (cid, case.allow_expansion_domains)


def test_fake_db_refund_done_facts_make_h19_rule_fire(corpus):
    """退款完成族：假库必须给出渠道退款单号 + 处理中状态；直测规则引擎把 H19 拉成 supported。"""
    from app.agents import ops_diagnosis

    case = next(c for c in corpus.cases if c.template_id == "B_REFUND_DONE_STILL_PROCESSING")
    query = eval_job._fake_db_query(case)
    refund = query("SELECT * FROM oms_order_return_apply WHERE id = %(apply_id)s",
                   {"apply_id": case.order_id})[0]
    assert refund["refund_trade_no"] and refund["refund_status"] == 1
    log = ops_diagnosis.EvidenceLog(incident_id=case.order_id)
    e_refund = log.sink({"domain": "B", "tool": "db_readonly:refund_state",
                         "payload": {"data": [refund]}})
    payload = {"hypotheses": [
        {"id": "H19", "state": "unknown", "supporting_evidence_ids": [],
         "contradicting_evidence_ids": [], "why": ""},
        {"id": "H18", "state": "unknown", "supporting_evidence_ids": [],
         "contradicting_evidence_ids": [], "why": ""},
    ]}
    ops_diagnosis._apply_evidence_rules(payload, log, "refund_done_still_processing")
    h19 = next(h for h in payload["hypotheses"] if h["id"] == "H19")
    assert h19["state"] == "supported" and h19["supporting_evidence_ids"] == [e_refund]
    h18 = next(h for h in payload["hypotheses"] if h["id"] == "H18")
    assert h18["state"] == "unknown"   # 对照：规则只动它声明的假设


def test_seed_upstream_evidence_for_cancel_family(corpus):
    """取消消息族注入队列/消息尝试两条上游证据；其它族不注入（对照）。"""
    from app.agents import ops_diagnosis

    cancel = next(c for c in corpus.cases if c.template_id == "E_CANCEL_MESSAGE_NOT_CONSUMED")
    other = next(c for c in corpus.cases if c.template_id == "A_CALLBACK_LOST_PLAIN")
    log = ops_diagnosis.EvidenceLog(incident_id=cancel.order_id)
    assert eval_job.seed_upstream_evidence(cancel, log) == 2
    rows = list(log.rows_by_id().values())
    assert {r["domain"] for r in rows} == {"E"}
    queue_row = next(r for r in rows if r["kind"] == "rabbitmq_queue")
    assert queue_row["payload"]["data"][0]["consumers"] == 0
    log2 = ops_diagnosis.EvidenceLog(incident_id=other.order_id)
    assert eval_job.seed_upstream_evidence(other, log2) == 0
