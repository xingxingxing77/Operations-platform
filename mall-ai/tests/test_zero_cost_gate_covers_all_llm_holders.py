"""欠账批③（⑤#3）的守门判据：**p14 那把零花费闸必须覆盖全部"装配期持有者"**。

背景（`docs/testing.md` §100 的两条学费之二）：`run5`/`run6` 各漏了 **1 发**到公网 —— 因为闸只换了
`app.state.llm` / `app.state.llm_no_retry` 两枚**引用**，而全仓有若干组件在 lifespan 里就把
`llm_no_retry` 的**原件**抓进自己的 `self._llm`（`Xxx(app.state.llm_no_retry)`）。少换一枚 = 真账单。

判据不硬编码名单：**从 `app/main.py` 现读**出所有"构造时吃 `app.state.llm_no_retry`"的 `app.state.X`，
再和探针里那份 `HOLDERS` 比 —— 两边**集合相等**才算过。⇒ 谁新增第八枚、或谁删了持有者，这里都会响。
"""
from __future__ import annotations

import re
from pathlib import Path

#: 构造时把 `app.state.llm_no_retry` 当**第一个参数**吃进去的形态（`CloudListwiseReranker` 那处跨行 ⇒ 用 `\s*`）。
_ASSIGN = re.compile(r"app\.state\.(\w+)\s*=\s*\w+\(\s*app\.state\.llm_no_retry")


def _holders_from_lifespan() -> set[str]:
    src = (Path("app") / "main.py").read_text(encoding="utf-8")
    return {m.group(1) for m in _ASSIGN.finditer(src)}


def _holders_from_probe() -> set[str]:
    src = (Path("probes") / "p14_fallback_observability.py").read_text(encoding="utf-8")
    m = re.search(r"^HOLDERS = \((.*?)\)\s*$", src, re.M)
    assert m, "探针里找不到 `HOLDERS = (...)` —— 名单被改名/删了？"
    return set(re.findall(r'"(\w+)"', m.group(1)))


def test_both_sides_are_non_empty_positive_control():
    """阳性对照：两把尺子都真的抽到了东西 —— 否则下面那条"集合相等"可能只是两个空集相等。"""
    assert len(_holders_from_lifespan()) >= 7, "正则没抽到持有者（尺子坏了，不是代码对了）"
    assert len(_holders_from_probe()) >= 7, "探针名单空/缺项"


def test_probe_zero_cost_gate_covers_every_assembly_time_llm_holder():
    live, gated = _holders_from_lifespan(), _holders_from_probe()
    assert live == gated, (
        f"零花费闸名单与主干不同步 ⇒ 漏的那几枚会打公网。\n"
        f"  主干有而闸没管：{sorted(live - gated)}\n"
        f"  闸管了而主干没有：{sorted(gated - live)}\n"
        f"  修法：同步 `probes/p14_fallback_observability.py` 的 `HOLDERS`（源码可 grep "
        f'`self\\._llm = ` 自查）'
    )
