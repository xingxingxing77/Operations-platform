# -*- coding: utf-8 -*-
"""L1a keyset 分页判据：完整覆盖、游标与命中同事务、失败页不推进、版本变更重置。"""

from __future__ import annotations

from app import db_ops
from jobs import ops_detect

ROWS = [{"id": i, "order_sn": f"SO-{i}", "status": 4,
         "payment_time": "2026-10-24 10:00:00", "pay_amount": "99.00"} for i in range(1, 6)]


class FakeStore:
    rule_version = "v1"

    def __init__(self, state: dict | None = None) -> None:
        self.state = dict(state or {})
        self.saves: list[tuple[int, int]] = []

    def load(self, rule_id: str) -> dict:
        return self.state.get(rule_id, {"cursor_key": 0, "upper_bound": 0,
                                        "scan_id": None, "rule_version": self.rule_version})

    def save(self, rule_id: str, *, cursor_key: int, upper_bound: int, scan_id) -> None:
        self.saves.append((cursor_key, upper_bound))
        self.state[rule_id] = {"cursor_key": cursor_key, "upper_bound": upper_bound,
                               "scan_id": scan_id, "rule_version": self.rule_version}


class FakeWriter:
    def __init__(self) -> None:
        self.begins = self.commits = self.rollbacks = 0

    def begin(self): self.begins += 1
    def commit(self): self.commits += 1
    def rollback(self): self.rollbacks += 1


def _scan(monkeypatch, *, fail_at_cursor: int | None = None):
    calls: list[tuple[str, dict]] = []

    def fake(reader, sql, params):
        calls.append((sql, dict(params)))
        if "MAX(id)" in sql:
            return [{"max_id": 5}]
        if "cursor" not in params:   # 非分页老路径
            return ROWS[: int(params.get("batch") or 10)]
        cursor, upper = int(params["cursor"]), int(params["upper"])
        if fail_at_cursor is not None and cursor == fail_at_cursor:
            raise RuntimeError("page failed")
        return [r for r in ROWS if cursor < r["id"] <= upper][: int(params["batch"])]

    monkeypatch.setattr(db_ops, "scan", fake)
    hits: list[dict] = []

    def fake_upsert(writer, **kwargs):
        hits.append(kwargs)
        return (1, True, 1)

    monkeypatch.setattr(db_ops, "upsert_incident_with_evidence", fake_upsert)
    return calls, hits


def test_paged_scan_covers_all_rows_and_advances_cursor(monkeypatch):
    calls, hits = _scan(monkeypatch)
    store, writer = FakeStore(), FakeWriter()
    report = ops_detect.run_detection(object(), writer, portal_query=None, rule_ids=["A2"],
                                      params={"batch": 2}, cursor_store=store)
    rr = report.by_rule("A2")
    assert (rr.scanned, rr.hits, rr.pages, rr.created, rr.evidence) == (5, 5, 3, 5, 5)
    assert store.saves == [(2, 5), (4, 5), (5, 0)]
    assert [c[1].get("cursor") for c in calls if "cursor" in c[1]] == [0, 2, 4]
    assert all("AND id > %(cursor)s AND id <= %(upper)s" in c[0]
               for c in calls if "cursor" in c[1])
    assert writer.rollbacks == 0 and writer.commits == 3


def test_failed_page_does_not_advance_cursor_and_exits_nonzero(monkeypatch):
    _calls, _hits = _scan(monkeypatch, fail_at_cursor=2)
    store, writer = FakeStore(), FakeWriter()
    report = ops_detect.run_detection(object(), writer, portal_query=None, rule_ids=["A2"],
                                      params={"batch": 2}, cursor_store=store)
    rr = report.by_rule("A2")
    assert rr.status == "failed" and "page failed" in rr.note
    assert store.saves == [(2, 5)], "失败页不得保存游标"
    # 取数失败发生在 begin 之前 ⇒ 没有可回滚的事务；第一页已提交
    assert (writer.rollbacks, writer.commits) == (0, 1)
    assert ops_detect.failed_exit_code(report) == 1


def test_version_change_resets_cursor(monkeypatch):
    calls, _ = _scan(monkeypatch)
    store = FakeStore({"A2": {"cursor_key": 4, "upper_bound": 0, "scan_id": "old",
                              "rule_version": "v0"}})
    ops_detect.run_detection(object(), FakeWriter(), portal_query=None, rule_ids=["A2"],
                             params={"batch": 10}, cursor_store=store)
    first_page = next(c[1] for c in calls if "cursor" in c[1])
    assert first_page["cursor"] == 0


def test_no_cursor_store_keeps_single_page_behavior(monkeypatch):
    calls, _ = _scan(monkeypatch)
    report = ops_detect.run_detection(object(), FakeWriter(), portal_query=None, rule_ids=["A2"],
                                      params={"batch": 10})
    assert report.by_rule("A2").pages == 0
    assert not any("MAX(id)" in sql for sql, _ in calls)


def test_time_threshold_rules_are_marked_for_circular_rescan():
    """A1/A2/D1 的阈值会随时间满足；单向 id 游标会永久跳过后才符合条件的老对象（2026-10-26 真机现证）。"""
    from app.ops_rules import RULES
    by_id = {rule.rule_id: rule for rule in RULES}
    for rid in ("A1", "A2", "D1"):
        assert by_id[rid].rescan is True, rid
