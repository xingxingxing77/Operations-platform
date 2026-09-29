"""`POST /chat/stream` 的判据（批66-1 的 ②③ + 契约「错误判别」那一行）。

覆盖的是**状态码语义**与**帧序**两件事：
- B-F2：401 在这条通道上只表达「票要重换」，且必带 code:40101；其它故障一律不占 401。
- B-F1：`expiresIn`/`sessionId` 的权威在票里，客户端传来的 sessionId 只能对账、不能选 thread。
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
    """🔴 批70-③：Java 通道断 ⇒ **不是 401**（否则前端会当成票过期而无限重换票），
    也不是 500/503 —— 与模型断同一条降级形状：HTTP 200 + X-AI-Fallback + delta + done(fallback)。

    真调两读数（改前/改后）见 `logs/2026-09-29-批70-剩余半边-判据五六与两个可选键.md`：
    改前 `503 + code:50300`，改后 `200 + X-AI-Fallback: true + done(finishReason=fallback)`。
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
    """B-F6：`done.aiFallback` 与 `X-AI-Fallback` 同义；降级不是 500（A1 验收原文那一半）。"""
    status, headers, body = await open_stream(build_app(fail_at_start=True))
    assert status == 200, f"上游失败要 200 + 降级帧，实得 {status}"
    assert headers.get("x-ai-fallback") == "true"
    frames = parse_frames(body)
    assert frames[-1][0] == "done"
    assert frames[-1][1]["aiFallback"] is True
    assert frames[-1][1]["finishReason"] == "fallback"
    assert any(name == "delta" for name, _ in frames), "降级也得给一句人话，不能空流"


async def test_overlong_content_is_not_a_401(build_app):
    """入参守卫失败也不许占 401 这个码位（B-F2「401 不再表达别的语义」的反面用例）。"""
    status, _, _ = await open_stream(build_app(), content="长" * 501)
    assert status == 422
    assert status != 401


async def test_thread_id_comes_from_the_ticket_not_the_body(build_app, caplog):
    """🔴 服务端权威：客户端把 sessionId 改成别的，thread 仍按票里那位走，并留下一行读数。"""
    with caplog.at_level(logging.INFO, logger="mall-ai"):
        status, _, _ = await open_stream(build_app(), ticket=GOOD_TICKET,
                                         session_id="someone-elses-session")
    assert status == 200
    joined = "\n".join(r.getMessage() for r in caplog.records)
    assert "按票为准" in joined, f"不一致要留读数，实得日志={joined!r}"
    assert f"thread=997611:{SESSION_ID}" in joined, "thread 必须是 {memberId}:{票里的 sessionId}"
