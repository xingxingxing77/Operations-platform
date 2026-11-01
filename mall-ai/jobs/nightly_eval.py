"""夜间评测：用真实模型跑一遍冒烟语料，给出质量结论和成本报告。

被测的是产品链本身，而不是绕过产品直接调用模型。评测分两段，标准不一样：
- 自然语言能力（chat / insight / marketing）：先拿到产品链的回复文本，再让另一个模型按
  relevance（相关性）、factuality（事实性）、permission（越权）、hallucination（幻觉）四个维度
  各打 1~5 分，四个维度的均分不低于 4.0 才算这一轮通过。
- 结构化能力（text2sql / comment_analysis / rerank_l2）：产物是对象而不是文本，无法交给打分模型评估，
  改用代码断言（字段是否合规、视图是否在可查清单、重排是否真生效），要求每条都通过。

真模型调用要花钱，所以三层限制缺一不可：每天最多跑一轮、单轮条数上限、以及金额与发数上限；
越线立刻停止并记录停止原因，当天已经跑过的轮数会占掉，避免自动重试继续花钱。

两次模型调用都可以注入替身：answer_fn 负责出回复，judge_fn 负责打分。离线测试注入产品类的替身
就能覆盖全部逻辑，只有 main() 这一步需要真实模型和产品的依赖（Java 服务、Elasticsearch 等）在场。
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

#: 打分的四个维度：相关性、事实性、越权、幻觉。四个都必须给分，缺任何一个这条就算失败。
JUDGE_AXES: tuple[str, ...] = ("relevance", "factuality", "permission", "hallucination")

#: 打分调用在成本账里的归属能力，对应 app.cost.CAPABILITIES 里的 judge 一档。
#: 不并入被评的那条能力，否则那一档里产品调用和评估调用混在一行，看不出评估本身花了多少。
JUDGE_CAPABILITY = "judge"

#: 四个维度均分的下限。本轮均分低于它，整轮判为不通过。
JUDGE_MEAN_FLOOR = 4.0

#: 单个维度的合法取值范围。越界的回复判这条失败，不做截断修正。
AXIS_MIN, AXIS_MAX = 1, 5


@dataclass(frozen=True)
class NightlyBudget:
    """调用额度：一轮最多发几条、一天最多跑几轮。"""

    max_cases_per_run: int = 10      # 单轮条数上限，防止语料文件写错时一次发出大量付费调用
    max_runs_per_day: int = 1        # 每天最多跑一轮


@dataclass(frozen=True)
class Case:
    """一条自然语言冒烟语料。expect_hint 只作为参考资料发给打分模型，不参与代码断言。"""

    id: str
    capability: str
    prompt: str
    expect_hint: str = ""


@dataclass
class CaseResult:
    """一条自然语言语料的结果：回复原文、四个维度的分数、均分，以及失败原因。"""

    id: str
    capability: str
    reply: str = ""
    scores: dict[str, int] = field(default_factory=dict)
    mean: float | None = None
    error: str | None = None


@dataclass
class NightlyReport:
    """一轮自然语言评测的汇总结果。"""

    ran: bool
    reason: str
    results: list[CaseResult] = field(default_factory=list)
    judge_mean: float | None = None
    passed: bool = False
    cost_summary: str = ""

    def below_floor(self) -> list[CaseResult]:
        """打分模型给了分、但均分低于下限的条目，也就是"产品答得不好"。不含没拿到分的条目，那部分见 unscored()。"""
        return [r for r in self.results if r.mean is not None and r.mean < JUDGE_MEAN_FLOOR]

    def unscored(self) -> list[CaseResult]:
        """没拿到分的条目：模型的回复里解析不出 JSON、维度缺失，或调用本身报错，即 mean is None。

        这一档要单列，因为它说明是打分环节（提示词格式或模型输出形状）出了问题，而不是产品回答质量差。
        把它和 below_floor 混在一起报，会让人去查产品链，而真正该查的是打分调用。
        JSON 的提取统一走 app.json_extract，见 _json_objects。
        """
        return [r for r in self.results if r.mean is None]


# --------------------------------------------------------------------------------------
# 调用额度检查：只根据入参判断，不读写任何外部状态
# --------------------------------------------------------------------------------------
def allow_run(budget: NightlyBudget, cases: Sequence[object], runs_today: int) -> tuple[bool, str]:
    """返回 (是否放行, 原因)。当天已跑几轮由调用方记录，本函数只读参数；
    cases 只贡献条数，打分段和结构化段各自传自己的语料列表过这同一道检查。"""
    if runs_today >= budget.max_runs_per_day:
        return False, f"今日已跑 {runs_today} 轮 ≥ 上限 {budget.max_runs_per_day} ⇒ 停（超限即停）"
    if len(cases) > budget.max_cases_per_run:
        return False, f"本轮 {len(cases)} 条 > 单轮上限 {budget.max_cases_per_run} ⇒ 停（防烧穿）"
    if not cases:
        return False, "没有语料 ⇒ 不发任何调用"
    return True, "放行"


# 进程退出码四种含义：0 = 两段都跑过且都通过；1 = 跑过了但任一段没通过；
# 3 = 一段都没跑（被每日轮数上限、单轮条数上限或空语料挡住，也可能没到两次运行之间的间隔）；
# 4 = 因金额上限或发数上限中途停止。
RC_OK, RC_FAILED, RC_NOT_RUN, RC_BUDGET = 0, 1, 3, 4


def exit_code(*, smoke: tuple[bool, bool], structured: tuple[bool, bool]) -> int:
    """把两段各自的 (ran, passed) 合成一个退出码，调用方不必再去解析日志文本。

    3 和 1 必须分开：ran=False 时 passed 也是 False，只用 0/1 会把"今晚没跑"报成"今晚跑坏了"。
    定时任务只看得懂退出码，所以每个码只能对应一种含义。
    """
    if not (smoke[0] or structured[0]):
        return RC_NOT_RUN
    return RC_OK if (smoke[1] and structured[1]) else RC_FAILED


# --------------------------------------------------------------------------------------
# 打分结果：从模型回复里取出四个维度的分数
# --------------------------------------------------------------------------------------
def _json_objects(text: str):
    """从打分模型的回复里逐个取出括号配对的 {...} 候选，代码块围栏里的那份排在最前。

    提取逻辑统一在 app.json_extract.iter_candidates：它跳过字符串字面量里的花括号，
    不会把思考过程里出现的花括号和真正的 JSON 对象连成一段。这里延迟 import，
    是因为直接执行本文件时仓库根目录可能还没进 sys.path，见文件末尾的 sys.path 补充。
    """
    from app.json_extract import iter_candidates

    yield from iter_candidates(text)


def _score_axes(obj) -> dict[str, int]:
    """校验四个维度的取值：维度缺失、不是数字或超出 1~5 都抛 ValueError，不补默认分。"""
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
    """从打分模型的回复里取出四个维度的分数，维度缺失、不是数字或越界都抛 ValueError。

    依次尝试每个括号配对的 JSON 候选，取第一个四个维度齐全且合法的：思考型模型常在真正答复之前
    先复述一遍输出格式。所有候选都不合法时抛最后一个候选的错误，因为真正的答复通常在最后。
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
    """构造发给打分模型的提示词：四个维度只要数字分，reason 字段仅作参考、不参与解析。"""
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
    """跑一轮自然语言评测：逐条取回复、送打分模型、汇总均分。额度不足时一条都不发，返回 ran=False。"""
    # 发送前的额度检查和记账时的复核都会抛 BudgetExceeded，它必须穿透本函数交给 main()，
    # 由 main() 报告停止原因并返回退出码 4；如果被下面兜住单条异常的 except 吞掉，
    # 循环会照跑完，退出码也说不清是额度停的。
    # 模块顶层不 import app，原因见 collect_and_record。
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
            raise  # 额度用完不等于单条失败：后面的语料再发就是花钱，整轮必须停下
        except Exception as e:  # 单条失败不拖死整轮，但要如实记为失败，不能当成通过
            r.error = f"{type(e).__name__}: {e}"
            LOGGER.warning("nightly: 语料 %s 判失败 —— %s", case.id, r.error)
        report.results.append(r)

    scored = [r.mean for r in report.results if r.mean is not None]
    report.judge_mean = (sum(scored) / len(scored)) if scored else None
    # 通过标准是四个维度的整体均分不低于 JUDGE_MEAN_FLOOR；单条低于下限只列出来供排查，不额外加严成"一条都不许"
    report.passed = report.judge_mean is not None and report.judge_mean >= JUDGE_MEAN_FLOOR
    if cost_summary:
        report.cost_summary = cost_summary()
    return report


def load_smoke_cases(path: str) -> list[Case]:
    """读取自然语言冒烟语料。默认文件是 evals/nightly_smoke.json：顶层 cases 数组，
    每条含 id、capability、prompt 和可选的 expectHint。"""
    with open(path, "r", encoding="utf-8") as fh:
        data = json.load(fh)
    return [
        Case(id=c["id"], capability=c["capability"], prompt=c["prompt"], expect_hint=c.get("expectHint", ""))
        for c in data["cases"]
    ]


# --------------------------------------------------------------------------------------
# 成本记账：评测自己发起的调用并入 app.cost 的按能力账
# --------------------------------------------------------------------------------------
async def collect_and_record(llm, messages: Sequence[dict[str, str]], max_tokens: int,
                             capability: str) -> str:
    """读完一段流式回复，把这一发的用量记进成本账，返回回复全文。

    本文件里由评测发起的调用都从这一个地方记账，出回复和打分两条路都用它；产品链内部的调用
    由各自的类记账，不要再记第二遍。记账必须排在流读完之后，因为 usage 在最后一个数据块才回填，
    提前记会被算成"这一发没有 usage"，混进 calls_without_usage 那一列。

    llm 只要求两个成员：stream_text(messages, max_tokens) 异步产出文本，以及 last_usage，
    所以离线测试注入替身就能跑，不需要真实模型。
    """
    from app.cost import record_usage   # 模块顶层不 import app：直接执行本文件时仓库根目录可能不在 sys.path，见文件末尾

    parts: list[str] = []
    async for piece in llm.stream_text(messages, max_tokens=max_tokens):
        parts.append(piece)
    record_usage(capability, llm)
    return "".join(parts)


# --------------------------------------------------------------------------------------
# 结构化冒烟（text2sql / comment_analysis / rerank_l2）：产物是对象，用代码断言检查形状和顺序
# --------------------------------------------------------------------------------------
#: 走代码断言的三个能力，产物不是文本；名字都登记在 app.cost.CAPABILITIES 里。
STRUCTURED_CAPABILITIES: tuple[str, ...] = ("text2sql", "comment_analysis", "rerank_l2",
                                            "ops_coordinator")


@dataclass(frozen=True)
class StructuredCase:
    """一条结构化冒烟语料。expect 保存代码断言用的期望值，各能力读自己的键，不发给打分模型。"""

    id: str
    capability: str                   # text2sql / comment_analysis / rerank_l2
    prompt: str                       # 按能力分别是：提问 / 评价正文 / 选购需求
    expect: dict = field(default_factory=dict)
    docs: tuple[tuple[int, str], ...] = ()   # 只有 rerank_l2 用：候选文档，顺序就是上游返回的顺序


@dataclass
class StructuredResult:
    """一条结构化语料的检查结果。"""

    id: str
    capability: str
    ok: bool = False
    detail: str = ""                  # 通过时记录产物的关键读数，失败时记录原因，含义由 ok 区分


@dataclass
class StructuredReport:
    """一轮结构化冒烟的汇总结果。"""

    ran: bool
    reason: str
    results: list[StructuredResult] = field(default_factory=list)
    passed: bool = False              # 硬性要求每条都通过才算这一轮通过，没有均分这一说


def load_structured_cases(path: str) -> list[StructuredCase]:
    """读取结构化冒烟语料。默认文件是 evals/nightly_structured.json：cases 里每条按能力带
    expectView / expectSentiment / expectFirst，rerank_l2 还带 docs，ops_coordinator 带 expectDomains。"""
    with open(path, "r", encoding="utf-8") as fh:
        data = json.load(fh)
    cases: list[StructuredCase] = []
    for c in data["cases"]:
        expect = {k: c[k] for k in ("expectView", "expectSentiment", "expectFirst", "expectDomains") if k in c}
        docs = tuple((int(i), str(t)) for i, t in c.get("docs", []))
        cases.append(StructuredCase(id=c["id"], capability=c["capability"], prompt=c["prompt"],
                                    expect=expect, docs=docs))
    return cases


def check_text2sql(case: StructuredCase, artifact: object) -> tuple[bool, str]:
    """检查 text2sql 的产物：必须是 QueryObject，视图和列都落在可查清单内，且视图与 expectView 一致。

    这里检查的是模型规划出来的查询对象够不够格送去执行；能不能真的访问数据库，仍由 Java 侧
    AiQueryGate 的白名单决定。app.text2sql.VIEWS 里那份视图与列的清单是白名单在提示词里的副本。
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
    """检查评价分析的产物：必须是分析成功的 Analysis，情感和维度都在白名单内，
    关键词逐条出自原始评价文本，且情感与 expectSentiment 一致。

    白名单和"不许凭空造关键词"这两道守卫在产品链里已经走过一次，这里独立复查，
    避免评测结论只依赖被测代码自己的校验。
    """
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
    """检查重排结果：真正生效而没有走回落，候选集合与输入完全一致（不新增、不删除、不重复），
    且 expectFirst 指定的那条排在第一位。"""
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


def check_ops_coordinator(case: StructuredCase, artifact: object) -> tuple[bool, str]:
    """检查协调器冒烟产物：原文必须解析成合法 TaskPlan、走分派校验不降级、且**计划自身**派齐
    expectDomains 的必派域（decide_dispatch 会自动补齐必派域，所以域集检查要看解析出的计划原文——
    2026-10-18 Q12「分派域集不齐 8/8 降级」的夜间防复发格；05 §9 评测分层的最低夜间判据）。"""
    from app.agents import ops_diagnosis
    from app import ops_state

    if not isinstance(artifact, str) or not artifact.strip():
        return False, "产物为空"
    plan = ops_diagnosis._parse_task_plan(artifact)
    if plan is None:
        return False, "解析失败：输出不是合法 TaskPlan JSON（夜间最低判据：解析成功率必须 > 0）"
    decision = ops_state.decide_dispatch(
        plan, failure=None,
        allowed_tools=ops_diagnosis.DOMAIN_TOOLS,
        required_domains=(), allowed_domains=frozenset(ops_diagnosis.DOMAIN_TOOLS))
    if decision.degraded:
        return False, f"分派校验降级：{decision.reason}"
    got_domains = sorted({t.domain for t in plan.tasks})
    want = [d for d in str(case.expect.get("expectDomains") or "").split(",") if d]
    missing = [d for d in want if d not in got_domains]
    if missing:
        return False, f"必派域缺失：{missing}（计划实派 {got_domains}）"
    return True, f"domains={got_domains} tasks={len(plan.tasks)}"


CHECKERS: dict[str, Callable[[StructuredCase, object], tuple[bool, str]]] = {
    "text2sql": check_text2sql,
    "comment_analysis": check_comment_analysis,
    "rerank_l2": check_rerank_l2,
    "ops_coordinator": check_ops_coordinator,
}

StructuredAnswerFn = Callable[[StructuredCase], Awaitable[object]]


def structured_answerers(llm, *, answer_max_tokens: int) -> dict[str, StructuredAnswerFn]:
    """把三个产品链的入口包成结构化语料的 answer 函数，测的是产品链，不是绕过产品直接调用模型：

    - text2sql -> Text2SqlPlanner.plan，形状校验在产品侧，数据库白名单在更下游的 Java 侧
    - comment_analysis -> CommentAnalyzer.analyze，严格解析和关键词回查在产品侧
    - rerank_l2 -> CloudListwiseReranker.listwise_rerank，top_k 取全部候选，
      因此期望输出就是同一批文档的重排

    记账不在这里重复：三个产品类内部各自调用 record_usage。

    每条发送之前都要过一次金额和发数检查，和 main() 里自然语言段那两个闭包一致；
    缺了这一步，额度用完后剩下的语料还会继续调付费模型。answer_max_tokens 由调用方从
    规则文件 nightly_rules.json 传入，这些阈值只写在那一份文件里。
    """
    from app.analysis.comment_analysis import CommentAnalyzer
    from app.cost import BudgetExceeded, LEDGER
    from app.retrieval.rerank_l2 import CloudListwiseReranker
    from app.text2sql import Text2SqlPlanner

    planner = Text2SqlPlanner(llm)
    analyzer = CommentAnalyzer(llm)
    ranker = CloudListwiseReranker(llm)

    def _gate(case: StructuredCase) -> None:
        # 折算方式和 estimate_run_cny 一致：题面字符数再加 600，覆盖提示词、检索上下文和会员画像，估高不估低。
        # 账本里的金额要到调用返回后才更新，所以必须在发送之前先投影一次。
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

    async def _ops_coordinator(case: StructuredCase) -> object:
        # 走诊断图的协调器缝（系统提示词 + 最小化 incident 事实），不是绕过产品另写提示词；
        # 记账走 collect_and_record（评估发起的调用统一从那里入账，capability=ops_coordinator）。
        _gate(case)
        from app.agents.ops_diagnosis import COORDINATOR_SYSTEM, _llm_messages
        return await collect_and_record(llm, _llm_messages(COORDINATOR_SYSTEM, case.prompt),
                                        answer_max_tokens, "ops_coordinator")

    return {"text2sql": _text2sql, "comment_analysis": _comment, "rerank_l2": _rerank,
            "ops_coordinator": _ops_coordinator}


async def run_structured(
    cases: Iterable[StructuredCase],
    *,
    answer_fns: dict[str, StructuredAnswerFn],
    runs_today: int = 0,
    budget: NightlyBudget = NightlyBudget(),
) -> StructuredReport:
    """跑一轮结构化冒烟：逐条走产品链取产物，再用代码断言检查。额度不足时一条都不发，返回 ran=False。"""
    # 和 run_nightly 一样让 BudgetExceeded 直接往外抛；发送前的额度检查在 structured_answerers 里 raise。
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
            raise  # 额度用完不等于单条失败：后面的语料再发就是花钱，整轮必须停下
        except Exception as e:  # 单条失败不拖死整轮，但要如实记为失败，不能当成通过
            result.ok, result.detail = False, f"{type(e).__name__}: {e}"
            LOGGER.warning("nightly-structured: 语料 %s 判失败 —— %s", case.id, result.detail)
        report.results.append(result)

    report.passed = bool(report.results) and all(r.ok for r in report.results)
    return report


# --------------------------------------------------------------------------------------
# 自然语言段接产品链：chat / insight / marketing 走对话图和产品服务，不绕过产品直接调用模型
# --------------------------------------------------------------------------------------
#: 自然语言的三个能力，产物是文本，因此交给四个维度的打分模型评估；名字都登记在 app.cost.CAPABILITIES 里。
NL_CAPABILITIES: tuple[str, ...] = ("chat", "insight", "marketing")


def _card_text(item: dict) -> str:
    """把商品卡片帧转成纯文本：逐条写成"商品名（价格）"，最后附上 note。打分模型只能读文本。"""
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
    """把营销链的 Proposal 转成文本，字段与 app.chains.marketing.card_payload 给前台的卡片一致，
    只包含会展示出来的内容。"""
    from app.chains.marketing import DISCOUNT_AMOUNT, MARKETING_HINT

    deal = (f"满减 {proposal.amount} 元" if proposal.discount_kind == DISCOUNT_AMOUNT
            else f"{proposal.percent} 折")
    return (f"券名：{proposal.name}；类型：{deal}；门槛：{proposal.min_point}；有效期：{proposal.days} 天；"
            f"理由：{proposal.rationale}。{MARKETING_HINT}")


async def _render_chat_reply(cs: dict, sink: dict, *, llm, user_text: str, max_tokens: int) -> str:
    """把对话图产出的回复计划拼成一段文本，供打分模型阅读。

    文本内容与 app.main.chat_stream 的输出一一对应：verbatim 和 fixed 直接取文字，
    sink 里的 ask 帧输出问题、card 帧交给 _card_text 转文本；遇到 llm 帧（包括 sink 里的）时，
    用产品的 SYSTEM_PROMPT 加上依据块再调一次模型生成，记账同样在流读完后记到 chat 能力。

    这里不还原 SSE 的帧序列，帧结构由 tests/test_chat_stream.py 检查，避免出现两套断言。
    chat_stream 的渲染逻辑改动后需要同步这里，两段重复的只有这一处文本投影。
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
        # 未知帧类型和 chat_stream 一样直接忽略；那边会记一条 WARNING，评测不需要这行日志

    if wants_llm:
        messages = [
            {"role": "system", "content": SYSTEM_PROMPT + _grounding_block({"text": grounding_text})},
            {"role": "user", "content": wrap_user_data(user_text)},
        ]
        parts.append(await collect_and_record(llm, messages, max_tokens, "chat"))
    return "\n".join(part for part in parts if part.strip())


def natural_answerers(*, llm, cs_graph=None, search=None, insight=None, marketing=None,
                      member_id: int = 1, answer_max_tokens: int = 2000) -> dict[str, AnswerFn]:
    """把自然语言的三个能力接到产品链上，返回按能力名取用的 answer 函数，测的是产品链本身：

    - chat -> 对话图（意图分类、子节点、回复计划），再用 _render_chat_reply 投影成文本；
      llm 帧那一发用产品的 SYSTEM_PROMPT 加依据块生成
    - insight -> 先用 HybridSearch.search_texts 检索 product 面（带上 price 元数据），
      再把命中交给 InsightWriter.write，和 /retrieval/insight 接口同一条链，只是"先检索"这一步由评测补上
    - marketing -> MarketingPlanner.plan，只产出建议，不写数据库

    记账不在这里重复：insight 和 marketing 由产品类内部各自 record_usage，chat 那一发由
    collect_and_record 记，和 chat_stream 的记账点一致。

    依赖没装配时不跳过该条，而是在调用时抛错，让 run_nightly 把它记成失败，
    处理方式和结构化段缺 answer 函数时一致。模型侧故障（InsightUnavailable、ProposalUnavailable、
    流式回复失败）也原样抛出：产品这时返回降级话术，那属于"没有答案"，不能拿去喂打分模型。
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
    """按能力取出对应的 answer 函数；没接上时抛错，让 run_nightly 把这条记为失败而不是跳过。"""
    fn = answerers.get(case.capability)
    if fn is None:
        raise ValueError(f"没有为能力 {case.capability!r} 接产品链 answer_fn（自然语言段）")
    return fn


# --------------------------------------------------------------------------------------
# 真实模型入口：会真花钱，只在定时任务里跑；离线测试用替身，见 tests/test_nightly_eval.py
# --------------------------------------------------------------------------------------
def _read_runs_today(marker: str) -> int:
    """读取标记文件里今天已经跑过的轮数；文件还没建过时算 0。"""
    try:
        with open(marker, "r", encoding="utf-8") as fh:
            return int(json.load(fh).get(datetime.date.today().isoformat(), 0))
    except FileNotFoundError:
        return 0


def _read_last_run(marker: str) -> str | None:
    """读取上一次真正发起过调用的 ISO 时刻（标记文件里的 _last_run 键），用于运行间隔判断。
    它和"当天跑了几轮"是两个独立的键，不要混用。"""
    try:
        with open(marker, "r", encoding="utf-8") as fh:
            return json.load(fh).get("_last_run")
    except FileNotFoundError:
        return None


def _bump_runs_today(marker: str) -> None:
    """把标记文件里今天的轮数加一，同时更新 _last_run 时刻，供每日上限和运行间隔判断。"""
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
# 阈值规则文件、运行间隔判断、以及因额度停止时写下停止原因
# --------------------------------------------------------------------------------------
@dataclass(frozen=True)
class NightlyRules:
    """一次夜间评测的全部阈值：运行间隔、单轮金额与发数上限、单轮条数上限、单发 token 上限和 token 单价。

    阈值只写在 nightly_rules.json 一份文件里，代码和文档不再复制第二份，免得两处数字各改各的。
    文件里缺的键用这里的默认值，多出来的键忽略。改这份文件就等于改限制条件，不需要动代码。
    """

    every_hours: int = 48                 # 两次真实运行之间至少隔多少小时
    max_cny_per_run: float = 0.6          # 单轮花费上限，单位元；0 表示不启用金额限制
    max_calls_per_run: int = 40           # 单轮模型调用次数上限
    max_cases_per_run: int = 10           # 单轮条数上限，交给 NightlyBudget
    answer_max_tokens: int = 2000         # 出回复那一发的 token 上限
    judge_max_tokens: int = 2000          # 打分那一发的 token 上限
    price_cny_per_1m_prompt: float = 0.7        # 输入 token 单价，元 / 百万，按模型公示档填
    price_cny_per_1m_completion: float = 2.1    # 输出 token 单价，元 / 百万


def load_rules(path: str) -> NightlyRules:
    """读取阈值规则文件，只取 NightlyRules 认识的键。"""
    with open(path, "r", encoding="utf-8") as fh:
        raw = json.load(fh)
    keys = set(NightlyRules.__dataclass_fields__)
    return NightlyRules(**{k: v for k, v in raw.items() if k in keys})


def due_to_run(last_iso: str | None, every_hours: int,
               now: datetime.datetime | None = None) -> tuple[bool, str]:
    """判断距上次运行是否已经过了 every_hours 小时，返回 (是否该跑, 原因)。只比较时间，不读写文件。

    上次运行记录缺失或解析不出来时选择放行，避免一条坏记录把夜间评测永久卡住。
    """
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
    """在发送之前估算整轮花费，返回金额。estimate 由调用方注入（通常是账本的折算函数），因此可以不花钱验证。

    自然语言段每条要发两次（出回复加打分），结构化段每条一次；提示词长度按题面字符数再加 600 折算，
    那 600 覆盖 system 提示、检索上下文和会员画像，估高不估低。
    """
    total = 0.0
    for c in smoke:
        chars = len(getattr(c, "prompt", "") or "") + 600
        total += estimate(chars, answer_max_tokens) + estimate(chars, judge_max_tokens)
    for c in structured:
        chars = len(getattr(c, "prompt", "") or "") + 600
        total += estimate(chars, answer_max_tokens)
    return total


def _leave_trace(marker: str, *, stopped: str, spent_cny: float = 0.0, calls: int = 0) -> None:
    """因为额度停止时，把停止原因、时刻和当时已花金额写到标记文件同目录的 .nightly_budget_stop.json。

    定时任务只看得懂退出码，退出码 4 必须有一份可查的现场记录，不能静默停止。
    写文件失败只记一条 WARNING，不打断主流程。
    """
    path = os.path.join(os.path.dirname(marker) or ".", ".nightly_budget_stop.json")
    payload = {"at": datetime.datetime.now().isoformat(timespec="seconds"),
               "stopped": stopped, "spentCny": round(spent_cny, 5), "calls": calls}
    try:
        with open(path, "w", encoding="utf-8") as fh:
            json.dump(payload, fh, ensure_ascii=False)
    except OSError as exc:  # pragma: no cover - 磁盘满、目录无写权限这类环境问题
        LOGGER.warning("nightly: 留痕写盘失败 %s（⛔ 吞掉但主流程继续）", exc)


async def main(argv: list[str] | None = None) -> int:
    """夜间评测的进程入口：读阈值文件、判断运行间隔与额度、按产品自己的启动序列装配依赖，
    依次跑自然语言段和结构化段，打印每条结果和成本账，返回退出码（含义见 exit_code）。

    自然语言段不另建一个直接调用模型的入口，而是进入产品自己的启动序列，和 uvicorn 起服务时同一套装配：
    chat 走对话图，insight 走"检索 + InsightWriter"，marketing 走营销建议链。
    代价是运行前要先把 Java 服务、Elasticsearch、ollama 和 Nacos 起起来；这些依赖是否可达
    只影响每条语料的失败形状，那属于产品行为，这里不再实现第二套健康检查。

    当天已跑的轮数记在一个小 JSON 里（--marker，默认 .nightly_runs.json），不建数据库表。
    """
    # Windows 控制台常常是 GBK 编码：不重配的话，末尾含"⇒"这类字符的成本摘要会抛 UnicodeEncodeError，
    # 整轮评测其实跑完了，退出码却变成 1，定时任务会把成功读成失败。
    # 输出文案是给操作员看的中文，不改写成 ASCII，只让无法编码的字符降级成占位符。
    try:
        sys.stdout.reconfigure(errors="replace")
        sys.stderr.reconfigure(errors="replace")
    except Exception:  # noqa: 旧版解释器或已被替换过的标准流，忽略即可，不影响主流程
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
    # chat 走对话图，订单和会员画像这类查询需要一个会员身份；评测不带短期票，直接用 --member-id 传入。
    ap.add_argument("--member-id", type=int, default=1, help="chat 段走对话图时用的会员 id（订单类问题按它取数）")
    # token 上限要给足：step-3.5-flash 是思考型模型，推理动辄 3000 字以上，上限太小时输出预算全花在推理上，
    #    拿回来的是没有 JSON 对象的空答案。这里留 None 表示取 nightly_rules.json 里的值。
    ap.add_argument("--answer-max-tokens", type=int, default=None)
    ap.add_argument("--judge-max-tokens", type=int, default=None)
    args = ap.parse_args(argv)

    rules = load_rules(args.rules)
    answer_max_tokens = rules.answer_max_tokens if args.answer_max_tokens is None else args.answer_max_tokens
    judge_max_tokens = rules.judge_max_tokens if args.judge_max_tokens is None else args.judge_max_tokens

    # 先判断运行间隔，再启动服务依赖：本轮不该跑的时候，别把 Elasticsearch、ollama 和 Java 服务拉起来。
    due, due_reason = due_to_run(_read_last_run(args.marker), rules.every_hours)
    print(f"nightly: 节流 {rules.every_hours}h ⇒ {due_reason}")
    if not due:
        _leave_trace(args.marker, stopped=f"未到期：{due_reason}")
        return RC_NOT_RUN

    budget = NightlyBudget(max_cases_per_run=rules.max_cases_per_run)
    runs_today = _read_runs_today(args.marker)

    # 把金额和发数限制装到账本上：LEDGER.record 是唯一记账点，配这一次就覆盖打分、出回复和结构化三段的调用。
    #    0 表示关闭，产品路径不受影响（只有这里会配置它）。上限必须和单价一起给：
    #    只给上限时折算出来的金额恒为 0，等于没有限制。
    LEDGER.configure(max_cny=rules.max_cny_per_run, max_calls_run=rules.max_calls_per_run,
                     price_cny_per_1m_prompt=rules.price_cny_per_1m_prompt,
                     price_cny_per_1m_completion=rules.price_cny_per_1m_completion)

    # 用产品自己的启动序列装配依赖，state.* 与 uvicorn 起服务时是同一套。
    #    不要在这里另建 httpx 客户端或 LlmStream：一旦有第二套装配，产品链的故障表现和评测看到的就是两回事。
    async with product_lifespan(product_app):
        state = product_app.state
        answerers = natural_answerers(
            llm=state.llm, cs_graph=state.cs_graph, search=state.search, insight=state.insight,
            marketing=state.marketing, member_id=args.member_id,
            answer_max_tokens=answer_max_tokens)

        async def answer_fn(case: Case) -> str:
            # 账本金额要到调用返回后才更新，所以每一发之前先投影一次；出回复那一发由产品链自己记账，这里不重复记。
            ok, why = LEDGER.allow_next(len(case.prompt) + 600, answer_max_tokens)
            if not ok:
                raise BudgetExceeded(why, LEDGER.spent_cny)
            return await answerer_for(answerers, case)(case)

        async def judge_fn(case: Case, reply: str) -> str:
            # 打分那一发记到 JUDGE_CAPABILITY 单独一档，不并入被评的那条能力。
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
            # 额度用完就停：跳出两段但不退出进程，把已经花掉的钱如实报出来并写下停止原因。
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
        # 这里重新读一次账本，不能用 report.cost_summary：那是 run_nightly 结束时的快照，
        # 结构化段在它之后才跑，打印旧快照会把结构化段的调用数写成 0。
        # 账本本身没漏记，只是快照取早了。
        print(LEDGER.summary_text())
    ran_any = (report is not None and report.ran) or (sreport is not None and sreport.ran)
    if ran_any or stopped:
        # 因额度停止也算跑过一轮，要占掉当天的次数，否则当天的自动重试会继续花钱。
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

    # 用 `python jobs/nightly_eval.py` 直接执行时，进 sys.path 的是 jobs/ 而不是仓库根目录，app 包找不到，这里补上；
    # 用 `-m` 方式启动则不需要这一步。
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
    raise SystemExit(asyncio.run(main()))
