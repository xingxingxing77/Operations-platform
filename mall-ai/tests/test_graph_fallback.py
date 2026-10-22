"""对话图中未捕获异常的统一降级出口，以及零生成分支的断连留痕测试。

背景：`/chat/stream` 的上游（票校验、权限）和下游（首 token、流中途）各有兜底，
唯独 `state.cs_graph.ainvoke` 这一段没有出口——节点里未捕获的异常会直接穿成 HTTP 500，
违背既定契约「下游不可用时返回 HTTP 200，而不是 500」。
修法：图调用与后续帧消化段整体收敛成既有的降级形状（200 + `X-AI-Fallback` 头 +
`delta(话术)` + `done(finishReason=fallback)`），运维面记 ERROR 日志并在 trace metadata
写 `finishReason=graph-error` 留痕。

三条约束：
- `finishReason` 对外仍是既有契约值 fallback，前端不需要任何改动；
  "graph-error" 只出现在日志与 trace metadata 里，不进入前端契约。
- 不接成全局 catch-all：404/405/400 的语义仍归 FastAPI 处理，
  与 Java 侧 `GlobalExceptionHandler` 的分工一致。
- 中断驱动用 `agen.athrow(asyncio.CancelledError)` 在挂起点抛入：
  这与生产取消通道一致（uvicorn 取消任务时生成器收到的正是 CancelledError），
  且无竞态、可以确定性复现。
"""

from __future__ import annotations

import asyncio
from typing import Any

import httpx
import pytest

from conftest import GOOD_TICKET, SESSION_ID, open_stream, parse_frames

from app.frames import delta, done
from app.main import ChatBody, FALLBACK_TEXT, chat_stream
from app.langfuse_report import TRACE_ID_SHAPE


class _BoomGraph:
    """图崩溃的替身：节点里未捕获的异常沿 `ainvoke` 直接向上抛（修复前这一发会变成 HTTP 500）。"""

    async def ainvoke(self, state: dict, config: dict | None = None) -> dict[str, Any]:
        raise RuntimeError("simulated node crash")


class _OkGraph:
    """正向对照替身：与 `_BoomGraph` 同一套调用方式，只是返回合法的图输出。"""

    async def ainvoke(self, state: dict, config: dict | None = None) -> dict[str, Any]:
        return {"replies": [["llm", {"text": "本轮依据"}]], "intent": "CHITCHAT",
                "intent_rule": "default", "agent_path": ["classify", "chitchat"]}


class _PlainGraph:
    """零生成替身：只返回现成帧（追问、政策原文那一类），`wants_llm=False` 时走 plain_stream。"""

    async def ainvoke(self, state: dict, config: dict | None = None) -> dict[str, Any]:
        return {"replies": [["verbatim", {"text": "政策原文"}], ["verbatim", {"text": "第二条"}]],
                "intent": "POLICY", "intent_rule": "policy-shipping", "finish_reason": "stop"}


class _SpyClient:
    """Langfuse 替身：记下 `start_observation` 与 `update` 收到的参数，供断言检查。"""

    def __init__(self) -> None:
        self.calls: list[dict] = []
        self.updated: list[dict] = []

    def start_observation(self, **kwargs):
        self.calls.append(kwargs)
        outer = self

        class _Span:
            trace_id = (kwargs.get("trace_context") or {}).get("trace_id")

            def update(self, **kw):
                outer.updated.append(kw)

            def end(self, **kw):
                pass

        return _Span()


def _request(app, *, ticket: str | None = GOOD_TICKET):
    """真 `chat_stream` 端点函数要的东西只有三样：`app.state`、票头、请求体。
    直接构造 scope 比过 FastAPI 路由更贴近"单元"，且能拿到 `body_iterator` 做中断注入。"""
    from starlette.requests import Request

    headers = [(b"content-type", b"application/json")]
    if ticket:
        headers.append((b"x-ai-ticket", ticket.encode()))
    return Request({"type": "http", "method": "POST", "path": "/chat/stream",
                    "headers": headers, "query_string": b"", "app": app})


async def test_1_graph_crash_degrades_instead_of_500(build_app):
    """本文件的核心：图崩溃时返回 200 + X-AI-Fallback + delta(话术) + done(finishReason=fallback)，而不是 500。"""
    app = build_app()
    app.state.cs_graph = _BoomGraph()
    status, headers, body = await open_stream(app)
    assert status == 200, f"图崩不许 500：{status} {body[:200]}"
    assert headers.get("x-ai-fallback") == "true"
    frames = parse_frames(body)
    assert [name for name, _ in frames] == ["delta", "done"]
    assert frames[0][1]["text"] == FALLBACK_TEXT
    assert frames[1][1]["finishReason"] == "fallback"
    assert frames[1][1]["aiFallback"] is True
    assert TRACE_ID_SHAPE.match(frames[1][1]["traceId"])


async def test_2_positive_control_same_mechanism_normal_shape(build_app):
    """正向对照：同一套替身机制下，图正常时输出正常形状；若替身路由本身坏了，这一条会先失败，
    说明后面的降级断言不是恒真。"""
    app = build_app()
    app.state.cs_graph = _OkGraph()
    status, headers, body = await open_stream(app)
    assert status == 200
    assert "x-ai-fallback" not in {k.lower() for k in headers}, "正常轮不许带降级头"
    frames = parse_frames(body)
    assert frames[-1][1]["finishReason"] == "stop"
    assert frames[-1][1]["aiFallback"] is False


async def test_3_crash_reports_graph_error_trace(build_app):
    """运维面：崩溃的那一轮也要留下 trace，metadata 里 `finishReason=graph-error` 可供筛选。"""
    app = build_app()
    app.state.cs_graph = _BoomGraph()
    spy = _SpyClient()
    app.state.langfuse = spy
    status, headers, body = await open_stream(app)
    assert status == 200, body[:200]
    assert len(spy.calls) == 1, "崩的那轮不许从观测面上消失"
    meta = spy.updated[0]["metadata"]
    assert meta["finishReason"] == "graph-error"
    assert meta["aiFallback"] is True
    assert "RuntimeError" in meta["error"]
    trace_in_frame = parse_frames(body)[-1][1]["traceId"]
    assert spy.calls[0]["trace_context"]["trace_id"] == trace_in_frame, "关联键必须仍是同一条"


async def test_4_zero_generation_full_read_reports_once(build_app):
    """正向对照：零生成的一轮正常读完，只记一笔账——frames 等于实际发出的 3 帧，disconnected=False。"""
    app = build_app()
    app.state.cs_graph = _PlainGraph()
    spy = _SpyClient()
    app.state.langfuse = spy
    status, headers, body = await open_stream(app)
    assert status == 200
    assert [name for name, _ in parse_frames(body)] == ["delta", "delta", "done"]
    assert len(spy.calls) == 1
    meta = spy.updated[0]["metadata"]
    assert meta["frames"] == 3 and meta["disconnected"] is False
    assert "usage" in meta and meta["usage"] == {}, "零生成不许报 usage（上一轮的 token 会串账）"


async def test_5_zero_generation_interrupted_still_reports(build_app):
    """零生成那一支中途被掐断时也要留一笔：原来只在正常走完时才上报，
    客户端拿完追问帧就关页的话，这一轮会在 trace 里整条消失。"""
    app = build_app()
    app.state.cs_graph = _PlainGraph()
    spy = _SpyClient()
    app.state.langfuse = spy
    body_model = ChatBody.model_construct(content="你好呀", session_id=SESSION_ID)
    resp = await chat_stream(_request(app), body_model)
    agen = resp.body_iterator
    await agen.__anext__()                       # 第一帧已发出，客户端此刻走人
    with pytest.raises(asyncio.CancelledError):  # 在挂起点抛入 CancelledError，与生产取消行为一致
        await agen.athrow(asyncio.CancelledError)
    assert len(spy.calls) == 1, "中断的轮次不许在观测面上消失"
    meta = spy.updated[0]["metadata"]
    assert meta["disconnected"] is True
    assert meta["frames"] == 1, "报的是**已发出**的帧数，不是计划的帧数"


async def test_6_degraded_headers_agree_with_done_frame(build_app):
    """头/帧一致性：图自己标记了降级时，响应头 `X-AI-Fallback` 与 `done.aiFallback` 必须同为真，两处语义相同。"""
    app = build_app()

    class _DegradedGraph:
        async def ainvoke(self, state: dict, config: dict | None = None) -> dict[str, Any]:
            return {"replies": [["verbatim", {"text": "帮助中心没找到"}]],
                    "degraded": True, "finish_reason": "policy-channel-unavailable"}

    app.state.cs_graph = _DegradedGraph()
    status, headers, body = await open_stream(app)
    assert status == 200
    assert headers.get("x-ai-fallback") == "true"
    last = parse_frames(body)[-1]
    assert last[0] == "done" and last[1]["aiFallback"] is True
    assert last[1]["finishReason"] == "policy-channel-unavailable"


async def test_8_degraded_turn_records_why_it_degraded(build_app, monkeypatch):
    """`turn-degraded` 这一笔账必须带上降级的原因。

    修复前，账本里「精排服务坏了（http-429）」与「精排压根没装」长得一模一样（都只有 `degraded=True`）。
    修复分两半：图把 `rerank-<reason>` 写进 sink（实现见 `agents/cs.py`，由 `test_cs_graph` 直驱
    shop 节点覆盖），记账点把它落成账本的 `degradedReason` 字段——本条盯着记账调用本身，
    不依赖真实账本文件在临时目录里的写入时机。

    正向对照：同一笔上既有的 `finishReason` 仍在，证明这一笔确实是这条流路写的。
    """
    from app.problem_ledger import PROBLEMS

    seen: list[tuple[str, dict]] = []
    monkeypatch.setattr(PROBLEMS, "record", lambda kind, **kw: seen.append((kind, kw)) or True)

    class _SinkWritingGraph:
        """替身图：只做与生产图相关的那一件事——把降级原因写进 sink；落账 `degradedReason` 是 main 的职责。"""

        async def ainvoke(self, state: dict, config: dict | None = None) -> dict[str, Any]:
            (config or {}).get("configurable", {}).get("sink", {})["degraded_reason"] = "rerank-http-429"
            return {"replies": [["verbatim", {"text": "挑了几款"}]],
                    "degraded": True, "finish_reason": "recommend"}

    app = build_app()
    app.state.cs_graph = _SinkWritingGraph()
    status, headers, body = await open_stream(app)
    assert status == 200 and headers.get("x-ai-fallback") == "true"

    rows = [kw for kind, kw in seen if kind == "turn-degraded"]
    assert len(rows) == 1, f"这一轮恰好一笔 turn-degraded，实得 {len(rows)}（{ [k for k, _ in seen] }）"
    assert rows[0].get("degradedReason") == "rerank-http-429", "⑤#2 的靶子：降级原因必须落账"
    assert rows[0].get("finishReason") == "recommend", "阳性对照：同一笔上的既有字段仍在"


def test_7_frame_encoders_shape_guard():
    """钉住帧编码器的输出形状：降级链的两帧都从这里出，字段形状一变前端就会静默丢帧。"""
    import json

    d = json.loads(delta("x").split("data:", 1)[1].strip())
    assert set(d) == {"text"}
    dn = json.loads(done("fallback", True, "a" * 32).split("data:", 1)[1].strip())
    assert set(dn) == {"finishReason", "aiFallback", "traceId"}


if __name__ == "__main__":                     # noqa: 仅用于手工单独运行本文件
    raise SystemExit(pytest.main([__file__, "-q"]))
