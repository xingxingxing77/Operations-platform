# -*- coding: utf-8 -*-
"""L5b 只读 HTTP 判据：async 客户端、连接/5xx 至多重试一次、429/4xx 不重试。"""

from __future__ import annotations

import httpx
import pytest

from jobs import ops_diagnose


def _factory(handler):
    def make():
        return httpx.AsyncClient(transport=httpx.MockTransport(handler),
                                 timeout=httpx.Timeout(0.2))
    return make


def _ok_payload(kind: str) -> dict:
    if kind == "pay":
        return {"code": 200, "data": {"trade_status": "TRADE_SUCCESS", "amount": 1,
                                      "channel": "probe"}}
    return {"code": 200, "data": [{"event_type": "pay.callback.rejected"}]}


async def test_pay_query_retries_once_on_503_then_succeeds(monkeypatch):
    monkeypatch.setattr(ops_diagnose, "RETRY_BACKOFF_SECONDS", 0)
    calls: list = []

    async def handler(request):
        calls.append(str(request.url))
        if len(calls) == 1:
            return httpx.Response(503, json={"code": 503})
        return httpx.Response(200, json=_ok_payload("pay"))

    query = ops_diagnose._portal_pay_query("http://portal", "tok", client_factory=_factory(handler))
    out = await query("SO-1")
    assert out["ok"] is True and out["data"]["trade_status"] == "TRADE_SUCCESS"
    assert len(calls) == 2


@pytest.mark.parametrize("status", [429, 401, 403, 404, 400])
async def test_pay_query_does_not_retry_non_retryable_status(status, monkeypatch):
    monkeypatch.setattr(ops_diagnose, "RETRY_BACKOFF_SECONDS", 0)
    calls: list = []

    async def handler(request):
        calls.append(str(request.url))
        return httpx.Response(status, json={"code": status})

    query = ops_diagnose._portal_pay_query("http://portal", "tok", client_factory=_factory(handler))
    out = await query("SO-1")
    assert out["ok"] is False and out["reason"] == f"channel-http:{status}"
    assert len(calls) == 1


async def test_pay_query_retries_once_on_transport_error(monkeypatch):
    monkeypatch.setattr(ops_diagnose, "RETRY_BACKOFF_SECONDS", 0)
    calls: list = []

    async def handler(request):
        calls.append(str(request.url))
        if len(calls) == 1:
            raise httpx.ConnectError("boom")
        return httpx.Response(200, json=_ok_payload("pay"))

    query = ops_diagnose._portal_pay_query("http://portal", "tok", client_factory=_factory(handler))
    out = await query("SO-1")
    assert out["ok"] is True and len(calls) == 2


async def test_trade_events_uses_the_same_retry_policy(monkeypatch):
    monkeypatch.setattr(ops_diagnose, "RETRY_BACKOFF_SECONDS", 0)
    calls: list = []

    async def handler(request):
        calls.append(str(request.url))
        if len(calls) == 1:
            return httpx.Response(504)
        return httpx.Response(200, json=_ok_payload("trade"))

    read = ops_diagnose._portal_trade_events("http://portal", "tok", client_factory=_factory(handler))
    out = await read(10017)
    assert out["ok"] is True and len(calls) == 2
    assert out["data"][0]["event_type"] == "pay.callback.rejected"


async def test_transport_error_twice_is_exactly_two_attempts(monkeypatch):
    monkeypatch.setattr(ops_diagnose, "RETRY_BACKOFF_SECONDS", 0)
    calls: list = []

    async def handler(request):
        calls.append(str(request.url))
        raise httpx.ConnectTimeout("slow")

    read = ops_diagnose._portal_trade_events("http://portal", "tok", client_factory=_factory(handler))
    out = await read(10017)
    assert out["ok"] is False and out["reason"].startswith("read-error:")
    assert len(calls) == 2
