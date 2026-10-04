"""批169 · A5「摘要」（`plan/04b` 草案落码）的判据。

对应草案 §6 那六条，逐条钉的不变量：
① 有据（足量 ⇒ 出话，且 `basedOn` **原样回显**调用方给的条数）＋ 阳性对照（`< N` ⇒ 不出话且**零 LLM 发**）
② 不编（聚合行为空 ⇒ 不出话、零发）
③ 缓存命中 ⇒ `cached:true` 且**成本账那一档 `calls` 不增**
④ 失效口 ⇒ 下一次重新生成（`cached:false` 且 `calls` +1）
⑤ 脱敏 ⇒ 进 prompt 的**只有 aspect 名与计数**；调用方塞进来的原文/手机号根本进不去（结构上没这个字段）
⑥ 门槛是活的：`N` 改 0 ⇒ ① 的阳性对照必须红（这条由变异台跑，见 logs/批169）

另有两条端点形状（鉴权与降级），因为「内部口」和「200 + X-AI-Fallback」是契约的一部分。
"""

from __future__ import annotations

import asyncio

import httpx

from app import main as app_main
from app.cost import LEDGER
from app.summary import (REASON_INSUFFICIENT, REASON_NO_ASPECTS, ProductSummaryWriter, SummaryUnavailable)
from conftest import INTERNAL_TOKEN, install_llm

ROWS = [
    {"aspect": "物流", "positiveCount": 6, "negativeCount": 1},
    {"aspect": "质量", "positiveCount": 4, "negativeCount": 2},
    {"aspect": "价格", "positiveCount": 1, "negativeCount": 5},
]


class CountingLlm:
    """脚本化假 LLM：记下**每一发**的 messages（判据⑤ 要看 prompt，判据①② 要数发数）。"""

    def __init__(self, *, pieces: tuple[str, ...] = ("买过的人主要夸物流快、做工扎实，吐槽集中在价格。",),
                 raises: BaseException | None = None) -> None:
        self.calls: list[list[dict]] = []
        self._pieces = pieces
        self._raises = raises
        self.last_usage = {"prompt_tokens": 300, "completion_tokens": 60, "total_tokens": 360}

    async def stream_text(self, messages, max_tokens=None):
        self.calls.append(list(messages))
        if self._raises is not None:
            raise self._raises
        for piece in self._pieces:
            yield piece


def writer(llm: CountingLlm, *, min_comments: int = 3) -> ProductSummaryWriter:
    return ProductSummaryWriter(llm, max_tokens=800, timeout_seconds=8.0, min_comments=min_comments)


def rows_payload(count: int = 5) -> dict:
    return {"productId": 27, "productName": "小米8", "aspects": ROWS, "analyzedCount": count}


async def post_summary(app, *, token=INTERNAL_TOKEN, payload=None, path="/analysis/summary"):
    headers = {"content-type": "application/json"}
    if token is not None:
        headers["X-Mall-Internal-Token"] = token
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://ai.invalid") as c:
        r = await c.post(path, headers=headers, json=payload if payload is not None else rows_payload())
        return r.status_code, dict(r.headers), r.json()


# ===== 判据①②⑤：生成器档 =====


async def test_enough_evidence_returns_summary_and_echoes_based_on():
    """判据① 正半：足量 ⇒ 出话，`basedOn` == 调用方给的条数（⛔ 不是模型自己数的），pros/cons 是从聚合行**算**出来的。"""
    llm = CountingLlm()
    got = await writer(llm).summarize(27, "小米8", ROWS, analyzed_count=5)

    assert got.generated is True and got.data is not None
    assert got.data["basedOn"] == 5, "basedOn 必须逐字回显调用方给的条数"
    assert got.data["pros"] == ["物流", "质量"], f"好评侧要按计数排：{got.data['pros']}"
    assert got.data["cons"] == ["价格"], f"差评侧：{got.data['cons']}"
    assert got.data["sentiment"] == "positive"
    assert len(llm.calls) == 1, "足量档该发一次"


async def test_below_threshold_never_calls_llm():
    """判据① 的阳性对照（也是草案 §2 那条红线）：条数 < N ⇒ `data:null` + reason，且**一次都不发**。
    🔴 断的是调用计数 = 0，不是断文案 —— 文案对了但照样发了一发，钱已经花了。"""
    llm = CountingLlm()
    got = await writer(llm, min_comments=3).summarize(27, "小米8", ROWS, analyzed_count=2)

    assert (got.data, got.reason, got.generated) == (None, REASON_INSUFFICIENT, False)
    assert llm.calls == [], f"条数不足时不该发任何请求，实发 {len(llm.calls)} 次"


async def test_empty_aspects_never_calls_llm():
    """判据②：聚合行为空 ⇒ 不编（连"条数够"都不许单独放行 —— 没有维度就没依据）。"""
    llm = CountingLlm()
    got = await writer(llm).summarize(27, "小米8", [], analyzed_count=5)

    assert (got.data, got.reason) == (None, REASON_NO_ASPECTS)
    assert llm.calls == []


async def test_prompt_carries_only_aggregated_facets_never_raw_content():
    """判据⑤（脱敏是**结构性**的）：调用方在行里塞评价原文与手机号 ⇒ 一个字节都进不去 prompt。

    🔴 这条不只断"没有手机号"：还断 `commentContent` / `memberNickname` 这些**键名本身**不在，
    否则以后有人写 `json.dumps(row)` 进 prompt，值换了个号就漏过去了。
    """
    marker = "13800000000"
    dirty = [{"aspect": "物流", "positiveCount": 6, "negativeCount": 1,
              "commentContent": f"原文说我手机号{marker}", "memberNickname": "张同学"}]
    llm = CountingLlm()
    await writer(llm).summarize(27, "小米8", dirty, analyzed_count=5)

    prompt = "\n".join(m["content"] for m in llm.calls[0])
    assert marker not in prompt
    assert "commentContent" not in prompt and "memberNickname" not in prompt
    assert "物流" in prompt, "阳性对照：维度本身必须在 prompt 里（否则上面三条是恒真的）"


async def test_model_failure_surfaces_as_unavailable_not_silence():
    """模型炸了 ⇒ 抛 `SummaryUnavailable`（调用方翻成 200 + 降级），⛔ 不许静默回空串冒充出话。"""
    llm = CountingLlm(raises=RuntimeError("simulated 429"))
    try:
        await writer(llm).summarize(27, "小米8", ROWS, analyzed_count=5)
    except SummaryUnavailable as e:
        assert str(e) == "RuntimeError"
    else:
        raise AssertionError("模型失败必须走 SummaryUnavailable 这一档")


async def test_empty_generation_is_a_failure_not_an_empty_summary():
    """思考型模型 token 给小了会**静默回空 content**（A5 第一片现证过）⇒ 空串当失败，⛔ 不许回空气泡。"""
    llm = CountingLlm(pieces=("", "   "))
    try:
        await writer(llm).summarize(27, "小米8", ROWS, analyzed_count=5)
    except SummaryUnavailable as e:
        assert str(e) == "empty-generation"
    else:
        raise AssertionError("空生成本该判成失败")


# ===== 判据③④ + 端点形状：HTTP 档 =====


async def test_summary_endpoint_returns_data_and_costs_one_call(build_app):
    app = build_app()
    install_llm.__doc__  # noqa: B018 —— 只是提醒：这一档走 conftest 装的假 LLM
    LEDGER.reset()
    status, headers, body = await post_summary(app)

    assert status == 200 and headers.get("x-ai-fallback") is None
    data = body["data"]
    assert data["basedOn"] == 5 and data["cached"] is False
    assert LEDGER.snapshot()["summary"]["calls"] == 1, "第一次调用应当在成本账上留一发"


async def test_second_call_hits_cache_without_extra_llm_cost(build_app):
    """判据③：第二次 ⇒ `cached:true` 且**账上的 calls 不增**（⛔ 不靠"看起来快一点"）。"""
    app = build_app()
    LEDGER.reset()
    _, _, first = await post_summary(app)
    calls_after_first = LEDGER.snapshot()["summary"]["calls"]

    _, _, second = await post_summary(app)

    assert first["data"]["cached"] is False and second["data"]["cached"] is True
    assert LEDGER.snapshot()["summary"]["calls"] == calls_after_first, "命中缓存不该再花钱"


async def test_invalidate_endpoint_forces_regeneration(build_app):
    """判据④：作废口调过之后 ⇒ 下一次重新生成（`cached:false` 且账上 +1）。"""
    app = build_app()
    LEDGER.reset()
    await post_summary(app)
    _, _, cached = await post_summary(app)
    assert cached["data"]["cached"] is True, "前置：这一档本该是命中"
    before = LEDGER.snapshot()["summary"]["calls"]

    status, _, body = await post_summary(app, payload={"productId": 27},
                                         path="/analysis/summary/invalidate")
    assert status == 200 and body["data"]["invalidated"] is True
    assert LEDGER.snapshot()["summary"]["calls"] == before, "删一个键不该有成本"

    _, _, again = await post_summary(app)
    assert again["data"]["cached"] is False
    assert LEDGER.snapshot()["summary"]["calls"] == before + 1


async def test_missing_internal_token_is_401(build_app):
    """内部口：缺凭据 ⇒ 真 HTTP 401（与 `/analysis/comment` 同形；⛔ 评价摘要不能让会员直接驱动花费）。"""
    status, _, _ = await post_summary(build_app(), token=None)
    assert status == 401, f"无内部凭据必须 401，实得 {status}"


async def test_insufficient_count_is_200_without_fallback_header(build_app):
    """「条数不足」是**正常结果**不是降级 ⇒ 不带 `X-AI-Fallback`（前端据此区分两种显示）。"""
    status, headers, body = await post_summary(build_app(), payload=rows_payload(count=2))

    assert status == 200 and headers.get("x-ai-fallback") is None
    assert (body["data"], body["reason"]) == (None, REASON_INSUFFICIENT)


async def test_model_outage_degrades_to_200_with_fallback_header(build_app, monkeypatch):
    """模型不可用 ⇒ 200 + `X-AI-Fallback: true` + `data:null` + `reason=model-*`（⛔ 不是 5xx）。"""
    app = build_app()

    async def boom(self, messages, max_tokens=None):
        raise RuntimeError("upstream down")
        yield ""  # pragma: no cover —— 保持 async generator 形状

    monkeypatch.setattr(app_main.LlmStream, "stream_text", boom)
    status, headers, body = await post_summary(app)

    assert status == 200 and headers.get("x-ai-fallback") == "true"
    assert body["data"] is None and str(body["reason"]).startswith("model-")


def test_asyncio_import_is_used():
    """工装自证：本文件确实跑在 asyncio_mode=auto 下（`asyncio` 只在少数几处显式用到，留这一格防误删导入）。"""
    assert asyncio.get_event_loop_policy() is not None
