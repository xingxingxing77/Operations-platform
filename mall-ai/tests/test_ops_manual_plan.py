# -*- coding: utf-8 -*-
"""P1-1 人工建计划起草服务与 HTTP 口的判据。

- 纯逻辑档：参数契约校验；服务层用脚本化连接替身，不连库。
- HTTP 档：真 ASGI 一发；只认内网令牌轨，actor 只从 `X-Mall-Actor` 取，
  请求体自报身份被 Pydantic 丢弃；业务错误按 4xx/409 映射，数据库不可用映射 503。
- 真库档（未设 `MALL_OPS_TEST_MYSQL` 时 skip）：由既有 `db_ops.draft_repair_plan`
  真库测试承底；人工口新增受控过程调用判据，本文件不重复造库。
"""

from __future__ import annotations

import inspect
import json
from unittest.mock import MagicMock

import httpx
import pytest

from app import db_ops, ops_actions, ops_manual_plan
from conftest import INTERNAL_TOKEN


# ---------------------------------------------------------------------------
# 参数契约
# ---------------------------------------------------------------------------

def test_validate_accepts_contract_params():
    assert ops_manual_plan.validate_manual_params(
        "reconcile_order_payment", {"order_id": 11, "amount": "198.00"}) == []


def test_validate_rejects_missing_unknown_bad_type_and_scale():
    errors = ops_manual_plan.validate_manual_params(
        "reconcile_order_payment",
        {"order_id": "11", "amount": "198.001", "foo": 1})
    joined = "；".join(errors)
    assert "order_id: 必须是整数" in joined
    assert "amount: 小数位超过 2" in joined
    assert "未声明的参数：foo" in joined

    missing = ops_manual_plan.validate_manual_params(
        "reconcile_order_payment", {"order_id": 11})
    assert "amount: 必填" in "；".join(missing)


#: P0-1 台账里“可执行但无产品入口”的 9 条；人工 API 必须逐条放行。
PREVIOUSLY_UNREACHABLE = (
    "reconcile_receive_status", "restore_order_visibility", "close_paid_order",
    "reconcile_refund_status", "reconcile_stock_lock_ledger",
    "reconcile_order_stock_delta", "handle_return_apply",
    "reconcile_coupon_quota", "replay_es_sync_failure",
)


def _sample_params(action: str) -> dict:
    """按注册表必填字段生成合法样例；值只求形状合法，不触达业务事实。"""
    out = {}
    for field in ops_actions.action_param_map()[action]:
        if not field.get("required"):
            continue
        name, ftype = field["name"], field.get("type")
        if ftype in ("int", "long"):
            out[name] = 1
        elif ftype == "decimal":
            out[name] = "1.00"
        elif ftype == "bool":
            out[name] = True
        elif ftype == "enum":
            values = field.get("values") or []
            out[name] = values[0] if values else "x"
        else:
            out[name] = "x"
    return out


# ---------------------------------------------------------------------------
# 服务层替身
# ---------------------------------------------------------------------------

class _Cursor:
    def __init__(self, owner):
        self.owner = owner
        self._row = None

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False

    def execute(self, sql, params=None):
        self.owner.sql.append((sql, params))
        self._row = self.owner.lookup(sql)

    def fetchone(self):
        return self._row


class _Conn:
    """按 SQL 片段返回脚本化结果；用于服务层的 reader/writer 替身。"""

    def __init__(self, rows):
        self.rows = rows
        self.sql = []

    def cursor(self):
        return _Cursor(self)

    def lookup(self, sql):
        for needle, row in self.rows:
            if needle in sql:
                return row
        return None


class _DraftSpy:
    def __init__(self, plan_id=88):
        self.plan_id = plan_id
        self.calls = []

    def __call__(self, conn, **kwargs):
        self.calls.append(kwargs)
        return self.plan_id


def _plan_row(plan_id=88, incident_id=7, action="reconcile_order_payment",
              created_by="manual:admin:it"):
    return {"id": plan_id, "incident_id": incident_id, "version": 1, "action": action,
            "risk_level": 2, "status": 1, "created_by": created_by}


def _success_conns(plan_id=88):
    reader = _Conn([("FROM ops_incident WHERE incident_no", {
        "id": 7, "incident_no": "INC-IT-1", "status": 2})])
    writer = _Conn([
        ("FROM ops_audit_event WHERE event_key", None),
        ("FROM ops_repair_plan WHERE id", _plan_row(plan_id)),
    ])
    return reader, writer


def test_draft_manual_plan_uses_registry_risk_and_manual_created_by():
    reader, writer = _success_conns()
    spy = _DraftSpy()
    data = ops_manual_plan.draft_manual_plan(
        reader, writer, incident_no="INC-IT-1", action="reconcile_order_payment",
        params={"order_id": 11, "amount": "198.00"}, reason="人工补记",
        actor="admin:it", idempotency_key="idem-1", draft_writer=spy)
    assert data["plan_id"] == 88 and data["replayed"] is False
    assert data["created_by"] == "manual:admin:it"
    assert spy.calls[0]["risk_level"] == 2                 # 注册表定档，不是调用方
    assert spy.calls[0]["created_by"] == "manual:admin:it"
    assert spy.calls[0]["preconditions"]                   # 起草时条件快照
    assert any("INSERT INTO ops_audit_event" in sql for sql, _ in writer.sql)


def test_draft_manual_plan_replays_same_idempotency_key():
    reader = _Conn([("FROM ops_incident WHERE incident_no", {
        "id": 7, "incident_no": "INC-IT-1", "status": 2})])
    writer = _Conn([
        ("FROM ops_audit_event WHERE event_key", {"detail": {
            "plan_id": 77, "incident_no": "INC-IT-1", "action": "reconcile_order_payment"}}),
        ("FROM ops_repair_plan WHERE id", _plan_row(77)),
    ])
    spy = _DraftSpy()
    data = ops_manual_plan.draft_manual_plan(
        reader, writer, incident_no="INC-IT-1", action="reconcile_order_payment",
        params={"order_id": 11, "amount": "198.00"}, reason="重放",
        actor="admin:it", idempotency_key="idem-1", draft_writer=spy)
    assert data["plan_id"] == 77 and data["replayed"] is True
    assert spy.calls == []


def test_draft_manual_plan_rejects_inactive_incident():
    reader = _Conn([("FROM ops_incident WHERE incident_no", {
        "id": 7, "incident_no": "INC-IT-1", "status": 4})])
    with pytest.raises(ops_manual_plan.ManualPlanError) as exc:
        ops_manual_plan.draft_manual_plan(
            reader, _Conn([]), incident_no="INC-IT-1", action="reconcile_order_payment",
            params={"order_id": 11, "amount": "198.00"}, reason="x",
            actor="admin:it", idempotency_key="idem-1", draft_writer=_DraftSpy())
    assert exc.value.code == "INCIDENT_NOT_ACTIVE" and exc.value.status == 409


def test_draft_manual_plan_rejects_disabled_and_readonly():
    reader = _Conn([("FROM ops_incident WHERE incident_no", {
        "id": 7, "incident_no": "INC-IT-1", "status": 2})])
    for action, code in (("close_refund_request", "ACTION_NOT_ENABLED"),
                         ("flag_low_stock", "ACTION_READONLY")):
        with pytest.raises(ops_manual_plan.ManualPlanError) as exc:
            ops_manual_plan.draft_manual_plan(
                reader, _Conn([]), incident_no="INC-IT-1", action=action,
                params={}, reason="x", actor="admin:it", idempotency_key="idem-1",
                draft_writer=_DraftSpy())
        assert exc.value.code == code


@pytest.mark.parametrize("action", PREVIOUSLY_UNREACHABLE)
def test_previously_unreachable_action_can_be_drafted(action):
    """P0-1 的 9 条无入口动作：注册表 enabled、非只读、参数契约、起草服务逐条放行。"""
    params = _sample_params(action)
    assert ops_manual_plan.validate_manual_params(action, params) == []
    reader = _Conn([("FROM ops_incident WHERE incident_no", {
        "id": 7, "incident_no": "INC-IT-1", "status": 2})])
    writer = _Conn([
        ("FROM ops_audit_event WHERE event_key", None),
        ("FROM ops_repair_plan WHERE id", _plan_row(88, action=action)),
    ])
    spy = _DraftSpy(88)
    data = ops_manual_plan.draft_manual_plan(
        reader, writer, incident_no="INC-IT-1", action=action, params=params,
        reason="人工补入口", actor="admin:it", idempotency_key="idem-" + action,
        draft_writer=spy)
    assert data["action"] == action and data["plan_id"] == 88
    assert spy.calls[0]["risk_level"] == ops_actions.action_status(action)["risk_level"]


def test_draft_manual_plan_rejects_active_plan():
    reader, writer = _success_conns()
    with pytest.raises(ops_manual_plan.ManualPlanError) as exc:
        ops_manual_plan.draft_manual_plan(
            reader, writer, incident_no="INC-IT-1", action="reconcile_order_payment",
            params={"order_id": 11, "amount": "198.00"}, reason="x",
            actor="admin:it", idempotency_key="idem-1", draft_writer=_DraftSpy(plan_id=None))
    assert exc.value.code == "ACTIVE_PLAN_EXISTS" and exc.value.status == 409


# ---------------------------------------------------------------------------
# HTTP 口：内网令牌轨 + 身份/幂等/错误映射
# ---------------------------------------------------------------------------

class _RouteGateway:
    def __init__(self, result=None, error=None):
        self.result = result or {"plan_id": 88, "version": 1, "action": "reconcile_order_payment",
                                 "risk_level": 2, "status": 1, "created_by": "manual:admin:it",
                                 "replayed": False, "audit_written": True}
        self.error = error
        self.calls = []

    def draft(self, **kwargs):
        self.calls.append(kwargs)
        if self.error is not None:
            raise self.error
        return self.result


async def _req(app, *, headers=None, json_body=None):
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                 base_url="http://ai.invalid") as c:
        r = await c.request("POST", "/ops/repair-plans/draft", headers=headers or {},
                            json=json_body)
        try:
            return r.status_code, r.json()
        except Exception:  # noqa: BLE001
            return r.status_code, None


BODY = {"incident_no": "INC-IT-1", "action": "reconcile_order_payment",
        "params": {"order_id": 11, "amount": "198.00"}, "reason": "人工补记"}


def _app(build_app, gateway):
    app = build_app()
    app.state.ops_manual_plan_gateway = gateway
    return app


async def test_route_requires_internal_token(build_app):
    gate = _RouteGateway()
    app = _app(build_app, gate)
    status, _ = await _req(app, json_body=BODY,
                           headers={"Idempotency-Key": "idem-1"})
    assert status == 401
    assert gate.calls == []

    status, _ = await _req(app, json_body=BODY,
                           headers={"X-Mall-Internal-Token": INTERNAL_TOKEN + "-bad",
                                    "Idempotency-Key": "idem-1"})
    assert status == 401 and gate.calls == []


async def test_route_requires_idempotency_key(build_app):
    gate = _RouteGateway()
    app = _app(build_app, gate)
    status, body = await _req(app, json_body=BODY,
                              headers={"X-Mall-Internal-Token": INTERNAL_TOKEN})
    assert status == 400 and body["code"] == 40000
    assert gate.calls == []


async def test_route_uses_header_actor_not_body_actor(build_app):
    gate = _RouteGateway()
    app = _app(build_app, gate)
    payload = dict(BODY, actor="attacker", created_by="attacker")
    status, body = await _req(app, json_body=payload,
                              headers={"X-Mall-Internal-Token": INTERNAL_TOKEN,
                                       "X-Mall-Actor": "admin:it",
                                       "Idempotency-Key": "idem-1"})
    assert status == 200 and body["data"]["plan_id"] == 88
    assert gate.calls[0]["actor"] == "admin:it"
    assert gate.calls[0]["incident_no"] == "INC-IT-1"
    assert gate.calls[0]["idempotency_key"] == "idem-1"


async def test_route_maps_business_error(build_app):
    gate = _RouteGateway(error=ops_manual_plan.ManualPlanError(
        "ACTIVE_PLAN_EXISTS", 409, "已有活动计划"))
    app = _app(build_app, gate)
    status, body = await _req(app, json_body=BODY,
                              headers={"X-Mall-Internal-Token": INTERNAL_TOKEN,
                                       "X-Mall-Actor": "admin:it",
                                       "Idempotency-Key": "idem-1"})
    assert status == 409 and body["code"] == 40900
    assert body["message"] == "已有活动计划"


def _procedure_conn(result):
    conn = MagicMock()
    cursor = conn.cursor.return_value.__enter__.return_value
    cursor.fetchone.return_value = result
    cursor.nextset.side_effect = [True, False]
    return conn, cursor


def test_manual_plan_default_writer_is_controlled_procedure():
    default = inspect.signature(ops_manual_plan.draft_manual_plan).parameters["draft_writer"].default
    assert default is db_ops.manual_draft_repair_plan


def test_manual_draft_calls_procedure_and_returns_plan_id():
    conn, cursor = _procedure_conn({"result_code": "DRAFTED", "plan_id": 88, "plan_version": 1})
    plan_id = db_ops.manual_draft_repair_plan(
        conn, incident_id=7, action="close_paid_order",
        preconditions={"order_exists": True}, params={"order_id": 40, "expect_status": 1},
        risk_level=2, risk_hint="manual", reason="人工发起", created_by="manual:admin:1")
    assert plan_id == 88
    sql, args = cursor.execute.call_args.args
    assert sql.startswith("CALL ops_manual_draft_plan(")
    assert "INSERT INTO" not in sql
    assert args[0] == 7 and args[1] == "close_paid_order"
    assert json.loads(args[2]) == {"order_exists": True}
    assert json.loads(args[3]) == {"order_id": 40, "expect_status": 1}
    assert args[4] == 2 and args[7] == "manual:admin:1"


def test_manual_draft_active_plan_returns_none():
    conn, _ = _procedure_conn({"result_code": "ACTIVE_PLAN_EXISTS", "plan_id": None})
    assert db_ops.manual_draft_repair_plan(
        conn, incident_id=7, action="close_paid_order", preconditions={}, params={},
        risk_level=2, reason="x", created_by="manual:admin:1") is None


def test_manual_draft_other_result_fails_closed():
    conn, _ = _procedure_conn({"result_code": "INCIDENT_NOT_ACTIVE", "plan_id": None})
    with pytest.raises(db_ops.DbError) as exc:
        db_ops.manual_draft_repair_plan(
            conn, incident_id=7, action="close_paid_order", preconditions={}, params={},
            risk_level=2, reason="x", created_by="manual:admin:1")
    assert "INCIDENT_NOT_ACTIVE" in str(exc.value)
