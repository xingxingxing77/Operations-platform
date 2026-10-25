"""LLM 重试策略与证据门槛的测试。

三条线各自验证：

1. 上游请求数：两枚 `LlmStream` 在 429 上的行为必须不同——默认策略下上游共收到 3 发
   （SDK `max_retries=2`），`max_retries=0` 只收到 1 发。断言的是 transport 实际
   收到几发请求，不是"客户端返回得快"——后者在单测里恒真，不构成证据。
2. 装配归属：洞察 / 评价分析 / L2 三处必须注入 `llm_no_retry`；chat 那一路保留 SDK
   默认重试——用户盯着屏幕的流式输出，遇 429 立刻断给用户看，比让 SDK 多重试两次更糟。
3. 证据门槛：检索命中 1 条但查询与标题词面零重叠 ⇒ 不生成内容，且一次 LLM 都不调
   （与「命中 0 条」走同一支）。
"""

from __future__ import annotations

import httpx
import pytest

from app.insight import NO_EVIDENCE_TEXT, InsightWriter
from app.llm import LlmStream
from conftest import make_settings

RETRY_AFTER_ZERO = {"retry-after": "0"}


def _rate_limit_transport(counter: list[int]) -> httpx.MockTransport:
    """每一请求都回 429（带 `retry-after: 0`，让 SDK 的重试立刻发生，测试不白等退避）。"""

    def handler(request: httpx.Request) -> httpx.Response:
        counter.append(1)
        return httpx.Response(429, headers=RETRY_AFTER_ZERO,
                              json={"error": {"message": "rate limited", "type": "rate_limit_error"}})

    return httpx.MockTransport(handler)


async def _drain(llm: LlmStream) -> None:
    async for _ in llm.stream_text([{"role": "user", "content": "hi"}]):
        pass


async def test_default_policy_retries_the_429_twice():
    """对照用例：不传 `max_retries` 就是 SDK 默认（2 次重试，上游共收到 3 发请求）。"""
    counter: list[int] = []
    llm = LlmStream(make_settings(), http_client=httpx.AsyncClient(transport=_rate_limit_transport(counter)))
    with pytest.raises(Exception):
        await _drain(llm)
    assert len(counter) == 3, f"SDK 默认应当重试 2 次（共 3 发），实得 {len(counter)} 发"


async def test_zero_retries_hits_upstream_exactly_once():
    """核心断言：`max_retries=0` 时 429 只发 1 个请求就快速失败，转入各自的降级路径。"""
    counter: list[int] = []
    llm = LlmStream(make_settings(), max_retries=0,
                    http_client=httpx.AsyncClient(transport=_rate_limit_transport(counter)))
    with pytest.raises(Exception):
        await _drain(llm)
    assert len(counter) == 1, f"max_retries=0 时上游只该收到 1 发，实得 {len(counter)} 发"


def test_bypass_consumers_use_the_no_retry_client(build_app):
    """装配归属检查（`build_app` 与 `main.lifespan` 同形）。

    chat 那一路（`app.state.llm`）必须是未改动的默认策略——把它也改成 0 会让用户直接看见 429。
    """
    app = build_app()
    assert app.state.llm.max_retries is None, "chat 那一路要保留 SDK 默认重试（D75 明写）"
    assert app.state.llm_no_retry.max_retries == 0
    assert app.state.llm is not app.state.llm_no_retry
    assert app.state.insight._llm is app.state.llm_no_retry
    assert app.state.analyzer._llm is app.state.llm_no_retry
    assert app.state.l2._llm is app.state.llm_no_retry
    # 2026-10-26：诊断臂关思考（推理 token 耗尽 1200 的修复），chat 那一路保持开思考
    assert app.state.llm_no_retry._disable_thinking is True
    assert app.state.llm._disable_thinking is False


class _SpyLlm:
    """只数调用次数：证据门槛验证的是发不发请求，不是发了什么内容。"""

    def __init__(self) -> None:
        self.calls = 0

    async def stream_text(self, messages, max_tokens=None):
        self.calls += 1
        yield "有据的一句话。"


def _writer(spy: _SpyLlm) -> InsightWriter:
    return InsightWriter(spy, max_tokens=200, timeout_seconds=5.0)


async def test_hits_without_word_overlap_never_call_llm():
    """检索命中 1 条但查询与标题词面零重叠 ⇒ 视为证据不足，与「命中 0 条」走同一支：不生成、零 LLM 调用。"""
    spy = _SpyLlm()
    got = await _writer(spy).write("降噪耳机", [{"name": "小米 移动电源 20000mAh", "price": 129}])

    assert (got.generated, got.reason, got.text) == (False, "no-evidence", NO_EVIDENCE_TEXT)
    assert spy.calls == 0, f"证据不足这一支一次 LLM 都不该发，实发 {spy.calls} 次"


async def test_word_overlap_still_generates():
    """对照用例：同一形状，查询与候选名有词面重叠 ⇒ 真的发一次请求并生成，否则上一条可能恒真。"""
    spy = _SpyLlm()
    got = await _writer(spy).write("降噪耳机", [{"name": "主动降噪蓝牙耳机", "price": 199}])

    assert (got.generated, got.reason) == (True, None)
    assert spy.calls == 1


async def test_query_without_cjk_is_not_blocked_by_the_overlap_rule():
    """边界（实现里写明的取舍）：查询不含中文时，词面重叠规则无法判定，不据此拦截，仍按命中条数走。

    否则一句纯英文查询会被静默判成"证据不足"——那是把一条语言相关的规则错用成通用闸。
    """
    spy = _SpyLlm()
    got = await _writer(spy).write("iphone", [{"name": "Apple 手机", "price": 5999}])

    assert got.generated is True
    assert spy.calls == 1


# ---------------- disable_thinking：诊断臂关思考（2026-10-26 推理耗尽 1200 的修复） ----------------

def _sse_transport(bodies: list[bytes]) -> httpx.MockTransport:
    """回一段最小 SSE 流，顺手把请求体收进 bodies（断言的对象是它，不是响应）。"""
    sse = (
        b'data: {"id":"t","choices":[{"index":0,"delta":{"content":"ok"}}]}\n\n'
        b'data: {"id":"t","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}\n\n'
        b'data: [DONE]\n\n'
    )

    def handler(request: httpx.Request) -> httpx.Response:
        bodies.append(request.content)
        return httpx.Response(200, headers={"content-type": "text/event-stream"}, content=sse)

    return httpx.MockTransport(handler)


async def test_disable_thinking_sends_enable_thinking_false_in_body():
    bodies: list[bytes] = []
    llm = LlmStream(make_settings(), max_retries=0, disable_thinking=True,
                    http_client=httpx.AsyncClient(transport=_sse_transport(bodies)))
    chunks = [c async for c in llm.stream_text([{"role": "user", "content": "hi"}], max_tokens=1200)]
    assert chunks == ["ok"]
    body = __import__("json").loads(bodies[0])
    assert body["chat_template_kwargs"] == {"enable_thinking": False}
    assert body["max_tokens"] == 1200


async def test_default_thinking_untouched_for_chat_path():
    bodies: list[bytes] = []
    llm = LlmStream(make_settings(),
                    http_client=httpx.AsyncClient(transport=_sse_transport(bodies)))
    _ = [c async for c in llm.stream_text([{"role": "user", "content": "hi"}])]
    body = __import__("json").loads(bodies[0])
    assert "chat_template_kwargs" not in body      # C 端聊天质量优先，不关思考
