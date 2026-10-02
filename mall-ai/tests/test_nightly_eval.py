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
    STRUCTURED_CAPABILITIES,
    Case,
    NightlyBudget,
    StructuredCase,
    allow_run,
    check_comment_analysis,
    check_rerank_l2,
    check_text2sql,
    collect_and_record,
    load_smoke_cases,
    load_structured_cases,
    parse_judge_reply,
    run_nightly,
    run_structured,
    structured_answerers,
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


# ---------------------------- 结构化冒烟（尾巴②，批113） ----------------------------
class _ProductChainFakeLlm:
    """按**系统提示词**分发三种产物（对齐三个产品链各自 SYSTEM_PROMPT 的标志句）+ 每次都给 usage。"""

    def __init__(self) -> None:
        self.last_usage = {"prompt_tokens": 7, "completion_tokens": 3, "total_tokens": 10}

    async def stream_text(self, messages, max_tokens=None):
        system, user = messages[0]["content"], messages[1]["content"]
        if "评价分析器" in system:
            if "续航" in user:
                yield ('{"sentiment":"positive","quality":5,'
                       '"aspects":[{"aspect":"性能","polarity":"positive"}],"keywords":["音质很好"]}')
            else:
                yield ('{"sentiment":"negative","quality":2,'
                       '"aspects":[{"aspect":"物流","polarity":"negative"}],"keywords":["物流太慢"]}')
        elif "查询规划器" in system:
            if "好评" in user:
                yield ('{"view":"v_ai_comment_aspect",'
                       '"columns":["product_id","positive_count","negative_count"],"limit":50}')
            else:
                yield ('{"view":"v_ai_product_overview",'
                       '"columns":["product_name","price"],"orderBy":[{"col":"price","dir":"desc"}],"limit":5}')
        elif "商品精排器" in system:
            yield '{"order":[2]}'      # 1 基序号：第 2 项 = 无线鼠标
        else:
            yield "{}"


def test_structured_corpus_loads_and_covers_three_capabilities():
    cases = load_structured_cases("evals/nightly_structured.json")
    assert {c.capability for c in cases} == set(STRUCTURED_CAPABILITIES)
    assert all(c.id and c.capability and c.prompt for c in cases)
    r2 = [c for c in cases if c.capability == "rerank_l2"]
    assert r2 and all(len(c.docs) >= 2 for c in r2)


async def test_structured_round_passes_via_product_chains(clean_ledger):
    """走**真产品链**（planner / analyzer / listwise reranker，只把 llm 换成替身）⇒ 全过，且三档都进了账。"""
    report = await run_structured(load_structured_cases("evals/nightly_structured.json"),
                                  answer_fns=structured_answerers(_ProductChainFakeLlm()))
    assert report.ran is True and report.passed is True
    assert all(r.ok for r in report.results)
    snap = clean_ledger.snapshot()
    assert snap["text2sql"]["calls"] == 2 and snap["comment_analysis"]["calls"] == 2
    assert snap["rerank_l2"]["calls"] == 1
    assert snap["judge"]["calls"] == 0          # ⛔ 结构化段不走裁判、也不进 judge 档


def test_text2sql_checker_has_teeth():
    from app.text2sql import QueryObject

    case = StructuredCase(id="t", capability="text2sql", prompt="p", expect={"expectView": "v_ai_product_overview"})
    assert check_text2sql(case, QueryObject(view="v_ai_product_overview", columns=["product_name"], limit=5))[0] is True
    # ① view 不在可查清单；② 列不在该视图暴露面；③ 期望视图不符
    ok, why = check_text2sql(case, QueryObject(view="pms_product", columns=["id"], limit=1))
    assert ok is False and "不在可查清单" in why
    ok, why = check_text2sql(case, QueryObject(view="v_ai_product_overview", columns=["nickname"], limit=1))
    assert ok is False and "暴露面" in why
    ok, why = check_text2sql(case, QueryObject(view="v_ai_comment_aspect", columns=["product_id"], limit=1))
    assert ok is False and "应为" in why


def test_comment_analysis_checker_has_teeth():
    from app.analysis.comment_analysis import Analysis

    case = StructuredCase(id="c", capability="comment_analysis",
                          prompt="物流太慢了，包装也破了。", expect={"expectSentiment": "negative"})
    good = Analysis(analyzed=True, sentiment="negative", quality=2,
                    aspects=[{"aspect": "物流", "polarity": "negative"}], keywords=["物流太慢"])
    assert check_comment_analysis(case, good)[0] is True
    # ① 没分析成；② 情感不符；③ 关键词不在原文
    ok, why = check_comment_analysis(case, Analysis(analyzed=False, reason="empty-generation"))
    assert ok is False and "未分析成" in why
    ok, why = check_comment_analysis(case, Analysis(analyzed=True, sentiment="positive", quality=5))
    assert ok is False and "sentiment 应为" in why
    ok, why = check_comment_analysis(case, Analysis(analyzed=True, sentiment="negative", quality=2,
                                                    keywords=["原装进口"]))
    assert ok is False and "关键词不在原文" in why


def test_rerank_l2_checker_has_teeth():
    from app.retrieval.rerank import RerankOutcome

    case = StructuredCase(id="r", capability="rerank_l2", prompt="q", expect={"expectFirst": 102},
                          docs=((101, "键盘"), (102, "鼠标"), (103, "笔记本")))
    assert check_rerank_l2(case, RerankOutcome(ids=[102, 101, 103], applied=True))[0] is True
    # ① 未生效（回落）；② 候选集被改动（多一个 / 少一个）；③ 首位不是期望的那项
    ok, why = check_rerank_l2(case, RerankOutcome(ids=[], applied=False, reason="http-429"))
    assert ok is False and "回落" in why
    ok, why = check_rerank_l2(case, RerankOutcome(ids=[102, 101, 999], applied=True))
    assert ok is False and "候选集被改动" in why
    assert check_rerank_l2(case, RerankOutcome(ids=[102, 101], applied=True))[0] is False
    ok, why = check_rerank_l2(case, RerankOutcome(ids=[101, 102, 103], applied=True))
    assert ok is False and "首位应为" in why


async def test_structured_round_blocks_when_runs_today_reached():
    report = await run_structured(load_structured_cases("evals/nightly_structured.json"),
                                  answer_fns={}, runs_today=1)
    assert report.ran is False and report.results == [] and report.passed is False


async def test_structured_round_missing_answer_fn_is_an_error_not_a_skip():
    report = await run_structured([StructuredCase(id="x", capability="text2sql", prompt="p")], answer_fns={})
    assert report.ran is True and report.passed is False
    assert "没有为能力" in report.results[0].detail


async def test_structured_round_records_a_case_error_not_pass():
    async def boom(case: StructuredCase) -> object:
        raise RuntimeError("模型炸了")

    report = await run_structured([StructuredCase(id="x", capability="text2sql", prompt="p")],
                                  answer_fns={"text2sql": boom})
    assert report.passed is False
    assert report.results[0].ok is False and "RuntimeError" in report.results[0].detail
