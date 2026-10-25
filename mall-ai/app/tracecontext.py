# -*- coding: utf-8 -*-
"""W3C Trace Context（traceparent）解析/生成与请求内上下文。

mall-ai 自身没有 OTel SDK：本模块只做 W3C 1.0 的格式校验与 ID 生成，导出由
`app.tracing` 的轻量 Zipkin 适配负责。⛔ 从随机串或时间戳猜 trace/span；
⛔ 把上游头原样当成本地 span（必须新建一个 span_id，父 ID 指向上游）。
"""

from __future__ import annotations

import contextvars
import re
import secrets
from dataclasses import dataclass

_HEADER = re.compile(r"^([0-9a-f]{2})-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})(?:-.*)?$")
_HEX_TRACE = re.compile(r"^[0-9a-f]{32}$")
_HEX_SPAN = re.compile(r"^[0-9a-f]{16}$")


@dataclass(frozen=True)
class TraceContext:
    trace_id: str
    span_id: str
    sampled: bool = True
    parent_span_id: str | None = None


_CURRENT: contextvars.ContextVar[TraceContext | None] = contextvars.ContextVar(
    "mall_ai_trace_context", default=None)


def _all_zero(value: str) -> bool:
    return set(value) == {"0"}


def parse_traceparent(raw: object) -> TraceContext | None:
    """解析上游 traceparent；非法/全 0/ff 版本返回 None（不猜）。"""
    if not isinstance(raw, str) or not raw.strip():
        return None
    match = _HEADER.match(raw.strip())
    if not match:
        return None
    version, trace_id, span_id, flags = match.groups()
    if version == "ff":
        return None
    if _all_zero(trace_id) or _all_zero(span_id):
        return None
    return TraceContext(trace_id=trace_id, span_id=span_id,
                        sampled=(int(flags, 16) & 1) == 1)


def new_trace(*, sampled: bool = True) -> TraceContext:
    """新建根 trace（后台作业没有上游头时用；⛔ 复用随机数冒充上游）。"""
    return TraceContext(trace_id=secrets.token_hex(16), span_id=secrets.token_hex(8),
                        sampled=sampled)


def child_context(parent: TraceContext) -> TraceContext:
    """在当前 trace 下新建一个 span；父 ID 指向上游/当前 span。"""
    return TraceContext(trace_id=parent.trace_id, span_id=secrets.token_hex(8),
                        sampled=parent.sampled, parent_span_id=parent.span_id)


def format_traceparent(ctx: TraceContext) -> str:
    """生成下游 header；调用方保证 ctx 是本模块产生的合法 ID。"""
    flags = "01" if ctx.sampled else "00"
    return f"00-{ctx.trace_id}-{ctx.span_id}-{flags}"


def is_valid_trace_id(value: str | None) -> bool:
    return bool(value) and bool(_HEX_TRACE.fullmatch(value))


def is_valid_span_id(value: str | None) -> bool:
    return bool(value) and bool(_HEX_SPAN.fullmatch(value))


def current() -> TraceContext | None:
    return _CURRENT.get()


def set_current(ctx: TraceContext | None):
    return _CURRENT.set(ctx)


def reset(token) -> None:
    _CURRENT.reset(token)


def current_traceparent() -> str | None:
    """出站请求用：当前有上下文才生成，⛔ 编一个随机 trace。"""
    ctx = _CURRENT.get()
    return format_traceparent(ctx) if ctx is not None else None
