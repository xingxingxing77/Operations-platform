"""pytest 夹具：不连 Nacos、不连 mall-portal、不打真模型，也能把这几格的判据点着。

三个接缝都在启动期注入：
- `load_settings` → 假 Settings（判据⑥⑦里「三键缺一就起不来」有一条**真 Nacos** 的读数，走 E2E，不在本文件）
- `app.state.http` → `httpx.MockTransport` 扮 mall-portal 的 `/internal/ai/ticket/verify`
- `LlmStream.stream_text` → 脚本化的 token 序列

刻意走真实的 `ticket.verify_ticket()` 与真实的 `main.chat_stream()`，只把最外层 IO 换掉：
直接调函数就测不到「状态码 / 响应头 / 帧序」这三件本批判据真正要的东西。
"""

from __future__ import annotations

import json
from collections.abc import AsyncIterator

import httpx
import pytest

from app import main as app_main
from app.config import Settings

INTERNAL_TOKEN = "pytest-internal-token"
LLM_KEY = "pytest-llm-key-0123456789"
GOOD_TICKET = "pytest-ticket"
SESSION_ID = "pytest-session"


def make_settings() -> Settings:
    return Settings(
        llm_base_url="http://llm.invalid/v1",
        llm_model="pytest-model",
        llm_api_key=LLM_KEY,
        internal_token=INTERNAL_TOKEN,
        portal_base_url="http://portal.invalid",
    )


@pytest.fixture(scope="session")
def ledger_guard_dir(tmp_path_factory):
    return tmp_path_factory.mktemp("problems-ledger-guard")


@pytest.fixture(autouse=True)
def ledger_never_writes_the_operator_file(ledger_guard_dir):
    """🔴 批211（活体枪现证的污染）：**任何判据都不许写运维账本那份真文件** `mall-ai/data/problems.jsonl`。

    为什么要在 conftest 兜：`test_problem_ledger.py` 自己那枚 `ledger` 夹具是**函数级**的，
    只护得住它自己的 9 条；而 `test_graph_fallback.py` 那批走真流路时会 `PROBLEMS.record(...)`
    却没有任何重定向 ⇒ 假轮次直接落进运维要看的那份文件（本批活体检视时现读到 **10 行**
    `content=你好呀` / `error=RuntimeError: simulated node crash`，`jobs/harvest_cases` 会把它们收成评估草案）。
    ⇒ 会话级目录 + **函数级 autouse** 逐次把路径指过去（`ledger` 夹具在同作用域里被显式请求，
    仍然优先于本夹具 ⇒ 它那几条自管的 tmp 不受影响）。teardown ⛔ 不还原成 `DEFAULT_PATH`
    （还原 = 又把运维文件打开一次），下一枚用例由本夹具重新覆盖。
    """
    from app.problem_ledger import DEFAULT_MAX_BYTES, PROBLEMS

    PROBLEMS.configure(path=ledger_guard_dir / "problems.jsonl", max_bytes=DEFAULT_MAX_BYTES)
    yield PROBLEMS


def portal_transport(*, valid: bool = True, expired: bool = False, member_id: int = 997_611,
                     session_id: str = SESSION_ID, unreachable: bool = False,
                     scope: tuple[str, ...] = ("chat",)) -> httpx.MockTransport:
    def handler(request: httpx.Request) -> httpx.Response:
        if unreachable:
            raise httpx.ConnectError("portal down", request=request)
        assert request.url.path == "/internal/ai/ticket/verify"
        assert request.headers.get("x-mall-internal-token") == INTERNAL_TOKEN
        ticket = json.loads(request.content).get("ticket")
        if not valid or not ticket:
            return httpx.Response(200, json={"code": 200, "data": {"valid": False, "expired": expired,
                                                                   "memberId": None, "sessionId": None,
                                                                   "scope": None, "expiresIn": 0}})
        return httpx.Response(200, json={"code": 200, "data": {"valid": True, "expired": False,
                                                               "memberId": member_id, "sessionId": session_id,
                                                               "scope": list(scope), "expiresIn": 299}})

    return httpx.MockTransport(handler)


def install_llm(monkeypatch, pieces: tuple[str, ...] = ("你", "好", "，我是 AI 助手"),
                fail_at_start: bool = False, usage: dict | None = None) -> None:
    """把 `stream_text` 换成脚本化输出；`fail_at_start=True` 用来量「首 token 就失败」那一档降级。"""

    # 🔴 签名必须与 `LlmStream.stream_text(messages, max_tokens=None)` 一致：
    # FA3 的洞察会带 max_tokens 调它，少这个形参会让「生成成功」那一档静默走成降级（本轮先红后修）。
    async def fake_stream(self, messages, max_tokens=None) -> AsyncIterator[str]:
        if fail_at_start:
            raise RuntimeError("simulated upstream failure")
        for piece in pieces:
            yield piece
        # M7 成本分账的判据要它：**给**才设（缺省仍不设 ⇒ 既有用例的"没有 usage"那一档不受影响）
        if usage is not None:
            self.last_usage = usage

    monkeypatch.setattr(app_main.LlmStream, "stream_text", fake_stream)


@pytest.fixture
def build_app(monkeypatch):
    def _build(*, valid: bool = True, expired: bool = False, unreachable: bool = False,
               pieces: tuple[str, ...] = ("你", "好", "，我是 AI 助手"), fail_at_start: bool = False,
               scope: tuple[str, ...] = ("chat",), member_id: int = 997_611,
               usage: dict | None = None, session_id: str = SESSION_ID,
               member_rpm: int = 0):
        monkeypatch.setattr(app_main, "load_settings", lambda: make_settings())
        install_llm(monkeypatch, pieces=pieces, fail_at_start=fail_at_start, usage=usage)
        settings = make_settings()
        app_main.app.state.settings = settings
        # 批255 会员级请求闸：夹具不走 lifespan ⇒ 必须同形装上（缺省 **0 = 关**，
        # 所以既有那批用例的行为逐字不变；要量限流的那几条显式传 member_rpm=N）。
        app_main.app.state.member_limiter = app_main.MemberRateLimiter(
            max_requests=member_rpm, window_seconds=settings.rate_limit_window_seconds)
        # 批256 checkpoint 保留期：夹具不走 lifespan ⇒ 同形挂上。🔴 缺省 **0 = 关**，
        # 且 `checkpoint_saver=None` ⇒ 任何端点判据都不会真的删到数据（真删那一档在
        # `test_checkpoint_retention.py` 里用临时文件直接喂 `purge()`，不经 HTTP）。
        app_main.app.state.checkpoint_saver = None
        app_main.app.state.retention = app_main.CheckpointRetention(days=0)
        app_main.app.state.llm = app_main.LlmStream(settings)
        # 🔴 D75 裁决一：装配处有**两枚**客户端（chat 走默认重试 / 旁路生成走 max_retries=0），
        #    夹具与 lifespan 同形 —— 少这一行，`/retrieval/insight` 与 `/analysis/comment` 会 AttributeError。
        app_main.app.state.llm_no_retry = app_main.LlmStream(settings, max_retries=0)
        # FA3：洞察生成器与 lifespan 里同形（夹具不走 lifespan，少这一行 /retrieval/insight 会 AttributeError）
        # A5：分析器（同样与 lifespan 同形；两者都用**快失败**那一枚）
        app_main.app.state.analyzer = app_main.CommentAnalyzer(
            app_main.app.state.llm_no_retry, max_tokens=settings.analysis_max_tokens,
            timeout_seconds=settings.analysis_timeout_seconds)
        app_main.app.state.insight = app_main.InsightWriter(
            app_main.app.state.llm_no_retry, max_tokens=settings.insight_max_tokens,
            timeout_seconds=settings.insight_timeout_seconds)
        # 批169 A5「摘要」：生成器 + 缓存都与 lifespan 同形（夹具不走 lifespan，少了这两行 /analysis/summary 会 AttributeError）
        app_main.app.state.summary = app_main.ProductSummaryWriter(
            app_main.app.state.llm_no_retry, max_tokens=settings.summary_max_tokens,
            timeout_seconds=settings.summary_timeout_seconds, min_comments=settings.summary_min_comments)
        app_main.app.state.summary_cache = app_main.QueryCache(ttl_seconds=settings.summary_cache_ttl_seconds)
        # A2.2 L2：同样与 lifespan 同形 —— D75 之后它也该拿**快失败**那一枚（判据② 要断装配归属）
        app_main.app.state.l2 = app_main.CloudListwiseReranker(app_main.app.state.llm_no_retry)
        # A6.1：Text-to-SQL 规划器（与 lifespan 同形 —— 夹具不走 lifespan，少了它 /text2sql/query 会 AttributeError）
        app_main.app.state.text2sql = app_main.Text2SqlPlanner(app_main.app.state.llm_no_retry)
        # 批259 A5「回复建议」：与 lifespan 同形（夹具不走 lifespan，少了这行 /analysis/reply-suggestion 会 AttributeError）
        app_main.app.state.suggester = app_main.ReplySuggester(
            app_main.app.state.llm_no_retry, max_tokens=settings.analysis_max_tokens,
            timeout_seconds=settings.analysis_timeout_seconds)
        # 批73 A3：客服图（同样与 lifespan 同形 —— 夹具不走 lifespan，少这一行 /chat/stream 会 AttributeError）。
        # java/search 传 None：夹具里的话术走 PRODUCT 分支 ⇒ 依据为空 ⇒ **仍是"纯 LLM 流"那条路**，
        # 批66/FA2 那几条「真流式」判据的形状因此逐字不变。不传 checkpointer ⇒ 不落盘、不碰 SQLite。
        # A6.2（批77）：营销建议链 —— 与 lifespan 同形，少了它 /chat/stream 走营销意图会 AttributeError
        app_main.app.state.marketing = app_main.MarketingPlanner(app_main.app.state.llm_no_retry)
        app_main.app.state.cs_graph = app_main.build_graph(
            None, None, marketing=app_main.app.state.marketing)
        app_main.app.state.http = httpx.AsyncClient(
            transport=portal_transport(valid=valid, expired=expired, unreachable=unreachable,
                                       scope=scope, member_id=member_id))
        return app_main.app

    return _build


async def open_stream(app: object, *, ticket: str | None = GOOD_TICKET,
                      content: str = "你好呀",
                      session_id: str | None = SESSION_ID,
                      resume: str | None = None) -> tuple[int, dict, str]:
    """真走 ASGI 一次，返回 (status, headers, 全文)。全文是原始 SSE 文本，不做任何预处理。

    批258 加了 `resume` 一枚（续答通道）：它进 body 的 `resume` 字段，⛔ 与 content 不同 ——
    content 是这一轮用户说的话（要过规则表分类），resume 是对**上一轮追问**的结构化答复（直接进槽位）。

    🔴 默认话术从「推荐一副 500 元以内的耳机」改成**中性一句**（批74）：那句现在会被对话图
    正确路由到 A4 的导购分支（抽槽位 → 追问 / 出卡片），于是不再走"纯 LLM 流"——
    那正是新行为，不是回归。本文件的判据是**SSE 帧形状**（delta×N + done、降级位、threadId），
    要它保持可断言，夹具就用一句不触发任何子节点的闲聊；A4 导购另在 `tests/test_cs_graph.py` 判。
    """
    headers = {"content-type": "application/json"}
    if ticket:
        headers["X-AI-Ticket"] = ticket
    payload: dict[str, object] = {"content": content}
    if session_id is not None:
        payload["sessionId"] = session_id
    if resume is not None:
        payload["resume"] = resume
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://ai.invalid") as c:
        async with c.stream("POST", "/chat/stream", headers=headers, json=payload) as resp:
            body = ""
            async for chunk in resp.aiter_bytes():
                body += chunk.decode("utf-8", errors="replace")
            return resp.status_code, dict(resp.headers), body


def parse_frames(raw: str) -> list[tuple[str, dict]]:
    """按前端 `ai-sse.ts` 的口径切帧：帧之间空行分隔，帧内 `event:` + `data:` 两行。"""
    out: list[tuple[str, dict]] = []
    for block in raw.split("\n\n"):
        block = block.strip("\n")
        if not block:
            continue
        name = data = None
        for line in block.split("\n"):
            if line.startswith("event:"):
                name = line[len("event:"):].strip()
            elif line.startswith("data:"):
                data = line[len("data:"):].strip()
        if name and data:
            out.append((name, json.loads(data)))
    return out
