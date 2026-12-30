"""pytest 夹具：不连 Nacos、不连 mall-portal、不打真模型，也能把这几组测试点着。

三个接缝都在启动期注入：
- `load_settings` → 假 Settings（生产配置来自 Nacos，测试不真连；"三个必填键缺一就起不来"
  的场景属于端到端验证，不在本文件）
- `app.state.http` → `httpx.MockTransport` 模拟 mall-portal 的 `/internal/ai/ticket/verify`
- `LlmStream.stream_text` → 脚本化的 token 序列

刻意走真实的 `ticket.verify_ticket()` 与真实的各端点处理器，只把最外层 IO 换掉：
直接调函数就测不到这些用例真正断言的三件事——状态码、响应头、响应体形状。
（历史上这里还有 /chat/stream 的 SSE 助手 `open_stream`/`parse_frames`，已随对话链剔除。）
"""

from __future__ import annotations

import json

import httpx
import pytest

from app import main as app_main
from app.config import Settings
from app.rate_limit import MemberRateLimiter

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
    只护得住它自己的用例；其它用例若经由产品链触发 `PROBLEMS.record(...)`，
    测试内容就落进了运维要看的文件里。
    ⇒ 本夹具在每条用例前把问题记录的写入路径指到会话级临时目录（`ledger` 夹具在同一作用域
    被显式请求时仍然优先 ⇒ 那些自管临时目录的用例不受影响）。teardown 不还原成 `DEFAULT_PATH`
    （还原等于又把运维文件打开一次），下一条用例由本夹具重新覆盖。
    """
    from app.problem_ledger import DEFAULT_MAX_BYTES, PROBLEMS

    PROBLEMS.configure(path=ledger_guard_dir / "problems.jsonl", max_bytes=DEFAULT_MAX_BYTES)
    yield PROBLEMS


def portal_transport(*, valid: bool = True, expired: bool = False, member_id: int = 997_611,
                     session_id: str = SESSION_ID, unreachable: bool = False,
                     scope: tuple[str, ...] = ("search",)) -> httpx.MockTransport:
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
    async def fake_stream(self, messages, max_tokens=None):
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
               scope: tuple[str, ...] = ("search",), member_id: int = 997_611,
               usage: dict | None = None, session_id: str = SESSION_ID,
               member_rpm: int = 0):
        monkeypatch.setattr(app_main, "load_settings", lambda: make_settings())
        install_llm(monkeypatch, pieces=pieces, fail_at_start=fail_at_start, usage=usage)
        settings = make_settings()
        app_main.app.state.settings = settings
        # AG-P2：与 lifespan 同形挂上当前注册表（测试走真数据文件；不写真实目录）
        from app import ops_registry
        loaded = ops_registry.load_registry()
        app_main.app.state.ops_registry = loaded
        ops_registry.set_current_registry(loaded)
        # 会员级请求限流：夹具不走 lifespan ⇒ 必须与生产同形装上（缺省 0 = 不限流，
        # 所以既有用例的行为逐字不变；要测限流的用例显式传 member_rpm=N）。
        app_main.app.state.member_limiter = MemberRateLimiter(
            max_requests=member_rpm, window_seconds=settings.rate_limit_window_seconds)
        # 旁路生成统一用 max_retries=0（快失败）的那枚客户端：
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
        # Text-to-SQL 规划器（与 lifespan 同形 —— 夹具不走 lifespan，少了它 /text2sql/query 会 AttributeError）
        app_main.app.state.text2sql = app_main.Text2SqlPlanner(app_main.app.state.llm_no_retry)
        # 回复建议生成器：与 lifespan 同形（夹具不走 lifespan，少了这行 /analysis/reply-suggestion 会 AttributeError）
        app_main.app.state.suggester = app_main.ReplySuggester(
            app_main.app.state.llm_no_retry, max_tokens=settings.analysis_max_tokens,
            timeout_seconds=settings.analysis_timeout_seconds)
        app_main.app.state.http = httpx.AsyncClient(
            transport=portal_transport(valid=valid, expired=expired, unreachable=unreachable,
                                       scope=scope, member_id=member_id))
        return app_main.app

    return _build
