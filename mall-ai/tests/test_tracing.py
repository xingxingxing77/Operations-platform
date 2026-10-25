# -*- coding: utf-8 -*-
"""L1c lightweight tracing：Zipkin span 形状、批量导出、/ops 中间件。

零服务：导出用注入的 post 函数，HTTP 用 FastAPI TestClient。
"""

from __future__ import annotations

from types import SimpleNamespace

from fastapi import FastAPI
from fastapi.testclient import TestClient

from app import tracing
from app.tracecontext import TraceContext, current

TRACE = "4bf92f3577b34da6a3ce929d0e0e4736"
PARENT = "00f067aa0ba902b7"


def _ctx(span: str = "aaaaaaaaaaaaaaaa") -> TraceContext:
    return TraceContext(trace_id=TRACE, span_id=span, sampled=True, parent_span_id=PARENT)


def _settings(endpoint=None):
    return SimpleNamespace(ops_trace_zipkin_endpoint=endpoint,
                           ops_trace_service_name="mall-ai",
                           ops_trace_max_queue=10)


def test_zipkin_span_shape_and_tag_truncation():
    span = tracing.zipkin_span(_ctx(), "GET /ops/ping", 1_000_000_000, 1_000_123_000,
                               "mall-ai", {"http.status_code": 200, "gone": None,
                                           "long": "x" * 300})
    assert span["traceId"] == TRACE
    assert span["id"] == "aaaaaaaaaaaaaaaa"
    assert span["parentId"] == PARENT
    assert span["name"] == "GET /ops/ping"
    assert span["timestamp"] == 1_000_000
    assert span["duration"] == 123
    assert span["localEndpoint"] == {"serviceName": "mall-ai"}
    assert span["tags"]["http.status_code"] == "200"
    assert "gone" not in span["tags"]
    assert len(span["tags"]["long"]) <= 257


def test_exporter_disabled_when_endpoint_missing():
    calls = []
    exporter = tracing.SpanExporter(None, post=lambda endpoint, spans: calls.append((endpoint, spans)))
    exporter.export(_ctx(), "op", 0, 1_000)
    exporter.close()
    assert exporter.enabled is False
    assert calls == []


def test_exporter_batches_and_posts_on_close():
    calls = []
    exporter = tracing.SpanExporter("http://zipkin", post=lambda endpoint, spans: calls.append((endpoint, spans)))
    exporter.export(_ctx(), "op-1", 0, 1_000)
    exporter.export(_ctx("bbbbbbbbbbbbbbbb"), "op-2", 0, 2_000)
    exporter.close()
    assert calls, "至少一批导出"
    assert all(endpoint == "http://zipkin" for endpoint, _ in calls)
    spans = [span for _, batch in calls for span in batch]
    assert {span["name"] for span in spans} == {"op-1", "op-2"}


def test_middleware_only_traces_ops_requests_with_valid_traceparent():
    tracing.reset_exporter_for_tests()
    app = FastAPI()
    app.state.settings = _settings(None)
    tracing.install(app)

    @app.get("/ops/ping")
    def ops_ping():
        ctx = current()
        return {"trace": ctx.trace_id if ctx else None}

    @app.get("/health")
    def health():
        return {"ok": True}

    client = TestClient(app)
    header = {"traceparent": f"00-{TRACE}-{PARENT}-01"}

    traced = client.get("/ops/ping", headers=header)
    assert traced.status_code == 200
    assert traced.headers["X-Trace-Id"] == TRACE
    assert traced.json()["trace"] == TRACE
    assert current() is None  # 请求结束后上下文已复位

    untraced = client.get("/ops/ping")
    assert "X-Trace-Id" not in untraced.headers

    non_ops = client.get("/health", headers=header)
    assert "X-Trace-Id" not in non_ops.headers

    tracing.reset_exporter_for_tests()
