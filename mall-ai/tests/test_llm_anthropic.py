"""LlmStream 的 Anthropic 兼容通路契约测试：请求形状、SSE 解析与 usage/finish_reason 映射、选路优先级。

请求形状取自已跑通的 Volcano Ark Anthropic 兼容端点（另一项目 2026-11-08 实测）：
`POST {base}/v1/messages`、`x-api-key` + `anthropic-version` 头、`max_tokens` 必填、
系统提示词走顶层 `system` 字段。SSE 事件形状（message_start / content_block_delta /
message_delta / message_stop）按 Anthropic 流式契约造。

⚠️ 全部用例写成裸 `async def`（pytest-asyncio auto）：usage/finish_reason 存在 ContextVar 里，
跨 `asyncio.run()` 的边界读不到（外层是另一份上下文），必须在同一个任务内断言——
与 test_llm_usage.py 的既有形状一致。

选路三格：显式 `protocol` 参数优先于配置；配置 `llm_protocol` 缺省 openai 不影响存量；
显式指定 openai 时绝不发出 /v1/messages 请求。
"""

from __future__ import annotations

import json

import httpx

from app.config import Settings
from app.llm import ANTHROPIC_DEFAULT_MAX_TOKENS, LlmStream

MESSAGES = [
    {"role": "system", "content": "你是运维诊断分析师"},
    {"role": "user", "content": "订单超时未发货，给根因"},
]


def _settings(**kw) -> Settings:
    base = dict(llm_base_url="http://ark.example/api/coding", llm_model="glm-5.3-flash",
                llm_api_key="not-a-real-key", internal_token="t",
                portal_base_url="http://example.invalid")
    base.update(kw)
    return Settings(**base)


def _events(stop_reason: str) -> list[dict]:
    """一条完整 Anthropic 流：input 在 message_start、正文两段、output 与截断原因在 message_delta。"""
    return [
        {"type": "message_start", "message": {"usage": {"input_tokens": 12}}},
        {"type": "content_block_delta", "delta": {"text": "根因是"}},
        {"type": "content_block_delta", "delta": {"text": "库存超卖"}},
        {"type": "message_delta", "delta": {"stop_reason": stop_reason}, "usage": {"output_tokens": 7}},
        {"type": "message_stop"},
    ]


def _transport(events: list[dict], status: int = 200):
    """MockTransport：记下收到的每个请求供形状断言；非 200 时回固定错误体（不含真密钥形状）。"""
    body = "".join(f"event: {e['type']}\ndata: {json.dumps(e, ensure_ascii=False)}\n\n" for e in events)
    calls: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request)
        if status != 200:
            return httpx.Response(status, text='{"error":{"message":"invalid api key"}}')
        return httpx.Response(200, text=body, headers={"content-type": "text/event-stream"})

    return handler, calls


def _llm(calls_handler, **kw) -> LlmStream:
    # base_url 必须与生产同形：anthropic 通路用相对路径 /v1/messages，靠客户端 base_url 拼全。
    client = httpx.AsyncClient(base_url="http://ark.example/api/coding",
                               transport=httpx.MockTransport(calls_handler))
    return LlmStream(_settings(), http_client=client, **kw)


async def _consume(llm: LlmStream, max_tokens: int | None = None) -> list[str]:
    pieces = []
    async for piece in llm.stream_text(MESSAGES, max_tokens=max_tokens):
        pieces.append(piece)
    return pieces


async def test_request_shape_system_hoisted_and_headers():
    """请求形状：/v1/messages、双头、系统提示词挪顶层、messages 不留 system 角色、温度透传。"""
    handler, calls = _transport(_events("end_turn"))
    llm = _llm(handler, protocol="anthropic", temperature=0.0)
    pieces = await _consume(llm, max_tokens=512)
    assert pieces == ["根因是", "库存超卖"]
    assert len(calls) == 1
    req = calls[0]
    assert req.url.path.endswith("/v1/messages")
    assert req.headers["x-api-key"] == "not-a-real-key"
    assert req.headers["anthropic-version"] == "2023-06-01"
    body = json.loads(req.content)
    assert body["model"] == "glm-5.3-flash"
    assert body["max_tokens"] == 512
    assert body["stream"] is True
    assert body["temperature"] == 0.0
    assert body["system"] == "你是运维诊断分析师"
    assert [m["role"] for m in body["messages"]] == ["user"]


async def test_usage_and_finish_reason_mapped_to_openai_shape():
    """usage 三键与 finish_reason 映射：成本记账与失败分流都按 openai 形的键读，消费方无感。"""
    handler, _ = _transport(_events("max_tokens"))
    llm = _llm(handler, protocol="anthropic")
    await _consume(llm, max_tokens=100)
    assert llm.last_usage == {"prompt_tokens": 12, "completion_tokens": 7, "total_tokens": 19}
    assert llm.last_finish_reason == "length"


async def test_end_turn_maps_to_stop():
    """end_turn（正常收尾）映射成 stop，与 openai 通路的收尾值同形。"""
    handler, _ = _transport(_events("end_turn"))
    llm = _llm(handler, protocol="anthropic")
    await _consume(llm, max_tokens=100)
    assert llm.last_finish_reason == "stop"


async def test_ark_input_tokens_in_message_delta_win():
    """Ark 形状：message_start 的 input_tokens 是占位 0，真值随 message_delta 到——非零时必须覆盖，
    否则成本记账漏算整个输入侧（2026-11-08 真端点探针现证的形状）。"""
    events = [
        {"type": "message_start", "message": {"usage": {"input_tokens": 0}}},
        {"type": "content_block_delta", "delta": {"text": "通了"}},
        {"type": "message_delta", "delta": {"stop_reason": "end_turn"},
         "usage": {"input_tokens": 17, "output_tokens": 64}},
        {"type": "message_stop"},
    ]
    handler, _ = _transport(events)
    llm = _llm(handler, protocol="anthropic")
    await _consume(llm, max_tokens=64)
    assert llm.last_usage == {"prompt_tokens": 17, "completion_tokens": 64, "total_tokens": 81}


async def test_max_tokens_default_when_caller_omits():
    """调用方没给 max_tokens：Anthropic 协议必填，补默认天花板而不是把字段省掉。"""
    handler, calls = _transport(_events("end_turn"))
    llm = _llm(handler, protocol="anthropic")
    await _consume(llm)
    assert json.loads(calls[0].content)["max_tokens"] == ANTHROPIC_DEFAULT_MAX_TOKENS


async def test_http_error_raises_without_key_in_message():
    """非 200 当场抛错：消息带状态码但不带密钥（⛔ 凭据不进日志/异常）。"""
    handler, _ = _transport(_events("end_turn"), status=401)
    llm = _llm(handler, protocol="anthropic")
    try:
        await _consume(llm, max_tokens=64)
        raise AssertionError("应当抛 RuntimeError")
    except RuntimeError as exc:
        message = str(exc)
        assert "401" in message
        assert "not-a-real-key" not in message


async def test_protocol_resolution_settings_and_override():
    """选路优先级：配置 llm_protocol=anthropic 生效；显式 protocol 覆盖配置；
    走 openai 通路（显式覆盖后）绝不向 MockTransport 发请求。"""
    handler, calls = _transport(_events("end_turn"))
    from_settings = LlmStream(_settings(llm_protocol="anthropic"),
                              http_client=httpx.AsyncClient(
                                  base_url="http://ark.example/api/coding",
                                  transport=httpx.MockTransport(handler)))
    assert from_settings._protocol == "anthropic"
    await _consume(from_settings, max_tokens=64)

    override = LlmStream(_settings(llm_protocol="anthropic"), protocol="openai")
    assert override._protocol == "openai"
    assert len(calls) == 1 and calls[0].url.path.endswith("/v1/messages")


def test_bad_protocol_value_fails_loud():
    """协议值非法当场报错，不静默回退——发错形状的请求只会表现为难排查的 4xx。"""
    try:
        LlmStream(_settings(), protocol="grpc")
        raise AssertionError("应当抛 ValueError")
    except ValueError as exc:
        assert "grpc" in str(exc)
