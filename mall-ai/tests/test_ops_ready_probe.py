# -*- coding: utf-8 -*-
"""A-P6 `/ready` 独立探测器的判据（无外部服务档）。

覆盖：
- 只有 HTTP 200 且响应体 `code=200` 才算 ready；503 / 业务码 / 坏形状都算失败；
- 成功写 `mark_success`、失败写 `mark_failure`（错误码原样带上）；
- 连续失败 3 次在心跳仍新鲜时也判异常；其它作业缺省不看失败次数（行为不变）；
- 监督者默认拉起这枚子进程（10 秒间隔）。
"""

from __future__ import annotations

import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from app import ops_health
from jobs import ops_ready_probe, ops_supervisor


class _Handler(BaseHTTPRequestHandler):
    status = 200
    body = b'{"code": 200, "message": "success", "data": {"ready": true}}'

    def do_GET(self):  # noqa: N802 标准库命名
        self.send_response(self.status)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(self.body)

    def log_message(self, *args):  # 静默测试服务日志
        pass


def _serve(status: int, body: bytes):
    handler = type("_H", (_Handler,), {"status": status, "body": body})
    server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, f"http://127.0.0.1:{server.server_address[1]}/ready"


def test_probe_requires_http_200_and_code_200():
    server, url = _serve(200, b'{"code": 200}')
    try:
        assert ops_ready_probe.probe(url) == (True, None)
    finally:
        server.shutdown()

    server, url = _serve(503, b'{"code": 50301}')
    try:
        assert ops_ready_probe.probe(url) == (False, "http-503")
    finally:
        server.shutdown()

    server, url = _serve(200, b'{"code": 500}')
    try:
        assert ops_ready_probe.probe(url) == (False, "code-500")
    finally:
        server.shutdown()

    server, url = _serve(200, b"not-json")
    try:
        assert ops_ready_probe.probe(url) == (False, "bad-shape")
    finally:
        server.shutdown()


class _FakeStore:
    def __init__(self):
        self.calls = []

    def mark_success(self, job_id, instance_id, **_kw):
        self.calls.append(("success", job_id, instance_id))

    def mark_failure(self, job_id, instance_id, error_code, **_kw):
        self.calls.append(("failure", job_id, instance_id, error_code))


def test_writer_records_success_and_failure():
    writer = ops_ready_probe._HeartbeatWriter(write=True)
    fake = _FakeStore()
    writer._ensure = lambda: fake  # type: ignore[method-assign]
    writer.record(True, None)
    writer.record(False, "http-503")
    assert fake.calls == [
        ("success", ops_ready_probe.JOB_ID, ops_ready_probe.INSTANCE_ID),
        ("failure", ops_ready_probe.JOB_ID, ops_ready_probe.INSTANCE_ID, "http-503"),
    ]


def _row(*, job_id: str, consecutive_failures: int):
    import datetime as dt

    now = dt.datetime.now()
    return {
        "job_id": job_id,
        "instance_id": "probe-1",
        "enabled": 1,
        "last_started_at": now,
        "last_heartbeat_at": now,
        "last_success_at": now if consecutive_failures == 0 else now,
        "deadline_at": None,
        "consecutive_failures": consecutive_failures,
        "backlog": 0,
        "last_error_code": None,
    }


def test_three_consecutive_failures_alert_even_with_fresh_heartbeat():
    policy = {"ops_ready_probe": ops_health.JOB_POLICIES["ops_ready_probe"]}
    healthy = ops_health.evaluate([_row(job_id="ops_ready_probe", consecutive_failures=2)],
                                      policies=policy)
    assert healthy[0].status == ops_health.HEALTHY

    failing = ops_health.evaluate([_row(job_id="ops_ready_probe", consecutive_failures=3)],
                                      policies=policy)
    assert failing[0].status == ops_health.STALE
    assert failing[0].reason == "consecutive_failures_3"


def test_other_jobs_ignore_consecutive_failures_by_default():
    policy = {"ops_worker": ops_health.JOB_POLICIES["ops_worker"]}
    job = ops_health.evaluate([_row(job_id="ops_worker", consecutive_failures=9)],
                                  policies=policy)
    assert job[0].status == ops_health.HEALTHY


def test_supervisor_starts_ready_probe_every_ten_seconds():
    specs = {spec.name: spec for spec in ops_supervisor.DEFAULT_CHILDREN}
    assert "ready_probe" in specs
    spec = specs["ready_probe"]
    assert spec.job_id == "ops_ready_probe"
    assert spec.args == ("--loop", "--interval", "10", "--write")
