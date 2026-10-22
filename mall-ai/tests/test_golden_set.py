"""golden set（离线回归语料）的回归入口。

跑法（唯一入口，别另造一套）：

```bash
cd E:/java-agent/mall-dev/mall-ai
.venv\\Scripts\\python.exe -m pytest -q tests/test_golden_set.py      # 只跑语料
.venv\\Scripts\\python.exe -m pytest -q                              # 全量（含这一份）
```

三条约定：
1. 语料与代码分离：case 放在 `evals/golden_set.json`（人可读、可增删），本文件只负责跑与判；
2. `knownGap` 不等于"期望"：带 `knownGap` 的条目表示期望与现状不一致，测试断言的是现状，
   同时要求写明缺口原因 —— 不要把"现状就是这样"读成"这样是对的"；
3. 下限保护：语料条数只增不减、缺口条数有上限、`intent` 与 `evidence` 两个面都得有 ——
   防止靠删语料来掩盖失败。
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from app.agents.cs import classify
from app.tools.faq_tools import has_evidence

GOLDEN = Path(__file__).resolve().parent.parent / "evals" / "golden_set.json"

#: 语料条数只许涨（删一条就会被这里挡住）；缺口条数不许超过上限（新增缺口要连上限一起改，逼人看一眼）。
MIN_CASES = 36   # 下限 = 当前条数："只许涨"意味着删一条就失败，留余量等于没有约束（+4：证据闸 ASCII/中英混排两档）
MAX_KNOWN_GAPS = 3


def _load() -> dict:
    return json.loads(GOLDEN.read_text(encoding="utf-8"))


def _cases() -> list[dict]:
    return _load()["cases"]


def test_the_corpus_is_well_formed_and_ratcheted() -> None:
    doc = _load()
    cases = doc["cases"]
    ids = [c["id"] for c in cases]

    assert len(cases) >= MIN_CASES, f"语料只许涨：现在是 {len(cases)}，下限 {MIN_CASES}"
    assert len(ids) == len(set(ids)), "id 不许重（重了就没法点名）"
    checks = {c["check"] for c in cases}
    assert checks == {"intent", "evidence"}, f"两个面都要有：{checks}"
    gaps = [c for c in cases if c.get("knownGap")]
    assert len(gaps) <= MAX_KNOWN_GAPS, f"缺口条数超上限（{len(gaps)} > {MAX_KNOWN_GAPS}）：{[c['id'] for c in gaps]}"
    for c in gaps:
        assert len(c["knownGap"]) >= 20, f"{c['id']} 的 knownGap 要写清'为什么是缺口 + 怎么修'"


@pytest.mark.parametrize("case", _cases(), ids=[c["id"] for c in _cases()])
def test_case(case: dict) -> None:
    if case["check"] == "intent":
        actual = {"intent": classify(case["text"])[0], "rule": classify(case["text"])[1]}
    elif case["check"] == "evidence":
        actual = has_evidence(case["query"], case["text"])
    else:
        raise AssertionError(f"未知的 check 类型：{case['check']}")

    assert actual == case["expect"], (
        f"case={case['id']}"
        + (f"（🔴 已知缺口：{case['knownGap'][:120]}…）" if case.get("knownGap") else "")
    )


def test_known_gaps_are_still_gaps() -> None:
    """已知缺口一旦被修好，这条测试就会失败 —— 那时该做的是把 golden_set.json 里该条的期望
    改成正确值并删掉 knownGap，而不是删掉这条测试。"""
    still_broken = []
    for c in _cases():
        if not c.get("knownGap"):
            continue
        if c["check"] == "intent":
            actual = {"intent": classify(c["text"])[0], "rule": classify(c["text"])[1]}
        else:
            actual = has_evidence(c["query"], c["text"])
        still_broken.append(actual == c["expect"])
    assert all(still_broken), "有缺口已经修好了 ⇒ 去 golden_set.json 把那条的期望改成正确值并删掉 knownGap"
