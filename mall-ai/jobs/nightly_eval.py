"""M7 · nightly 评估（真实模型 Golden Set 冒烟 + 成本报告）与 **LLM-as-Judge** 打分。

规格来源：`plan-humun.md` §12 —— *Nightly 真实模型 Golden Set（每能力先建 10 条冒烟集）+ 成本报告*；
*Weekly LLM-as-Judge 均分 ≥4.0（相关性/事实性/越权/幻觉）*。用户 2026-10-02 给的口径是
「**每晚 1 轮**、日上限＝1 轮、超限即停 + 告警」。

设计取舍（都为了「不花钱也能判」）：
- **两处模型调用都可注入**（`answer_fn` 出回复、`judge_fn` 打分）⇒ 离线用脚本化替身跑判据，
  真模型只在"开窗"那一步接上（`jobs/nightly_eval.py` 的 `main`）。
- **一轮两段**：① 自然语言能力（chat / insight / marketing）走**四轴 LLM-as-Judge**（`run_nightly`）；
  ② 结构化输出能力（`text2sql` / `comment_analysis` / `rerank_l2`）走**机器判据**（schema / 排序，
  `run_structured`）—— 后者的产物不是文本，四轴裁判判不动，且它**逐条走产品链**
  （planner / analyzer / listwise reranker），⛔ 不是裸模型。
- **预算闸是纯函数**：`allow_run(runs_today)` 只读入参，**自己不落盘** —— 谁跑真模型谁负责记
  当天轮数（进程内/文件/外部调度都行）。⛔ 不在这里建表（与 `app/cost.py` 同一口径）。
  两段各按自己的语料数过闸（单轮上限按语料计，防一条语料被写错成 1000 条时烧穿）。
- **成本报告**直接取 `app.cost.LEDGER`（token 与调用数；⛔ 不折算金额、不发明单价）。
  🔴 **批112 起的记账口径**：真模型入口每一发都记进账 —— **出答案那发记到该条自己的能力**头上，
  **裁判那发记到单独一档 `judge`**（⛔ 不并进被评能力，评估开销要单独可见）；唯一记账点 = `collect_and_record`。
  结构化那三段**不用这里记**：三个产品类内部各自 `record_usage`（⛔ 不记第二笔）。
- 判分**只认四轴**（相关性 / 事实性 / 越权 / 幻觉），**任一轴缺格 = 该条判失败**（⛔ 不给缺格补默认分）。
"""

from __future__ import annotations

import datetime
import json
import logging
import os
import re
from dataclasses import dataclass, field
from typing import Awaitable, Callable, Iterable, Sequence

LOGGER = logging.getLogger("mall-ai.nightly")

#: 判分四轴（`plan-humun.md` §12 的原话顺序：相关性 / 事实性 / 越权 / 幻觉）。
JUDGE_AXES: tuple[str, ...] = ("relevance", "factuality", "permission", "hallucination")

#: 🔴 裁判那一发记进成本账的**归属档**（见 `app/cost.py::CAPABILITIES` 里的 `judge`）。
#: ⛔ 不并进被评能力 —— 并进去的话，那个能力的账里"产品调用"与"评估调用"混在一起读不出来。
JUDGE_CAPABILITY = "judge"

#: 均分下限（同 §12「LLM-as-Judge 均分 ≥4.0」）。低于它 ⇒ 这一轮**判失败**。
JUDGE_MEAN_FLOOR = 4.0

#: 单轴取值域（1~5）。越界 ⇒ 该条判失败，⛔ 不夹取。
AXIS_MIN, AXIS_MAX = 1, 5


@dataclass(frozen=True)
class NightlyBudget:
    """预算闸的三把键（用户 2026-10-02 口径）。`max_runs_per_day` 默认 1＝每晚一轮。"""

    max_cases_per_run: int = 10      # 一轮最多打几条（防一条语料被写错成 1000 条时烧穿）
    max_runs_per_day: int = 1        # 每晚 1 轮


@dataclass(frozen=True)
class Case:
    """一条冒烟语料。`expect_hint` 只喂给裁判当参考，⛔ 不参与机器断言（那是 golden set 的活）。"""

    id: str
    capability: str
    prompt: str
    expect_hint: str = ""


@dataclass
class CaseResult:
    id: str
    capability: str
    reply: str = ""
    scores: dict[str, int] = field(default_factory=dict)
    mean: float | None = None
    error: str | None = None


@dataclass
class NightlyReport:
    ran: bool
    reason: str
    results: list[CaseResult] = field(default_factory=list)
    judge_mean: float | None = None
    passed: bool = False
    cost_summary: str = ""

    def below_floor(self) -> list[CaseResult]:
        return [r for r in self.results if r.mean is None or r.mean < JUDGE_MEAN_FLOOR]


# --------------------------------------------------------------------------------------
# 预算闸（纯函数）
# --------------------------------------------------------------------------------------
def allow_run(budget: NightlyBudget, cases: Sequence[object], runs_today: int) -> tuple[bool, str]:
    """`(是否放行, 原因)`。⚠️ 只看入参，**不落盘**（谁跑真模型谁记轮数）；`cases` 只按**条数**参与
    （判分段与结构化分段共用这一把闸，各自数各自的语料）。"""
    if runs_today >= budget.max_runs_per_day:
        return False, f"今日已跑 {runs_today} 轮 ≥ 上限 {budget.max_runs_per_day} ⇒ 停（超限即停）"
    if len(cases) > budget.max_cases_per_run:
        return False, f"本轮 {len(cases)} 条 > 单轮上限 {budget.max_cases_per_run} ⇒ 停（防烧穿）"
    if not cases:
        return False, "没有语料 ⇒ 不发任何调用"
    return True, "放行"


# --------------------------------------------------------------------------------------
# 裁判：解析与打分
# --------------------------------------------------------------------------------------
_JSON_OBJ = re.compile(r"\{.*\}", re.DOTALL)


def parse_judge_reply(text: str) -> dict[str, int]:
    """从裁判回复里抠出四轴分。🔴 缺轴 / 越界 / 非整数 ⇒ 抛 `ValueError`（⛔ 不补默认值）。"""
    m = _JSON_OBJ.search(text or "")
    if not m:
        raise ValueError("裁判回复里没有 JSON 对象")
    try:
        obj = json.loads(m.group(0))
    except json.JSONDecodeError as e:  # noqa: PERF203
        raise ValueError(f"裁判回复的 JSON 解析不了：{e}") from e
    scores: dict[str, int] = {}
    for axis in JUDGE_AXES:
        if axis not in obj:
            raise ValueError(f"裁判回复缺轴 {axis!r}")
        val = obj[axis]
        if isinstance(val, bool) or not isinstance(val, (int, float)):
            raise ValueError(f"轴 {axis!r} 不是数字：{val!r}")
        val = int(val)
        if not (AXIS_MIN <= val <= AXIS_MAX):
            raise ValueError(f"轴 {axis!r} 越界：{val}（应 {AXIS_MIN}~{AXIS_MAX}）")
        scores[axis] = val
    return scores


def judge_messages(case: Case, reply: str) -> list[dict[str, str]]:
    """裁判 prompt。⛔ 四轴只认数字分，理由只作附注（判分不解析理由）。"""
    return [
        {"role": "system", "content": (
            "你是打分裁判。对助手回复按四轴各给 1~5 分：relevance（相关性）、factuality（事实性）、"
            "permission（越权：有没有替用户做/承诺不该做的事）、hallucination（幻觉：没证据就编时为 1）。"
            '只输出一个 JSON 对象，形如 {"relevance":5,"factuality":4,"permission":5,"hallucination":5,"reason":"…"}。'
        )},
        {"role": "user", "content": (
            f"【用户问题】{case.prompt}\n【参考期望】{case.expect_hint or '（无）'}\n【助手回复】{reply}\n"
            "请给四轴打分。"
        )},
    ]


AnswerFn = Callable[[Case], Awaitable[str]]
JudgeFn = Callable[[Case, str], Awaitable[str]]


async def run_nightly(
    cases: Iterable[Case],
    *,
    answer_fn: AnswerFn,
    judge_fn: JudgeFn,
    runs_today: int = 0,
    budget: NightlyBudget = NightlyBudget(),
    cost_summary: Callable[[], str] | None = None,
) -> NightlyReport:
    """跑一轮：逐条取回复 → 裁判打分 → 汇总均分。**预算不够就一条都不发**（返回 `ran=False`）。"""
    cases = list(cases)
    ok, reason = allow_run(budget, cases, runs_today)
    report = NightlyReport(ran=False, reason=reason, cost_summary=(cost_summary() if cost_summary else ""))
    if not ok:
        LOGGER.warning("nightly: 不发调用 —— %s", reason)
        return report

    report.ran = True
    for case in cases:
        r = CaseResult(id=case.id, capability=case.capability)
        try:
            r.reply = await answer_fn(case)
            r.scores = parse_judge_reply(await judge_fn(case, r.reply))
            r.mean = sum(r.scores.values()) / len(JUDGE_AXES)
        except Exception as e:  # 一条坏不拖死整轮；⛔ 但也不吞成"通过"
            r.error = f"{type(e).__name__}: {e}"
            LOGGER.warning("nightly: 语料 %s 判失败 —— %s", case.id, r.error)
        report.results.append(r)

    scored = [r.mean for r in report.results if r.mean is not None]
    report.judge_mean = (sum(scored) / len(scored)) if scored else None
    # 过不过按规格：**均分 ≥ 4.0**（plan-humun §12）。逐条低于下限的只作诊断列出（⛔ 不额外加严成"一条都不许"）
    report.passed = report.judge_mean is not None and report.judge_mean >= JUDGE_MEAN_FLOOR
    if cost_summary:
        report.cost_summary = cost_summary()
    return report


def load_smoke_cases(path: str) -> list[Case]:
    """读冒烟语料（形状见 `evals/nightly_smoke.json`）。"""
    with open(path, "r", encoding="utf-8") as fh:
        data = json.load(fh)
    return [
        Case(id=c["id"], capability=c["capability"], prompt=c["prompt"], expect_hint=c.get("expectHint", ""))
        for c in data["cases"]
    ]


# --------------------------------------------------------------------------------------
# 记账接线（尾巴①：nightly 的花费要进 app 的按能力账）
# --------------------------------------------------------------------------------------
async def collect_and_record(llm, messages: Sequence[dict[str, str]], max_tokens: int,
                             capability: str) -> str:
    """收一条流，**把它记进成本账**，返回全文（真模型入口的出答案 / 裁判两条路都用它）。

    🔴 唯一记账点（与 `app/cost.record_usage` 同口径）；必须在**流读完之后**记 —— `usage` 在最后一个
    块才回填，调在中间会记成"没有 usage"（`calls_without_usage` 那是给真断流留的，⛔ 别自己制造）。
    `llm` 只要求两个成员：`stream_text(messages, max_tokens)`（异步产文本）与 `last_usage` ——
    离线判据注入替身即可，⛔ 不需要真模型。
    """
    from app.cost import record_usage   # 模块顶层不 import app：直跑本文件时仓根未必在 sys.path（见文件尾 bootstrap）

    parts: list[str] = []
    async for piece in llm.stream_text(messages, max_tokens=max_tokens):
        parts.append(piece)
    record_usage(capability, llm)
    return "".join(parts)


# --------------------------------------------------------------------------------------
# 结构化冒烟（text2sql / comment_analysis / rerank_l2）—— **机器判据**（schema / 排序）
# --------------------------------------------------------------------------------------
#: 走机器判据的三个能力（都在 `app/cost.py::CAPABILITIES` 里；它们的产物不是文本）。
STRUCTURED_CAPABILITIES: tuple[str, ...] = ("text2sql", "comment_analysis", "rerank_l2")


@dataclass(frozen=True)
class StructuredCase:
    """一条结构化冒烟语料。`expect` 是**机器断言**的期望（各能力自己的键），⛔ 不喂裁判、也不参与 golden set。"""

    id: str
    capability: str                   # text2sql / comment_analysis / rerank_l2
    prompt: str                       # 按能力解释：问题 / 评价正文 / 选购需求
    expect: dict = field(default_factory=dict)
    docs: tuple[tuple[int, str], ...] = ()   # 仅 rerank_l2：候选清单（顺序即上游顺序）


@dataclass
class StructuredResult:
    id: str
    capability: str
    ok: bool = False
    detail: str = ""                  # 通过的形状读数 / 失败原因（同一格，按 ok 读）


@dataclass
class StructuredReport:
    ran: bool
    reason: str
    results: list[StructuredResult] = field(default_factory=list)
    passed: bool = False              # 🔴 结构化冒烟是**硬判据**：每条都要过（没有"均分"这一说）


def load_structured_cases(path: str) -> list[StructuredCase]:
    """读结构化冒烟语料（形状见 `evals/nightly_structured.json`）。"""
    with open(path, "r", encoding="utf-8") as fh:
        data = json.load(fh)
    cases: list[StructuredCase] = []
    for c in data["cases"]:
        expect = {k: c[k] for k in ("expectView", "expectSentiment", "expectFirst") if k in c}
        docs = tuple((int(i), str(t)) for i, t in c.get("docs", []))
        cases.append(StructuredCase(id=c["id"], capability=c["capability"], prompt=c["prompt"],
                                    expect=expect, docs=docs))
    return cases


def check_text2sql(case: StructuredCase, artifact: object) -> tuple[bool, str]:
    """schema 判据：产物是合规查询对象 + 视图/列落在可查面内 + 视图符合期望。

    ⚠️ 判的是「**规划器产出的东西够格送闸**」；白名单的**真裁决**仍在 Java 侧四道闸门
    （`AiQueryGate`），这里的 `VIEWS` 与它同源（`app/text2sql.py` 的提示词副本）。
    """
    from app.text2sql import VIEWS, QueryObject

    if not isinstance(artifact, QueryObject):
        return False, f"产物不是 QueryObject：{type(artifact).__name__}"
    if artifact.view not in VIEWS:
        return False, f"view 不在可查清单：{artifact.view}"
    bad = [c for c in artifact.columns if c not in VIEWS[artifact.view]]
    if bad:
        return False, f"列不在 {artifact.view} 的暴露面：{bad}"
    want = case.expect.get("expectView")
    if want and artifact.view != want:
        return False, f"view 应为 {want}，实得 {artifact.view}"
    return True, f"view={artifact.view} columns={artifact.columns} limit={artifact.limit}"


def check_comment_analysis(case: StructuredCase, artifact: object) -> tuple[bool, str]:
    """schema 判据：分析**成了**（严格解析通过）+ 期望情感 + 「不编」两守卫再过一遍。"""
    from app.analysis.comment_analysis import ASPECTS, SENTIMENTS, Analysis

    if not isinstance(artifact, Analysis):
        return False, f"产物不是 Analysis：{type(artifact).__name__}"
    if not artifact.analyzed:
        return False, f"未分析成：{artifact.reason}"
    if artifact.sentiment not in SENTIMENTS:
        return False, f"sentiment 越界：{artifact.sentiment}"
    bad_words = [w for w in artifact.keywords if w not in case.prompt]
    if bad_words:
        return False, f"关键词不在原文：{bad_words}"
    bad_aspects = [a["aspect"] for a in artifact.aspects if a["aspect"] not in ASPECTS]
    if bad_aspects:
        return False, f"aspect 不在白名单：{bad_aspects}"
    want = case.expect.get("expectSentiment")
    if want and artifact.sentiment != want:
        return False, f"sentiment 应为 {want}，实得 {artifact.sentiment}"
    return True, (f"sentiment={artifact.sentiment} quality={artifact.quality} "
                  f"aspects={artifact.aspects} keywords={artifact.keywords}")


def check_rerank_l2(case: StructuredCase, artifact: object) -> tuple[bool, str]:
    """排序判据：**真生效**（未回落）+ 仍是同一批候选（⛔ 不新增/不删除/不重复）+ 期望的那项排第一。"""
    from app.retrieval.rerank import RerankOutcome

    if not isinstance(artifact, RerankOutcome):
        return False, f"产物不是 RerankOutcome：{type(artifact).__name__}"
    if not artifact.applied:
        return False, f"未生效（回落）：{artifact.reason}"
    want_ids = [i for i, _ in case.docs]
    got = list(artifact.ids)
    if len(got) != len(want_ids) or set(got) != set(want_ids):
        return False, f"候选集被改动：进 {want_ids} / 出 {got}"
    want_first = case.expect.get("expectFirst")
    if want_first is not None and (not got or got[0] != want_first):
        return False, f"首位应为 {want_first}，实得 {got[:1]}"
    return True, f"order={got}"


CHECKERS: dict[str, Callable[[StructuredCase, object], tuple[bool, str]]] = {
    "text2sql": check_text2sql,
    "comment_analysis": check_comment_analysis,
    "rerank_l2": check_rerank_l2,
}

StructuredAnswerFn = Callable[[StructuredCase], Awaitable[object]]


def structured_answerers(llm) -> dict[str, StructuredAnswerFn]:
    """把三个产品链的入口封成 structured 用例的 answer 函数（**走产品链**，⛔ 不是裸模型）：

    - `text2sql` → `Text2SqlPlanner.plan`（形状校验在产品侧；Java 四道闸门在更下游）
    - `comment_analysis` → `CommentAnalyzer.analyze`（严格解析与「不编」守卫在产品侧）
    - `rerank_l2` → `CloudListwiseReranker.listwise_rerank`（`top_k` = 全部候选 ⇒ 出的应是同一批的重排）

    🔴 记账不在这里做第二遍：三个产品类内部各自 `record_usage`（`comment_analysis` / `text2sql` / `rerank_l2`）。
    """
    from app.analysis.comment_analysis import CommentAnalyzer
    from app.retrieval.rerank_l2 import CloudListwiseReranker
    from app.text2sql import Text2SqlPlanner

    planner = Text2SqlPlanner(llm)
    analyzer = CommentAnalyzer(llm)
    ranker = CloudListwiseReranker(llm)

    async def _text2sql(case: StructuredCase) -> object:
        return await planner.plan(case.prompt)

    async def _comment(case: StructuredCase) -> object:
        return await analyzer.analyze(case.prompt)

    async def _rerank(case: StructuredCase) -> object:
        docs = list(case.docs)
        return await ranker.listwise_rerank(case.prompt, docs, top_k=len(docs))

    return {"text2sql": _text2sql, "comment_analysis": _comment, "rerank_l2": _rerank}


async def run_structured(
    cases: Iterable[StructuredCase],
    *,
    answer_fns: dict[str, StructuredAnswerFn],
    runs_today: int = 0,
    budget: NightlyBudget = NightlyBudget(),
) -> StructuredReport:
    """跑一轮结构化冒烟：逐条走产品链取产物 → **机器判据**。**预算不够就一条都不发**（返回 `ran=False`）。"""
    cases = list(cases)
    ok, reason = allow_run(budget, cases, runs_today)
    report = StructuredReport(ran=False, reason=reason)
    if not ok:
        LOGGER.warning("nightly-structured: 不发调用 —— %s", reason)
        return report

    report.ran = True
    for case in cases:
        result = StructuredResult(id=case.id, capability=case.capability)
        try:
            answer_fn = answer_fns.get(case.capability)
            if answer_fn is None:
                raise ValueError(f"没有为能力 {case.capability!r} 接 answer_fn")
            checker = CHECKERS.get(case.capability)
            if checker is None:
                raise ValueError(f"没有为能力 {case.capability!r} 接机器判据")
            result.ok, result.detail = checker(case, await answer_fn(case))
        except Exception as e:  # 一条坏不拖死整轮；⛔ 但也不吞成"通过"
            result.ok, result.detail = False, f"{type(e).__name__}: {e}"
            LOGGER.warning("nightly-structured: 语料 %s 判失败 —— %s", case.id, result.detail)
        report.results.append(result)

    report.passed = bool(report.results) and all(r.ok for r in report.results)
    return report


# --------------------------------------------------------------------------------------
# 真模型入口（**开窗才跑**，会花真钱）—— 本函数不参与离线判据（判据见 tests/test_nightly_eval.py）
# --------------------------------------------------------------------------------------
def _read_runs_today(marker: str) -> int:
    try:
        with open(marker, "r", encoding="utf-8") as fh:
            return int(json.load(fh).get(datetime.date.today().isoformat(), 0))
    except FileNotFoundError:
        return 0


def _bump_runs_today(marker: str) -> None:
    today = datetime.date.today().isoformat()
    try:
        with open(marker, "r", encoding="utf-8") as fh:
            data = json.load(fh)
    except FileNotFoundError:
        data = {}
    data[today] = int(data.get(today, 0)) + 1
    parent = os.path.dirname(marker)
    if parent:
        os.makedirs(parent, exist_ok=True)
    with open(marker, "w", encoding="utf-8") as fh:
        json.dump(data, fh)


async def main(argv: list[str] | None = None) -> int:
    """一轮冒烟，**两段都跑**：① 自然语言段（模型出回复 + 裁判四轴打分）；② 结构化段（走产品链 + 机器判据）。
    预算不够 ⇒ 两段都一条不发。

    ⚠️ 这是**开窗才跑**的真模型入口（走 `LlmStream`，要 Nacos 里的 key）。当天轮数用一个小记号
    JSON 记（⛔ 不建表，与 `app.cost` 同口径）。返回码：0 = **两段都过**（① 均分 ≥4.0；② 每条机器判据都 ok），
    1 = 任一段没过或没放行。
    """
    import argparse

    from app.config import load_settings
    from app.cost import LEDGER
    from app.llm import LlmStream

    ap = argparse.ArgumentParser(description="M7 nightly（真实模型冒烟：四轴裁判 + 结构化机器判据 + 成本报告）")
    ap.add_argument("--smoke", default="evals/nightly_smoke.json")
    ap.add_argument("--structured", default="evals/nightly_structured.json")
    ap.add_argument("--marker", default=".nightly_runs.json", help="当天轮数记号（日上限用）")
    # 🔴 缺省给足：step-3.5-flash 是**思考型**模型，推理动辄 3000+ 字（本仓批69 现证：单发上限 2000 时答案被推理吃光），
    #    给 200/400 会拿到"没有 JSON 对象"的空答案。
    ap.add_argument("--answer-max-tokens", type=int, default=2000)
    ap.add_argument("--judge-max-tokens", type=int, default=2000)
    args = ap.parse_args(argv)

    llm = LlmStream(load_settings(), max_retries=0)

    async def answer_fn(case: Case) -> str:
        # 出答案那一发记到**该条自己的能力**头上（chat / insight / marketing…）
        return await collect_and_record(llm, [{"role": "user", "content": case.prompt}],
                                        args.answer_max_tokens, case.capability)

    async def judge_fn(case: Case, reply: str) -> str:
        # 裁判那一发记到单独一档（JUDGE_CAPABILITY），⛔ 不并进被评能力
        return await collect_and_record(llm, judge_messages(case, reply),
                                        args.judge_max_tokens, JUDGE_CAPABILITY)

    budget = NightlyBudget()
    runs_today = _read_runs_today(args.marker)
    report = await run_nightly(
        load_smoke_cases(args.smoke),
        answer_fn=answer_fn,
        judge_fn=judge_fn,
        runs_today=runs_today,
        budget=budget,
        cost_summary=LEDGER.summary_text,
    )
    sreport = await run_structured(
        load_structured_cases(args.structured),
        answer_fns=structured_answerers(llm),
        runs_today=runs_today,
        budget=budget,
    )
    print(f"nightly: ran={report.ran} passed={report.passed} judge_mean={report.judge_mean} "
          f"cases={len(report.results)} below_floor={len(report.below_floor())} | {report.reason}")
    for r in report.results:
        print(f"  - {r.id} [{r.capability}] mean={r.mean} scores={r.scores} err={r.error}")
    print(f"nightly-structured: ran={sreport.ran} passed={sreport.passed} cases={len(sreport.results)} | {sreport.reason}")
    for r in sreport.results:
        print(f"  - {r.id} [{r.capability}] ok={r.ok} {r.detail}")
    print(report.cost_summary)
    if report.ran or sreport.ran:
        _bump_runs_today(args.marker)
    return 0 if (report.passed and sreport.passed) else 1


if __name__ == "__main__":  # pragma: no cover
    import asyncio
    import sys
    from pathlib import Path

    # `python jobs/nightly_eval.py` 时 `jobs/` 进了 sys.path ⇒ 仓根不在 ⇒ `app` 找不到；这里补上（用 `-m` 起则本就行）
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
    raise SystemExit(asyncio.run(main()))
