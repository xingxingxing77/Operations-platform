"""批205 判据：对话图里未捕异常的**统一降级出口** + 零生成分支的断连留痕。

背景（本轮审计结论，落进 `docs/api/ai.md` §3）：`/chat/stream` 的上游（票/权限）、下游
（首 token、流中途）各有兜底，唯独 `state.cs_graph.ainvoke` 这一段**没有出口**——node 里
未捕的异常会裸穿成 HTTP 500，推翻 A1 验收原文「下游不可用 ⇒ HTTP 200，不是 500」。
修法 = 图调用 + 计划消化段整体兜成既有降级形状（200 + `X-AI-Fallback` +
`delta(话术)` + `done(finishReason=fallback)`），运维面 ERROR 日志 + trace metadata
`finishReason=graph-error` 留痕。

⛔ 口径三条：
- `finishReason` 对外仍是既有契约值 **fallback**（B-F6 一等公民，前端零改动）；
  "graph-error" 只活在日志与 trace metadata 里 —— 前端契约一个字不动。
- 不接成全局 catch-all：404/405/400 的语义仍归 FastAPI（与 Java 侧
  `GlobalExceptionHandler` 同一条裁决，见 `docs/backend/observability.md` §6）。
- 中断驱动用 `agen.athrow(asyncio.CancelledError)`：在挂起点抛入 —— 正是探针⑥现证的
  生产通道（uvicorn 取消任务 ⇒ CancelledError 进入生成器），且无竞态、可确定性复现。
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
    """图崩了的替身：node 里未捕异常沿 `ainvoke` 裸穿（修复前 = HTTP 500 的那一发）。"""

    async def ainvoke(self, state: dict, config: dict | None = None) -> dict[str, Any]:
        raise RuntimeError("simulated node crash")


class _OkGraph:
    """阳性对照替身：与 `_BoomGraph` 同一套调用方式，只是返回**合法**的图输出。"""

    async def ainvoke(self, state: dict, config: dict | None = None) -> dict[str, Any]:
        return {"replies": [["llm", {"text": "本轮依据"}]], "intent": "CHITCHAT",
                "intent_rule": "default", "agent_path": ["classify", "chitchat"]}


class _PlainGraph:
    """零生成替身：只回现成帧（追问/政策原文那一族），`wants_llm=False` ⇒ 走 plain_stream。"""

    async def ainvoke(self, state: dict, config: dict | None = None) -> dict[str, Any]:
        return {"replies": [["verbatim", {"text": "政策原文"}], ["verbatim", {"text": "第二条"}]],
                "intent": "POLICY", "intent_rule": "policy-shipping", "finish_reason": "stop"}


class _SpyClient:
    """Langfuse 替身（同 `test_langfuse_report.py` 的 RecordingClient，本地最小版）。"""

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
    """判据①（主格）：图崩 ⇒ **200 + X-AI-Fallback + delta(话术) + done(fallback)**，不是 500。"""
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
    """阳性对照：同一套替身机制，图正常 ⇒ 正常形状（防"断言恒真"——stub 路由本身坏了的话这格先红）。"""
    app = build_app()
    app.state.cs_graph = _OkGraph()
    status, headers, body = await open_stream(app)
    assert status == 200
    assert "x-ai-fallback" not in {k.lower() for k in headers}, "正常轮不许带降级头"
    frames = parse_frames(body)
    assert frames[-1][1]["finishReason"] == "stop"
    assert frames[-1][1]["aiFallback"] is False


async def test_3_crash_reports_graph_error_trace(build_app):
    """判据②（运维面）：崩的那一轮也要落 trace，metadata 里 `finishReason=graph-error` 可筛。"""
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
    """判据③（阳性对照）：零生成整轮读完 ⇒ 恰一笔账，frames=2、disconnected=False。"""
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
    """判据④（本批补的洞）：零生成那一支**中途被掐**也要留一笔——原来只在正常走完才报，
    客户端拿完追问条就关页的话，这一轮在 trace 里整条消失。"""
    app = build_app()
    app.state.cs_graph = _PlainGraph()
    spy = _SpyClient()
    app.state.langfuse = spy
    body_model = ChatBody.model_construct(content="你好呀", session_id=SESSION_ID)
    resp = await chat_stream(_request(app), body_model)
    agen = resp.body_iterator
    await agen.__anext__()                       # 第一帧已发出，客户端此刻走人
    with pytest.raises(asyncio.CancelledError):  # 生产通道：在挂起点抛入（探针⑥ 同款）
        await agen.athrow(asyncio.CancelledError)
    assert len(spy.calls) == 1, "中断的轮次不许在观测面上消失"
    meta = spy.updated[0]["metadata"]
    assert meta["disconnected"] is True
    assert meta["frames"] == 1, "报的是**已发出**的帧数，不是计划的帧数"


async def test_6_degraded_headers_agree_with_done_frame(build_app):
    """判据⑤（头/帧一致性）：图自己标了降级 ⇒ 头里 X-AI-Fallback 与 done.aiFallback 同真（B-F6 两边同义）。"""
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
    """欠账批③（⑤#2）：`turn-degraded` 那一笔必须把**为什么降级**带上。

    改前账本里「精排坏了（http-429）」与「精排压根没装」长得一模一样（都只有 `degraded=True`）。
    本批两半：图把 `rerank-<reason>` 写进 sink（`agents/cs.py`，由 `test_cs_graph` 直驱 shop 节点钉），
    记账点把它落成账本字段（本判据钉 —— 用 spy 盯记账调用本身，⛔ 不依赖真实账本文件在夹具里的落盘时机）。

    阳性对照：同一笔上既有的 `finishReason` 仍在（证明这一笔确实是这条流路写的）。
    """
    from app.problem_ledger import PROBLEMS

    seen: list[tuple[str, dict]] = []
    monkeypatch.setattr(PROBLEMS, "record", lambda kind, **kw: seen.append((kind, kw)) or True)

    class _SinkWritingGraph:
        """替身图：它替生产图做唯一那件相关的事 —— 把降级原因**写进 sink**（main 只负责把它落账）。"""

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
    """钉住帧编码器形状（降级链两帧都从这出，形状漂一格前端就静默丢帧——B-F9）。"""
    import json

    d = json.loads(delta("x").split("data:", 1)[1].strip())
    assert set(d) == {"text"}
    dn = json.loads(done("fallback", True, "a" * 32).split("data:", 1)[1].strip())
    assert set(dn) == {"finishReason", "aiFallback", "traceId"}


if __name__ == "__main__":                     # noqa: 只给手工单跑用
    raise SystemExit(pytest.main([__file__, "-q"]))
