"""`POST /chat/stream` 端点测试：状态码语义与帧序契约。

覆盖：
- 401 只表达"票需要重新换取"（code:40101），其它故障不占用 401；
- `expiresIn`/`sessionId` 以票为权威，客户端传来的 sessionId 仅用于对账，不能决定 thread。
"""

from __future__ import annotations

import logging

from conftest import GOOD_TICKET, SESSION_ID, open_stream, parse_frames


async def test_missing_ticket_is_401_with_40101(build_app):
    status, _, body = await open_stream(build_app(), ticket=None)
    assert status == 401, f"无票必须真 HTTP 401（B-F2），实得 {status}：{body!r}"
    assert '"code":40101' in body.replace(" ", ""), f"要带票失效判别码，实得 {body!r}"


async def test_unknown_ticket_is_401_with_40101(build_app):
    status, _, body = await open_stream(build_app(valid=False), ticket="never-issued")
    assert (status, '"code":40101' in body.replace(" ", "")) == (401, True)


async def test_expired_ticket_is_401_with_40101(build_app):
    status, _, body = await open_stream(build_app(valid=False, expired=True))
    assert status == 401 and '"code":40101' in body.replace(" ", "")


async def test_portal_unreachable_degrades_not_401(build_app):
    """Java 通道不可达时不返回 401（否则前端会误判为票过期而无限重换票），
    也不返回 500/503 — 与模型故障使用同一降级形状：HTTP 200 + X-AI-Fallback + delta + done(fallback)。
    """
    status, headers, body = await open_stream(build_app(unreachable=True))
    assert status == 200, f"通道断要降级（200+fallback），实得 {status}：{body!r}"
    assert '"code":40101' not in body.replace(" ", "")
    assert headers.get("x-ai-fallback") == "true"
    frames = parse_frames(body)
    assert [name for name, _ in frames] == ["delta", "done"], frames
    assert frames[-1][1]["aiFallback"] is True
    assert frames[-1][1]["finishReason"] == "fallback"


async def test_happy_path_frames_end_with_done(build_app):
    status, headers, body = await open_stream(build_app(pieces=("你", "好", "，我是 AI 助手")))
    assert status == 200
    assert headers.get("content-type", "").startswith("text/event-stream")
    frames = parse_frames(body)
    assert [name for name, _ in frames] == ["delta", "delta", "delta", "done"], frames
    assert "".join(data["text"] for name, data in frames if name == "delta") == "你好，我是 AI 助手"
    name, done_payload = frames[-1]
    assert name == "done"
    assert done_payload["finishReason"] == "stop" and done_payload["aiFallback"] is False
    assert done_payload["traceId"], "D68 第 3 条：traceId 由 mall-ai 自生成，字段不动"
    assert done_payload["traceId"] == headers.get("x-trace-id"), "done 帧里的 traceId 要能与响应头指同一条链"


async def test_first_token_failure_degrades_with_header_and_done(build_app):
    """降级响应：`done.aiFallback` 与 `X-AI-Fallback` 头同义；上游失败返回 200 加降级帧，不返回 500。"""
    status, headers, body = await open_stream(build_app(fail_at_start=True))
    assert status == 200, f"上游失败要 200 + 降级帧，实得 {status}"
    assert headers.get("x-ai-fallback") == "true"
    frames = parse_frames(body)
    assert frames[-1][0] == "done"
    assert frames[-1][1]["aiFallback"] is True
    assert frames[-1][1]["finishReason"] == "fallback"
    assert any(name == "delta" for name, _ in frames), "降级也得给一句人话，不能空流"


async def test_overlong_content_is_not_a_401(build_app):
    """入参校验失败时不占用 401 状态码（401 只表达票过期，不表达参数错误）。"""
    status, _, _ = await open_stream(build_app(), content="长" * 501)
    assert status == 422
    assert status != 401


async def test_thread_id_comes_from_the_ticket_not_the_body(build_app, caplog):
    """服务端权威：客户端篡改 sessionId 时，thread 仍按票里的 sessionId 构造，并记录一行对账日志。"""
    with caplog.at_level(logging.INFO, logger="mall-ai"):
        status, _, _ = await open_stream(build_app(), ticket=GOOD_TICKET,
                                         session_id="someone-elses-session")
    assert status == 200
    joined = "\n".join(r.getMessage() for r in caplog.records)
    assert "按票为准" in joined, f"不一致要留读数，实得日志={joined!r}"
    assert f"thread=997611:{SESSION_ID}" in joined, "thread 必须是 {memberId}:{票里的 sessionId}"
