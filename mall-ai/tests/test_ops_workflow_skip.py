# -*- coding: utf-8 -*-
"""P1-4 工作流人工跳过口（mall-ai 内部）的判据。

只认内网令牌轨；actor 必须是 admin:<loginId>；Idempotency-Key 与 reason 必填；
业务拒绝 404/409，库不可用 503。网关替身注入，不连数据库。
"""

from __future__ import annotations

import httpx

from app import routes_ops
from conftest import INTERNAL_TOKEN

SKIP_PATH = "/ops/workflows/42/steps/3/skip"
BODY = {"reason": "第 3 步积分动作 L3 禁用，人工确认跳过"}
RESULT = {"run_id": 42, "run_no": "WF-20261120-IT", "step_no": 3,
          "action_id": "reconcile_member_integration", "status": 7,
          "outcome_code": "SKIPPED", "actor": "admin:it", "reason": BODY["reason"],
          "already_skipped": False, "audit_written": True}


class _SkipGateway:
    def __init__(self, result=None, error=None):
        self.result = result or RESULT
        self.error = error
        self.calls = []

    def skip(self, run_id, step_no, *, actor, reason, idempotency_key):
        self.calls.append({"run_id": run_id, "step_no": step_no, "actor": actor,
                           "reason": reason, "idempotency_key": idempotency_key})
        if self.error is not None:
            raise self.error
        return self.result


async def _req(app, *, headers=None, json_body=None):
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                 base_url="http://ai.invalid", trust_env=False) as c:
        r = await c.request("POST", SKIP_PATH, headers=headers or {}, json=json_body)
        try:
            return r.status_code, r.json()
        except Exception:  # noqa: BLE001
            return r.status_code, None


def _app(build_app, gate):
    app = build_app()
    app.state.ops_workflow_gateway = gate
    return app


def _headers(**extra):
    h = {"X-Mall-Internal-Token": INTERNAL_TOKEN, "X-Mall-Actor": "admin:it",
         "Idempotency-Key": "skip-1"}
    h.update(extra)
    return h


async def test_skip_requires_internal_token(build_app):
    gate = _SkipGateway()
    app = _app(build_app, gate)
    status, _ = await _req(app, headers={"X-Mall-Actor": "admin:it",
                                        "Idempotency-Key": "skip-1"}, json_body=BODY)
    assert status == 401 and gate.calls == []
    status, _ = await _req(app, headers={**_headers(), "X-Mall-Internal-Token": "bad"},
                           json_body=BODY)
    assert status == 401 and gate.calls == []


async def test_skip_requires_admin_actor(build_app):
    gate = _SkipGateway()
    app = _app(build_app, gate)
    status, body = await _req(app, headers=_headers(**{"X-Mall-Actor": "svc:admin-proxy"}),
                              json_body=BODY)
    assert status == 403 and body["code"] == 40300
    assert gate.calls == []


async def test_skip_requires_idempotency_key_and_reason(build_app):
    gate = _SkipGateway()
    app = _app(build_app, gate)
    status, body = await _req(app, headers=_headers(**{"Idempotency-Key": ""}), json_body=BODY)
    assert status == 400 and body["code"] == 40001
    status, body = await _req(app, headers=_headers(), json_body={"reason": "  "})
    assert status == 400 and body["code"] == 40001
    assert gate.calls == []


async def test_skip_success_passes_actor_reason_and_idempotency(build_app):
    gate = _SkipGateway()
    app = _app(build_app, gate)
    status, body = await _req(app, headers=_headers(), json_body=BODY)
    assert status == 200 and body["data"]["status"] == 7
    call = gate.calls[0]
    assert call["run_id"] == 42 and call["step_no"] == 3
    assert call["actor"] == "admin:it"
    assert call["reason"] == BODY["reason"]
    assert call["idempotency_key"] == "skip-1"


async def test_skip_maps_not_found_conflict_and_db_unavailable(build_app):
    for error, status, code in (
            (routes_ops.WorkflowNotFound("run 42 不存在"), 404, 40400),
            (routes_ops.WorkflowConflict("第 3 步当前状态不可跳过"), 409, 40900),
            (routes_ops.WorkflowDbUnavailable("OperationalError"), 503, 50301)):
        gate = _SkipGateway(error=error)
        app = _app(build_app, gate)
        got, body = await _req(app, headers=_headers(), json_body=BODY)
        assert got == status and body["code"] == code
