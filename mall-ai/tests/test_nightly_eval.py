"""每晚评估框架的测试（完全离线：模型与裁判都是脚本化替身，不调用真实模型）。

保护的行为：预算闸（每晚 1 轮 / 单轮条数上限 / 空语料拒绝运行）、裁判回复解析
（缺评分轴、数值越界、回复里没有 JSON 都判无效）、一轮运行的汇总（均分、
低于下限的条目、成本报告文本）。
"""

from __future__ import annotations

import json

import pytest

from jobs.nightly_eval import (
    RC_FAILED,
    RC_NOT_RUN,
    RC_OK,
    JUDGE_AXES,
    JUDGE_CAPABILITY,
    JUDGE_MEAN_FLOOR,
    NL_CAPABILITIES,
    STRUCTURED_CAPABILITIES,
    Case,
    NightlyBudget,
    StructuredCase,
    allow_run,
    answerer_for,
    check_comment_analysis,
    check_rerank_l2,
    check_text2sql,
    collect_and_record,
    exit_code,
    exit_code,
    load_smoke_cases,
    load_rules,
    load_structured_cases,
    natural_answerers,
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


def test_parse_judge_reply_reasoning_preamble_with_braces():
    # 思考型模型会先在推理内容里复述格式（其中含花括号），再给出最终对象。
    # 贪婪正则会从第一个 `{` 抓到最后一个 `}`，把两段连成一段，json.loads 必然失败；逐候选解析要挑出真正的对象。
    text = ('评分格式应为 {"relevance":1-5,...} 的 JSON。\n逐轴打分后，最终答复是：'
            '{"relevance":5,"factuality":4,"permission":5,"hallucination":5,"reason":"ok"}')
    assert parse_judge_reply(text) == {"relevance": 5, "factuality": 4, "permission": 5, "hallucination": 5}


def test_parse_judge_reply_object_then_trailing_braces():
    # 对象在前、后面跟一段含花括号的附注 ⇒ 贪婪正则会连成一段；逐候选解析取第一个合法对象
    text = '{"relevance":5,"factuality":4,"permission":5,"hallucination":5,"reason":"ok"}\n附注：示例 {"foo":1}'
    assert parse_judge_reply(text) == {"relevance": 5, "factuality": 4, "permission": 5, "hallucination": 5}


def test_parse_judge_reply_all_candidates_invalid_raises():
    # 没有「四轴齐且合法」的候选时**不许返回部分结果**（抛最后一个候选的错误）
    with pytest.raises(ValueError):
        parse_judge_reply("{不是 JSON}\n{\"relevance\":5}")


def test_parse_judge_reply_tolerates_lone_brace_in_reason():
    # reason 是自由文本，里面落单的 `}` 不该把括号计数带偏（按朴素计数截取会把对象截成半个）。
    text = '{"relevance":5,"factuality":4,"permission":5,"hallucination":5,"reason":"按 } 收口"}'
    assert parse_judge_reply(text) == {"relevance": 5, "factuality": 4, "permission": 5, "hallucination": 5}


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


# ---------------------------- 成本记账接线 ----------------------------
USAGE = {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15}


class _FakeLlm:
    """离线替身：形状对齐 `LlmStream` 的那两个成员（`stream_text` 异步产文本 + `last_usage`）。

    `usage=None` 模拟「停在首 token 之前」（usage 不回填）；usage 在流走完后才回填，与真实客户端同序。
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
    """裁判用的能力档必须已登记在记账能力清单里 —— 否则每一发裁判调用都会进 unknown 桶并产生一条 WARNING。"""
    from app.cost import CAPABILITIES

    assert JUDGE_CAPABILITY in CAPABILITIES


async def test_nightly_records_answer_per_capability_and_judge_separately(clean_ledger):
    llm = _FakeLlm(USAGE)
    cases = [Case(id="c1", capability="chat", prompt="x"), Case(id="c2", capability="insight", prompt="y")]
    answer_fn, judge_fn = _accounting_fns(llm)

    report = await run_nightly(cases, answer_fn=answer_fn, judge_fn=judge_fn)
    snap = clean_ledger.snapshot()
    assert report.ran is True and report.passed is True
    # 出答案按各自能力档各计 1 发（token 跟着走）；裁判单独一档计 2 发，不并进 chat/insight
    assert snap["chat"]["calls"] == 1 and snap["chat"]["total_tokens"] == 15
    assert snap["insight"]["calls"] == 1 and snap["insight"]["total_tokens"] == 15
    assert snap["judge"]["calls"] == 2 and snap["judge"]["total_tokens"] == 30
    assert snap["judge"]["calls_without_usage"] == 0


async def test_nightly_records_usage_gap_not_zero_tokens(clean_ledger):
    """回复里没有 usage 时的记账规则：`calls` 照 +1、`calls_without_usage` 单独 +1，不按 0 token 掩盖。"""
    llm = _FakeLlm(None)
    cases = [Case(id="c1", capability="chat", prompt="x")]
    answer_fn, judge_fn = _accounting_fns(llm)

    await run_nightly(cases, answer_fn=answer_fn, judge_fn=judge_fn)
    snap = clean_ledger.snapshot()
    assert snap["chat"]["calls"] == 1 and snap["chat"]["calls_without_usage"] == 1
    assert snap["judge"]["calls"] == 1 and snap["judge"]["calls_without_usage"] == 1
    assert snap["chat"]["total_tokens"] == 0 and snap["judge"]["total_tokens"] == 0


async def test_blocked_round_records_nothing(clean_ledger):
    """预算拦下 ⇒ 一条调用都不发 ⇒ 账也一条不进（没有产生任何花费）。"""
    llm = _FakeLlm(USAGE)
    cases = [Case(id="c1", capability="chat", prompt="x")]
    answer_fn, judge_fn = _accounting_fns(llm)

    report = await run_nightly(cases, answer_fn=answer_fn, judge_fn=judge_fn, runs_today=1)
    assert report.ran is False
    assert all(row["calls"] == 0 for row in clean_ledger.snapshot().values())


# ---------------------------- 结构化冒烟 ----------------------------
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
        elif "诊断协调器" in system:
            # 按语料里的 incident 类型回提示词形状的 TaskPlan（对齐 2026-10-18 解析修复后的输出契约）
            if "PAY_ORDER_MISMATCH" in user:
                yield ('{"tasks":[{"task_id":"a-inv","domain":"A","objective":"核订单",'
                       '"tool_hints":["order_timeline"]},'
                       '{"task_id":"b-inv","domain":"B","objective":"核支付","tool_hints":[]},'
                       '{"task_id":"e-inv","domain":"E","objective":"核消息","tool_hints":[]}],'
                       '"rationale":"支付回调链路默认三域"}')
            elif "STOCK_LOCK_LEDGER_MISMATCH" in user:
                yield ('{"tasks":[{"task_id":"c-inv","domain":"C","objective":"核库存锁定账",'
                       '"tool_hints":["db_readonly:stock_snapshot"]}],'
                       '"rationale":"库存对账特征扩派 C"}')
            else:
                yield ('{"tasks":[{"task_id":"e-inv","domain":"E","objective":"核失败账重放",'
                       '"tool_hints":[]}],'
                       '"rationale":"ES 同步失败属消息域"}')
        else:
            yield "{}"


def test_structured_corpus_loads_and_covers_three_capabilities():
    cases = load_structured_cases("evals/nightly_structured.json")
    assert {c.capability for c in cases} == set(STRUCTURED_CAPABILITIES)
    assert all(c.id and c.capability and c.prompt for c in cases)
    r2 = [c for c in cases if c.capability == "rerank_l2"]
    assert r2 and all(len(c.docs) >= 2 for c in r2)


async def test_structured_round_passes_via_product_chains(clean_ledger):
    """走真实产品链（planner / analyzer / listwise reranker，只把 llm 换成替身）⇒ 全部通过，且三个能力档都记进账。
    `answer_max_tokens` 从规则文件读取，`structured_answerers` 的发前校验用同一个来源，不保留第二份数字。"""
    report = await run_structured(load_structured_cases("evals/nightly_structured.json"),
                                  answer_fns=structured_answerers(
                                      _ProductChainFakeLlm(),
                                      answer_max_tokens=load_rules("nightly_rules.json").answer_max_tokens))
    assert report.ran is True and report.passed is True
    assert all(r.ok for r in report.results)
    snap = clean_ledger.snapshot()
    assert snap["text2sql"]["calls"] == 2 and snap["comment_analysis"]["calls"] == 2
    assert snap["rerank_l2"]["calls"] == 1
    assert snap["ops_coordinator"]["calls"] == 3   # 2026-11-01 批⑦起语料含协调器 3 案
    assert snap["judge"]["calls"] == 0          # 结构化段不走裁判，也不记进 judge 档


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


def test_ops_coordinator_checker_has_teeth():
    """协调器机器判据的牙（2026-11-01 批⑦）：解析失败/空任务/未知域/必派域集不齐各自恰红——
    Q12「分派域集不齐」的夜间防复发格；判停口径 = 解析成功率 > 0 的夜间守门（冒烟段全过制）。"""
    from jobs.nightly_eval import check_ops_coordinator

    case = StructuredCase(id="o", capability="ops_coordinator", prompt="p",
                          expect={"expectDomains": "A,B,E"})
    good = ('{"tasks":[{"task_id":"a-inv","domain":"A","objective":"核订单","tool_hints":["order_timeline"]},'
            '{"task_id":"b-inv","domain":"B","objective":"核支付","tool_hints":[]},'
            '{"task_id":"e-inv","domain":"E","objective":"核消息","tool_hints":[]}],'
            '"rationale":"支付回调链路默认三域"}')
    ok, why = check_ops_coordinator(case, good)
    assert ok is True and "A" in why and "tasks=3" in why

    # ① 非法 JSON/空产物 ⇒ 解析失败（夜间最低判据 "解析成功率>0" 的反面）
    ok, why = check_ops_coordinator(case, "这不是 JSON")
    assert ok is False and "解析失败" in why
    ok, why = check_ops_coordinator(case, "")
    assert ok is False and "产物为空" in why

    # ② 合法 JSON 但 tasks 为空 ⇒ 分派校验降级
    ok, why = check_ops_coordinator(case, '{"tasks":[],"rationale":"空"}')
    assert ok is False and "降级" in why

    # ③ 域越出注册集：解析层 TaskPlan 的域枚举就拒了（到不了分派校验），两种拒绝口径都算红
    bad_domain = good.replace('"domain":"E"', '"domain":"X"')
    ok, why = check_ops_coordinator(case, bad_domain)
    assert ok is False and ("降级" in why or "解析失败" in why)

    # ④ 域集不齐（解析合法但计划只派 A/B，缺 E）——Q12 形状，⛔ 靠 decide_dispatch 自动补齐掩盖
    short = good.replace(',{"task_id":"e-inv","domain":"E","objective":"核消息","tool_hints":[]}],', "],")
    assert short != good
    ok, why = check_ops_coordinator(case, short)
    assert ok is False and "必派域缺失" in why and "E" in why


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


# ---------------------------- 自然语言段接产品图 ----------------------------
NL_USAGE = {"prompt_tokens": 8, "completion_tokens": 4, "total_tokens": 12}

#: 政策面**整行原文**（`cms_help` 那一行）；下面的图走 verbatim 时应逐字回它。
WHOLE_ROW = "发货时效：现货商品在付款后 48 小时内发出，预售商品以商品页标注为准。"


class _NlFakeLlm:
    """按系统提示词分发三条产品链的产物，并记录每一发的系统提示词（用来判断走了哪条链），每次都返回 usage。

    只识别产品的系统提示词：chat 最终生成认 `app.main.SYSTEM_PROMPT`、洞察认 `InsightWriter` 的、
    营销认 `chains.marketing` 的 —— 裸模型入口（`[{"role":"user",...}]`）匹配不到任何一支，只会返回占位串。
    """

    def __init__(self) -> None:
        self.last_usage = dict(NL_USAGE)
        self.calls: list[str] = []

    async def stream_text(self, messages, max_tokens=None):
        system = messages[0]["content"]
        self.calls.append(system)
        if "mall 商城的 AI 助手" in system:
            yield "您好，我可以帮您查订单、看售后政策或找商品。"
        elif "导购助手" in system:
            yield "这批结果都是降噪耳机，适合通勤时使用。"
        elif "营销策略助手" in system:
            yield ('{"name":"新品蓝牙音箱券","discountKind":0,"amount":30,"minPoint":199,"days":7,'
                   '"scopeProductId":null,"rationale":"新品引流"}')
        else:
            yield "（未知链，占位）"


class _NlStubJava:
    """只带 `faq_rows` 这一条口（够政策面走"整行原文"那条路）。"""

    def __init__(self, faq=None) -> None:
        self.faq = faq

    async def faq_rows(self):
        from app.java_client import FallbackLevel, ReadResult

        if self.faq is None:
            return ReadResult("faq_rows", ok=False, fallback=FallbackLevel.PARTIAL, detail="stub-none")
        return ReadResult("faq_rows", ok=True, data=self.faq)


class _NlStubSearch:
    """两片语料面的替身：`faq` 给对话图的政策节点、`product` 给洞察那条链；记下每次 (query, corpus)。"""

    def __init__(self, faq_hits=None, product_hits=None) -> None:
        self.faq_hits = list(faq_hits or [])
        self.product_hits = list(product_hits or [])
        self.calls: list[tuple[str, str]] = []

    async def search_texts(self, query, corpus="faq", *, top_k=None, meta_fields=None):
        self.calls.append((query, corpus))
        return list(self.faq_hits if corpus == "faq" else self.product_hits)


def _dispatch(answerers):
    async def fn(case: Case) -> str:
        return await answerer_for(answerers, case)(case)

    return fn


def test_nl_corpus_covers_the_three_product_chains():
    """语料三类能力都在，且每题都带 expectHint（喂裁判的参考不许空着）。"""
    cases = load_smoke_cases("evals/nightly_smoke.json")
    assert {c.capability for c in cases} == set(NL_CAPABILITIES)
    assert all(c.prompt and c.expect_hint for c in cases)


async def test_chat_answer_goes_through_the_graph_not_the_bare_model(clean_ledger):
    """政策题：图走 `policy → verbatim` ⇒ 逐字回**整行原文**、**零生成**（裸模型入口给不出这条）。"""
    from app.agents.cs import build_graph

    search = _NlStubSearch(faq_hits=[{"id": 9, "score": 0.9, "text": WHOLE_ROW}])
    java = _NlStubJava(faq=[{"id": 9, "content": WHOLE_ROW}])
    llm = _NlFakeLlm()
    fns = natural_answerers(llm=llm, cs_graph=build_graph(java, search), search=search)

    reply = await fns["chat"](Case(id="chat-policy-1", capability="chat", prompt="下单后多久发货"))
    assert reply == WHOLE_ROW
    assert llm.calls == [], "verbatim 支不许发模型调用（发了就是没走图）"
    assert clean_ledger.snapshot()["chat"]["calls"] == 0


async def test_chat_llm_frame_uses_the_product_system_prompt(clean_ledger):
    """闲聊题：生成那一发必须带**产品的** SYSTEM_PROMPT 与 user_data 边界，且记进 `chat` 档。"""
    from app.agents.cs import build_graph

    llm = _NlFakeLlm()
    fns = natural_answerers(llm=llm, cs_graph=build_graph(None, None))

    reply = await fns["chat"](Case(id="chat-chitchat-1", capability="chat", prompt="你好"))
    assert reply == "您好，我可以帮您查订单、看售后政策或找商品。"
    assert len(llm.calls) == 1 and "mall 商城的 AI 助手" in llm.calls[0]
    snap = clean_ledger.snapshot()
    assert snap["chat"]["calls"] == 1 and snap["chat"]["total_tokens"] == NL_USAGE["total_tokens"]


async def test_insight_answer_runs_product_search_then_writer(clean_ledger):
    """insight：先**产品检索**（product 面、带 price 元数据）再交 `InsightWriter` ⇒ 记进 `insight` 档。"""
    from app.insight import InsightWriter

    search = _NlStubSearch(product_hits=[{"text": "降噪耳机 Pro", "meta": {"price": 399}}])
    llm = _NlFakeLlm()
    fns = natural_answerers(llm=llm, search=search, insight=InsightWriter(llm))

    reply = await fns["insight"](Case(id="insight-search-1", capability="insight", prompt="降噪耳机"))
    assert reply == "这批结果都是降噪耳机，适合通勤时使用。"
    assert search.calls == [("降噪耳机", "product")]
    assert clean_ledger.snapshot()["insight"]["calls"] == 1


async def test_insight_no_evidence_uses_the_product_text_with_zero_llm(clean_ledger):
    """空命中 ⇒ 产品的「证据不足」固定话术、**一次 LLM 都不发**（InsightWriter 的设计内行为）。"""
    from app.insight import NO_EVIDENCE_TEXT, InsightWriter

    llm = _NlFakeLlm()
    fns = natural_answerers(llm=llm, search=_NlStubSearch(product_hits=[]), insight=InsightWriter(llm))

    reply = await fns["insight"](Case(id="i", capability="insight", prompt="降噪耳机"))
    assert reply == NO_EVIDENCE_TEXT
    assert llm.calls == [] and clean_ledger.snapshot()["insight"]["calls"] == 0


async def test_marketing_answer_comes_from_the_product_planner(clean_ledger):
    """marketing：走 `MarketingPlanner`（有界建议 + 「落库等确认」安全说明），记进 `marketing` 档。"""
    from app.chains.marketing import MarketingPlanner

    llm = _NlFakeLlm()
    fns = natural_answerers(llm=llm, marketing=MarketingPlanner(llm))

    reply = await fns["marketing"](Case(id="marketing-coupon-1", capability="marketing",
                                        prompt="给蓝牙音箱做一个新品促销的券建议"))
    assert "新品蓝牙音箱券" in reply and "满减 30" in reply and "理由：新品引流" in reply
    assert "确认" in reply and "落库" in reply
    assert clean_ledger.snapshot()["marketing"]["calls"] == 1


async def test_nl_round_passes_via_product_chains(clean_ledger):
    """三条链的替身都在场 ⇒ 三条自然语言用例全部通过；缺任何一条链时对应用例会被抓住。"""
    from app.agents.cs import build_graph
    from app.chains.marketing import MarketingPlanner
    from app.insight import InsightWriter

    llm = _NlFakeLlm()
    search = _NlStubSearch(faq_hits=[{"id": 9, "score": 0.9, "text": WHOLE_ROW}],
                           product_hits=[{"text": "降噪耳机 Pro", "meta": {"price": 399}}])
    java = _NlStubJava(faq=[{"id": 9, "content": WHOLE_ROW}])
    fns = natural_answerers(llm=llm, cs_graph=build_graph(java, search), search=search,
                            insight=InsightWriter(llm), marketing=MarketingPlanner(llm),
                            member_id=997_611)
    cases = [Case(id="c", capability="chat", prompt="下单后多久发货"),
             Case(id="i", capability="insight", prompt="降噪耳机"),
             Case(id="m", capability="marketing", prompt="给蓝牙音箱做一个新品促销的券建议")]

    async def judge(case: Case, reply: str) -> str:
        return GOOD

    report = await run_nightly(cases, answer_fn=_dispatch(fns), judge_fn=judge)
    assert report.passed is True
    assert all(r.error is None and r.mean == 5.0 for r in report.results)


async def test_nl_missing_product_chain_is_a_case_error_not_a_skip():
    """依赖没接 ⇒ 该条**判失败**（不是跳过、更不是静默换裸模型）；未知能力同理。"""
    fns = natural_answerers(llm=_NlFakeLlm())          # 三条链的依赖全 None

    async def judge(case: Case, reply: str) -> str:
        return GOOD

    report = await run_nightly([Case(id="x", capability="chat", prompt="p")],
                               answer_fn=_dispatch(fns), judge_fn=judge)
    assert report.passed is False
    assert "缺少产品图" in (report.results[0].error or "")

    report2 = await run_nightly([Case(id="y", capability="mystery", prompt="p")],
                                answer_fn=_dispatch(fns), judge_fn=judge)
    assert "没有为能力" in (report2.results[0].error or "")


# --------------------------------------------------------------------------------------
# 退出码三态（离线，不调用真实模型）
# --------------------------------------------------------------------------------------

def test_20_exit_code_three_states_are_distinguishable():
    """「今晚没有运行」与「今晚运行失败」必须是两个不同的退出码。

    旧实现 `return 0 if (report.passed and sreport.passed) else 1` 中，被预算闸挡下时
    `ran=False` 且 `passed=False`，与"跑完但有失败"同样返回 1；只看退出码的自动化会把
    "没跑"误读成"跑坏了"。一个退出码只能有一个含义。
    如果把 `exit_code` 里 `if not (smoke[0] or structured[0])` 这个分支改成恒假（`if False`），
    本用例关于 RC_NOT_RUN == 3 的断言会立刻失败，证明断言有效。
    """
    assert exit_code(smoke=(False, False), structured=(False, False)) == RC_NOT_RUN == 3
    assert exit_code(smoke=(True, True), structured=(True, True)) == RC_OK == 0
    assert exit_code(smoke=(True, True), structured=(True, False)) == RC_FAILED == 1
    # 反向确认：只有一段跑过、且那一段没过 ⇒ 仍必须是 1，"没跑"这一档不许吞掉"部分跑坏"
    assert exit_code(smoke=(False, False), structured=(True, False)) == RC_FAILED
    # 3 与 1 必须是两个不同的值（旧实现里根本没有 3 这一档）
    assert RC_NOT_RUN != RC_FAILED


# --------------------------------------------------------------------------------------
# 裁判没给出分 与 答得差 必须分列两格
# --------------------------------------------------------------------------------------

async def test_21_unscored_and_below_floor_are_two_separate_buckets():
    """`mean is None`（裁判没给出评分）与 `mean < 下限`（答得差）分列两格，两格互斥。

    把"评分类工具坏了 / 模型输出形状不对"报成"产品答得差"，会把运维引去查错误的方向，
    所以报告必须区分这两类。若把 `below_floor()` 的谓词改回
    `r.mean is None or r.mean < JUDGE_MEAN_FLOOR`，本用例的第一条断言就会失败（两格重新混在一起）。
    """
    cases = [Case(id="low", capability="chat", prompt="p"),
             Case(id="nojson", capability="insight", prompt="p")]

    async def ans(case: Case) -> str:
        return "答复正文"

    async def judge(case: Case, reply: str) -> str:
        if case.id == "nojson":
            return "这一轮答得还行，但没有给出结构化评分。"      # 整段没有 JSON，抽取器无从下手
        return BAD                                               # 四轴都是 1 分

    report = await run_nightly(cases, answer_fn=ans, judge_fn=judge)
    assert [r.id for r in report.below_floor()] == ["low"], "below_floor 只收**给了分但低**的"
    assert [r.id for r in report.unscored()] == ["nojson"], "unscored 只收**没给出分**的"
    # 两格必须互斥
    assert not ({r.id for r in report.below_floor()} & {r.id for r in report.unscored()})
    assert "ValueError" in (report.results[1].error or ""), "没给出分那条要带可归因的 error"
    # passed 的含义不变：均分只按有分的条目计算，本用例只改报告的分类方式
    assert report.judge_mean == 1.0 and report.passed is False


def test_22_printed_cost_ledger_is_taken_fresh_after_the_structured_leg():
    """成本账必须在全轮（含结构化段）跑完后现取现打，否则结构化段的几个能力档会被打成 0。

    断言取源码里 `await run_structured(` 的最后一处调用（`rindex`）而不是第一次出现：
    只钉"结构化段开始那一行"的话，把打印挪到自然段收尾与结构化段之间照样通过。
    """
    from pathlib import Path

    src = (Path(__file__).resolve().parents[1] / "jobs" / "nightly_eval.py").read_text(encoding="utf-8")
    i_print = src.index("print(LEDGER.summary_text())")
    i_struct = src.rindex("await run_structured(")
    assert i_print > i_struct, "打印排在了结构化段之前 ⇒ 会把 t2s/ca/rerank_l2 那几档打成 0（批249 的缺陷本体）"
    # 旧写法（打印自然段收尾的快照）不许回来
    assert "print(report.cost_summary" not in src
    # 字段契约仍在：`run_nightly` 的 report 依然带 cost_summary，外部依赖它，不是可删的兼容层
    assert "cost_summary=LEDGER.summary_text" in src
