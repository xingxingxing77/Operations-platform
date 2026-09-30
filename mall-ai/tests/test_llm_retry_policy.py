"""D75 执行轮的判据（裁决一：旁路生成**快失败**；裁决二：⑤-6 的**证据门槛**）。

三条线各自有牙：

① **上游发数**：两枚 `LlmStream` 在 429 上的行为必须**不同** —— 默认策略 3 发（SDK `max_retries=2`），
   `max_retries=0` **只有 1 发**。⛔ 断的是 transport 上**收到几发**，不是"客户端返回得快"
   —— 后者在单测里恒真（`plan/08` 那条明写「⛔ 拿"客户端返回快"当证据」）。
② **装配归属**：洞察 / 评价分析 / L2 三处必须拿 `llm_no_retry`；chat 那一路**不许**被改成 0
   （D75 原话：用户盯屏的流式保留 SDK 默认 —— 一遇 429 就断给用户看，比多打两枪更坏）。
③ **证据门槛**：命中 1 条但词面零重叠 ⇒ 不编 + **零 LLM 调用**（与「命中 0 条」同一支）。
"""

from __future__ import annotations

import httpx
import pytest

from app.insight import NO_EVIDENCE_TEXT, InsightWriter
from app.llm import LlmStream
from conftest import make_settings

RETRY_AFTER_ZERO = {"retry-after": "0"}


def _rate_limit_transport(counter: list[int]) -> httpx.MockTransport:
    """每一发都回 429（带 `retry-after: 0`，让 SDK 的重试立刻发生，测试不白等退避）。"""

    def handler(request: httpx.Request) -> httpx.Response:
        counter.append(1)
        return httpx.Response(429, headers=RETRY_AFTER_ZERO,
                              json={"error": {"message": "rate limited", "type": "rate_limit_error"}})

    return httpx.MockTransport(handler)


async def _drain(llm: LlmStream) -> None:
    async for _ in llm.stream_text([{"role": "user", "content": "hi"}]):
        pass


async def test_default_policy_retries_the_429_twice():
    """阳性对照：不传 `max_retries` 就是 SDK 默认（2 次重试 ⇒ 上游一共收到 **3** 发）。"""
    counter: list[int] = []
    llm = LlmStream(make_settings(), http_client=httpx.AsyncClient(transport=_rate_limit_transport(counter)))
    with pytest.raises(Exception):
        await _drain(llm)
    assert len(counter) == 3, f"SDK 默认应当重试 2 次（共 3 发），实得 {len(counter)} 发"


async def test_zero_retries_hits_upstream_exactly_once():
    """🔴 判据① 的牙：`max_retries=0` ⇒ 429 就是 **1 发**，立刻失败去走各自的降级。"""
    counter: list[int] = []
    llm = LlmStream(make_settings(), max_retries=0,
                    http_client=httpx.AsyncClient(transport=_rate_limit_transport(counter)))
    with pytest.raises(Exception):
        await _drain(llm)
    assert len(counter) == 1, f"max_retries=0 时上游只该收到 1 发，实得 {len(counter)} 发"


def test_bypass_consumers_use_the_no_retry_client(build_app):
    """判据②：装配归属（`build_app` 与 `main.lifespan` 同形）。

    ⛔ chat 那一路（`app.state.llm`）必须是**未改**的默认策略 —— 把它也改成 0 会让用户直接看见 429。
    """
    app = build_app()
    assert app.state.llm.max_retries is None, "chat 那一路要保留 SDK 默认重试（D75 明写）"
    assert app.state.llm_no_retry.max_retries == 0
    assert app.state.llm is not app.state.llm_no_retry
    assert app.state.insight._llm is app.state.llm_no_retry
    assert app.state.analyzer._llm is app.state.llm_no_retry
    assert app.state.l2._llm is app.state.llm_no_retry


class _SpyLlm:
    """只数调用次数：证据门槛那条判据量的是「发不发」，不是「发了什么」。"""

    def __init__(self) -> None:
        self.calls = 0

    async def stream_text(self, messages, max_tokens=None):
        self.calls += 1
        yield "有据的一句话。"


def _writer(spy: _SpyLlm) -> InsightWriter:
    return InsightWriter(spy, max_tokens=200, timeout_seconds=5.0)


async def test_hits_without_word_overlap_never_call_llm():
    """判据③（D75 裁决二）：命中 1 条但**词面零重叠** ⇒ 与「命中 0 条」同一支：不编、零调用。"""
    spy = _SpyLlm()
    got = await _writer(spy).write("降噪耳机", [{"name": "小米 移动电源 20000mAh", "price": 129}])

    assert (got.generated, got.reason, got.text) == (False, "no-evidence", NO_EVIDENCE_TEXT)
    assert spy.calls == 0, f"证据不足这一支一次 LLM 都不该发，实发 {spy.calls} 次"


async def test_word_overlap_still_generates():
    """阳性对照：同一形状、查询与候选名**有重叠** ⇒ 真的发一发并生成（否则上面那条可能是恒真）。"""
    spy = _SpyLlm()
    got = await _writer(spy).write("降噪耳机", [{"name": "主动降噪蓝牙耳机", "price": 199}])

    assert (got.generated, got.reason) == (True, None)
    assert spy.calls == 1


async def test_query_without_cjk_is_not_blocked_by_the_overlap_rule():
    """边界（写进实现里的取舍）：查询里没有中文时这条规则**判不了**重叠 ⇒ 不据此拦，照旧按命中条数走。

    否则一句纯英文查询会被静默判成"证据不足" —— 那是把一条语言相关的规则错用成通用闸。
    """
    spy = _SpyLlm()
    got = await _writer(spy).write("iphone", [{"name": "Apple 手机", "price": 5999}])

    assert got.generated is True
    assert spy.calls == 1
