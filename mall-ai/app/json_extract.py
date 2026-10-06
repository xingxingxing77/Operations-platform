"""从模型输出里抠 JSON 对象 —— **一处实现**，供各条链复用。

🔴 为什么要有这个模块（2026-10-05 批186）：这段「找平衡大括号」的算法在本仓一度有 **5 份拷贝**
（`jobs/nightly_eval.py` / `app/text2sql.py` / `app/chains/marketing.py` / `app/analysis/comment_analysis.py`
/ `app/retrieval/rerank_l2.py`），而每一份都各自带着同一族缺陷：

1. **贪婪版**（`text.find("{")..text.rfind("}")`）：把「推理/散文里出现的花括号」与真对象**连成一段**
   ⇒ `json.loads` 失败（批184 在评估工装、批185 在产品链各修了一次）；
2. **朴素平衡版**（只数 `{` / `}`）：**不认字符串字面量** ⇒ 字符串里落单的一个 `{` 或 `}` 就把计数带偏
   （批186 现证：`{"...":"reason 里写了 }"}` 会被截成半个对象）。

把算法收成**一处**并在这里把它做对：**认字符串 + 认转义**。⛔ 各链路不要再自己手搓这个扫描。
"""

from __future__ import annotations

import re
from typing import Iterator

#: ```json ... ``` 围栏（内容作为**第一个**候选；正文里配对的那些随后补上）。
_FENCE = re.compile(r"```(?:json)?\s*(\{.*?\})\s*```", re.DOTALL)


def iter_json_objects(text: str) -> Iterator[str]:
    """按出现顺序产出 `text` 里**括号各自配对**的 `{...}` 片段。

    🔴 字符串字面量里的 `{` / `}` **不计数**（认 `"`、认 `\\` 转义）—— 这是与朴素版唯一的区别，
    也是它存在的理由。未闭合的对象（depth 没回到 0）不产出。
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
    """候选顺序：**围栏里的内容排第一**，其后是正文里逐个配对的 `{...}`（按原文去重）。

    各链路的调用口径：逐个候选试**完整**校验、取第一个通过的（⛔ 不在候选里挑"半对的"）。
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


def first_json_object(text: str) -> str | None:
    """只取**第一个**配对的 `{...}`（没围栏特殊处理）；抠不出回 `None`。

    给「先抠形状、再单独校验」的调用方用（`comment_analysis` / `rerank_l2`）。
    """
    return next(iter_json_objects(text), None)
