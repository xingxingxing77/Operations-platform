"""SSE 帧编码判据（批66-1 的 B-F9 + 四类事件契约）。

这里刻意**用前端解析器那两条正则的等价形式**断言，而不是断我自己的实现：
`mall-app-web/src/utils/ai-sse.ts:31` 是 `/^event:[ \t]*(.+)$/m` 与 `/^data:[ \t]*(.+)$/m`，
两条都命中才算一帧，缺一条静默丢帧 ⇒ 编码错了不会报错，只会「前端什么都不显示」。
"""

from __future__ import annotations

import json
import re

import pytest

from app.frames import ask, card, delta, done, encode_frame

JS_EVENT_RE = re.compile(r"^event:[ \t]*(.+)$", re.M)
JS_DATA_RE = re.compile(r"^data:[ \t]*(.+)$", re.M)


def test_four_events_each_parse_as_a_frame():
    raw = delta("你好") + card("product", [{"productId": 1, "title": "耳机", "pic": "http://x/1.jpg", "price": 99.0}]) \
        + ask("预算多少？", {"budget": None}, ["300 以内", "500 以内"], 1) + done("stop", False, "t" * 32)
    blocks = [b for b in raw.split("\n\n") if b.strip()]
    assert len(blocks) == 4, "四类事件各成一帧"
    for block in blocks:
        assert JS_EVENT_RE.search(block), f"前端会丢这帧（没有 event 行）：{block!r}"
        assert JS_DATA_RE.search(block), f"前端会丢这帧（没有 data 行）：{block!r}"


def test_data_line_is_single_line_compact_json():
    frame = delta("第一行\n第二行\t带制表符")
    lines = frame.rstrip("\n").split("\n")
    assert len(lines) == 2, f"B-F9 要求一帧只有 event 与 data 两行，实得 {lines!r}"
    data_line = lines[1]
    assert data_line.startswith("data: ")
    payload = json.loads(data_line[len("data: "):])
    assert payload["text"] == "第一行\n第二行\t带制表符", "转义后要能原样还原"


def test_chinese_is_not_escaped_but_stays_one_line():
    payload = json.loads(JS_DATA_RE.search(delta("给我推荐三首歌")).group(1).strip())
    assert payload["text"] == "给我推荐三首歌"
    assert "\\u" not in JS_DATA_RE.search(delta("中文")).group(1)


def test_done_payload_has_the_three_frozen_fields():
    _, data = parse_one(done("await_input", True, "abc123"))
    assert set(data) == {"finishReason", "aiFallback", "traceId"}
    assert data["finishReason"] == "await_input" and data["aiFallback"] is True and data["traceId"] == "abc123"


def test_card_omits_optional_fields_and_keeps_items_array():
    _, data = parse_one(card("product", []))
    assert data == {"kind": "product", "items": []}, "note/preferenceHint 缺席时不要发 null，前端按 undefined 走"
    _, with_note = parse_one(card("unknown_kind", [], note="这张卡暂不支持"))
    assert with_note["note"] == "这张卡暂不支持"


def test_ask_payload_field_names():
    _, data = parse_one(ask("用途？", {"budget": 500}, ["跑步", "通勤"], 2))
    assert data == {"question": "用途？", "collected": {"budget": 500}, "options": ["跑步", "通勤"],
                    "retryCount": 2}, "字段名是 camelCase，与 ai.d.ts 的 AiAskPayload 逐字对齐"


def test_unknown_event_is_rejected_not_silently_encoded():
    with pytest.raises(ValueError):
        encode_frame("poll", {})


def parse_one(frame: str) -> tuple[str, dict]:
    name = JS_EVENT_RE.search(frame).group(1).strip()
    data = json.loads(JS_DATA_RE.search(frame).group(1))
    return name, data
