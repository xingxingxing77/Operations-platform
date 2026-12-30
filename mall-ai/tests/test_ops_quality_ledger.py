# -*- coding: utf-8 -*-
"""C-P0 检测质量账本判据：口径逐条钉住，纯函数不连库。

三条夹具事件特意覆盖三种终态：已解决（12 分钟）、误报、活动且重复检出 3 次；
手算值写在断言里，改口径必须先改这里，避免"实现顺手改了、账目悄悄变形"。
"""

from __future__ import annotations

import datetime as dt

import pytest

from app import db_ops, ops_quality
from jobs import ops_quality_ledger

BASE = dt.datetime(2026, 12, 1, 10, 0, 0)
KNOWN = ("A1", "A2", "B3")


def _row(fingerprint, status, *, detected=BASE, resolved=None, count=1):
    return {"fingerprint": fingerprint, "status": status,
            "detected_at": detected, "resolved_at": resolved, "detect_count": count}


def _by_rule(ledger, rule_id):
    return next(item for item in ledger.rules if item.rule_id == rule_id)


def test_three_fixture_incidents_hand_computed():
    rows = [
        _row("A1:100:oms_order", ops_quality.STATUS_RESOLVED,
             resolved=BASE + dt.timedelta(minutes=12), count=2),
        _row("A2:200:oms_order", ops_quality.STATUS_FALSE_POSITIVE,
             resolved=BASE + dt.timedelta(minutes=5), count=1),
        _row("B3:300:oms_refund", ops_quality.STATUS_OPEN, count=3),
    ]

    ledger = ops_quality.build_ledger(rows, known_rule_ids=KNOWN)

    a1 = _by_rule(ledger, "A1")
    assert (a1.events, a1.detections, a1.merged) == (1, 2, 1)
    assert (a1.resolved, a1.closed, a1.false_positives, a1.active) == (1, 0, 0, 0)
    assert a1.confirm_rate == 1.0
    assert a1.mttr_minutes == 12

    a2 = _by_rule(ledger, "A2")
    assert (a2.events, a2.detections, a2.merged) == (1, 1, 0)
    assert (a2.false_positives, a2.resolved, a2.confirm_rate) == (1, 0, 0.0)
    assert a2.mttr_minutes is None, "误报不算确认，也不算修复耗时"

    b3 = _by_rule(ledger, "B3")
    assert (b3.events, b3.detections, b3.merged, b3.active) == (1, 3, 2, 1)
    assert b3.confirm_rate is None, "活动事件还没进终态，分母为 0 记 None"

    total = ledger.total
    assert (total.events, total.detections, total.merged) == (3, 6, 3)
    assert (total.resolved, total.closed, total.false_positives, total.active) == (1, 0, 1, 1)
    assert total.confirm_rate == 0.5
    assert total.mttr_minutes == 12


def test_empty_ledger_keeps_known_rules_and_null_rates():
    ledger = ops_quality.build_ledger([], known_rule_ids=KNOWN)

    assert [item.rule_id for item in ledger.rules] == ["A1", "A2", "B3"]
    assert all(item.events == 0 for item in ledger.rules)
    assert ledger.unknown == ()
    assert ledger.total.events == 0
    assert ledger.total.confirm_rate is None
    assert ledger.total.mttr_minutes is None
    assert "规则" in ops_quality.render_table(ledger)


def test_unknown_prefix_is_listed_separately_not_dropped():
    rows = [_row("ZX:9:oms_order", ops_quality.STATUS_CLOSED,
                 resolved=BASE + dt.timedelta(minutes=30))]

    ledger = ops_quality.build_ledger(rows, known_rule_ids=KNOWN)

    assert ledger.rules and all(item.events == 0 for item in ledger.rules)
    assert [(item.rule_id, item.events, item.closed) for item in ledger.unknown] == [("ZX", 1, 1)]
    assert ledger.total.events == 1
    assert ledger.total.closed == 1
    assert ops_quality.rule_id_of("") == ops_quality.UNKNOWN_RULE_ID
    assert ops_quality.rule_id_of(":1:oms_order") == ops_quality.UNKNOWN_RULE_ID


def test_null_or_zero_detect_count_is_treated_as_one():
    rows = [_row("A1:1:oms_order", ops_quality.STATUS_OPEN, count=None),
            _row("A1:2:oms_order", ops_quality.STATUS_OPEN, count=0)]

    a1 = _by_rule(ops_quality.build_ledger(rows, known_rule_ids=KNOWN), "A1")

    assert (a1.events, a1.detections, a1.merged) == (2, 2, 0)


def test_resolved_without_resolved_at_keeps_status_but_no_mttr():
    rows = [_row("A1:1:oms_order", ops_quality.STATUS_RESOLVED, resolved=None)]

    a1 = _by_rule(ops_quality.build_ledger(rows, known_rule_ids=KNOWN), "A1")

    assert a1.resolved == 1
    assert a1.confirm_rate == 1.0
    assert a1.mttr_minutes is None


def test_closed_counts_as_confirmed_and_enters_mttr():
    rows = [_row("A1:1:oms_order", ops_quality.STATUS_CLOSED,
                 resolved=BASE + dt.timedelta(minutes=30))]

    a1 = _by_rule(ops_quality.build_ledger(rows, known_rule_ids=KNOWN), "A1")

    assert a1.closed == 1
    assert a1.confirm_rate == 1.0
    assert a1.mttr_minutes == 30


def test_sql_is_select_only_and_days_is_parameterized():
    for sql in (ops_quality_ledger.LEDGER_SQL_SINCE, ops_quality_ledger.LEDGER_SQL_ALL):
        assert sql.lstrip().upper().startswith("SELECT")
        for keyword in ("INSERT", "UPDATE", "DELETE", "DROP", "ALTER", "TRUNCATE"):
            assert keyword not in sql.upper(), f"只读账本里出现了 {keyword}"
    assert "INTERVAL %(days)s DAY" in ops_quality_ledger.LEDGER_SQL_SINCE
    assert "WHERE" not in ops_quality_ledger.LEDGER_SQL_ALL


def test_load_rows_passes_days_as_parameter_and_all_skips_filter():
    seen = {}

    def fake_query(sql, params):
        seen["sql"] = sql
        seen["params"] = params
        return []

    ops_quality_ledger.load_rows(fake_query, days=7)
    assert seen["params"] == {"days": 7}
    assert seen["sql"] == ops_quality_ledger.LEDGER_SQL_SINCE

    ops_quality_ledger.load_rows(fake_query, days=None)
    assert seen["params"] == {}
    assert seen["sql"] == ops_quality_ledger.LEDGER_SQL_ALL


def test_reader_config_needs_only_reader_password():
    config = ops_quality_ledger._reader_config({
        "MALL_OPS_READER_PASSWORD": "reader-secret",
        "MALL_OPS_DB_HOST": "127.0.0.1",
        "MALL_OPS_DB_PORT": "3307",
        "MALL_OPS_DB_NAME": "mall",
    })

    assert config.reader_password == "reader-secret"
    assert config.writer_password == "", "只读账本不取 writer 口令"
    with pytest.raises(db_ops.DbError):
        ops_quality_ledger._reader_config({})


def test_json_and_table_shapes_carry_total_and_null_markers():
    rows = [_row("A1:100:oms_order", ops_quality.STATUS_OPEN, count=2)]
    ledger = ops_quality.build_ledger(rows, known_rule_ids=KNOWN)

    payload = ops_quality.ledger_as_dict(ledger)
    assert payload["total"]["events"] == 1
    assert payload["total"]["merged"] == 1
    assert payload["total"]["confirm_rate"] is None
    assert payload["rules"][0]["rule_id"] == "A1"

    table = ops_quality.render_table(ledger)
    assert "A1" in table and "确认率" in table and "-" in table
    assert payload["total"]["mttr_samples"] == 0


async def _quality_request(app, path, *, token=None):
    import httpx
    from conftest import INTERNAL_TOKEN

    headers = {"X-Mall-Internal-Token": INTERNAL_TOKEN if token is None else token}
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                 base_url="http://ai.invalid") as client:
        return await client.get(path, headers=headers)


async def test_quality_ledger_route_requires_internal_token(build_app):
    app = build_app()
    r = await _quality_request(app, "/ops/quality/ledger", token="")
    assert r.status_code == 401
    r = await _quality_request(app, "/ops/quality/ledger", token="bad-token")
    assert r.status_code == 401


async def test_quality_ledger_route_rejects_invalid_window_before_loading(build_app):
    app = build_app()
    called = []
    app.state.ops_quality_rows_loader = lambda days: called.append(days) or []
    for bad in (0, 366):
        r = await _quality_request(app, f"/ops/quality/ledger?days={bad}")
        assert r.status_code == 400
        assert r.json()["code"] == 40002
        assert "QUALITY_WINDOW_INVALID" in r.json()["message"]
    assert called == []


async def test_quality_ledger_route_returns_aggregated_payload(build_app):
    app = build_app()
    rows = [
        _row("A1:100:oms_order", ops_quality.STATUS_RESOLVED,
             resolved=BASE + dt.timedelta(minutes=12), count=2),
        _row("ZX:9:oms_order", ops_quality.STATUS_CLOSED,
             resolved=BASE + dt.timedelta(minutes=30)),
    ]
    app.state.ops_quality_rows_loader = lambda days: rows if days == 7 else []
    r = await _quality_request(app, "/ops/quality/ledger?days=7")
    assert r.status_code == 200
    data = r.json()["data"]
    assert data["window"] == {"days": 7}
    assert data["total"]["events"] == 2
    assert data["total"]["detections"] == 3
    assert data["total"]["merged"] == 1
    assert data["total"]["confirm_rate"] == 1.0
    assert data["total"]["mttr_minutes"] == 21
    assert data["total"]["mttr_samples"] == 2
    assert [item["rule_id"] for item in data["unknown"]] == ["ZX"]
    assert any(item["rule_id"] == "A1" and item["events"] == 1 for item in data["rules"])


async def test_quality_ledger_route_keeps_db_errors_503_without_leaking_details(build_app):
    app = build_app()

    def boom(_days):
        raise db_ops.DbError("PRIVATE-DSN-SHOULD-NOT-LEAK")

    app.state.ops_quality_rows_loader = boom
    r = await _quality_request(app, "/ops/quality/ledger")
    assert r.status_code == 503
    body = r.json()
    assert body["code"] == 50302
    assert body["message"] == "质量账本库不可用"
    assert "PRIVATE-DSN" not in r.text


# ---------------------------------------------------------------------------
# AG-P2 · 质量账本只读追加字段：unknown_count / false_positive_by_reason（09 §4.1）
# ---------------------------------------------------------------------------

def test_new_fields_default_empty_and_do_not_change_old_formulas():
    rows = [
        _row("A1:100:oms_order", ops_quality.STATUS_RESOLVED,
             resolved=BASE + dt.timedelta(minutes=12), count=2),
        _row("A2:200:oms_order", ops_quality.STATUS_FALSE_POSITIVE,
             resolved=BASE + dt.timedelta(minutes=5), count=1),
    ]
    ledger = ops_quality.build_ledger(rows, known_rule_ids=KNOWN)

    a1 = _by_rule(ledger, "A1")
    assert a1.unknown_count == 0
    assert a1.false_positive_by_reason == {}
    assert a1.confirm_rate == 1.0
    assert ledger.total.false_positive_by_reason == {}
    assert ledger.total.unknown_count == 0


def test_unknown_count_and_false_positive_by_reason_merge_per_rule():
    rows = [
        _row("A1:100:oms_order", ops_quality.STATUS_FALSE_POSITIVE, resolved=BASE),
        _row("A1:101:oms_order", ops_quality.STATUS_FALSE_POSITIVE, resolved=BASE),
        _row("A2:200:oms_order", ops_quality.STATUS_FALSE_POSITIVE, resolved=BASE),
    ]
    ledger = ops_quality.build_ledger(rows, known_rule_ids=KNOWN,
                                      unknown_counts={"A1": 2, "A2": 1},
                                      false_positive_reasons={
                                          "A1": {"rule_mistrigger": 1, "data_delay": 1},
                                          "A2": {"rule_mistrigger": 1},
                                      })

    a1 = _by_rule(ledger, "A1")
    assert a1.unknown_count == 2
    assert a1.false_positive_by_reason == {"rule_mistrigger": 1, "data_delay": 1}
    a2 = _by_rule(ledger, "A2")
    assert a2.unknown_count == 1
    assert a2.false_positive_by_reason == {"rule_mistrigger": 1}

    total = ledger.total
    assert total.unknown_count == 3
    assert total.false_positive_by_reason == {"rule_mistrigger": 2, "data_delay": 1}


def test_ledger_as_dict_contains_new_keys_on_every_row():
    ledger = ops_quality.build_ledger([], known_rule_ids=KNOWN)
    payload = ops_quality.ledger_as_dict(ledger)
    for row in [*payload["rules"], *payload["unknown"], payload["total"]]:
        assert "unknown_count" in row and "false_positive_by_reason" in row


def test_false_positive_reason_aggregation_sql_is_readonly_select():
    from jobs import ops_quality_ledger

    sql = ops_quality_ledger.FP_REASON_SQL
    body = sql.strip()
    assert body.upper().startswith("SELECT")
    assert "ops_audit_event" in body
    assert "FALSE_POSITIVE" in body
    assert "reason_code" in body
    assert body.rstrip().rstrip(";").count(";") == 0
    assert isinstance(ops_quality_ledger.load_false_positive_reasons_by_rule(lambda sql, params: [], 30), dict)


async def test_quality_ledger_route_includes_new_fields(build_app):
    app = build_app()
    rows = [_row("A1:100:oms_order", ops_quality.STATUS_FALSE_POSITIVE, resolved=BASE)]
    app.state.ops_quality_rows_loader = lambda days: rows
    app.state.ops_quality_fp_reason_loader = lambda days: {"A1": {"rule_mistrigger": 1}}
    app.state.ops_quality_unknown_loader = lambda days: {"A1": 2}

    r = await _quality_request(app, "/ops/quality/ledger?days=7")
    assert r.status_code == 200
    data = r.json()["data"]
    a1 = next(item for item in data["rules"] if item["rule_id"] == "A1")
    assert a1["unknown_count"] == 2
    assert a1["false_positive_by_reason"] == {"rule_mistrigger": 1}
    assert data["total"]["unknown_count"] == 2
    assert data["total"]["false_positive_by_reason"] == {"rule_mistrigger": 1}


def test_false_positive_reason_loader_shapes_rows_and_skips_bad():
    from jobs import ops_quality_ledger as ql

    rows = [
        {"rule_id": "A1", "reason_code": "rule_mistrigger", "cnt": 2},
        {"rule_id": "A1", "reason_code": "data_delay", "cnt": 1},
        {"rule_id": "A2", "reason_code": "", "cnt": 5},        # 坏行跳过
        {"rule_id": "", "reason_code": "x", "cnt": 1},         # 坏行跳过
        {"rule_id": "A3", "reason_code": "y", "cnt": 0},       # 0 次跳过
    ]
    out = ql.load_false_positive_reasons_by_rule(lambda sql, params: rows, 30)
    assert out == {"A1": {"rule_mistrigger": 2, "data_delay": 1}}
    # --all 走无窗 SQL
    seen = {}

    def spy(sql, params):
        seen["sql"] = sql
        seen["params"] = params
        return []

    ql.load_false_positive_reasons_by_rule(spy, None)
    assert "%(days)s" not in seen["sql"]
