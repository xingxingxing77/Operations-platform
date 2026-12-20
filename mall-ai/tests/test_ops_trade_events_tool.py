# -*- coding: utf-8 -*-
"""`trade_events(order_id)` 只读工具的测试：mall-ai 侧的装配、参数校验、返回信封与证据记录。

这条链路分两半：portal 侧的 `GET /internal/ops/trade-events` 由 Java 的 `TradeEventReadApiIT` 覆盖，
本文件覆盖 mall-ai 这一半。

每种"读不到"都配一条正常场景的用例：读不到有三种原因（工具没接线、调用抛异常、业务码非 200），
任何一种都不许被当成"这个订单没有交易事件"——那是把工具故障说成业务结论。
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


# ------------------------------------------------------------------ 装配

def test_trade_events_is_wired_only_into_domain_e():
    """`trade_events` 只挂在 E 域（消息与链路诊断），A~D 域装配不到它；越权工具在装配阶段就不出现。"""
    assert "trade_events" in ops_tools.TOOL_WHITELIST["E"]
    e_tools = set(ops_tools.build_domain_tools("E"))
    assert "trade_events" in e_tools, f"E 域装配集缺台账口：{sorted(e_tools)}"
    for domain in ("A", "B", "C", "D"):
        assert "trade_events" not in ops_tools.build_domain_tools(domain), domain
    # 同时确认 E 域其余三件工具仍在位：白名单里删掉别的名字这里也会失败，避免出现"只剩新工具"的假装配
    assert {"db_readonly:order_history", "db_readonly:es_sync_fail_list",
            "db_readonly:comment_ai_fail_list"} <= e_tools


def test_investigator_script_knows_the_tool_param_name():
    """给模型看的工具说明必须带参数名 `order_id`，否则模型构造不出合法的参数键集，每次调用都会被校验拒绝。"""
    assert ops_tools.tool_param_names("trade_events") == ("order_id",)


# ------------------------------------------------------------------ 参数守卫

def test_params_are_exact_key_set():
    """参数键集必须精确相等，且 `order_id` 是正整数（bool 不算）：多给、少给、负数、布尔都返回 invalid-params，不发请求。"""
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


# ------------------------------------------------------------------ 三种失败各有可区分的读数

def test_unconfigured_is_reported_as_not_configured_not_empty():
    """工具没接线（`trade_events=None`）时返回 `portal-not-configured`，不能返回成"没有事件记录"。"""
    tool = ops_tools._trade_events_tool(None, None)
    res = _run(tool, {"order_id": 7})
    assert res == {"ok": False, "tool": "trade_events", "reason": "portal-not-configured"}


def test_read_failure_and_bad_shape_are_envelopes_not_exceptions():
    """调用抛异常、或返回的不是 Mapping，都收敛成失败信封返回给调用方（不向 Agent 节点抛异常），两种情况的 reason 可以区分。"""
    async def boom(_order_id):
        raise RuntimeError("connect-timeout")
    assert _run(ops_tools._trade_events_tool(boom, None), {"order_id": 7})["reason"] == "read-error:RuntimeError"

    async def wrong_shape(_order_id):
        return ["not-a-mapping"]
    assert _run(ops_tools._trade_events_tool(wrong_shape, None), {"order_id": 7})["reason"] == "portal-bad-shape"


def test_business_rejection_passes_through_with_its_reason():
    """下游给出的业务结论（接口未开放返回 404、内部令牌不对返回 401）原样透传：ok=False 加对应的 reason，并且不记录证据。"""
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
    """成功时 data 原样带回，同时记录一条 E 域证据，payload 里是事件条数和事件类型集合；诊断只看这条证据就能区分"没有回调事件"和"回调被拒"。"""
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
                     "payload": {"summary": "订单 7 的交易事件：1 条",
                                 "event_count": 1,
                                 "event_types": ["pay.callback.rejected"],
                                 "object_ref": {"type": "order", "id": 7},
                                 "scope_source": None}}], sunk


def test_empty_ledger_is_a_real_reading_and_still_evidence():
    """订单没有任何交易事件记录是合法结果（返回空列表）：仍算成功、仍记录证据，`event_count` 为 0。"""
    sunk = []

    def sink(record):
        sunk.append(record)
        return 43

    async def empty(_order_id):
        return {"ok": True, "data": []}

    res = _run(ops_tools._trade_events_tool(empty, sink), {"order_id": 7})
    assert res["ok"] is True and res["data"] == [] and res["evidence_id"] == 43
    assert sunk[0]["payload"] == {"summary": "订单 7 的交易事件：0 条",
                                  "event_count": 0, "event_types": [],
                                  "object_ref": {"type": "order", "id": 7},
                                  "scope_source": None}


# ------------------------------------------------------------------ CLI 侧的 HTTP 接线

class _Resp:
    def __init__(self, status: int, body) -> None:
        self.status_code = status
        self._body = body

    def json(self):
        if isinstance(self._body, Exception):
            raise self._body
        return self._body


class _FakeClient:
    """假 httpx.AsyncClient：记录发出的请求，并按预设返回响应，写法与 tests/test_ops_pay_query_wiring.py 一致。"""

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
    import httpx
    fake = _FakeClient(resp)
    monkeypatch.setattr(httpx, "AsyncClient", lambda **kw: fake)
    return fake


def test_portal_trade_events_maps_the_contract_envelope(monkeypatch):
    """正常情况：HTTP 200 且 code=200 时返回 `{"ok": True, "data": [行…]}`；请求打到 `/internal/ops/trade-events`，参数带 `orderId`，并带内部令牌请求头。"""
    fake = _install(monkeypatch, _Resp(200, {"code": 200, "data": _rows()}))
    out = asyncio.run(ops_diagnose._portal_trade_events("http://portal:8085/", TOKEN)(7))
    # 判据同步（L5c 轨迹字段）：信封带 `attempts`（单次成功传输 = 1，重试时由传输层上报真实次数）
    assert out == {"ok": True, "attempts": 1, "data": _rows()}
    call = fake.calls[0]
    assert call["url"] == "http://portal:8085/internal/ops/trade-events"
    assert call["params"]["orderId"] == 7 and call["params"]["limit"] == 50
    assert call["headers"]["X-Mall-Internal-Token"] == TOKEN

    # 下面几种失败一律 ok=False，且 reason 能区分开，不能返回成"没有事件记录"
    for resp, expect in ((_Resp(404, {"code": 404}), "read-http:404"),
                         (_Resp(200, {"code": 404, "message": "limit 必须在 1~200 之间"}), "read-code:404"),
                         (_Resp(200, ValueError("boom")), "read-bad-json")):
        _install(monkeypatch, resp)
        bad = asyncio.run(ops_diagnose._portal_trade_events("http://portal:8085", TOKEN)(7))
        assert bad["ok"] is False and bad["reason"] == expect, (resp.status_code, bad)


def test_runtime_tools_for_wires_trade_events_into_domain_e(monkeypatch):
    """`_db_runtime(...).tools_for("E")` 装配出来的 `trade_events` 必须是真实接线，而不是 None。

    如果这里退化成 None，工具只会返回 `portal-not-configured`，而这个失败信封看起来和"业务上查不到"很像，
    诊断结论就会被误导。本用例用真实的配置对象加假的 httpx 客户端，一路读到返回的数据。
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
