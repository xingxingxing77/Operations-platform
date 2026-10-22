"""商品评论摘要功能（`app/summary.py` 与 `/analysis/summary` 端点）的测试。

覆盖的不变量：
1. 有据才生成：评论数达到门槛才调用模型，且 `basedOn` 原样回显调用方传入的条数；
   条数不足时返回 `data:null` 加原因，并且一次都不调用模型。
2. 不编造：聚合行为空时不生成、不调用模型（仅有"条数够"不足以放行）。
3. 缓存命中时返回 `cached:true`，且成本账 `calls` 不增长。
4. 调用 `/analysis/summary/invalidate` 后，下一次请求重新生成（`cached:false` 且 `calls` +1）。
5. 脱敏是结构性的：进入 prompt 的只有 aspect 名与计数；调用方在行里塞入的原文/手机号
   在数据结构上就没有通道，进不去 prompt。
6. 门槛 `min_comments` 真实参与判定（把门槛改掉，条数不足的用例必须随之失败）。

另有两条端点契约：内部接口缺少凭据返回 HTTP 401；模型不可用返回 200 并带 `X-AI-Fallback` 头。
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
    """脚本化的假 LLM：记录每次调用的 messages 与次数（脱敏测试要看 prompt 内容，调用次数测试要数次数）。"""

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


# ===== 生成器（ProductSummaryWriter）行为 =====


async def test_enough_evidence_returns_summary_and_echoes_based_on():
    """评论数足够时正常生成：`basedOn` 逐字等于调用方传入的条数（不是模型自己数的），
    pros/cons 由聚合行按计数算出。"""
    llm = CountingLlm()
    got = await writer(llm).summarize(27, "小米8", ROWS, analyzed_count=5)

    assert got.generated is True and got.data is not None
    assert got.data["basedOn"] == 5, "basedOn 必须逐字回显调用方给的条数"
    assert got.data["pros"] == ["物流", "质量"], f"好评侧要按计数排：{got.data['pros']}"
    assert got.data["cons"] == ["价格"], f"差评侧：{got.data['cons']}"
    assert got.data["sentiment"] == "positive"
    assert len(llm.calls) == 1, "足量档该发一次"


async def test_below_threshold_never_calls_llm():
    """评论数低于门槛 ⇒ 返回 `data:null` 加原因，且一次都不调用模型。
    这里断的是调用次数为 0，不是断返回文案 —— 文案对了但模型被调了，成本已经发生。"""
    llm = CountingLlm()
    got = await writer(llm, min_comments=3).summarize(27, "小米8", ROWS, analyzed_count=2)

    assert (got.data, got.reason, got.generated) == (None, REASON_INSUFFICIENT, False)
    assert llm.calls == [], f"条数不足时不该发任何请求，实发 {len(llm.calls)} 次"


async def test_empty_aspects_never_calls_llm():
    """聚合行为空时不生成（仅有"条数够"不允许放行 —— 没有维度就没有依据）。"""
    llm = CountingLlm()
    got = await writer(llm).summarize(27, "小米8", [], analyzed_count=5)

    assert (got.data, got.reason) == (None, REASON_NO_ASPECTS)
    assert llm.calls == []


async def test_prompt_carries_only_aggregated_facets_never_raw_content():
    """脱敏是结构性保证：调用方在聚合行里塞评价原文与手机号 ⇒ 一个字节都进不去 prompt。

    这条不只断"没有手机号"：还断 `commentContent` / `memberNickname` 这些键名本身不在 prompt 里，
    否则以后有人把整行 `json.dumps(row)` 塞进 prompt，换个号码就漏过去了。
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
    """模型调用失败时抛 `SummaryUnavailable`（由调用方转成 200 + 降级标记），不允许静默返回空串冒充生成成功。"""
    llm = CountingLlm(raises=RuntimeError("simulated 429"))
    try:
        await writer(llm).summarize(27, "小米8", ROWS, analyzed_count=5)
    except SummaryUnavailable as e:
        assert str(e) == "RuntimeError"
    else:
        raise AssertionError("模型失败必须走 SummaryUnavailable 这一档")


async def test_empty_generation_is_a_failure_not_an_empty_summary():
    """思考型模型在输出预算过小时会静默返回空 content（实测发生过）⇒ 空结果按失败处理，不返回空摘要。"""
    llm = CountingLlm(pieces=("", "   "))
    try:
        await writer(llm).summarize(27, "小米8", ROWS, analyzed_count=5)
    except SummaryUnavailable as e:
        assert str(e) == "empty-generation"
    else:
        raise AssertionError("空生成本该判成失败")


# ===== 缓存 / 失效与 HTTP 端点契约 =====


async def test_summary_endpoint_returns_data_and_costs_one_call(build_app):
    app = build_app()
    install_llm.__doc__  # noqa: B018 —— 提醒：这一档使用 conftest 安装的假 LLM
    LEDGER.reset()
    status, headers, body = await post_summary(app)

    assert status == 200 and headers.get("x-ai-fallback") is None
    data = body["data"]
    assert data["basedOn"] == 5 and data["cached"] is False
    assert LEDGER.snapshot()["summary"]["calls"] == 1, "第一次调用应当在成本账上留一发"


async def test_second_call_hits_cache_without_extra_llm_cost(build_app):
    """第二次请求命中缓存：`cached:true` 且成本账上的 `calls` 不增长（以账本计数为准，不靠"看起来快一点"）。"""
    app = build_app()
    LEDGER.reset()
    _, _, first = await post_summary(app)
    calls_after_first = LEDGER.snapshot()["summary"]["calls"]

    _, _, second = await post_summary(app)

    assert first["data"]["cached"] is False and second["data"]["cached"] is True
    assert LEDGER.snapshot()["summary"]["calls"] == calls_after_first, "命中缓存不该再花钱"


async def test_invalidate_endpoint_forces_regeneration(build_app):
    """调用失效口后，下一次请求重新生成（`cached:false` 且成本账 +1）。"""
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
    """内部接口：缺少内部令牌返回真实 HTTP 401（与 `/analysis/comment` 一致；摘要生成有成本，不向会员侧直接开放）。"""
    status, _, _ = await post_summary(build_app(), token=None)
    assert status == 401, f"无内部凭据必须 401，实得 {status}"


async def test_insufficient_count_is_200_without_fallback_header(build_app):
    """「条数不足」是正常结果而不是降级 ⇒ 响应不带 `X-AI-Fallback` 头（前端据此区分两种显示）。"""
    status, headers, body = await post_summary(build_app(), payload=rows_payload(count=2))

    assert status == 200 and headers.get("x-ai-fallback") is None
    assert (body["data"], body["reason"]) == (None, REASON_INSUFFICIENT)


async def test_model_outage_degrades_to_200_with_fallback_header(build_app, monkeypatch):
    """模型不可用 ⇒ 200 + `X-AI-Fallback: true` + `data:null` + `reason` 以 `model-` 开头（不是 5xx）。"""
    app = build_app()

    async def boom(self, messages, max_tokens=None):
        raise RuntimeError("upstream down")
        yield ""  # pragma: no cover —— 保持 async generator 形状

    monkeypatch.setattr(app_main.LlmStream, "stream_text", boom)
    status, headers, body = await post_summary(app)

    assert status == 200 and headers.get("x-ai-fallback") == "true"
    assert body["data"] is None and str(body["reason"]).startswith("model-")


def test_asyncio_import_is_used():
    """本文件依赖 pytest 的 asyncio_mode=auto 配置运行；`asyncio` 显式用到的地方很少，
    保留这条断言防止导入被误删。"""
    assert asyncio.get_event_loop_policy() is not None
