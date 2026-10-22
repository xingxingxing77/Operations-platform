"""夜间评测任务的预算闸传播测试。

修复前有两处缺陷：宽 except Exception 会把 BudgetExceeded 吞成「每条一格的 error」，
循环照跑、退出码也体现不出是因预算停止；结构化段（structured_answerers）完全没有发前预算检查，
超预算后剩余用例仍会继续调用付费模型。

本文件钉住两侧的正确行为：超预算必须停止（异常向上穿透 + 发前拦截、零发送），
同时保留对照——普通单条失败不拖垮整轮、预算闸未配置时照常发送。零请求、零容器、不调真模型。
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


# ── 一、自然语言段：预算越线向上抛，而不是记成每条一格的 error ─────────────────────────────

async def test_run_nightly_reraises_budget_exceeded_at_the_crossing():
    """单发约 0.0056 元：第一发放行并记账后跨过上限，第二发的发前预估被拦，整轮抛出 BudgetExceeded。
    修复前这一异常会被吞进 r.error、循环跑到最后；若删掉重新抛出的分支，本测试应当失败。"""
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
    """对照用例：预算闸未配置（默认 0）时，普通异常依旧按「一条坏不拖死整轮」处理——
    重新抛出只对 BudgetExceeded 生效，两类异常不能混为一谈。"""
    async def answer_fn(case: Case) -> str:
        raise RuntimeError("一条坏")

    async def judge_fn(case: Case, reply: str) -> str:
        return GOOD

    report = await run_nightly(CASES, answer_fn=answer_fn, judge_fn=judge_fn)
    assert report.ran is True and len(report.results) == 2
    assert all(r.error and "RuntimeError" in r.error for r in report.results)


# ── 二、结构化段：发前预算检查 + 异常向上穿透 ──────────────────────────────────────────────

class _CountingLlm:
    """假模型，只统计真实发送次数；输出内容与 _ProductChainFakeLlm 的 text2sql 档保持一致。"""

    def __init__(self) -> None:
        self.sends = 0
        self.last_usage = {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15}

    async def stream_text(self, messages, max_tokens=None):
        self.sends += 1
        yield ('{"view":"v_ai_product_overview","columns":["product_name"],'
               '"orderBy":[{"col":"price","dir":"desc"}],"limit":5}')


STRUCT_CASES = [StructuredCase(id="s1", capability="text2sql", prompt="卖得最好的 5 个商品")]


async def test_structured_gate_blocks_before_any_send_when_over_budget():
    """预算超限时结构化段一次都不发送（sends == 0），且 BudgetExceeded 一路穿透 run_structured。
    修复前 structured_answerers 没有发前检查；若删掉发前拦截，本测试应当失败。"""
    _arm(max_cny=0.0001)
    llm = _CountingLlm()

    with pytest.raises(BudgetExceeded):
        await run_structured(STRUCT_CASES,
                             answer_fns=structured_answerers(llm, answer_max_tokens=ANSWER_MAX_TOKENS))

    assert llm.sends == 0, f"发前闸没挡住：真发了 {llm.sends} 发"
    assert LEDGER.total_calls() == 0


async def test_structured_gate_off_still_sends():
    """对照用例：预算闸未配置时，同一批用例照常发送并通过——防止把拦截写死导致假通过。"""
    llm = _CountingLlm()
    report = await run_structured(
        STRUCT_CASES, answer_fns=structured_answerers(llm, answer_max_tokens=ANSWER_MAX_TOKENS))

    assert llm.sends == 1 and report.ran is True and report.passed is True


async def test_run_structured_reraises_budget_exceeded():
    """answer_fn 抛出 BudgetExceeded 时，不许吞成 ok=False 的一格结果，必须向上穿透。"""
    async def answer_fn(case: StructuredCase) -> object:
        raise BudgetExceeded("投影超限", 0.0)

    with pytest.raises(BudgetExceeded):
        await run_structured(STRUCT_CASES, answer_fns={"text2sql": answer_fn})


# ── 三、GBK 控制台修复在 import 调用方式下也生效（import sys 已上移到模块顶层） ──────────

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
    """以 import 方式调用 main()（自动化脚本调用时）也必须真正装上控制台的 errors="replace"。
    修复前 import sys 只写在 __main__ 块里，这一句因 NameError 被 except Exception: pass 吞掉，
    修复静默失效；若把 import sys 挪回 __main__ 块，本测试应当失败。
    规则文件故意传一个不存在的路径：本测试只关心 reconfigure 是否已发生。"""
    probe_out, probe_err = _ProbeStream(), _ProbeStream()
    monkeypatch.setattr(sys, "stdout", probe_out)
    monkeypatch.setattr(sys, "stderr", probe_err)

    with pytest.raises(Exception):
        await ne.main(["--rules", str(tmp_path / "missing-rules.json")])

    assert probe_out.reconfigured == {"errors": "replace"}
    assert probe_err.reconfigured == {"errors": "replace"}
