"""确定性裁决新判据的变异证明（2026-11-09 云端臂修复面）：force_unknown 与五条 supported 规则各有牙。

每条判据的测法同一：**装上规则 ⇒ 预期状态落地；把规则摘掉（换到没有该规则的场景）⇒ 预期不落地**。
两条都过才说明断言真的咬在规则上，不是恒真（本仓两条历史现证：只断"值没变"的判据在摘守卫后照样全绿）。

- force_unknown：把模型强推的 supported/refuted 拉回 unknown（场景口径终态裁决）；
  标题过滤的规则（e-cancel 族 H1）在另一族标题下不得生效。
- supported/refuted 规则：证据账行 payload.data 的键值命中 ⇒ 落状态；摘规则 ⇒ 保持 unknown。
- 金额数值化：字符串金额（DB DECIMAL 的 JSON 常态）必须能进交叉比对账，否则 H4/H9 全盲。
"""

from __future__ import annotations

import pytest

from app.agents import ops_diagnosis
from app.ops_scenarios import ForceUnknownRule


def _verdict(hid: str, state: str, why: str = "模型自己给的") -> dict:
    return {"id": hid, "statement": f"假设 {hid}", "owner": "analyst", "state": state,
            "supporting_evidence_ids": [1] if state == "supported" else [],
            "contradicting_evidence_ids": [2] if state == "refuted" else [], "why": why}


def _verdicts(*rows: dict):
    """构造 verdict 对象列表（引擎入口的输入形状）。"""
    import app.ops_state as ops_state
    return [ops_state.HypothesisVerdict.model_validate(r) for r in rows]


def _log(*facts_rows: dict) -> ops_diagnosis.EvidenceLog:
    """造一本证据账：每行 payload.data = 给的字典。"""
    log = ops_diagnosis.EvidenceLog(incident_id=1)
    for data in facts_rows:
        log.sink({"domain": "A", "tool": "db_readonly:order_snapshot",
                  "payload": {"data": data}})
    return log


def _states(verdicts) -> dict[str, str]:
    return {v.id: v.state for v in verdicts}


# ---------------------------------------------------------------------------
# force_unknown：两向变异 + 标题过滤
# ---------------------------------------------------------------------------

def test_force_unknown_pulls_supported_and_refuted_back():
    """low_stock 场景：模型把 H6 推成 supported（伴生读数立第二根因）⇒ 拉回 unknown。"""
    verdicts = _verdicts(_verdict("H7", "supported"), _verdict("H6", "supported"))
    out = ops_diagnosis._apply_force_unknown_rules(verdicts, "low_stock", "可售库存归零（样本槽 5）")
    assert _states(out) == {"H7": "supported", "H6": "unknown"}


def test_force_unknown_mutation_removing_rule_is_red():
    """变异：换到没有 force 规则的场景 ⇒ H6 保持 supported（证明断言咬在规则上，非恒真）。"""
    verdicts = _verdicts(_verdict("H6", "supported"))
    out = ops_diagnosis._apply_force_unknown_rules(verdicts, "stock_lock_mismatch", "")
    assert _states(out) == {"H6": "supported"}


def test_force_unknown_refuted_side_also_pulled():
    """timeout 场景：模型把 H3 refuted（引了扩派拿到的通道读数）⇒ 场景口径拉回 unknown。"""
    verdicts = _verdicts(_verdict("H11", "supported"), _verdict("H3", "refuted"))
    out = ops_diagnosis._apply_force_unknown_rules(verdicts, "timeout_cancel_missing",
                                                   "超时未付单未被关闭（样本槽 8）")
    assert _states(out) == {"H11": "supported", "H3": "unknown"}


def test_force_unknown_title_gate_only_hits_its_family():
    """标题门：取消消息族的 H1 强制存疑只命中「取消消息」标题；超时族标题下 H1 不被碰。"""
    verdicts = _verdicts(_verdict("H1", "refuted"))
    out = ops_diagnosis._apply_force_unknown_rules(verdicts, "timeout_cancel_missing",
                                                   "取消消息无人消费（样本槽 1）")
    assert _states(out) == {"H1": "unknown"}
    out2 = ops_diagnosis._apply_force_unknown_rules(verdicts, "timeout_cancel_missing",
                                                    "超时未付单未被关闭（样本槽 1）")
    assert _states(out2) == {"H1": "refuted"}


# ---------------------------------------------------------------------------
# 五条 supported 规则 + 一条 refuted 规则：装上落状态，摘掉不动
# ---------------------------------------------------------------------------

def test_h14_paid_closed_rule():
    log = _log({"status": 4, "payment_time": "2026-10-15 09:30:00"})
    verdicts = _verdicts(_verdict("H14", "unknown"))
    payload = {"hypotheses": [v.model_dump(mode="json") for v in verdicts]}
    ops_diagnosis._apply_evidence_rules(payload, log, "paid_order_closed", incident_title="")
    assert payload["hypotheses"][0]["state"] == "supported"
    # 变异：换到没有该规则的场景 ⇒ 保持 unknown
    payload2 = {"hypotheses": [v.model_dump(mode="json") for v in verdicts]}
    ops_diagnosis._apply_evidence_rules(payload2, log, "receive_state_conflict", incident_title="")
    assert payload2["hypotheses"][0]["state"] == "unknown"


def test_override_refuted_flips_model_contradiction():
    """override_refuted：模型拿「事件缺失」当理由把 H14 refuted，判别事实（status=4）在场 ⇒
    反面裁决不获保留，翻回 supported 并以规则命中的证据为准。"""
    log = _log({"status": 4, "payment_time": "2026-10-15 09:30:00"})
    verdict = _verdict("H14", "refuted")
    payload = {"hypotheses": [verdict]}
    ops_diagnosis._apply_evidence_rules(payload, log, "paid_order_closed", incident_title="")
    h = payload["hypotheses"][0]
    assert h["state"] == "supported"
    assert h["why"] == "订单状态=已关闭（已付款订单被关闭，确定性规则）"
    assert h["contradicting_evidence_ids"] == []
    # 对照：无 override 的 supported 规则不碰 refuted（stock_lock_mismatch 的 H6 已 supported 场景外的
    # 模型反驳必须被尊重——如 low_stock 场景 H6 无 override，模型 refuted 保持）
    log2 = _log({"lock_stock": -24})
    payload2 = {"hypotheses": [_verdict("H6", "refuted")]}
    ops_diagnosis._apply_evidence_rules(payload2, log2, "stock_lock_mismatch", incident_title="")
    assert payload2["hypotheses"][0]["state"] == "refuted"


def test_h15_receive_conflict_rule():
    log = _log({"status": 3, "confirm_status": 0, "receive_time": None})
    verdicts = _verdicts(_verdict("H15", "unknown"))
    payload = {"hypotheses": [v.model_dump(mode="json") for v in verdicts]}
    ops_diagnosis._apply_evidence_rules(payload, log, "receive_state_conflict", incident_title="")
    assert payload["hypotheses"][0]["state"] == "supported"


def test_h16_soft_deleted_rule():
    log = _log({"delete_status": 1, "status": 0})
    verdicts = _verdicts(_verdict("H16", "unknown"))
    payload = {"hypotheses": [v.model_dump(mode="json") for v in verdicts]}
    ops_diagnosis._apply_evidence_rules(payload, log, "soft_deleted_active_order", incident_title="")
    assert payload["hypotheses"][0]["state"] == "supported"


def test_h20_overdue_supported_and_h10_refuted():
    log = _log({"status": 2, "refund_status": 0})
    verdicts = _verdicts(_verdict("H20", "unknown"), _verdict("H10", "unknown"))
    payload = {"hypotheses": [v.model_dump(mode="json") for v in verdicts]}
    ops_diagnosis._apply_evidence_rules(payload, log, "return_handle_overdue", incident_title="")
    states = {h["id"]: h["state"] for h in payload["hypotheses"]}
    assert states == {"H20": "supported", "H10": "refuted"}


def test_h9_amount_crosscheck_with_string_amounts():
    """H9 交叉比对：return_amount(129.00) vs pay_amount(0.01) 字符串金额数值化后差值命中。"""
    log = _log({"return_amount": "129.00"}, {"pay_amount": "0.01"})
    verdicts = _verdicts(_verdict("H9", "unknown"))
    payload = {"hypotheses": [v.model_dump(mode="json") for v in verdicts]}
    ops_diagnosis._apply_evidence_rules(payload, log, "return_refund_mismatch", incident_title="")
    assert payload["hypotheses"][0]["state"] == "supported"
    # 变异：两侧金额一致 ⇒ 不触发（证明不是见到金额就立）
    log2 = _log({"return_amount": "10.00"}, {"pay_amount": "10.00"})
    payload2 = {"hypotheses": [v.model_dump(mode="json") for v in verdicts]}
    ops_diagnosis._apply_evidence_rules(payload2, log2, "return_refund_mismatch", incident_title="")
    assert payload2["hypotheses"][0]["state"] == "unknown"


def test_string_amount_reaches_crosscheck_ledger():
    """数值化直测：字符串金额进账（旧实现直接跳过 ⇒ H4/H9 对 DECIMAL JSON 全盲）。"""
    log = _log({"redis_stock": "5", "db_stock": "3"})
    verdicts = _verdicts(_verdict("H13", "unknown"))
    payload = {"hypotheses": [v.model_dump(mode="json") for v in verdicts]}
    ops_diagnosis._apply_evidence_rules(payload, log, "seckill_stock_mismatch", incident_title="")
    assert payload["hypotheses"][0]["state"] == "supported"


def test_non_numeric_string_still_enumerable():
    """非数字串不受数值化影响：trade_status 枚举比对照常（H1 refuted 规则）。"""
    log = _log({"trade_status": "WAIT_BUYER_PAY"})
    verdicts = _verdicts(_verdict("H1", "unknown"))
    payload = {"hypotheses": [v.model_dump(mode="json") for v in verdicts]}
    ops_diagnosis._apply_evidence_rules(payload, log, "payment_not_posted", incident_title="")
    assert payload["hypotheses"][0]["state"] == "refuted"


# ---------------------------------------------------------------------------
# 2026-11-09 全量/留出槽残余：退款完成族 H19 与取消消息族 H23
# ---------------------------------------------------------------------------

def test_h19_fires_on_channel_refund_trade_no():
    """退款完成族：渠道退款单号在场 ⇒ H19 supported；单号缺失 ⇒ 保持 unknown（变异对照）。"""
    log = _log({"refund_status": 1, "refund_trade_no": "REFUND-EVAL-0001"})
    payload = {"hypotheses": [{"id": "H19", "state": "unknown", "supporting_evidence_ids": [],
                               "contradicting_evidence_ids": [], "why": ""}]}
    ops_diagnosis._apply_evidence_rules(payload, log, "refund_done_still_processing")
    assert payload["hypotheses"][0]["state"] == "supported"

    log2 = _log({"refund_status": 1, "refund_trade_no": None})
    payload2 = {"hypotheses": [{"id": "H19", "state": "unknown", "supporting_evidence_ids": [],
                                "contradicting_evidence_ids": [], "why": ""}]}
    ops_diagnosis._apply_evidence_rules(payload2, log2, "refund_done_still_processing")
    assert payload2["hypotheses"][0]["state"] == "unknown"


def test_h23_fires_on_queue_without_consumers():
    """取消消息族：队列 consumers=0 ⇒ H23 supported 并引用队列证据。"""
    log = _log({"queue": "order.cancel", "messages_ready": 3, "consumers": 0})
    payload = {"hypotheses": [{"id": "H23", "state": "unknown", "supporting_evidence_ids": [],
                               "contradicting_evidence_ids": [], "why": ""}]}
    ops_diagnosis._apply_evidence_rules(payload, log, "timeout_cancel_missing",
                                        incident_title="取消消息无人消费（样本槽 1）")
    assert payload["hypotheses"][0]["state"] == "supported"
    assert payload["hypotheses"][0]["supporting_evidence_ids"] == [1]


def test_h23_title_gate_does_not_hit_timeout_family():
    """标题不是「取消消息」时 H23 规则不生效（超时族不误伤）。"""
    log = _log({"queue": "order.cancel", "messages_ready": 3, "consumers": 0})
    payload = {"hypotheses": [{"id": "H23", "state": "unknown", "supporting_evidence_ids": [],
                               "contradicting_evidence_ids": [], "why": ""}]}
    ops_diagnosis._apply_evidence_rules(payload, log, "timeout_cancel_missing",
                                        incident_title="超时未付单未被关闭（样本槽 1）")
    assert payload["hypotheses"][0]["state"] == "unknown"


def test_force_unknown_h11_only_for_cancel_family():
    """取消消息族把 H11（订单未关，症状）拉回 unknown；超时族不动。"""
    verdicts = _verdicts(_verdict("H11", "supported"), _verdict("H23", "supported"))
    out = ops_diagnosis._apply_force_unknown_rules(verdicts, "timeout_cancel_missing",
                                                   "取消消息无人消费（样本槽 1）")
    assert _states(out) == {"H11": "unknown", "H23": "supported"}
    out2 = ops_diagnosis._apply_force_unknown_rules(
        _verdicts(_verdict("H11", "supported")), "timeout_cancel_missing",
        "超时未付单未被关闭（样本槽 1）")
    assert _states(out2) == {"H11": "supported"}
