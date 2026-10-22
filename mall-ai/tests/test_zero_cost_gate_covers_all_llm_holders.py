"""守门测试：探针 `p14` 的零花费闸必须覆盖所有在装配期持有 LLM 引用的组件。

背景：曾有两次运行各漏发了 1 个请求到公网 LLM——因为零花费闸只替换了
`app.state.llm` / `app.state.llm_no_retry` 两个属性引用，而若干组件在 lifespan 里构造时
就把 `llm_no_retry` 的原件保存进了自己的 `self._llm`（形如 `Xxx(app.state.llm_no_retry)`）。
只要有一个持有者没被替换，真实请求和费用就会发生。

本测试不硬编码名单：用正则从 `app/main.py` 现读所有以 `app.state.llm_no_retry` 为构造参数
的 `app.state.X` 赋值，再与探针里的 `HOLDERS` 名单比对，两边集合相等才算通过。
任何新增或删除持有者的改动都会在这里暴露。
"""
from __future__ import annotations

import re
from pathlib import Path

#: 匹配「构造时把 `app.state.llm_no_retry` 作为第一个参数传入」的赋值形态；`CloudListwiseReranker` 的调用处跨行，用 `\s*` 兼容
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
    """前置检查：两侧的提取逻辑都要真的抽到条目，否则下面的"集合相等"可能只是两个空集相等。"""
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
