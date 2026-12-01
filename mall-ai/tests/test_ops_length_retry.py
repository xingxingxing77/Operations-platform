# -*- coding: utf-8 -*-
"""R4c 截断自动补发：length ⇒ 用更大输出上限重试一次；两次 length 记 exhausted。"""

from __future__ import annotations

import asyncio

from jobs.ops_diagnose import call_with_length_retry


def _run(coro):
    return asyncio.run(coro)


def test_length_then_stop_retries_once_with_retry_budget():
    state = {"finish": "length", "calls": 0, "retry_tokens": None}

    async def base(_messages):
        state["calls"] += 1
        return "first"

    async def retry(_messages):
        state["calls"] += 1
        state["finish"] = "stop"
        return "second"

    def make_retry(max_tokens):
        state["retry_tokens"] = max_tokens
        return retry

    executor = call_with_length_retry(base, make_retry, lambda: state["finish"], 2000)
    assert _run(executor([{"role": "user", "content": "x"}])) == "second"
    assert state["calls"] == 2
    assert state["retry_tokens"] == 2000


def test_double_length_marks_exhausted():
    state = {"finish": "length", "calls": 0, "exhausted": 0}

    async def base(_messages):
        state["calls"] += 1
        return "first"

    async def retry(_messages):
        state["calls"] += 1
        return "second"

    executor = call_with_length_retry(
        base, lambda _mt: retry, lambda: state["finish"], 2000,
        on_exhausted=lambda: state.__setitem__("exhausted", state["exhausted"] + 1))
    assert _run(executor([])) == "second"
    assert state["calls"] == 2
    assert state["exhausted"] == 1


def test_non_length_does_not_retry():
    state = {"finish": "stop", "calls": 0}

    async def base(_messages):
        state["calls"] += 1
        return "only"

    executor = call_with_length_retry(
        base, lambda _mt: (_ for _ in ()).throw(AssertionError("不应重试")),
        lambda: state["finish"], 2000)
    assert _run(executor([])) == "only"
    assert state["calls"] == 1
