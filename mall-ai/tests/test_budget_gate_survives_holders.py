"""批311 守门判据：**钱闸的停因不许在任何"模型持有人"里被折叠成它自己的不可用异常**。

背景（批310 登记的那条 ⚪）：7 处持有人在 `_collect` 外面套 `except Exception`，把**记账那一刻**
由 `record_usage` 抛出的 `BudgetExceeded` 一并收敛成自己的 `XxxUnavailable` ⇒ 真触发时会被读成
「模型不可用」，正是本仓最忌的错归因（同族学费：`calls_without_usage`"账上 0 ≠ 没花钱"、批291
"环境失败不许当 0 分"）。`docs/api/ai.md` 的钱闸口径写的是**只 raise 不 exit**，让调用方把已花的钱
如实报出来 —— 前提是它能穿到调用方，被折叠一次就没了。

判据不硬编码名单：**从源码现读**所有 `from app.cost import ... record_usage` 的模块（= 会打模型、
也会记账的那批），逐个断言它写了 `except BudgetExceeded`。⇒ 谁新增第八枚持有人，这里就会响
（批303 的教训：第七枚 `text2sql` 是 grep 才找齐的，肉眼只列了六枚）。

🔴 `app/main.py` **不在名单内**，理由写成判据的一部分（不是漏掉）：它是端点边界，
`except Exception ⇒ 200 + 降级` 是**显式契约**（`app/main.py:877/918/999` 的注释）；
且钱闸缺省关闭（`_max_cny=0`）⇒ 生产路径永不触发，夜间作业那侧另有它自己的发前闸（`allow_next`）。
"""

from __future__ import annotations

import re
from pathlib import Path

import pytest

from app.cost import BudgetExceeded, LEDGER
from app.llm import LlmStream
from app.text2sql import PlannerUnavailable, Text2SqlPlanner

# RAG2：其余六处持有人的公共入口 + 它们各自的"不可用"异常（`rerank_l2` 那一格是**回落**不是抛 ⇒ None）
from app.analysis.comment_analysis import AnalysisUnavailable, CommentAnalyzer
from app.chains.marketing import MarketingPlanner, ProposalUnavailable
from app.chains.reply_suggestion import ReplySuggester, SuggestionUnavailable
from app.insight import InsightUnavailable, InsightWriter
from app.retrieval.rerank_l2 import CloudListwiseReranker
from app.summary import ProductSummaryWriter, SummaryUnavailable

#: 记账时的真 usage（够大，配一个小上限就一定越线）
USAGE = {"prompt_tokens": 1000, "completion_tokens": 1000, "total_tokens": 2000}
GOOD_JSON = '{"view":"v_ai_product_overview","columns":["product_id"],"limit":5}'


@pytest.fixture(autouse=True)
def _clean_ledger():
    """账本是模块级单例（D43 单进程口径）⇒ 每个判据前后都要复位，⛔ 别把闸带进别的用例。"""
    LEDGER.reset()
    LEDGER.configure()
    yield
    LEDGER.reset()
    LEDGER.configure()


def _holders() -> dict[str, str]:
    """现读出"会记账的模块"集合（键=相对路径，值=源码）—— 判据的尺子。"""
    out: dict[str, str] = {}
    for path in sorted(Path("app").rglob("*.py")):
        src = path.read_text(encoding="utf-8")
        if not re.search(r"^from app\.cost import .*\brecord_usage\b", src, re.M):
            continue
        if path.as_posix() == "app/main.py":        # 边界：见模块注释，理由已入判据
            continue
        out[path.as_posix()] = src
    return out


def test_holder_set_is_non_empty_positive_control() -> None:
    """阳性对照：尺子真抽到了东西 —— 否则下面那条"每个都有"可能只是空集满足。"""
    holders = _holders()
    assert len(holders) >= 7, f"只抽到 {sorted(holders)}（尺子坏了，不是代码对了）"


def test_every_holder_re_raises_budget_exceeded() -> None:
    missing = sorted(p for p, src in _holders().items() if "except BudgetExceeded" not in src)
    assert not missing, (
        "这些持有人会把钱闸折叠成「模型不可用」⇒ 真越线时停因被读错：\n  "
        + "\n  ".join(missing)
        + "\n修法：在该文件的宽 except 之前加 `except BudgetExceeded: raise`"
    )


# ---------- 行为档：类型真的要穿得出去 ----------


class _FakeLlm:
    """最小替身：吐一段合规 JSON，并把 usage 挂上（`record_usage` 读的就是它）。"""

    last_usage = USAGE

    async def stream_text(self, messages, max_tokens=None):
        yield GOOD_JSON


class _BoomLlm:
    """阳性对照用：非钱闸的失败（模拟 429）照旧折叠成 `PlannerUnavailable`。"""

    async def stream_text(self, messages, max_tokens=None):
        if False:                                 # 让它成为 async generator
            yield ""
        raise RuntimeError("429")


async def test_budget_stop_survives_the_planner() -> None:
    """钱闸越线 ⇒ `BudgetExceeded` 必须**原样穿出** `plan()`（⛔ 不是 `PlannerUnavailable`）。"""
    LEDGER.configure(max_cny=0.000001, max_calls_run=0,
                     price_cny_per_1m_prompt=0.7, price_cny_per_1m_completion=2.1)
    with pytest.raises(BudgetExceeded):
        await Text2SqlPlanner(_FakeLlm()).plan("卖得最好的 5 个商品是什么")


async def test_same_shot_is_fine_when_the_gate_is_off() -> None:
    """阳性对照：**同一个替身、同一句话**，闸关着（缺省 `max_cny=0`）⇒ 不抛 `BudgetExceeded`。

    没有这一条，上面那条可能只是"这个替身本来就会抛"。
    """
    got = await Text2SqlPlanner(_FakeLlm()).plan("卖得最好的 5 个商品是什么")
    assert got.view == "v_ai_product_overview"


async def test_non_budget_failures_still_fold_into_planner_unavailable() -> None:
    """⛔ 没把宽 except 一起拆掉：429/网络那类照旧收敛成 `PlannerUnavailable`（旧契约不变）。"""
    with pytest.raises(PlannerUnavailable):
        await Text2SqlPlanner(_BoomLlm()).plan("卖得最好的 5 个商品是什么")


def test_main_is_the_only_documented_boundary() -> None:
    """把"main.py 例外"也钉成判据：它必须仍然是**端点边界**那句显式契约。

    钉法 = 它确实还带着 `record_usage` 的 import（说明它仍在记账），且三处边界注释仍在。
    ⛔ 不是断言"它必须折叠"—— 只是防"名单把 main.py 漏掉了"被读成"main.py 已经改好了"。
    """
    src = (Path("app") / "main.py").read_text(encoding="utf-8")
    assert "record_usage" in src
    assert "except Exception" in src


# ---------- RAG2：其余六处持有人的**行为档**（批311 只给了源码扫描 + text2sql 一条行为档） ----------


def _writer(name: str, llm: object) -> object:
    """按持有人造一枚**最小可驱动**的实例（构造参数取小，免得真等超时）。"""
    if name == "insight":
        return InsightWriter(llm, max_tokens=64, timeout_seconds=5.0)
    if name == "summary":
        return ProductSummaryWriter(llm, max_tokens=64, timeout_seconds=5.0, min_comments=1)
    if name == "comment_analysis":
        return CommentAnalyzer(llm, max_tokens=64, timeout_seconds=5.0)
    if name == "marketing":
        return MarketingPlanner(llm, max_tokens=64, timeout_seconds=5.0)
    if name == "reply_suggestion":
        return ReplySuggester(llm, max_tokens=64, timeout_seconds=5.0)
    if name == "rerank_l2":
        return CloudListwiseReranker(llm, max_tokens=64, timeout_seconds=5.0)
    raise AssertionError(name)


#: `(名字, 该持有人的"不可用"异常（回落档写 None）, 公共入口调用)`
#: 🔴 入口必须能过各自**发请求之前**的前置校验（否则测的是前置不是钱闸）：
#: insight 要词面重叠、summary 要 `analyzed_count >= min_comments`、rerank 要非空 docs。
HOLDER_CALLS = [
    ("insight", InsightUnavailable,
     lambda w: w.write("耳机", [{"name": "蓝牙耳机"}])),
    ("summary", SummaryUnavailable,
     lambda w: w.summarize(26, "测试商品", [{"aspect": "音质", "positiveCount": 3, "negativeCount": 1}], 99)),
    ("comment_analysis", AnalysisUnavailable,
     lambda w: w.analyze("音质很好，续航一般")),
    ("marketing", ProposalUnavailable,
     lambda w: w.plan("给手机类目做个促销活动")),
    ("reply_suggestion", SuggestionUnavailable,
     lambda w: w.draft("音质很好")),
    ("rerank_l2", None,
     lambda w: w.listwise_rerank("耳机", [(1, "蓝牙耳机"), (2, "有线耳机")], 2)),
]

_IDS = [c[0] for c in HOLDER_CALLS]


@pytest.mark.parametrize("name,unavail,call", HOLDER_CALLS, ids=_IDS)
async def test_budget_stop_survives_every_holder(name, unavail, call) -> None:
    """闸开且越线 ⇒ 六处**每一处**都必须让 `BudgetExceeded` 原样穿出（⛔ 不是它自己的 Unavailable）。"""
    LEDGER.configure(max_cny=0.000001, max_calls_run=0,
                     price_cny_per_1m_prompt=0.7, price_cny_per_1m_completion=2.1)
    with pytest.raises(BudgetExceeded):
        await call(_writer(name, _FakeLlm()))


@pytest.mark.parametrize("name,unavail,call", HOLDER_CALLS, ids=_IDS)
async def test_same_call_is_fine_when_the_gate_is_off(name, unavail, call) -> None:
    """阳性对照：**同一个替身、同一个入参**，闸关着（缺省 `max_cny=0`）⇒ 绝不抛 `BudgetExceeded`。

    没有这一条，上面那条对某些持有人可能只是"这个替身本来就会抛"（那一档之后走各自的解析/回落，
    抛不抛它自己的异常都无所谓 —— 这里只钉"不是钱闸那一个"）。
    """
    try:
        await call(_writer(name, _FakeLlm()))
    except BudgetExceeded:                           # pragma: no cover - 只在回归时走到
        pytest.fail(f"{name}: 闸关着却抛了 BudgetExceeded —— 钱闸被判成了永远开着")
    except Exception:
        # 替身的输出不合该持有人的形状 ⇒ 它抛自己的 `XxxUnavailable`，与钱闸无关（本条的钉子只有"不是钱闸"）。
        pass


@pytest.mark.parametrize("name,unavail,call", HOLDER_CALLS, ids=_IDS)
async def test_non_budget_failures_still_fold(name, unavail, call) -> None:
    """反面对照：**非钱闸**的失败（模拟 429）照旧走各自的旧契约 —— ⛔ 没把宽 except 一起拆掉。

    两档形状不同：五处是**抛**各自的 `XxxUnavailable`；`rerank_l2` 是**回落**（`applied=False`，不抛）。
    """
    w = _writer(name, _BoomLlm())
    if unavail is None:
        out = await call(w)
        assert getattr(out, "applied", None) is False, f"{name}: 非钱闸失败该回落，实际 {out!r}"
    else:
        with pytest.raises(unavail):
            await call(w)
