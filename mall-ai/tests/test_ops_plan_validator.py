# -*- coding: utf-8 -*-
"""P2-2 计划定稿前的确定性校验：动作白名单、参数契约、证据存在与新鲜度。"""

from __future__ import annotations

import datetime as dt

from app import ops_plan_validator
from app.agents.ops_diagnosis import EvidenceLog


def _log(observed_at=None):
    log = EvidenceLog(incident_id=7)
    record = {"domain": "A", "source_type": 1, "reference_id": "11", "payload": {"status": 0}}
    if observed_at is not None:
        record["observed_at"] = observed_at
    eid = log.sink(record)
    return log, eid


def _diag(eid: int, state: str = "supported") -> dict:
    return {"hypotheses": [{"id": "H4", "state": state,
                            "supporting_evidence_ids": [eid] if state == "supported" else []}]}


def _validate(log, eid, *, action="reconcile_order_payment",
              params=None, allowed=("reconcile_order_payment",), state="supported"):
    return ops_plan_validator.validate_plan_draft(
        action=action,
        params={"order_id": 11, "amount": "198.00"} if params is None else params,
        allowed_actions=allowed, diagnosis=_diag(eid, state), evidence_log=log)


def test_valid_plan_passes():
    log, eid = _log()
    assert _validate(log, eid) == []


def test_rejects_action_outside_whitelist():
    log, eid = _log()
    errors = _validate(log, eid, allowed=("other_action",))
    assert "action_not_allowed:reconcile_order_payment" in errors


def test_rejects_params_violating_contract():
    log, eid = _log()
    errors = _validate(log, eid, params={"order_id": 11})     # 缺必填 amount
    assert any("amount" in err and "必填" in err for err in errors)


def test_rejects_plan_without_supported_hypothesis():
    log, eid = _log()
    errors = _validate(log, eid, state="unknown")
    assert "no_supported_hypothesis" in errors


def test_rejects_missing_evidence():
    log, _ = _log()
    errors = ops_plan_validator.validate_plan_draft(
        action="reconcile_order_payment", params={"order_id": 11, "amount": "198.00"},
        allowed_actions={"reconcile_order_payment"},
        diagnosis={"hypotheses": [{"id": "H4", "state": "supported",
                                   "supporting_evidence_ids": [999]}]},
        evidence_log=log)
    assert "missing_evidence:999" in errors


def test_rejects_stale_evidence():
    log, eid = _log(observed_at=dt.datetime.now() - dt.timedelta(hours=1))
    errors = _validate(log, eid)
    assert any(err.startswith("stale_evidence:") for err in errors)
