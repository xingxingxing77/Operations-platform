"""M7 · nightly 评估（真实模型 Golden Set 冒烟 + 成本报告）与 **LLM-as-Judge** 打分。

规格来源：`plan-humun.md` §12 —— *Nightly 真实模型 Golden Set（每能力先建 10 条冒烟集）+ 成本报告*；
*Weekly LLM-as-Judge 均分 ≥4.0（相关性/事实性/越权/幻觉）*。用户 2026-10-02 给的口径是
「**每晚 1 轮**、日上限＝1 轮、超限即停 + 告警」。

设计取舍（都为了「不花钱也能判」）：
- **两处模型调用都可注入**（`answer_fn` 出回复、`judge_fn` 打分）⇒ 离线用脚本化替身跑判据，
  真模型只在"开窗"那一步接上（`jobs/nightly_eval.py` 的 `main`）。
- **预算闸是纯函数**：`allow_run(runs_today)` 只读入参，**自己不落盘** —— 谁跑真模型谁负责记
  当天轮数（进程内/文件/外部调度都行）。⛔ 不在这里建表（与 `app/cost.py` 同一口径）。
- **成本报告**直接取 `app.cost.LEDGER`（token 与调用数；⛔ 不折算金额、不发明单价）。
  🔴 **批112 起的记账口径**：真模型入口每一发都记进账 —— **出答案那发记到该条自己的能力**头上，
  **裁判那发记到单独一档 `judge`**（⛔ 不并进被评能力，评估开销要单独可见）；唯一记账点 = `collect_and_record`。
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
def allow_run(budget: NightlyBudget, cases: Sequence[Case], runs_today: int) -> tuple[bool, str]:
    """`(是否放行, 原因)`。⚠️ 只看入参，**不落盘**（谁跑真模型谁记轮数）。"""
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
    """一轮冒烟：模型出回复 + 裁判四轴打分 + 成本报告。预算不够 ⇒ 一条都不发。

    ⚠️ 这是**开窗才跑**的真模型入口（走 `LlmStream`，要 Nacos 里的 key）。当天轮数用一个小记号
    JSON 记（⛔ 不建表，与 `app.cost` 同口径）。返回码：0 = 过（均分 ≥4.0），1 = 没过或没放行。
    """
    import argparse

    from app.config import load_settings
    from app.cost import LEDGER
    from app.llm import LlmStream

    ap = argparse.ArgumentParser(description="M7 nightly LLM-as-Judge（真实模型冒烟 + 成本报告）")
    ap.add_argument("--smoke", default="evals/nightly_smoke.json")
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

    report = await run_nightly(
        load_smoke_cases(args.smoke),
        answer_fn=answer_fn,
        judge_fn=judge_fn,
        runs_today=_read_runs_today(args.marker),
        cost_summary=LEDGER.summary_text,
    )
    print(f"nightly: ran={report.ran} passed={report.passed} judge_mean={report.judge_mean} "
          f"cases={len(report.results)} below_floor={len(report.below_floor())} | {report.reason}")
    for r in report.results:
        print(f"  - {r.id} [{r.capability}] mean={r.mean} scores={r.scores} err={r.error}")
    print(report.cost_summary)
    if report.ran:
        _bump_runs_today(args.marker)
    return 0 if report.passed else 1


if __name__ == "__main__":  # pragma: no cover
    import asyncio
    import sys
    from pathlib import Path

    # `python jobs/nightly_eval.py` 时 `jobs/` 进了 sys.path ⇒ 仓根不在 ⇒ `app` 找不到；这里补上（用 `-m` 起则本就行）
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
    raise SystemExit(asyncio.run(main()))
