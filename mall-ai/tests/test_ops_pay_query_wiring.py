# -*- coding: utf-8 -*-
"""把支付渠道查单口接进 `active_pay_query` 工具的测试。

曾被修复的缺口：`jobs/ops_diagnose._db_runtime.tools_for` 把 `pay_query` 写死成 `None` ⇒ 支付域
`active_pay_query` 恒返回 `channel-not-configured` ⇒ 拿不到权威渠道读数 ⇒ 分析师判证据不足
⇒ `recommended_action=null` ⇒ 无修复计划可起草 ⇒ 端到端走不到 `RESOLVED`。

保护的行为：`_portal_pay_query(portal_base, token)` 的契约封装（成功信封、三种失败形状、请求形制），
以及它接进工具层后的信封（工具落一条证据、`ok` 字段在）。
"""

from __future__ import annotations

import asyncio

import httpx
import pytest

from app.tools import ops_tools
from jobs import ops_diagnose

TOKEN = "it-internal-token"


class _Resp:
    def __init__(self, status: int, body) -> None:
        self.status_code = status
        self._body = body

    def json(self):
        if isinstance(self._body, Exception):
            raise self._body
        return self._body


class _FakeClient:
    """假 httpx.AsyncClient：记录请求、按预设返回；异步上下文与同步上下文同形（实现改走 AsyncClient）。"""

    def __init__(self, resp: _Resp) -> None:
        self.resp = resp
        self.calls: list[dict] = []

    async def __aenter__(self):
        return self

    async def __aexit__(self, *exc):
        return False

    async def get(self, url, params=None, headers=None):
        self.calls.append({"url": url, "params": params, "headers": headers})
        return self.resp


def _install(monkeypatch, resp: _Resp) -> _FakeClient:
    fake = _FakeClient(resp)
    monkeypatch.setattr(httpx, "AsyncClient", lambda **kw: fake)
    return fake


def _query(monkeypatch, resp: _Resp):
    fake = _install(monkeypatch, resp)
    fn = ops_diagnose._portal_pay_query("http://portal:8085/", TOKEN)
    out = asyncio.run(fn("SO-1"))
    return out, fake


def test_pay_query_maps_contract_envelope_ok(monkeypatch):
    """成功案：200 + code=200 ⇒ ok 信封带 trade_status/amount/channel；请求形制为 orderSn 查询参数 + 内部令牌头。"""
    out, fake = _query(monkeypatch, _Resp(200, {"code": 200, "data": {
        "order_id": 9000011, "order_sn": "SO-1", "trade_status": "TRADE_SUCCESS",
        "amount": "198.00", "channel": "local_stub"}}))
    assert out["ok"] is True and out["data"]["trade_status"] == "TRADE_SUCCESS"
    assert out["data"]["amount"] == "198.00" and out["data"]["channel"] == "local_stub"
    call = fake.calls[0]
    assert call["url"] == "http://portal:8085/internal/ops/payments/active-query"
    assert call["params"] == {"orderSn": "SO-1"}
    assert call["headers"]["X-Mall-Internal-Token"] == TOKEN


def test_pay_query_fails_soft_on_all_failure_shapes(monkeypatch):
    """三种失败形状一律返回 ok=False + 可读 reason（工具层承诺 fail-soft，不向外抛异常）。"""
    cases = [
        (_Resp(409, {"code": 409}), "channel-http:409"),
        (_Resp(200, {"code": 409, "message": "CHANNEL_UNAVAILABLE"}), "channel-code:409"),
        (_Resp(200, ValueError("boom")), "channel-bad-json"),
    ]
    for resp, expect in cases:
        out, _ = _query(monkeypatch, resp)
        assert out["ok"] is False and out["reason"] == expect, (resp.status_code, out)

    # 连接异常（httpx.ConnectError）⇒ reason 记为 channel-error；遵守"渠道不可用就明确失败（503 OPS_CHANNEL_UNAVAILABLE），绝不静默改调真实渠道"的约定
    class _Boom(_FakeClient):
        async def get(self, url, params=None, headers=None):
            raise httpx.ConnectError("refused")

    monkeypatch.setattr(httpx, "AsyncClient", lambda **kw: _Boom(_Resp(200, {})))
    out = asyncio.run(ops_diagnose._portal_pay_query("http://portal:8085", TOKEN)("SO-1"))
    assert out["ok"] is False and out["reason"] == "channel-error:ConnectError"


def test_wired_pay_query_feeds_tool_envelope_and_evidence(monkeypatch):
    """接进工具层：`active_pay_query` 返回 ok 信封并真落一条证据；未接线时同一调用返回 channel-not-configured。"""
    _install(monkeypatch, _Resp(200, {"code": 200, "data": {
        "trade_status": "TRADE_SUCCESS", "amount": "198.00", "channel": "local_stub"}}))
    records: list = []

    def sink(rec):                       # 真 sink 返回证据 id（records.append 只会返回 None）
        records.append(rec)
        return 90 + len(records)

    tools = ops_tools.build_domain_tools(
        "B", pay_query=ops_diagnose._portal_pay_query("http://portal:8085", TOKEN),
        evidence_sink=sink)
    out = asyncio.run(tools["active_pay_query"]({"order_sn": "SO-1"}))
    assert out["ok"] is True and out["evidence_id"] == 91
    # 判据同步（L5a 事实信封 + L5c 轨迹字段）：证据 payload 带完整事实信封
    #（source_ref/observed_at/facts/截断标记/attempts），无 scope 时 order_sn 解析不出对象 ⇒ object_ref=None
    assert len(records) == 1
    row = records[0]
    assert row["domain"] == "B" and row["source_type"] == 2 and row["reference_id"] == "SO-1"
    payload = row["payload"]
    assert payload["trade_status"] == "TRADE_SUCCESS" and payload["amount"] == "198.00"
    assert payload["scope_source"] is None and payload["object_ref"] is None
    assert payload["source_ref"]["kind"] == "http"
    assert payload["source_ref"]["query_id"] == "active_pay_query"
    assert payload["facts"]["channel"] == "local_stub"
    assert payload["attempts"] == 1 and payload["truncated"] is False
    # 反向对照：未接线（pay_query=None）时同一调用返回 channel-not-configured —— 正是被修复的缺口形状
    bare = ops_tools.build_domain_tools("B", evidence_sink=sink)
    assert asyncio.run(bare["active_pay_query"]({"order_sn": "SO-1"}))["reason"] == "channel-not-configured"


def test_runtime_tools_for_wires_pay_query_into_domain_b(monkeypatch):
    """`_db_runtime(...).tools_for("B")` 必须真正接好 `active_pay_query`，而不是留 None。

    如果把 `tools_for` 的 `pay_query` 改回 `None`，本用例会立刻失败（实得 `channel-not-configured`）。
    """
    monkeypatch.setenv("MALL_OPS_READER_PASSWORD", "fake-reader-pw")
    monkeypatch.setenv("MALL_OPS_WRITER_PASSWORD", "fake-writer-pw")
    _install(monkeypatch, _Resp(200, {"code": 200, "data": {
        "trade_status": "TRADE_SUCCESS", "amount": "198.00", "channel": "local_stub"}}))
    from app.config import Settings
    settings = Settings(llm_base_url="http://it", llm_model="it", llm_api_key="it",
                        internal_token=TOKEN, portal_base_url="http://portal:8085",
                        ops_worker_id="it-w", ops_db_host="127.0.0.1", ops_db_port=3307,
                        ops_db_name="mall")
    runtime = ops_diagnose._db_runtime(settings)
    out = asyncio.run(runtime.tools_for("B")["active_pay_query"]({"order_sn": "SO-1"}))
    assert out["ok"] is True, f"active_pay_query 未接线（实得 {out.get('reason')}）"
