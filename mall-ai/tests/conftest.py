"""pytest 夹具：不连 Nacos、不连 mall-portal、不打真模型，也能把这几组测试点着。

三个接缝都在启动期注入：
- `load_settings` → 假 Settings（生产配置来自 Nacos，测试不真连；"三个必填键缺一就起不来"
  的场景属于端到端验证，不在本文件）
- `app.state.http` → `httpx.MockTransport` 模拟 mall-portal 的 `/internal/ai/ticket/verify`
- `LlmStream.stream_text` → 脚本化的 token 序列

刻意走真实的 `ticket.verify_ticket()` 与真实的 `main.chat_stream()`，只把最外层 IO 换掉：
直接调函数就测不到这些用例真正断言的三件事——状态码、响应头、帧序。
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
    """构造一份最小可用配置：域名都指向 .invalid，保证任何真网络请求都不可能发出。"""
    return Settings(
        llm_base_url="http://llm.invalid/v1",
        llm_model="pytest-model",
        llm_api_key=LLM_KEY,
        internal_token=INTERNAL_TOKEN,
        portal_base_url="http://portal.invalid",
    )


@pytest.fixture(scope="session")
def ledger_guard_dir(tmp_path_factory):
    """会话级临时目录，专供下面这个夹具重定向问题记录文件用。"""
    return tmp_path_factory.mktemp("problems-ledger-guard")


@pytest.fixture(autouse=True)
def ledger_never_writes_the_operator_file(ledger_guard_dir):
    """自动生效的保护：任何用例都不许写运维问题记录的真文件 `mall-ai/data/problems.jsonl`。

    为什么兜底放在 conftest：`test_problem_ledger.py` 自带的 `ledger` 夹具是函数级的，
    只护得住它自己的用例；而走真实对话流程的用例会直接调 `PROBLEMS.record(...)`，
    测试内容就落进了运维要看的文件里，后续 `jobs/harvest_cases` 还会把它们收编成评估草案。
    ⇒ 本夹具在每条用例前把问题记录的写入路径指到会话级临时目录（`ledger` 夹具在同一作用域
    被显式请求时仍然优先 ⇒ 那些自管临时目录的用例不受影响）。teardown 不还原成 `DEFAULT_PATH`
    （还原等于又把运维文件打开一次），下一条用例由本夹具重新覆盖。
    """
    from app.problem_ledger import DEFAULT_MAX_BYTES, PROBLEMS

    PROBLEMS.configure(path=ledger_guard_dir / "problems.jsonl", max_bytes=DEFAULT_MAX_BYTES)
    yield PROBLEMS


def portal_transport(*, valid: bool = True, expired: bool = False, member_id: int = 997_611,
                     session_id: str = SESSION_ID, unreachable: bool = False,
                     scope: tuple[str, ...] = ("chat",)) -> httpx.MockTransport:
    """模拟 mall-portal 的票据校验接口 `/internal/ai/ticket/verify`。

    各参数对应被模拟的服务端行为：valid/expired/member_id/scope 控制校验结果，
    unreachable 模拟门户服务连不上（连接错误）。处理器会断言请求路径与内部令牌头
    `x-mall-internal-token` 正确，请求真发错了会当场失败。
    """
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
    """把 `stream_text` 换成脚本化输出；`fail_at_start=True` 模拟"首 token 就失败"的降级场景。"""

    # 签名必须与 `LlmStream.stream_text(messages, max_tokens=None)` 一致：
    # 洞察生成等调用方会带 max_tokens 调它，缺这个形参会让调用抛 TypeError，
    # "生成成功"那一档就被静默当成降级处理。
    async def fake_stream(self, messages, max_tokens=None) -> AsyncIterator[str]:
        if fail_at_start:
            raise RuntimeError("simulated upstream failure")
        for piece in pieces:
            yield piece
        # 成本分摊的测试需要 usage：只有调用方传了才设置（不传时既有用例"没有 usage"的行为不变）
        if usage is not None:
            self.last_usage = usage

    monkeypatch.setattr(app_main.LlmStream, "stream_text", fake_stream)


@pytest.fixture
def build_app(monkeypatch):
    """工厂夹具：装配一枚可直接发请求的应用。

    测试不走 lifespan 启动流程，这里按与 lifespan 完全相同的形状挂满 `app.state` 成员，
    只把外部 IO（Nacos 配置、门户票据校验、大模型流、会员限流等）换成可控的替身。
    少挂任何一件，对应端点的用例都会以 AttributeError 失败而不是业务断言失败。
    """
    def _build(*, valid: bool = True, expired: bool = False, unreachable: bool = False,
               pieces: tuple[str, ...] = ("你", "好", "，我是 AI 助手"), fail_at_start: bool = False,
               scope: tuple[str, ...] = ("chat",), member_id: int = 997_611,
               usage: dict | None = None, session_id: str = SESSION_ID,
               member_rpm: int = 0):
        monkeypatch.setattr(app_main, "load_settings", lambda: make_settings())
        install_llm(monkeypatch, pieces=pieces, fail_at_start=fail_at_start, usage=usage)
        settings = make_settings()
        app_main.app.state.settings = settings
        # 会员级请求限流：夹具不走 lifespan ⇒ 必须与生产同形装上（缺省 0 = 不限流，
        # 所以既有用例的行为逐字不变；要测限流的用例显式传 member_rpm=N）。
        app_main.app.state.member_limiter = app_main.MemberRateLimiter(
            max_requests=member_rpm, window_seconds=settings.rate_limit_window_seconds)
        # checkpoint 保留期清理：夹具不走 lifespan ⇒ 同形挂上。缺省 0 = 关闭，
        # 且 `checkpoint_saver=None` ⇒ 任何端点测试都不会真删数据（真删除的场景在
        # `test_checkpoint_retention.py` 里用临时文件直接喂 `purge()`，不经 HTTP）。
        app_main.app.state.checkpoint_saver = None
        app_main.app.state.retention = app_main.CheckpointRetention(days=0)
        app_main.app.state.llm = app_main.LlmStream(settings)
        # 装配处有两枚 LLM 客户端：对话流用默认重试的，旁路生成用 max_retries=0（快失败）的；
        #    夹具与 lifespan 同形 —— 少这一行，`/retrieval/insight` 与 `/analysis/comment` 会 AttributeError。
        app_main.app.state.llm_no_retry = app_main.LlmStream(settings, max_retries=0, disable_thinking=True)
        # ↑ 与 main.lifespan 同形：诊断臂关思考（2026-10-26 推理耗尽 1200 的修复）
        # 洞察生成器与 lifespan 同形（夹具不走 lifespan，少这一行 /retrieval/insight 会 AttributeError）；
        # 评价分析器同样与 lifespan 同形。两者都用快失败那一枚客户端：旁路生成慢或不成功
        # 不影响主流程，宁可立刻降级也不让用户等重试。
        app_main.app.state.analyzer = app_main.CommentAnalyzer(
            app_main.app.state.llm_no_retry, max_tokens=settings.analysis_max_tokens,
            timeout_seconds=settings.analysis_timeout_seconds)
        app_main.app.state.insight = app_main.InsightWriter(
            app_main.app.state.llm_no_retry, max_tokens=settings.insight_max_tokens,
            timeout_seconds=settings.insight_timeout_seconds)
        # 商品摘要：生成器 + 缓存都与 lifespan 同形（夹具不走 lifespan，少了这两行 /analysis/summary 会 AttributeError）
        app_main.app.state.summary = app_main.ProductSummaryWriter(
            app_main.app.state.llm_no_retry, max_tokens=settings.summary_max_tokens,
            timeout_seconds=settings.summary_timeout_seconds, min_comments=settings.summary_min_comments)
        app_main.app.state.summary_cache = app_main.QueryCache(ttl_seconds=settings.summary_cache_ttl_seconds)
        # L2 精排（listwise 重排器）也与 lifespan 同形，用同一枚快失败客户端（测试会断言这一装配归属）
        app_main.app.state.l2 = app_main.CloudListwiseReranker(app_main.app.state.llm_no_retry)
        # Text-to-SQL 规划器（与 lifespan 同形 —— 夹具不走 lifespan，少了它 /text2sql/query 会 AttributeError）
        app_main.app.state.text2sql = app_main.Text2SqlPlanner(app_main.app.state.llm_no_retry)
        # 回复建议生成器：与 lifespan 同形（夹具不走 lifespan，少了这行 /analysis/reply-suggestion 会 AttributeError）
        app_main.app.state.suggester = app_main.ReplySuggester(
            app_main.app.state.llm_no_retry, max_tokens=settings.analysis_max_tokens,
            timeout_seconds=settings.analysis_timeout_seconds)
        # 客服对话图（同样与 lifespan 同形 —— 夹具不走 lifespan，少这一行 /chat/stream 会 AttributeError）。
        # java/search 传 None：测试话术走 PRODUCT 分支 ⇒ 依据为空 ⇒ 返回路径仍是"纯 LLM 流"，
        # SSE 帧形状的断言因此逐字不变。不传 checkpointer ⇒ 不写快照、不碰 SQLite。
        # 营销建议链：与 lifespan 同形（夹具不走 lifespan，少了它 /chat/stream 命中营销意图会 AttributeError）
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
    """真走一次 ASGI，返回 (status, headers, 全文)。全文是原始 SSE 文本，不做任何预处理。

    `resume` 是续答通道：它进 body 的 `resume` 字段，与 content 含义不同——
    content 是这一轮用户说的话（要过规则表分类），resume 是对上一轮追问的结构化答复（直接进槽位）。

    默认话术用一句中性问候，而不是具体的购物请求："推荐 500 元以内的耳机"这类句子会被
    对话图正确路由到导购分支（抽槽位、追问或出卡片），不再走"纯 LLM 流"——这是预期行为，
    不是回归。本文件的断言对象是 SSE 帧形状（delta×N + done、降级位、threadId），
    要让它保持可断言，夹具就用一句不触发任何子节点的闲聊；导购分支另外在
    `tests/test_cs_graph.py` 里断言。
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
    """按前端 `ai-sse.ts` 的同一套规则切帧：帧之间空行分隔，帧内 `event:` + `data:` 两行。"""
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
