# -*- coding: utf-8 -*-
"""MO-D104-7c 判据：`trade_events(order_id)` 只读工具（台账口的 mall-ai 侧接线）。

它验的是「H2 能不能从工具层读到」这一条链的后半：portal 那半（`GET /internal/ops/trade-events`）
由 `TradeEventReadApiIT` 打，本文件打装配/参数/信封/sink 这半。

🔴 反证格都配阳性对照（§6-1）：「读不到」有三档（未接线 / 抛 / 业务码非 200），⛔ 任何一档都不许
被写成「台账里没有事件」—— 那是把工具坏了伪装成业务结论，正是 7f-F 那族缺陷的形状。
"""

from __future__ import annotations

import asyncio

from app.config import Settings
from app.tools import ops_tools
from jobs import ops_diagnose

TOKEN = "it-internal-token"


def _run(tool, params):
    return asyncio.run(tool(params))


def _rows():
    return [{"event_type": "pay.callback.rejected", "source": "alipay-notify",
             "order_sn": "SO-1", "payload": {"stage": "sign"}}]


# ------------------------------------------------------------------ 装配面

def test_trade_events_is_wired_only_into_domain_e():
    """装配面：`trade_events` 只挂 E 域（消息与链路）；A~D 装配不到它 = 越权工具在装配期就不出现。"""
    assert "trade_events" in ops_tools.TOOL_WHITELIST["E"]
    e_tools = set(ops_tools.build_domain_tools("E"))
    assert "trade_events" in e_tools, f"E 域装配集缺台账口：{sorted(e_tools)}"
    for domain in ("A", "B", "C", "D"):
        assert "trade_events" not in ops_tools.build_domain_tools(domain), domain
    # 阳性对照：E 域其余三件照旧在位（摘掉白名单里别的名字也会红，这条防止「只剩新工具」的假装配）
    assert {"db_readonly:order_history", "db_readonly:es_sync_fail_list",
            "db_readonly:comment_ai_fail_list"} <= e_tools


def test_investigator_script_knows_the_tool_param_name():
    """7f-E 那条纪律的同族：话术必须渲染出 `order_id`，否则模型给不出合法键集、每次调用都被拒。"""
    assert ops_tools.tool_param_names("trade_events") == ("order_id",)


# ------------------------------------------------------------------ 参数守卫

def test_params_are_exact_key_set():
    """键集精确相等 + 正整数（bool 不算）：多给/少给/负数/布尔一律 invalid-params，⛔ 不发请求。"""
    calls = []

    async def spy(order_id):
        calls.append(order_id)
        return {"ok": True, "data": _rows()}

    tool = ops_tools._trade_events_tool(spy, None)
    assert _run(tool, {"order_id": 7}).get("ok") is True and calls == [7]
    for bad in ({"order_id": 0}, {"order_id": -3}, {"order_id": True}, {"order_id": "7"},
                {}, {"order_id": 7, "limit": 5}, {"limit": 5}):
        res = _run(tool, bad)
        assert res["ok"] is False and str(res["reason"]).startswith("invalid-params"), bad
    assert _run(tool, "not-a-mapping")["reason"] == "invalid-params:not-a-mapping"
    assert calls == [7], f"非法参数不该发出请求：{calls}"


# ------------------------------------------------------------------ 三档失败各有读数

def test_unconfigured_is_reported_as_not_configured_not_empty():
    """未接线（trade_events=None）⇒ `portal-not-configured`，⛔ 不许回成「台账空」。"""
    tool = ops_tools._trade_events_tool(None, None)
    res = _run(tool, {"order_id": 7})
    assert res == {"ok": False, "tool": "trade_events", "reason": "portal-not-configured"}


def test_read_failure_and_bad_shape_are_envelopes_not_exceptions():
    """抛 / 返回非 Mapping ⇒ 都收成失败信封（工具层承诺 ⛔ 不抛给节点），且 reason 分得开。"""
    async def boom(_order_id):
        raise RuntimeError("connect-timeout")
    assert _run(ops_tools._trade_events_tool(boom, None), {"order_id": 7})["reason"] == "read-error:RuntimeError"

    async def wrong_shape(_order_id):
        return ["not-a-mapping"]
    assert _run(ops_tools._trade_events_tool(wrong_shape, None), {"order_id": 7})["reason"] == "portal-bad-shape"


def test_business_rejection_passes_through_with_its_reason():
    """门控关（404）/ token 坏（401）这类下游结论原样透传：ok=False + 那一档的 reason，不写证据。"""
    sunk = []

    def sink(record):
        sunk.append(record)
        return 1

    async def denied(_order_id):
        return {"ok": False, "reason": "read-http:404"}

    res = _run(ops_tools._trade_events_tool(denied, sink), {"order_id": 7})
    assert res["ok"] is False and res["reason"] == "read-http:404"
    assert sunk == [], "失败路径不许落证据（证据只在成功路径上）"


# ------------------------------------------------------------------ 成功路径与证据

def test_success_returns_rows_and_sinks_evidence_with_types():
    """成功 ⇒ data 原样带回 + 证据落 E 域、payload 里是「事件数 + 事件类型集」（诊断读它就能分 H1/H2）。"""
    sunk = []

    def sink(record):
        sunk.append(record)
        return 42

    async def ok(_order_id):
        return {"ok": True, "data": _rows()}

    res = _run(ops_tools._trade_events_tool(ok, sink), {"order_id": 7})
    assert res["ok"] is True and res["data"] == _rows()
    assert res["evidence_id"] == 42
    assert sunk == [{"domain": "E", "source_type": 2, "reference_id": "trade-events:7",
                     "payload": {"event_count": 1,
                                 "event_types": ["pay.callback.rejected"]}}], sunk


def test_empty_ledger_is_a_real_reading_and_still_evidence():
    """空台账是**合法读数**（H1 场景就是「没有任何回调行」）⇒ 仍算成功、仍落证据，event_count=0。"""
    sunk = []

    def sink(record):
        sunk.append(record)
        return 43

    async def empty(_order_id):
        return {"ok": True, "data": []}

    res = _run(ops_tools._trade_events_tool(empty, sink), {"order_id": 7})
    assert res["ok"] is True and res["data"] == [] and res["evidence_id"] == 43
    assert sunk[0]["payload"] == {"event_count": 0, "event_types": []}


# ------------------------------------------------------------------ CLI 接线（承重格）

class _Resp:
    def __init__(self, status: int, body) -> None:
        self.status_code = status
        self._body = body

    def json(self):
        if isinstance(self._body, Exception):
            raise self._body
        return self._body


class _FakeClient:
    """假 httpx.Client：记录请求、按预设返回（形制照 tests/test_ops_pay_query_wiring.py）。"""

    def __init__(self, resp: _Resp) -> None:
        self.resp = resp
        self.calls: list[dict] = []

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False

    def get(self, url, params=None, headers=None):
        self.calls.append({"url": url, "params": params, "headers": headers})
        return self.resp


def _install(monkeypatch, resp: _Resp) -> _FakeClient:
    import httpx
    fake = _FakeClient(resp)
    monkeypatch.setattr(httpx, "Client", lambda **kw: fake)
    return fake


def test_portal_trade_events_maps_the_contract_envelope(monkeypatch):
    """正案：200 + code=200 ⇒ `{"ok": True, "data": [行…]}`；请求形制 = `/internal/ops/trade-events` + `orderId` + 内部令牌头。"""
    fake = _install(monkeypatch, _Resp(200, {"code": 200, "data": _rows()}))
    out = asyncio.run(ops_diagnose._portal_trade_events("http://portal:8085/", TOKEN)(7))
    assert out == {"ok": True, "data": _rows()}
    call = fake.calls[0]
    assert call["url"] == "http://portal:8085/internal/ops/trade-events"
    assert call["params"]["orderId"] == 7 and call["params"]["limit"] == 50
    assert call["headers"]["X-Mall-Internal-Token"] == TOKEN

    # 失败四形状一律 ok=False + 分得开的 reason（⛔ 不许回成「台账空」）
    for resp, expect in ((_Resp(404, {"code": 404}), "read-http:404"),
                         (_Resp(200, {"code": 404, "message": "limit 必须在 1~200 之间"}), "read-code:404"),
                         (_Resp(200, ValueError("boom")), "read-bad-json")):
        _install(monkeypatch, resp)
        bad = asyncio.run(ops_diagnose._portal_trade_events("http://portal:8085", TOKEN)(7))
        assert bad["ok"] is False and bad["reason"] == expect, (resp.status_code, bad)


def test_runtime_tools_for_wires_trade_events_into_domain_e(monkeypatch):
    """🔴 本批承重格（7f-F 同族）：`_db_runtime(...).tools_for("E")` 的 `trade_events` 不是 None 接线。

    变异（把 `tools_for` 里的 `trade_events=` 改回 `None`）⇒ 本格恰红（实得 `portal-not-configured`）；
    写死 None 的那一版读数是「工具恒失败」，而失败信封长得很像「业务上查不到」⇒ H2 转实白做。
    """
    monkeypatch.setenv("MALL_OPS_READER_PASSWORD", "fake-reader-pw")
    monkeypatch.setenv("MALL_OPS_WRITER_PASSWORD", "fake-writer-pw")
    _install(monkeypatch, _Resp(200, {"code": 200, "data": _rows()}))
    settings = Settings(llm_base_url="http://it", llm_model="it", llm_api_key="it",
                        internal_token=TOKEN, portal_base_url="http://portal:8085",
                        ops_worker_id="it-w", ops_db_host="127.0.0.1", ops_db_port=3307,
                        ops_db_name="mall")
    runtime = ops_diagnose._db_runtime(settings)
    tools = runtime.tools_for("E")
    assert "trade_events" in tools, f"E 域装配集：{sorted(tools)}"
    out = asyncio.run(tools["trade_events"]({"order_id": 7}))
    assert out["ok"] is True, f"trade_events 未接线（实得 {out.get('reason')}）"
    assert out["data"] == _rows()
