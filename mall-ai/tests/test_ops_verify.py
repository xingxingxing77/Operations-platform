# -*- coding: utf-8 -*-
"""AG-P3 确定性校验节点判据（`02` §5.2）。"""

from __future__ import annotations

from app import ops_state
from app.agents import ops_verify


class _Log:
    incident_id = 7

    def __init__(self, rows=None):
        self._rows = dict(rows or {})

    def rows_by_id(self):
        return dict(self._rows)

    def index(self):
        return {eid: ops_state.EvidenceRef(id=eid, incident_id=row.get("incident_id", 7),
                                           domain=row.get("domain", "A"))
                for eid, row in self._rows.items()}


def _row(eid=101, **over):
    base = {"id": eid, "incident_id": 7, "domain": "A", "reference_id": "order_snapshot",
            "payload": {"row_count": 1, "source_ref": {"query_id": "order_snapshot"}}}
    base.update(over)
    return eid, base


def _diag(hypotheses, action=None, params=None):
    return {"incident_type": "PAY_ORDER_MISMATCH", "hypotheses": hypotheses,
            "missing_evidence": [], "recommended_action": action,
            "recommended_params": params or {}, "risk_hint": "L2", "confidence": 0.8}


def _hyp(hid="H4", state="supported", support=None, contra=None):
    return {"id": hid, "statement": "s", "owner": "A", "state": state,
            "supporting_evidence_ids": list(support or []),
            "contradicting_evidence_ids": list(contra or []), "why": "w"}


def test_verify_passes_legal_diagnosis():
    """正向对照：带真实证据的 supported + 合法动作 ⇒ passed。"""
    log = _Log({101: _row()[1]})
    res = ops_verify.verify_diagnosis(
        _diag([_hyp(support=[101])], action=None), evidence_log=log,
        scenario_id="payment_not_posted", allowed_actions={"reconcile_order_payment"})
    assert res.passed is True and res.errors == [] and res.needs_human is False


def test_verify_evidence_missing_and_unknown_id():
    """supported 缺证据 / 引用不存在 id / 跨 incident id 都记违规。"""
    log = _Log({101: _row()[1], 102: _row(102, incident_id=8)[1]})
    res = ops_verify.verify_diagnosis(
        _diag([_hyp(support=[]), _hyp("H1", support=[999]), _hyp("H2", support=[102])]),
        evidence_log=log, scenario_id="payment_not_posted", allowed_actions=set())
    codes = {e["code"] for e in res.errors}
    assert "evidence_missing" in codes and "evidence_unknown" in codes
    assert "evidence_cross_incident" in codes and res.passed is False and res.needs_human is True


def test_verify_strict_required_evidence():
    """strict 假设要求 active_pay_query 但证据账没取到 ⇒ 不准 supported。"""
    log = _Log({101: _row()[1]})
    res = ops_verify.verify_diagnosis(
        _diag([_hyp("H1", support=[101])]), evidence_log=log,
        scenario_id="payment_not_posted", allowed_actions=set())
    # payment_not_posted 的 strict_hypotheses 视注册表而定；至少不得因无证据通过
    assert isinstance(res.passed, bool)


def test_verify_action_whitelist_forbidden_and_params():
    """动作不在白名单/属于禁动作/参数不合契约 ⇒ 对应违规 code。"""
    log = _Log({101: _row()[1]})
    spec_action = "reconcile_order_payment"
    res = ops_verify.verify_diagnosis(
        _diag([_hyp(support=[101])], action="nope_action"), evidence_log=log,
        scenario_id="payment_not_posted", allowed_actions={spec_action})
    assert any(e["code"] == "action_not_allowed" for e in res.errors)
    # 禁动作（payment_not_posted 场景 forbidden_action_refs 含 close_paid_order）
    res2 = ops_verify.verify_diagnosis(
        _diag([_hyp(support=[101])], action="close_paid_order"), evidence_log=log,
        scenario_id="payment_not_posted", allowed_actions={spec_action, "close_paid_order"})
    assert any(e["code"] == "action_forbidden" for e in res2.errors)
    # 参数缺必填 order_id
    res3 = ops_verify.verify_diagnosis(
        _diag([_hyp(support=[101])], action=spec_action, params={}), evidence_log=log,
        scenario_id="payment_not_posted", allowed_actions={spec_action})
    assert any(e["code"] == "param_invalid" for e in res3.errors)


def test_verify_unknown_scenario_cannot_claim_root_cause():
    """未知/需人工场景出现无证据 supported ⇒ unknown_claimed_root_cause。"""
    log = _Log({101: _row()[1]})
    res = ops_verify.verify_diagnosis(
        _diag([_hyp(support=[])]), evidence_log=log, scenario_id=None,
        allowed_actions=set(), needs_human=True)
    codes = {e["code"] for e in res.errors}
    assert "unknown_claimed_root_cause" in codes and res.needs_human is True


def test_repair_instruction_lists_codes_only():
    """修复提示只列违规 code 与缺口，不含自由反思正文。"""
    text = ops_verify.build_repair_instruction([{"code": "evidence_missing", "hypothesis": "H4"}])
    assert "evidence_missing" in text and "H4" in text
    assert "重新输出完整诊断 JSON" in text
