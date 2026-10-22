"""SSE 帧编码。

前端解析器（mall-app-web/src/utils/ai-sse.ts）用两条正则识别一帧：event: 行与 data: 行，
缺任何一条就整帧丢弃。因此事件类型靠 SSE 的 event: 行区分，而不是 data JSON 里的 type 字段，
编码格式必须与消费方逐字对齐。

每帧的 data: 必须是单行紧凑 JSON：json.dumps 配 separators=(",",":") 会把字符串内的
换行、制表符转义成两字符序列，物理行不会被打断（ensure_ascii=False 保留中文时同样安全，
控制字符仍走 \\uXXXX 转义）。
"""

from __future__ import annotations

import json
from collections.abc import Mapping, Sequence

EVENTS = ("delta", "card", "ask", "done")


def encode_frame(event: str, payload: Mapping[str, object]) -> str:
    if event not in EVENTS:
        raise ValueError(f"未知事件类型 {event!r}，四类之外不收（前端解析器 default 分支会丢帧）")
    body = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
    if "\n" in body:
        raise AssertionError("data 行出现裸换行，违反 B-F9 的「单行」口径")
    return f"event: {event}\ndata: {body}\n\n"


def delta(text: str) -> str:
    return encode_frame("delta", {"text": text})


def card(kind: str, items: Sequence[Mapping[str, object]], note: str | None = None,
         preference_hint: str | None = None) -> str:
    payload: dict[str, object] = {"kind": kind, "items": list(items)}
    if note is not None:
        payload["note"] = note
    if preference_hint is not None:
        payload["preferenceHint"] = preference_hint
    return encode_frame("card", payload)


def ask(question: str, collected: Mapping[str, object] | None = None,
        options: Sequence[str] | None = None, retry_count: int | None = None) -> str:
    payload: dict[str, object] = {"question": question}
    if collected is not None:
        payload["collected"] = dict(collected)
    if options is not None:
        payload["options"] = list(options)
    if retry_count is not None:
        payload["retryCount"] = retry_count
    return encode_frame("ask", payload)


def done(finish_reason: str, ai_fallback: bool, trace_id: str) -> str:
    return encode_frame("done", {"finishReason": finish_reason, "aiFallback": ai_fallback, "traceId": trace_id})
