# -*- coding: utf-8 -*-
"""P2-2 工具护栏：JSON Schema 与参数清单同源；同参缓存；超时转失败信封。"""

from __future__ import annotations

import asyncio

from app.tools import ops_tools


def test_tool_schema_covers_every_whitelisted_tool():
    for role, names in ops_tools.TOOL_WHITELIST.items():
        assert names, f"{role} 白名单不应为空（阳性对照）"
        for name in names:
            schema = ops_tools.tool_schema(name)
            params = list(ops_tools.tool_param_names(name))
            assert schema["type"] == "object"
            assert list(schema["properties"]) == params
            assert schema["required"] == params
            assert schema["additionalProperties"] is False


def test_schema_limit_is_capped_to_rows():
    schema = ops_tools.tool_schema("db_readonly:order_history")
    assert schema["properties"]["limit"]["maximum"] == ops_tools.MAX_ROWS
    assert schema["properties"]["order_id"]["type"] == "integer"


def test_schema_string_params_are_strings():
    assert ops_tools.tool_schema("active_pay_query")["properties"]["order_sn"]["type"] == "string"
    assert ops_tools.tool_schema("search_runbook")["properties"]["query"]["type"] == "string"


async def test_guard_tools_caches_identical_calls():
    calls: list[dict] = []

    async def tool(params):
        calls.append(dict(params))
        return {"ok": True, "data": params}

    guarded = ops_tools.guard_tools({"t": tool}, cache={})
    first = await guarded["t"]({"order_id": 11})
    second = await guarded["t"]({"order_id": 11})
    assert first is second and len(calls) == 1
    await guarded["t"]({"order_id": 12})
    assert len(calls) == 2


async def test_guard_tools_timeout_returns_failure_envelope():
    async def slow(params):
        await asyncio.sleep(0.2)
        return {"ok": True}

    guarded = ops_tools.guard_tools({"slow_tool": slow}, timeout_seconds=0.01)
    result = await guarded["slow_tool"]({})
    assert result["ok"] is False and result["error"] == "tool-timeout"
    assert result["attempts"] == 1 and result["dependency"] == "unknown"


async def test_guard_tools_cache_is_keyed_by_params():
    """对照：缓存键按参数隔离，不同参数各算一次；同参数命中时不再调用。"""
    calls = []

    async def tool(params):
        calls.append(params["n"])
        return {"ok": True, "n": params["n"]}

    cache: dict = {}
    guarded = ops_tools.guard_tools({"t": tool}, cache=cache)
    await guarded["t"]({"n": 1})
    await guarded["t"]({"n": 1})
    await guarded["t"]({"n": 2})
    assert calls == [1, 2]
    assert len(cache) == 2
