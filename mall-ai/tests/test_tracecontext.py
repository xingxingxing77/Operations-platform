# -*- coding: utf-8 -*-
"""W3C traceparent 解析/生成：合法往返、外来版本、全 0/大小写/ff 版本拒绝。"""

from __future__ import annotations

from app import tracecontext

TRACE = "4bf92f3577b34da6a3ce929d0e0e4736"
SPAN = "00f067aa0ba902b7"


def test_parse_sampled_and_not_sampled():
    sampled = tracecontext.parse_traceparent(f"00-{TRACE}-{SPAN}-01")
    assert sampled is not None
    assert (sampled.trace_id, sampled.span_id, sampled.sampled) == (TRACE, SPAN, True)

    not_sampled = tracecontext.parse_traceparent(f"00-{TRACE}-{SPAN}-00")
    assert not_sampled is not None and not_sampled.sampled is False


def test_parse_future_version_with_suffix():
    ctx = tracecontext.parse_traceparent(f"01-{TRACE}-{SPAN}-01-extra")
    assert ctx is not None and ctx.trace_id == TRACE


def test_reject_invalid_headers_not_guess():
    for raw in (
        None,
        "",
        "garbage",
        f"00-{'0' * 32}-{SPAN}-01",
        f"00-{TRACE}-{'0' * 16}-01",
        f"00-{TRACE.upper()}-{SPAN}-01",
        f"ff-{TRACE}-{SPAN}-01",
    ):
        assert tracecontext.parse_traceparent(raw) is None


def test_child_creates_new_span_with_parent():
    parent = tracecontext.parse_traceparent(f"00-{TRACE}-{SPAN}-01")
    assert parent is not None
    child = tracecontext.child_context(parent)
    assert child.trace_id == TRACE
    assert child.parent_span_id == SPAN
    assert child.span_id != SPAN and len(child.span_id) == 16
    assert tracecontext.format_traceparent(child).endswith("-01")
    assert tracecontext.format_traceparent(child).startswith(f"00-{TRACE}-")


def test_new_trace_ids_are_w3c_shaped():
    ctx = tracecontext.new_trace()
    assert tracecontext.is_valid_trace_id(ctx.trace_id)
    assert tracecontext.is_valid_span_id(ctx.span_id)
    assert tracecontext.is_valid_trace_id("x") is False
