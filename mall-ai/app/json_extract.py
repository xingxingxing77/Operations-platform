"""从模型输出中提取 JSON 对象——唯一实现，供各条链路复用。

为什么需要独立模块：这段"找平衡大括号"的算法曾被复制到
`jobs/nightly_eval.py`、`app/text2sql.py`、`app/chains/marketing.py`、
`app/analysis/comment_analysis.py`、`app/retrieval/rerank_l2.py` 等多处，
每一份拷贝都带着同一族缺陷：

1. 贪婪版（`text.find("{")..text.rfind("}")`）：把推理或散文里出现的花括号与真正的 JSON
   对象连成一段，导致 `json.loads` 解析失败；
2. 朴素平衡版（只数 `{` / `}`）：不识别字符串字面量，字符串里一个单独的 `{` 或 `}`
   就会带偏计数，把完整的对象截成一半。

本模块只实现一次并做对：扫描时识别字符串字面量和转义符。各链路请直接调用这里，
不要再手写同类扫描。
"""

from __future__ import annotations

import json
import re
from typing import Iterator

#: ```json ... ``` 围栏；围栏内容作为第一个候选，正文里配对完整的对象随后补上。
_FENCE = re.compile(r"```(?:json)?\s*(\{.*?\})\s*```", re.DOTALL)


def iter_json_objects(text: str) -> Iterator[str]:
    """按出现顺序产出 text 里括号配对完整的 `{...}` 片段。

    关键点：字符串字面量里的 `{` / `}` 不参与计数（识别 `"` 边界和 `\\` 转义）——
    这是与朴素计数版的本质区别。未闭合的对象（深度没有回到 0）不会产出。
    """
    depth = 0
    start = -1
    in_str = False
    escaped = False
    for i, ch in enumerate(text or ""):
        if in_str:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_str = False
            continue
        if ch == '"':
            in_str = True
        elif ch == "{":
            if depth == 0:
                start = i
            depth += 1
        elif ch == "}" and depth > 0:
            depth -= 1
            if depth == 0:
                yield text[start:i + 1]


def iter_candidates(raw: str) -> Iterator[str]:
    """产出候选 JSON 片段：围栏里的内容排第一，其后是正文里逐个配对完整的 `{...}`（按原文去重）。

    调用方的正确用法：对每个候选做完整校验，取第一个通过的；不要在候选里接受只有一部分合法的。
    """
    text = (raw or "").strip()
    seen: set[str] = set()
    m = _FENCE.search(text)
    if m:
        cand = m.group(1)
        seen.add(cand)
        yield cand
    for cand in iter_json_objects(text):
        if cand not in seen:
            seen.add(cand)
            yield cand


_DECODER = json.JSONDecoder()


def iter_embedded_objects(text: str) -> Iterator[dict]:
    """逐个产出文本里可独立解析的 JSON 对象（对象之间可夹散文/标点）。

    与 `iter_json_objects` 的差别：后者按括号配对切片，遇到「多个对象被标点粘在一起、
    外层没有正常闭合」时会切出一个整块不可解析的候选；本函数从每个 `{` 起用
    `JSONDecoder.raw_decode` 试解析，成功就跳过该对象，失败只前进一个字符。
    """
    i = 0
    n = len(text or "")
    while i < n:
        j = text.find("{", i)
        if j < 0:
            return
        try:
            obj, end = _DECODER.raw_decode(text, j)
        except ValueError:
            i = j + 1
            continue
        if isinstance(obj, dict):
            yield obj
        i = end


def first_json_object(text: str) -> str | None:
    """只取第一个括号配对完整的 `{...}`，不做围栏特殊处理；找不到返回 None。

    供「先取形状、再单独校验」的调用方使用（`comment_analysis` / `rerank_l2`）。
    """
    return next(iter_json_objects(text), None)
