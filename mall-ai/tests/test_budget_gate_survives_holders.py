"""预算保护测试：超出预算的 `BudgetExceeded` 不允许在任何调模型的模块里被折叠成它自己的不可用异常。

背景：调模型并记账的模块普遍在生成调用外面套 `except Exception`，这会把记账那一刻
由 `record_usage` 抛出的 `BudgetExceeded` 一并收敛成自己的 `XxxUnavailable` ⇒ 真越线时会被误读成
「模型不可用」。预算策略是只 raise、不结束进程，让调用方如实上报已花的钱；前提是
这个异常能穿到调用方，被折叠一次就丢了。

本测试不硬编码名单：直接扫描 app/ 源码，找出所有导入 `record_usage` 的模块（会调用模型并记账），
逐个断言其中写了 `except BudgetExceeded: raise`。谁新增一处持有人而忘了放行，这里就会失败。

`app/main.py` 有意不在检查名单内，理由如下：它是 HTTP 端点边界，捕获异常后返回
200 + 降级是明确的对外契约；且预算闸默认关闭（`_max_cny=0`），生产路径不会触发，
夜间作业另有发前的自检（`allow_next`）。
"""

from __future__ import annotations

import re
from pathlib import Path

import pytest

from app.cost import BudgetExceeded, LEDGER
from app.llm import LlmStream
from app.text2sql import PlannerUnavailable, Text2SqlPlanner

# 其余六处持有人的公共入口 + 它们各自的"不可用"异常（`rerank_l2` 不抛异常、走回落，故填 None）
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
    """账本是模块级单例，每个用例前后都要复位，避免预算闸的状态泄漏到其他测试。"""
    LEDGER.reset()
    LEDGER.configure()
    yield
    LEDGER.reset()
    LEDGER.configure()


def _holders() -> dict[str, str]:
    """扫描 app/ 源码，找出会记账的模块（键=相对路径，值=源码），即本测试的检查对象。"""
    out: dict[str, str] = {}
    for path in sorted(Path("app").rglob("*.py")):
        src = path.read_text(encoding="utf-8")
        if not re.search(r"^from app\.cost import .*\brecord_usage\b", src, re.M):
            continue
        if path.as_posix() == "app/main.py":        # 端点边界豁免，理由见模块注释
            continue
        out[path.as_posix()] = src
    return out


def test_holder_set_is_non_empty_positive_control() -> None:
    """确认扫描真的抽到了模块；若集合为空，下面那条"每个都有"会空洞地通过。"""
    holders = _holders()
    assert len(holders) >= 7, f"只抽到 {sorted(holders)}（尺子坏了，不是代码对了）"


def test_every_holder_re_raises_budget_exceeded() -> None:
    missing = sorted(p for p, src in _holders().items() if "except BudgetExceeded" not in src)
    assert not missing, (
        "这些持有人会把钱闸折叠成「模型不可用」⇒ 真越线时停因被读错：\n  "
        + "\n  ".join(missing)
        + "\n修法：在该文件的宽 except 之前加 `except BudgetExceeded: raise`"
    )


# ---------- 行为验证：异常要真的穿得出去 ----------


class _FakeLlm:
    """最小替身：吐一段合规 JSON，并把 usage 挂上（`record_usage` 读的就是它）。"""

    last_usage = USAGE

    async def stream_text(self, messages, max_tokens=None):
        yield GOOD_JSON


class _BoomLlm:
    """用于反面对照：非预算的失败（模拟 429）照旧折叠成 `PlannerUnavailable`。"""

    async def stream_text(self, messages, max_tokens=None):
        if False:                                 # 让它成为 async generator
            yield ""
        raise RuntimeError("429")


async def test_budget_stop_survives_the_planner() -> None:
    """预算越线时 `BudgetExceeded` 必须原样穿出 `plan()`，不能被换成 `PlannerUnavailable`。"""
    LEDGER.configure(max_cny=0.000001, max_calls_run=0,
                     price_cny_per_1m_prompt=0.7, price_cny_per_1m_completion=2.1)
    with pytest.raises(BudgetExceeded):
        await Text2SqlPlanner(_FakeLlm()).plan("卖得最好的 5 个商品是什么")


async def test_same_shot_is_fine_when_the_gate_is_off() -> None:
    """反向验证：同一个替身、同一句话，预算闸关着（缺省 `max_cny=0`）时不抛 `BudgetExceeded`。

    没有这一条，上面那条可能只是"这个替身本来就会抛"。
    """
    got = await Text2SqlPlanner(_FakeLlm()).plan("卖得最好的 5 个商品是什么")
    assert got.view == "v_ai_product_overview"


async def test_non_budget_failures_still_fold_into_planner_unavailable() -> None:
    """宽 except 没有被一起拆掉：429/网络那类失败照旧收敛成 `PlannerUnavailable`（旧契约不变）。"""
    with pytest.raises(PlannerUnavailable):
        await Text2SqlPlanner(_BoomLlm()).plan("卖得最好的 5 个商品是什么")


def test_main_is_the_only_documented_boundary() -> None:
    """确认 main.py 的豁免依据仍然成立：它是端点边界，捕获异常返回降级是显式契约。

    检查方式 = 它确实还带着 `record_usage` 的 import（说明仍在记账），且仍有兜底的 `except Exception`。
    这里不是断言"它必须折叠异常"，只是防止"名单漏了 main.py"被误读成"main.py 已经改好了"。
    """
    src = (Path("app") / "main.py").read_text(encoding="utf-8")
    assert "record_usage" in src
    assert "except Exception" in src


# ---------- 其余六处持有人的行为验证（上面只做了源码扫描 + text2sql 一条行为示例） ----------


def _writer(name: str, llm: object) -> object:
    """按持有人造一枚最小可驱动的实例；构造参数取小，免得真的等超时。"""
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


#: `(名字, 该持有人的"不可用"异常（回落档填 None）, 公共入口调用)`
#: 入口必须先过各自发请求之前的前置校验，否则测到的是前置校验而不是预算闸：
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
    """预算闸开着且越线时，六处持有人每一处都必须让 `BudgetExceeded` 原样穿出，而不是它自己的 Unavailable 异常。"""
    LEDGER.configure(max_cny=0.000001, max_calls_run=0,
                     price_cny_per_1m_prompt=0.7, price_cny_per_1m_completion=2.1)
    with pytest.raises(BudgetExceeded):
        await call(_writer(name, _FakeLlm()))


@pytest.mark.parametrize("name,unavail,call", HOLDER_CALLS, ids=_IDS)
async def test_same_call_is_fine_when_the_gate_is_off(name, unavail, call) -> None:
    """反向验证：同一个替身、同一个入参，预算闸关着（缺省 `max_cny=0`）时绝不抛 `BudgetExceeded`。

    没有这一条，上面那条对某些持有人可能只是"这个替身本来就会抛"。过闸之后各自走解析或回落，
    抛不抛自己的异常都无所谓——这里只钉"不是 `BudgetExceeded`"。
    """
    try:
        await call(_writer(name, _FakeLlm()))
    except BudgetExceeded:                           # pragma: no cover - 只在回归时走到
        pytest.fail(f"{name}: 闸关着却抛了 BudgetExceeded —— 钱闸被判成了永远开着")
    except Exception:
        # 替身的输出不合该持有人的形状 ⇒ 它抛自己的 `XxxUnavailable`，与预算无关（本条只钉"不是 BudgetExceeded"）。
        pass


@pytest.mark.parametrize("name,unavail,call", HOLDER_CALLS, ids=_IDS)
async def test_non_budget_failures_still_fold(name, unavail, call) -> None:
    """反面对照：非预算的失败（模拟 429）照旧走各自的旧契约，宽 except 没有被一起拆掉。

    两档形状不同：五处抛各自的 `XxxUnavailable`；`rerank_l2` 不抛，走回落（`applied=False`）。
    """
    w = _writer(name, _BoomLlm())
    if unavail is None:
        out = await call(w)
        assert getattr(out, "applied", None) is False, f"{name}: 非钱闸失败该回落，实际 {out!r}"
    else:
        with pytest.raises(unavail):
            await call(w)
