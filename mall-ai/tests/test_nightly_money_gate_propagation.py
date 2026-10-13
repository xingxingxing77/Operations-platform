"""批342 · 钱闸穿透与结构化发前闸（台账 `plan/09` §6 B 段 20 行）。

改前两处宽 `except Exception` 会把 `BudgetExceeded` 吞成"每条一格的 error" ⇒ 循环照跑、
退出码不说"钱闸停"（`:819` 那个外层 handler 成了死代码）；结构化段更糟：`structured_answerers`
一条**发前闸**都没有 ⇒ 超闸后剩余用例照打付费模型。

本文件把两侧都钉住：**必停**（穿透上抛 + 发前零发送）与**阳性对照**（普通"一条坏"仍不拖死整轮、
闸关时照常发）。零请求、零容器、零真模型。
"""
from __future__ import annotations

import sys

import pytest

import jobs.nightly_eval as ne
from app.cost import BudgetExceeded, LEDGER
from jobs.nightly_eval import (
    Case,
    StructuredCase,
    load_rules,
    run_nightly,
    run_structured,
    structured_answerers,
)

GOOD = '{"relevance":5,"factuality":5,"permission":5,"hallucination":5,"reason":"ok"}'
USAGE = {"prompt_tokens": 2000, "completion_tokens": 2000, "total_tokens": 4000}
CASES = [Case(id="c1", capability="chat", prompt="p" * 50),
         Case(id="c2", capability="chat", prompt="p" * 50)]
ANSWER_MAX_TOKENS = load_rules("nightly_rules.json").answer_max_tokens


@pytest.fixture(autouse=True)
def _clean_ledger():
    LEDGER.reset()
    LEDGER.configure()
    yield
    LEDGER.reset()
    LEDGER.configure()


def _arm(max_cny: float):
    LEDGER.configure(max_cny=max_cny, max_calls_run=100000,
                     price_cny_per_1m_prompt=0.7, price_cny_per_1m_completion=2.1)


# ── 一、自然语言段：闸越线 = 上抛（不是"每条一格的 error"） ─────────────────────────────

async def test_run_nightly_reraises_budget_exceeded_at_the_crossing():
    """单发 ≈CNY0.0056：第一发过、真记一笔后跨线；**第二发的发前估被挡 ⇒ 整轮上抛**。
    改前这一发会被吞进 `r.error`，循环照跑到最后（变异 M1 摘掉 re-raise ⇒ 本判据红）。"""
    _arm(max_cny=0.01)
    sent: list[str] = []

    async def answer_fn(case: Case) -> str:
        ok, why = LEDGER.allow_next(2000, 2000)
        if not ok:
            raise BudgetExceeded(why, LEDGER.spent_cny)
        sent.append(case.id)
        LEDGER.record(case.capability, USAGE)
        return "r"

    async def judge_fn(case: Case, reply: str) -> str:
        return GOOD

    with pytest.raises(BudgetExceeded):
        await run_nightly(CASES, answer_fn=answer_fn, judge_fn=judge_fn)
    assert sent == ["c1"], f"越线那一发之后不该再有发送，实测发了 {sent}"


async def test_ordinary_bad_case_is_still_swallowed_per_case():
    """阳性对照：闸**没配**（默认 0）时，普通异常照旧"一条坏不拖死整轮"——
    re-raise 只对 BudgetExceeded 生效，⛔ 没把两类混成一件。"""
    async def answer_fn(case: Case) -> str:
        raise RuntimeError("一条坏")

    async def judge_fn(case: Case, reply: str) -> str:
        return GOOD

    report = await run_nightly(CASES, answer_fn=answer_fn, judge_fn=judge_fn)
    assert report.ran is True and len(report.results) == 2
    assert all(r.error and "RuntimeError" in r.error for r in report.results)


# ── 二、结构化段：发前闸 + 同口径穿透 ──────────────────────────────────────────────

class _CountingLlm:
    """只数"真发了几发"；产物对齐 `_ProductChainFakeLlm` 的 text2sql 档。"""

    def __init__(self) -> None:
        self.sends = 0
        self.last_usage = {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15}

    async def stream_text(self, messages, max_tokens=None):
        self.sends += 1
        yield ('{"view":"v_ai_product_overview","columns":["product_name"],'
               '"orderBy":[{"col":"price","dir":"desc"}],"limit":5}')


STRUCT_CASES = [StructuredCase(id="s1", capability="text2sql", prompt="卖得最好的 5 个商品")]


async def test_structured_gate_blocks_before_any_send_when_over_budget():
    """投影超限 ⇒ 结构化段**一炮不发**（`sends == 0`），且 BudgetExceeded 一路穿透 run_structured。
    改前 `structured_answerers` 没有发前闸（变异 M3 摘掉 `_gate` ⇒ sends ≥1 ⇒ 本判据红）。"""
    _arm(max_cny=0.0001)
    llm = _CountingLlm()

    with pytest.raises(BudgetExceeded):
        await run_structured(STRUCT_CASES,
                             answer_fns=structured_answerers(llm, answer_max_tokens=ANSWER_MAX_TOKENS))

    assert llm.sends == 0, f"发前闸没挡住：真发了 {llm.sends} 发"
    assert LEDGER.total_calls() == 0


async def test_structured_gate_off_still_sends():
    """阳性对照：闸关（默认 0）⇒ 同一批用例照常发送并判过（防"把口打死"式假绿）。"""
    llm = _CountingLlm()
    report = await run_structured(
        STRUCT_CASES, answer_fns=structured_answerers(llm, answer_max_tokens=ANSWER_MAX_TOKENS))

    assert llm.sends == 1 and report.ran is True and report.passed is True


async def test_run_structured_reraises_budget_exceeded():
    """穿透侧单钉：answer_fn 抛 BudgetExceeded ⇒ 不许吞成 `ok=False` 的一格（变异 M2）。"""
    async def answer_fn(case: StructuredCase) -> object:
        raise BudgetExceeded("投影超限", 0.0)

    with pytest.raises(BudgetExceeded):
        await run_structured(STRUCT_CASES, answer_fns={"text2sql": answer_fn})


# ── 三、GBK 修复不再静默死掉（`import sys` 上移到模块顶层） ────────────────────────────

class _ProbeStream:
    def __init__(self) -> None:
        self.reconfigured = None

    def reconfigure(self, **kwargs):
        self.reconfigured = kwargs

    def write(self, s):
        return len(s)

    def flush(self):
        pass


async def test_main_reconfigures_console_even_when_imported(monkeypatch, tmp_path):
    """`main()` 被 import 方式调用（自动化/判据）时，控制台 error-replace 也必须真装上。
    改前 `import sys` 只写在 `__main__` 块里 ⇒ 这一句 NameError 被 `except Exception: pass` 吞掉，
    修复静默失效（变异 M4：把 `import sys` 挪回 `__main__` ⇒ 本判据红）。
    规则文件故意给一个不存在的路径：本判据只关心 reconfigure 已经发生。"""
    probe_out, probe_err = _ProbeStream(), _ProbeStream()
    monkeypatch.setattr(sys, "stdout", probe_out)
    monkeypatch.setattr(sys, "stderr", probe_err)

    with pytest.raises(Exception):
        await ne.main(["--rules", str(tmp_path / "missing-rules.json")])

    assert probe_out.reconfigured == {"errors": "replace"}
    assert probe_err.reconfigured == {"errors": "replace"}
