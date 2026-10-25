# -*- coding: utf-8 -*-
"""L1a 检测器原子写入判据：事件+证据同过程、归并补证据、失败非零。"""

from __future__ import annotations

from app import db_ops
from jobs import ops_detect

ROW = {"id": 10017, "order_sn": "SO-10017", "status": 4,
       "payment_time": "2026-10-24 10:00:00", "pay_amount": "99.00"}


def _run(monkeypatch, *, created: bool, evidence: int, boom: bool = False):
    calls: dict = {}

    def fake_scan(reader, sql, params):
        return [ROW]

    def fake_upsert(writer, **kwargs):
        calls.update(kwargs)
        if boom:
            raise RuntimeError("db down")
        return (11, created, evidence)

    monkeypatch.setattr(db_ops, "scan", fake_scan)
    monkeypatch.setattr(db_ops, "upsert_incident_with_evidence", fake_upsert)
    report = ops_detect.run_detection(object(), object(), portal_query=None,
                                      rule_ids=["A2"], params={"batch": 10})
    return report, calls


def test_new_incident_passes_evidence_and_counts_it(monkeypatch):
    report, calls = _run(monkeypatch, created=True, evidence=2)
    rr = report.by_rule("A2")
    assert (rr.created, rr.evidence) == (1, 2)
    assert calls["fingerprint"] == "A2:10017:oms_order"
    assert calls["order_id"] == 10017 and calls["order_sn"] == "SO-10017"
    assert len(calls["evidences"]) == 1
    assert calls["evidences"][0][1] == "oms_order:10017"


def test_merge_also_passes_evidence(monkeypatch):
    """归并分支也必须补证据：旧实现只在 created 时写证据。"""
    report, calls = _run(monkeypatch, created=False, evidence=1)
    rr = report.by_rule("A2")
    assert (rr.merged, rr.evidence) == (1, 1)
    assert len(calls["evidences"]) == 1


def test_hit_failure_is_nonzero_exit(monkeypatch):
    report, _ = _run(monkeypatch, created=False, evidence=0, boom=True)
    rr = report.by_rule("A2")
    assert rr.failed == 1 and "db down" in rr.note
    assert ops_detect.failed_exit_code(report) == 1


def test_all_ok_is_zero_exit_and_rule_failure_is_nonzero(monkeypatch):
    report, _ = _run(monkeypatch, created=True, evidence=1)
    assert ops_detect.failed_exit_code(report) == 0
    report.rules[0].status = "failed"
    assert ops_detect.failed_exit_code(report) == 1
