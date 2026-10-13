"""M7 · nightly 评估（真实模型 Golden Set 冒烟 + 成本报告）与 **LLM-as-Judge** 打分。

规格来源：`plan-humun.md` §12 —— *Nightly 真实模型 Golden Set（每能力先建 10 条冒烟集）+ 成本报告*；
*Weekly LLM-as-Judge 均分 ≥4.0（相关性/事实性/越权/幻觉）*。用户 2026-10-02 给的口径是
「**每晚 1 轮**、日上限＝1 轮、超限即停 + 告警」。

设计取舍（都为了「不花钱也能判」）：
- **两处模型调用都可注入**（`answer_fn` 出回复、`judge_fn` 打分）⇒ 离线用脚本化替身跑判据，
  真模型只在"开窗"那一步接上（`jobs/nightly_eval.py` 的 `main`）。
- 🔴 **批121 起自然语言段也走产品图**（⛔ 不再是裸模型）：chat → 对话图（`natural_answerers` /
  `_render_chat_reply`）、insight → 产品检索 + `InsightWriter`、marketing → A6.2 `MarketingPlanner`
  —— 与结构化段同一口径（"裸模型量不动产品链"，批113 那条边界的另一半）。
  离线判据注入**产品类的替身**（假 llm + 假 java/search），真栈只在开窗那一步要求在场。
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
import sys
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
        """**答得差**：裁判给了分但均分低于下限。⛔ 不含"裁判没给出分"那一档（见 `unscored()`）。"""
        return [r for r in self.results if r.mean is not None and r.mean < JUDGE_MEAN_FLOOR]

    def unscored(self) -> list[CaseResult]:
        """**裁判没给出分**：回复里没 JSON / 缺轴 / 抛异常 ⇒ `mean is None`。

        🔴 为什么要单列（批213 的 #5 更正 + 批215 现证）：这一档是**评的工具或模型的形状**出了问题，
        不是"产品答得差"。旧口径把它和 `below_floor` 混在一格（`mean is None or mean < FLOOR`），
        批213 那轮活体就见过一次：`insight-search-1` 报 `below_floor` 里的 1 条，
        真相是裁判回复里没有 JSON 对象（抽取那一层**早已是单源** `app.json_extract`，见 `_json_objects`）
        ⇒ 混报会让运维去查产品链，而该查的是裁判。
        """
        return [r for r in self.results if r.mean is None]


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


# 🔴 退出码四态（批213 缺陷 #6 立三态；批303 加第四态）：0=跑过且两段都过 / 1=**跑过**但任一段没过 /
#    3=**没跑**（被日上限/单轮上限/空语料挡或**每两天一次**未到期）/ 4=**被钱闸停**（¥ 上限或发数上限越线）。
RC_OK, RC_FAILED, RC_NOT_RUN, RC_BUDGET = 0, 1, 3, 4


def exit_code(*, smoke: tuple[bool, bool], structured: tuple[bool, bool]) -> int:
    """两段各自的 `(ran, passed)` ⇒ 退出码。纯函数，离线可判（⛔ 别让调用方去读日志文本区分）。

    🔴 为什么要有 3：`ran=False` 时 `passed` 也是 False，旧口径 `0 if (passed and passed) else 1`
    把「今晚没开窗」刷成「今晚跑坏了」—— 这是批204 那条「GBK 让跑过的 nightly 退出码变 1」的**续集**
    （同一类错：自动化只看退出码，就要让每个码只有一个含义）。
    """
    if not (smoke[0] or structured[0]):
        return RC_NOT_RUN
    return RC_OK if (smoke[1] and structured[1]) else RC_FAILED


# --------------------------------------------------------------------------------------
# 裁判：解析与打分
# --------------------------------------------------------------------------------------
def _json_objects(text: str):
    """裁判回复里**括号各自配对**的 `{...}` 候选（围栏里那份排第一）。

    批184 修掉了贪婪正则（`\\{.*\\}` 会把推理里的花括号与真对象连成一段）；批186 把算法收进
    `app.json_extract` 一处并做对（**认字符串字面量**）。本文件顶层 ⛔ 不 import app
    （直跑本文件时仓根未必在 sys.path，见文件尾 bootstrap）⇒ 此处**延迟 import**。
    """
    from app.json_extract import iter_candidates

    yield from iter_candidates(text)


def _score_axes(obj) -> dict[str, int]:
    """四轴取值校验（缺轴 / 越界 / 非整数一律 `ValueError`，⛔ 不补默认值）。"""
    if not isinstance(obj, dict):
        raise ValueError(f"裁判回复不是 JSON 对象：{type(obj).__name__}")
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


def parse_judge_reply(text: str) -> dict[str, int]:
    """从裁判回复里抠出四轴分。🔴 缺轴 / 越界 / 非整数 ⇒ 抛 `ValueError`（⛔ 不补默认值）。

    逐个「配对对象」候选试解析，**取第一个四轴齐且合法的**（思考型模型常在真答复前先复述格式，
    见 `_json_objects`）。候选全不合法时抛**最后一个候选的**错误（真答复通常在最后）。
    """
    last_err: ValueError | None = None
    seen = False
    for cand in _json_objects(text or ""):
        seen = True
        try:
            obj = json.loads(cand)
        except json.JSONDecodeError as e:
            last_err = ValueError(f"裁判回复的 JSON 解析不了：{e}")
            continue
        try:
            return _score_axes(obj)
        except ValueError as e:
            last_err = e
            continue
    if not seen:
        raise ValueError("裁判回复里没有 JSON 对象")
    raise last_err if last_err is not None else ValueError("裁判回复里没有 JSON 对象")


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
    # 批342（台账 B 段 20 行）：钱闸不可吞。收银员在下一发之前 raise 的 BudgetExceeded 必须
    # 穿透本函数交给 main() 的"钱闸停"处理（留痕 + 退出码 4）；改前被下面那个宽 except 吞成
    # 每条一格的 error ⇒ 循环照跑、退出码不说钱闸停。模块顶层不 import app（见 collect_and_record）。
    from app.cost import BudgetExceeded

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
        except BudgetExceeded:
            raise  # 钱闸 ≠ "一条坏"：预算没了，后面的用例再发就是烧钱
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


def structured_answerers(llm, *, answer_max_tokens: int) -> dict[str, StructuredAnswerFn]:
    """把三个产品链的入口封成 structured 用例的 answer 函数（**走产品链**，⛔ 不是裸模型）：

    - `text2sql` → `Text2SqlPlanner.plan`（形状校验在产品侧；Java 四道闸门在更下游）
    - `comment_analysis` → `CommentAnalyzer.analyze`（严格解析与「不编」守卫在产品侧）
    - `rerank_l2` → `CloudListwiseReranker.listwise_rerank`（`top_k` = 全部候选 ⇒ 出的应是同一批的重排）

    🔴 记账不在这里做第二遍：三个产品类内部各自 `record_usage`（`comment_analysis` / `text2sql` / `rerank_l2`）。

    🔴 批342（台账 B 段 20 行）：**每条发前过一次钱闸**（与自然语言段 `main()` 里两个闭包同口径）——
    改前这一段**一条发前闸都没有**，超闸后剩余用例照打付费模型。`answer_max_tokens` 从规则文件一路传进来
    （⛔ 不给代码内默认值：闸值只写在 `nightly_rules.json` 一处）。
    """
    from app.analysis.comment_analysis import CommentAnalyzer
    from app.cost import BudgetExceeded, LEDGER
    from app.retrieval.rerank_l2 import CloudListwiseReranker
    from app.text2sql import Text2SqlPlanner

    planner = Text2SqlPlanner(llm)
    analyzer = CommentAnalyzer(llm)
    ranker = CloudListwiseReranker(llm)

    def _gate(case: StructuredCase) -> None:
        # prompt 字符数折算与 estimate_run_cny 同式（题面 + 600 宁高不低）；账本读数是滞后的 ⇒ 必须发前投影
        ok, why = LEDGER.allow_next(len(case.prompt) + 600, answer_max_tokens)
        if not ok:
            raise BudgetExceeded(why, LEDGER.spent_cny)

    async def _text2sql(case: StructuredCase) -> object:
        _gate(case)
        return await planner.plan(case.prompt)

    async def _comment(case: StructuredCase) -> object:
        _gate(case)
        return await analyzer.analyze(case.prompt)

    async def _rerank(case: StructuredCase) -> object:
        _gate(case)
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
    # 批342：与 run_nightly 同口径 —— 钱闸不吞（发前闸在 structured_answerers 里 raise）
    from app.cost import BudgetExceeded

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
        except BudgetExceeded:
            raise  # 钱闸 ≠ "一条坏"：预算没了，后面的用例再发就是烧钱
        except Exception as e:  # 一条坏不拖死整轮；⛔ 但也不吞成"通过"
            result.ok, result.detail = False, f"{type(e).__name__}: {e}"
            LOGGER.warning("nightly-structured: 语料 %s 判失败 —— %s", case.id, result.detail)
        report.results.append(result)

    report.passed = bool(report.results) and all(r.ok for r in report.results)
    return report


# --------------------------------------------------------------------------------------
# 自然语言段接产品链（尾巴③，批121）—— chat / insight / marketing 走产品图（⛔ 不是裸模型）
# --------------------------------------------------------------------------------------
#: 自然语言三能力（都在 `app/cost.py::CAPABILITIES` 里；产物是文本 ⇒ 走四轴裁判）。
NL_CAPABILITIES: tuple[str, ...] = ("chat", "insight", "marketing")


def _card_text(item: dict) -> str:
    """卡片帧 → 文本面（判官要的是文本，不是帧）。逐项「商品名（价格）」+ note。"""
    lines: list[str] = []
    for row in item.get("items") or []:
        if not isinstance(row, dict):
            continue
        name = str(row.get("name") or "").strip()
        price = row.get("price")
        if name and price not in (None, ""):
            lines.append(f"{name}（{price}）")
        elif name:
            lines.append(name)
    note = str(item.get("note") or "").strip()
    if note:
        lines.append(note)
    return "\n".join(lines)


def _proposal_text(proposal) -> str:
    """A6.2 的 `Proposal` → 文本面（与 `card_payload` 同字段，⛔ 不落库、不带未展示字段）。"""
    from app.chains.marketing import DISCOUNT_AMOUNT, MARKETING_HINT

    deal = (f"满减 {proposal.amount} 元" if proposal.discount_kind == DISCOUNT_AMOUNT
            else f"{proposal.percent} 折")
    return (f"券名：{proposal.name}；类型：{deal}；门槛：{proposal.min_point}；有效期：{proposal.days} 天；"
            f"理由：{proposal.rationale}。{MARKETING_HINT}")


async def _render_chat_reply(cs: dict, sink: dict, *, llm, user_text: str, max_tokens: int) -> str:
    """把对话图产出的**回复计划**翻成**文本**（判官吃文本）。

    🔴 与 `app.main.chat_stream` 的**文本面同义**：`verbatim`/`fixed` 直出、`sink` 里的 ask/card 直出、
    `llm` 帧（含 sink 里的）用产品的 `SYSTEM_PROMPT` + 依据块再生成一发（记账同在流读完后记 `chat`）。
    ⛔ 这里不做 SSE 帧序 —— 帧形状的判据在 `tests/test_chat_stream.py`，别在这里复制第二套。
    ⚠️ `chat_stream` 的渲染改了，这里要同步（两处同源的只有这一段投影）。
    """
    from app.main import SYSTEM_PROMPT, _grounding_block
    from app.security.prompt_boundary import wrap_user_data

    parts: list[str] = []
    grounding_text, wants_llm = "", False
    for kind, payload in (cs.get("replies") or [["llm", {"text": ""}]]):
        payload = payload or {}
        if kind == "llm":
            wants_llm, grounding_text = True, str(payload.get("text") or "")
        elif kind in ("verbatim", "fixed"):
            parts.append(str(payload.get("text") or ""))
        elif kind == "sink":
            for item in sink.get("frames") or []:
                which = item.get("frame")
                if which == "ask":
                    parts.append(str(item.get("question") or ""))
                elif which == "card":
                    parts.append(_card_text(item))
                elif which == "llm":
                    wants_llm, grounding_text = True, str(item.get("text") or "")
        # 未知帧类型：与 chat_stream 同口径 —— 忽略（那边留一行 WARNING，评估面不需要）

    if wants_llm:
        messages = [
            {"role": "system", "content": SYSTEM_PROMPT + _grounding_block({"text": grounding_text})},
            {"role": "user", "content": wrap_user_data(user_text)},
        ]
        parts.append(await collect_and_record(llm, messages, max_tokens, "chat"))
    return "\n".join(part for part in parts if part.strip())


def natural_answerers(*, llm, cs_graph=None, search=None, insight=None, marketing=None,
                      member_id: int = 1, answer_max_tokens: int = 2000) -> dict[str, AnswerFn]:
    """自然语言三能力 → **产品链** answer 函数（与 `structured_answerers` 同形，⛔ 不是裸模型）：

    - `chat` → **对话图**（`build_graph` 那一套：意图分类 → 子节点 → 回复计划）+ 文本面投影
      （`_render_chat_reply`；llm 帧用产品的 SYSTEM_PROMPT + 依据块）；
    - `insight` → 产品检索（`HybridSearch.search_texts`，product 面）+ `InsightWriter.write`
      —— 与 `/retrieval/insight` 同一条链（调用方那半由这里补：先检索再交 hits）；
    - `marketing` → `MarketingPlanner.plan`（A6.2 单次流水线，⛔ 只出建议）。

    🔴 记账不在这里做第二遍：`insight`/`marketing` 由产品类内部各自 `record_usage`；
    `chat` 那一发生成由 `collect_and_record` 记（与 `chat_stream` 的唯一记账点同口径）。
    🔴 依赖缺一个不是"跳过"：调用时抛错 ⇒ `run_nightly` 把该条记为**失败**（同结构化段的"缺 answer_fn 是错误"）。
    🔴 模型侧故障（`InsightUnavailable` / `ProposalUnavailable` / 流失败）**不吞成固定话术**：
    产品会回降级话术，那是"没有答案"，评估口径按条失败（⛔ 不拿降级话术喂裁判）。
    """

    async def _chat(case: Case) -> str:
        if cs_graph is None:
            raise ValueError("自然语言段 chat 缺少产品图（cs_graph 未装配）")
        thread = f"{member_id}:nightly-{case.id}"
        sink: dict = {}
        cs = await cs_graph.ainvoke(
            {"user_text": case.prompt, "thread_id": thread, "member_id": member_id,
             "session_id": f"nightly-{case.id}", "scope": ("chat",)},
            config={"configurable": {"thread_id": thread, "sink": sink, "scopes": ("chat",)}})
        return await _render_chat_reply(cs, sink, llm=llm, user_text=case.prompt,
                                        max_tokens=answer_max_tokens)

    async def _insight(case: Case) -> str:
        if insight is None:
            raise ValueError("自然语言段 insight 缺少产品链（InsightWriter 未装配）")
        if search is None:
            raise ValueError("自然语言段 insight 缺少产品检索（未配 mall.ai.es.base-url）")
        found = await search.search_texts(case.prompt, "product", meta_fields=["price"])
        hits = [{"name": hit.get("text") or "", "price": (hit.get("meta") or {}).get("price")}
                for hit in found]
        got = await insight.write(case.prompt, hits)
        return got.text

    async def _marketing(case: Case) -> str:
        if marketing is None:
            raise ValueError("自然语言段 marketing 缺少产品链（MarketingPlanner 未装配）")
        return _proposal_text(await marketing.plan(case.prompt))

    return {"chat": _chat, "insight": _insight, "marketing": _marketing}


def answerer_for(answerers: dict[str, AnswerFn], case: Case) -> AnswerFn:
    """按能力取 answer 函数；没有 ⇒ 抛错（`run_nightly` 会把该条记失败，⛔ 不是跳过）。"""
    fn = answerers.get(case.capability)
    if fn is None:
        raise ValueError(f"没有为能力 {case.capability!r} 接产品链 answer_fn（自然语言段）")
    return fn


# --------------------------------------------------------------------------------------
# 真模型入口（**开窗才跑**，会花真钱）—— 本函数不参与离线判据（判据见 tests/test_nightly_eval.py）
# --------------------------------------------------------------------------------------
def _read_runs_today(marker: str) -> int:
    try:
        with open(marker, "r", encoding="utf-8") as fh:
            return int(json.load(fh).get(datetime.date.today().isoformat(), 0))
    except FileNotFoundError:
        return 0


def _read_last_run(marker: str) -> str | None:
    """上一次真跑（任一段发过调用）的 ISO 时刻；⛔ 别把它与「当天轮数」混成一个键。"""
    try:
        with open(marker, "r", encoding="utf-8") as fh:
            return json.load(fh).get("_last_run")
    except FileNotFoundError:
        return None


def _bump_runs_today(marker: str) -> None:
    today = datetime.date.today().isoformat()
    try:
        with open(marker, "r", encoding="utf-8") as fh:
            data = json.load(fh)
    except FileNotFoundError:
        data = {}
    data[today] = int(data.get(today, 0)) + 1
    data["_last_run"] = datetime.datetime.now().isoformat(timespec="seconds")
    parent = os.path.dirname(marker)
    if parent:
        os.makedirs(parent, exist_ok=True)
    with open(marker, "w", encoding="utf-8") as fh:
        json.dump(data, fh)


# --------------------------------------------------------------------------------------
# 闸值规则文件 + 「每两天一次」节流 + 「超闸即停留痕」（批303 · 链上第 11 行 B1）
# --------------------------------------------------------------------------------------
@dataclass(frozen=True)
class NightlyRules:
    """闸值**只从 `nightly_rules.json` 读**（⛔ 不在代码 / 文档 / 作业正文里写第二份 —— 复制一次漂一次）。
    缺键走这里的缺省（与规则文件现值同口径），多了的键忽略。"""

    every_hours: int = 48
    max_cny_per_run: float = 0.6
    max_calls_per_run: int = 40
    max_cases_per_run: int = 10
    answer_max_tokens: int = 2000
    judge_max_tokens: int = 2000
    price_cny_per_1m_prompt: float = 0.7
    price_cny_per_1m_completion: float = 2.1


def load_rules(path: str) -> NightlyRules:
    with open(path, "r", encoding="utf-8") as fh:
        raw = json.load(fh)
    keys = set(NightlyRules.__dataclass_fields__)
    return NightlyRules(**{k: v for k, v in raw.items() if k in keys})


def due_to_run(last_iso: str | None, every_hours: int,
               now: datetime.datetime | None = None) -> tuple[bool, str]:
    """**每两天一次** 的纯函数（判据用它，⛔ 不碰文件）：距上次 < `every_hours` ⇒ 不放行。
    ⚠️ 上次记录坏掉/读不出 ⇒ **放行**（⛔ 不因一条坏记录把 nightly 永久卡死）。"""
    if not last_iso:
        return True, "无上次记录 ⇒ 放行"
    try:
        last = datetime.datetime.fromisoformat(last_iso)
    except ValueError:
        return True, f"上次记录无法解析（{last_iso!r}）⇒ 放行"
    now = now or datetime.datetime.now()
    elapsed = (now - last).total_seconds() / 3600.0
    if elapsed < every_hours:
        return False, f"距上次 {elapsed:.1f}h < {every_hours}h ⇒ 停（每两天一次）"
    return True, f"距上次 {elapsed:.1f}h ≥ {every_hours}h ⇒ 放行"


def estimate_run_cny(smoke: Sequence[object], structured: Sequence[object], *,
                     answer_max_tokens: int, judge_max_tokens: int, estimate) -> float:
    """**发前估**（纯函数，`estimate` 注入 ⇒ 判据可离线跑）。自然语言段每条 = 出答案 + 裁判**两发**，
    结构化段每条一发；prompt 字符数按「题面 + 600（system/上下文/画像）」宁高不低地折算。"""
    total = 0.0
    for c in smoke:
        chars = len(getattr(c, "prompt", "") or "") + 600
        total += estimate(chars, answer_max_tokens) + estimate(chars, judge_max_tokens)
    for c in structured:
        chars = len(getattr(c, "prompt", "") or "") + 600
        total += estimate(chars, answer_max_tokens)
    return total


def _leave_trace(marker: str, *, stopped: str, spent_cny: float = 0.0, calls: int = 0) -> None:
    """🔴 **「超闸即停留痕」**：把停因与当时花费落一个同目录小 JSON（⛔ 不静默 —— 自动化只看退出码，
    退出码 4 要有对应的盘上痕迹可查）。写盘失败只 WARN，⛔ 不打断主流程。"""
    path = os.path.join(os.path.dirname(marker) or ".", ".nightly_budget_stop.json")
    payload = {"at": datetime.datetime.now().isoformat(timespec="seconds"),
               "stopped": stopped, "spentCny": round(spent_cny, 5), "calls": calls}
    try:
        with open(path, "w", encoding="utf-8") as fh:
            json.dump(payload, fh, ensure_ascii=False)
    except OSError as exc:  # pragma: no cover - 盘满/权限这类环境因
        LOGGER.warning("nightly: 留痕写盘失败 %s（⛔ 吞掉但主流程继续）", exc)


async def main(argv: list[str] | None = None) -> int:
    # 批204 · 本仓控制台常是 GBK：不重配的话，末尾那句含 `⇒` 的成本摘要会抛 UnicodeEncodeError
    #   ⇒ **整轮活都跑过了、退出码却是 1**（自动化只看退出码就被误红；本会话实测踩到）。
    #   ⛔ 不改成 ASCII 文案（那是给操作员看的中文）；只让不可编码字符降级成占位符。
    try:
        sys.stdout.reconfigure(errors="replace")
        sys.stderr.reconfigure(errors="replace")
    except Exception:  # noqa: 老解释器 / 已被替换的流：不影响主流程
        pass
    """一轮冒烟，**两段都跑**：① 自然语言段（**走产品图**出回复 + 裁判四轴打分）；② 结构化段（走产品链 + 机器判据）。
    预算不够 ⇒ 两段都一条不发。

    🔴 批121 起：自然语言段**不再自建裸模型入口** —— 直接进产品的启动序列（与 uvicorn 同一个
    `lifespan`），chat 走对话图、insight 走「产品检索 + InsightWriter」、marketing 走 A6.2 链。
    代价：跑之前要起 **Java 栈 + ES**（portal / admin / ES / ollama / Nacos，见 runbook §附）；
    服务的可达性只影响各条的降级形状（那是产品行为），⛔ 这里不做第二套探活。
    当天轮数用一个小记号 JSON 记（⛔ 不建表，与 `app.cost` 同口径）。返回码（口径见 `exit_code`）：
    **0 = 两段都跑过且都过**（① 均分 ≥4.0；② 每条机器判据都 ok），**1 = 跑过了但任一段没过**，
    🔴 **3 = 一段都没跑**（被日上限/单轮上限/空语料挡下，或**每两天一次**未到期）—— 批213 缺陷 #6 修的就是"3 以前混进 1"，
    🔴 **4 = 被钱闸停**（批303）：¥ 上限 / 发数上限越线 ⇒ 停在半路并把停因与花费落 `.nightly_budget_stop.json`。
    闸值（每两天一次 / ¥ 上限 / 发数上限 / 单发 token / 单价）**只从 `--rules` 指的规则文件读**，⛔ 不在代码里写第二份。
    """
    import argparse

    from app.cost import BudgetExceeded, LEDGER
    from app.main import app as product_app
    from app.main import lifespan as product_lifespan

    ap = argparse.ArgumentParser(description="M7 nightly（真实模型冒烟：四轴裁判 + 结构化机器判据 + 成本报告）")
    ap.add_argument("--smoke", default="evals/nightly_smoke.json")
    ap.add_argument("--structured", default="evals/nightly_structured.json")
    ap.add_argument("--marker", default=".nightly_runs.json", help="当天轮数记号（日上限用）")
    ap.add_argument("--rules", default="nightly_rules.json",
                    help="闸值规则文件（每两天一次 / ¥ 上限 / 发数上限 / 单发 token / 单价）—— 闸值只写在这一份里")
    # 🔴 chat 段走产品图 ⇒ 订单/画像这类查询要一个会员身份（票那一层不在评估里，直接给 member_id）。
    ap.add_argument("--member-id", type=int, default=1, help="chat 段走对话图时用的会员 id（订单类问题按它取数）")
    # 🔴 缺省给足：step-3.5-flash 是**思考型**模型，推理动辄 3000+ 字（本仓批69 现证：单发上限 2000 时答案被推理吃光），
    #    给 200/400 会拿到"没有 JSON 对象"的空答案。缺省 None ⇒ 取规则文件里的值。
    ap.add_argument("--answer-max-tokens", type=int, default=None)
    ap.add_argument("--judge-max-tokens", type=int, default=None)
    args = ap.parse_args(argv)

    rules = load_rules(args.rules)
    answer_max_tokens = rules.answer_max_tokens if args.answer_max_tokens is None else args.answer_max_tokens
    judge_max_tokens = rules.judge_max_tokens if args.judge_max_tokens is None else args.judge_max_tokens

    # 🔴 每两天一次：**在起产品栈之前**判 —— 别为一个不该跑的轮次把 ES/ollama/Java 拉起来。
    due, due_reason = due_to_run(_read_last_run(args.marker), rules.every_hours)
    print(f"nightly: 节流 {rules.every_hours}h ⇒ {due_reason}")
    if not due:
        _leave_trace(args.marker, stopped=f"未到期：{due_reason}")
        return RC_NOT_RUN

    budget = NightlyBudget(max_cases_per_run=rules.max_cases_per_run)
    runs_today = _read_runs_today(args.marker)

    # 🔴 钱闸装到**账本**上：账本 `record` 是唯一记账点 ⇒ 一处覆盖所有调用方（judge / answer / 结构化三段产品链）。
    #    **0 = 关闭** ⇒ 产品路径不受影响（只有这里配它）。单价与上限必须同给（只给上限 ⇒ 金额恒 0 = 假绿）。
    LEDGER.configure(max_cny=rules.max_cny_per_run, max_calls_run=rules.max_calls_per_run,
                     price_cny_per_1m_prompt=rules.price_cny_per_1m_prompt,
                     price_cny_per_1m_completion=rules.price_cny_per_1m_completion)

    # 🔴 走产品的**启动序列**（不是自建裸模型）：`state.*` 与 uvicorn 起服务时逐字同一套装配。
    #    ⛔ 别在这里另建 httpx/LlmStream —— 长了第二套装配，产品链的故障形状与评估口径就分叉了。
    async with product_lifespan(product_app):
        state = product_app.state
        answerers = natural_answerers(
            llm=state.llm, cs_graph=state.cs_graph, search=state.search, insight=state.insight,
            marketing=state.marketing, member_id=args.member_id,
            answer_max_tokens=answer_max_tokens)

        async def answer_fn(case: Case) -> str:
            # 发前估（账本读数滞后 ⇒ 每发之前投影一次）；出答案那一发由各产品链自己记账，⛔ 不记第二笔。
            ok, why = LEDGER.allow_next(len(case.prompt) + 600, answer_max_tokens)
            if not ok:
                raise BudgetExceeded(why, LEDGER.spent_cny)
            return await answerer_for(answerers, case)(case)

        async def judge_fn(case: Case, reply: str) -> str:
            # 裁判那一发记到单独一档（JUDGE_CAPABILITY），⛔ 不并进被评能力。
            ok, why = LEDGER.allow_next(len(case.prompt) + len(reply) + 600, judge_max_tokens)
            if not ok:
                raise BudgetExceeded(why, LEDGER.spent_cny)
            return await collect_and_record(state.llm_no_retry, judge_messages(case, reply),
                                            judge_max_tokens, JUDGE_CAPABILITY)

        print(f"nightly: 产品图已装配（member_id={args.member_id}，"
              f"检索={'已配' if state.search is not None else '未配'}，smoke={args.smoke}）")
        smoke_cases = load_smoke_cases(args.smoke)
        struct_cases = load_structured_cases(args.structured)
        est = estimate_run_cny(smoke_cases, struct_cases, answer_max_tokens=answer_max_tokens,
                               judge_max_tokens=judge_max_tokens, estimate=LEDGER.estimate_cny)
        print(f"nightly: 发前估 CNY{est:.4f} | 上限 CNY{rules.max_cny_per_run:.2f} / {rules.max_calls_per_run} 发")
        if rules.max_cny_per_run and est > rules.max_cny_per_run:
            print("nightly: 投影成本 > 上限 ⇒ 两段都一条不发")
            _leave_trace(args.marker, stopped=f"发前估 CNY{est:.4f} > 上限 CNY{rules.max_cny_per_run:.2f}",
                         spent_cny=LEDGER.spent_cny, calls=LEDGER.total_calls())
            return RC_NOT_RUN

        report = None
        sreport = None
        stopped = ""
        try:
            report = await run_nightly(
                smoke_cases,
                answer_fn=answer_fn,
                judge_fn=judge_fn,
                runs_today=runs_today,
                budget=budget,
                cost_summary=LEDGER.summary_text,
            )
            sreport = await run_structured(
                struct_cases,
                answer_fns=structured_answerers(state.llm_no_retry, answer_max_tokens=answer_max_tokens),
                runs_today=runs_today,
                budget=budget,
            )
        except BudgetExceeded as exc:
            # 🔴 超闸即停：跳出两段，**不 exit** —— 把已花的钱如实报出来 + 盘上留痕。
            stopped = f"钱闸停：{exc.reason}"
            print(f"nightly: 🔴 {stopped}")
        if report is not None:
            print(f"nightly: ran={report.ran} passed={report.passed} judge_mean={report.judge_mean} "
                  f"cases={len(report.results)} below_floor={len(report.below_floor())} "
                  f"unscored={len(report.unscored())} | {report.reason}")
            for r in report.unscored():
                print(f"  ! 裁判没给出分：{r.id} [{r.capability}] err={r.error}")
            for r in report.results:
                print(f"  - {r.id} [{r.capability}] mean={r.mean} scores={r.scores} err={r.error}")
        if sreport is not None:
            print(f"nightly-structured: ran={sreport.ran} passed={sreport.passed} cases={len(sreport.results)} | {sreport.reason}")
            for r in sreport.results:
                print(f"  - {r.id} [{r.capability}] ok={r.ok} {r.detail}")
        # 批250：这里必须取**新鲜的**账 —— `report.cost_summary` 是 `run_nightly` 收尾时的快照，
        # 而结构化段在它之后才跑，直接打印那个快照会把结构化段的调用写成 0
        # （2026-10-08 批249 现证：枪日志 17 发真实调用 vs 打印面 12 发；账本本身没丢，是打印早了）。
        print(LEDGER.summary_text())
    ran_any = (report is not None and report.ran) or (sreport is not None and sreport.ran)
    if ran_any or stopped:
        # 🔴 被钱闸停也算「跑过」：占掉当天的轮数配额（⛔ 不许停完当天再自动重试，那会继续烧钱）。
        _bump_runs_today(args.marker)
    if stopped:
        _leave_trace(args.marker, stopped=stopped, spent_cny=LEDGER.spent_cny, calls=LEDGER.total_calls())
        return RC_BUDGET
    rc = exit_code(smoke=(report.ran, report.passed), structured=(sreport.ran, sreport.passed))
    if rc == RC_NOT_RUN:
        print('nightly: 未开窗（两段都没发调用）⇒ 退出码 3，⛔ 这不是跑坏了（批213 缺陷 #6）')
    return rc


if __name__ == "__main__":  # pragma: no cover
    import asyncio
    from pathlib import Path

    # `python jobs/nightly_eval.py` 时 `jobs/` 进了 sys.path ⇒ 仓根不在 ⇒ `app` 找不到；这里补上（用 `-m` 起则本就行）
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
    raise SystemExit(asyncio.run(main()))
