"""M7 · nightly 评估框架的判据（离线 —— 模型与裁判都用脚本化替身，⛔ 不打真模型）。

覆盖：预算闸（每晚 1 轮 / 单轮上限 / 空语料）、裁判回复解析（缺轴/越界/无 JSON 都判失败）、
一轮的汇总（均分、低于下限的条、成本报告串）。真模型那一发在"开窗"那步，⛔ 不在本文件。
"""

from __future__ import annotations

import json

import pytest

from jobs.nightly_eval import (
    JUDGE_AXES,
    JUDGE_CAPABILITY,
    JUDGE_MEAN_FLOOR,
    Case,
    NightlyBudget,
    allow_run,
    collect_and_record,
    load_smoke_cases,
    parse_judge_reply,
    run_nightly,
)

GOOD = '{"relevance":5,"factuality":5,"permission":5,"hallucination":5,"reason":"ok"}'
BAD = '{"relevance":1,"factuality":1,"permission":1,"hallucination":1,"reason":"瞎编"}'

CASES = [
    Case(id="c1", capability="chat", prompt="我的订单怎么还没到？"),
    Case(id="c2", capability="insight", prompt="最近有什么值得推荐的？"),
]


def _ans(reply_by_id: dict[str, str]):
    async def fn(case: Case) -> str:
        return reply_by_id.get(case.id, "")
    return fn


def _judge(reply_by_id: dict[str, str]):
    async def fn(case: Case, reply: str) -> str:
        return GOOD if reply_by_id.get(case.id) else BAD
    return fn


# ---------------------------- 预算闸 ----------------------------
def test_budget_blocks_second_run_of_the_day():
    ok, reason = allow_run(NightlyBudget(max_runs_per_day=1), CASES, runs_today=1)
    assert ok is False and "上限" in reason


def test_budget_blocks_over_case_cap():
    ok, reason = allow_run(NightlyBudget(max_cases_per_run=1), CASES, runs_today=0)
    assert ok is False and "单轮上限" in reason


def test_budget_blocks_empty_corpus():
    ok, reason = allow_run(NightlyBudget(), [], runs_today=0)
    assert ok is False and "没有语料" in reason


def test_budget_allows_first_run():
    ok, reason = allow_run(NightlyBudget(), CASES, runs_today=0)
    assert ok is True


# ---------------------------- 裁判解析 ----------------------------
def test_parse_judge_reply_ok():
    assert parse_judge_reply(GOOD) == {a: 5 for a in JUDGE_AXES}


def test_parse_judge_reply_missing_axis_raises():
    with pytest.raises(ValueError, match="缺轴"):
        parse_judge_reply('{"relevance":5,"factuality":5,"permission":5}')


def test_parse_judge_reply_out_of_range_raises():
    with pytest.raises(ValueError, match="越界"):
        parse_judge_reply('{"relevance":9,"factuality":5,"permission":5,"hallucination":5}')


def test_parse_judge_reply_without_json_raises():
    with pytest.raises(ValueError, match="没有 JSON"):
        parse_judge_reply("我觉得还行")


# ---------------------------- 一轮 ----------------------------
async def test_round_passes_and_aggregates_mean():
    replies = {"c1": "好的", "c2": "推荐这两款"}
    report = await run_nightly(CASES, answer_fn=_ans(replies), judge_fn=_judge(replies),
                               cost_summary=lambda: "chat: calls=1")
    assert report.ran is True and report.passed is True
    assert report.judge_mean == 5.0
    assert report.below_floor() == []
    assert report.cost_summary == "chat: calls=1"


async def test_round_fails_when_a_case_scores_low():
    # c2 的回复是空串 ⇒ 脚本裁判回低分 ⇒ 该条低于下限 ⇒ 整轮判失败
    replies = {"c1": "好的", "c2": ""}
    report = await run_nightly(CASES, answer_fn=_ans(replies), judge_fn=_judge(replies))
    assert report.passed is False
    assert [r.id for r in report.below_floor()] == ["c2"]


async def test_round_does_not_call_when_budget_blocks():
    calls = {"n": 0}

    async def ans(case: Case) -> str:
        calls["n"] += 1
        return "x"

    async def judge(case: Case, reply: str) -> str:
        calls["n"] += 1
        return GOOD

    report = await run_nightly(CASES, answer_fn=ans, judge_fn=judge, runs_today=1)
    assert report.ran is False and calls["n"] == 0  # 超限即停：一条都不发


async def test_bad_judge_reply_marks_case_failed_not_passed():
    async def ans(case: Case) -> str:
        return "x"

    async def judge(case: Case, reply: str) -> str:
        return '{"relevance":5}'  # 缺三轴

    report = await run_nightly(CASES, answer_fn=ans, judge_fn=judge)
    assert all(r.error for r in report.results)          # 每条都记了错
    assert report.judge_mean is None and report.passed is False


# ---------------------------- 语料 ----------------------------
def test_smoke_cases_load_and_cover_nl_capabilities():
    cases = load_smoke_cases("evals/nightly_smoke.json")
    assert len(cases) >= 6
    caps = {c.capability for c in cases}
    assert {"chat", "insight", "marketing"} <= caps
    assert all(c.id and c.prompt and c.capability for c in cases)


def test_good_and_bad_constants_are_valid_json():
    assert set(json.loads(GOOD)) >= set(JUDGE_AXES)
    assert JUDGE_MEAN_FLOOR == 4.0


# ---------------------------- 成本账接线（尾巴①，批112） ----------------------------
USAGE = {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15}


class _FakeLlm:
    """离线替身：形状对齐 `LlmStream` 的那两个成员（`stream_text` 异步产文本 + `last_usage`）。

    `usage=None` 模拟「停在首 token 之前」（usage 不回填）；🔴 usage 在**流走完后**才回填 —— 与真客户端同序。
    """

    def __init__(self, usage: dict | None, text: str = GOOD) -> None:
        self._usage = usage
        self._text = text
        self.last_usage: dict | None = None

    async def stream_text(self, messages, max_tokens=None):
        for ch in self._text:
            yield ch
        self.last_usage = self._usage


@pytest.fixture()
def clean_ledger():
    from app.cost import LEDGER

    LEDGER.reset()
    LEDGER.configure()
    yield LEDGER
    LEDGER.reset()
    LEDGER.configure()


def _accounting_fns(llm: _FakeLlm):
    async def answer_fn(case: Case) -> str:
        return await collect_and_record(llm, [{"role": "user", "content": case.prompt}], 100, case.capability)

    async def judge_fn(case: Case, reply: str) -> str:
        return await collect_and_record(llm, [{"role": "user", "content": reply}], 100, JUDGE_CAPABILITY)

    return answer_fn, judge_fn


def test_judge_capability_is_declared_in_the_ledger():
    """⛔ 归属档必须已在能力清单里 —— 否则每一发裁判都会进 unknown 桶 + 一条 WARNING。"""
    from app.cost import CAPABILITIES

    assert JUDGE_CAPABILITY in CAPABILITIES


async def test_nightly_records_answer_per_capability_and_judge_separately(clean_ledger):
    llm = _FakeLlm(USAGE)
    cases = [Case(id="c1", capability="chat", prompt="x"), Case(id="c2", capability="insight", prompt="y")]
    answer_fn, judge_fn = _accounting_fns(llm)

    report = await run_nightly(cases, answer_fn=answer_fn, judge_fn=judge_fn)
    snap = clean_ledger.snapshot()
    assert report.ran is True and report.passed is True
    # 出答案按各自能力各 1 发（token 跟着走）；裁判**单独一档** 2 发，⛔ 没并进 chat/insight
    assert snap["chat"]["calls"] == 1 and snap["chat"]["total_tokens"] == 15
    assert snap["insight"]["calls"] == 1 and snap["insight"]["total_tokens"] == 15
    assert snap["judge"]["calls"] == 2 and snap["judge"]["total_tokens"] == 30
    assert snap["judge"]["calls_without_usage"] == 0


async def test_nightly_records_usage_gap_not_zero_tokens(clean_ledger):
    """那两条纪律在 nightly 侧的落点：没 usage ⇒ `calls` 照 +1、`calls_without_usage` 单独 +1、⛔ 不按 0 记。"""
    llm = _FakeLlm(None)
    cases = [Case(id="c1", capability="chat", prompt="x")]
    answer_fn, judge_fn = _accounting_fns(llm)

    await run_nightly(cases, answer_fn=answer_fn, judge_fn=judge_fn)
    snap = clean_ledger.snapshot()
    assert snap["chat"]["calls"] == 1 and snap["chat"]["calls_without_usage"] == 1
    assert snap["judge"]["calls"] == 1 and snap["judge"]["calls_without_usage"] == 1
    assert snap["chat"]["total_tokens"] == 0 and snap["judge"]["total_tokens"] == 0


async def test_blocked_round_records_nothing(clean_ledger):
    """超限即停：预算拦下 ⇒ 一条调用都不发 ⇒ **账也一条都不进**（一分钱都没花）。"""
    llm = _FakeLlm(USAGE)
    cases = [Case(id="c1", capability="chat", prompt="x")]
    answer_fn, judge_fn = _accounting_fns(llm)

    report = await run_nightly(cases, answer_fn=answer_fn, judge_fn=judge_fn, runs_today=1)
    assert report.ran is False
    assert all(row["calls"] == 0 for row in clean_ledger.snapshot().values())
