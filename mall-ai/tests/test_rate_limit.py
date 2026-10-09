"""批255 · 会员级请求闸的判据（`plan/04` §8 第 13 行那格真欠账）。

分工照 `test_insight.py` 那套：单元档量「建不建桶、滚不滚窗口、键是谁」，端点档量「状态码 / 响应头 /
配额到底被哪一发消耗」。🔴 最关键的是 R2（红的那一发零花费）与 R4（桶按会员不按会话）——
前者是「闸真的在钱前面」的唯一证据，后者钉的是 `AiTicketService.java:74` 那条一手事实
（每次发票换新 sessionId ⇒ 会话键等于免费重置配额）。

变异位（§6 第 2 条）：M1 摘掉 `if not decision.allowed` ⇒ R1/R2/R4/R10 一起红；
M2 把闸挪到 `ainvoke` 之后 ⇒ R2 红；M3 桶键换成 `grant.session_id` ⇒ R4 红；
M4 摘掉窗口滚动 ⇒ R5 红；M5 把 0 当"拦光" ⇒ R6 红；M6 把闸挪到票/权限之前 ⇒ R7 红；
M7 键换成常量 ⇒ R8 红；M8 摘掉 LRU 收敛 ⇒ R9 红；M9 把 429 包成 `200 + code` ⇒ R10 红。
"""

from __future__ import annotations

import httpx
import pytest

from app import main as app_main
from app.config import parse_config
from app.cost import LEDGER
from app.rate_limit import Decision, MemberRateLimiter
from conftest import GOOD_TICKET, SESSION_ID, make_settings, open_stream, portal_transport

GOOD_YAML = """
mall:
  ai:
    llm:
      base-url: https://api.stepfun.com/v1
      model: step-3.5-flash
    portal:
      base-url: http://127.0.0.1:8085
"""
ENV_OK = {"MALL_AI_LLM_API_KEY": "k", "MALL_AI_INTERNAL_TOKEN": "t"}


# ===== 单元档：闸本身 =====


def test_limiter_counts_within_window_then_rejects():
    limiter = MemberRateLimiter(max_requests=2, window_seconds=60.0, clock=lambda: 1000.0)
    assert limiter.try_acquire(7).allowed is True
    assert limiter.try_acquire(7).allowed is True
    third = limiter.try_acquire(7)
    assert third.allowed is False and third.reason == "member-rpm-limited"
    assert third.count == 2, "拒绝时要把窗口内已计数带出去（日志那一行的读数来源）"


def test_retry_after_is_always_positive():
    """`Retry-After` 不许算出 0 或负数 —— 那等于叫客户端立刻重打。"""
    limiter = MemberRateLimiter(max_requests=1, window_seconds=60.0, clock=lambda: 1000.0)
    limiter.try_acquire(7)
    assert limiter.try_acquire(7).retry_after_seconds > 0


def test_zero_means_off_and_creates_no_bucket():
    """M5 的靶：0 = 关闭（不是"拦光"），且关闭时一个桶都不建（匿名洪峰不许能把 Map 填满）。"""
    limiter = MemberRateLimiter(max_requests=0)
    for _ in range(30):
        assert limiter.try_acquire(1).allowed is True
    assert limiter.armed is False
    assert limiter.stats()["tracked_members"] == 0, "关闭时不许建桶"


def test_window_rolls_and_quota_comes_back():
    """M4 的靶：注入 clock 前进 61 s ⇒ 同一会员重新放行（固定窗口，与 `_roll_day` 同手法）。"""
    now = [1000.0]
    limiter = MemberRateLimiter(max_requests=1, window_seconds=60.0, clock=lambda: now[0])
    limiter.try_acquire(9)
    assert limiter.try_acquire(9).allowed is False
    now[0] += 61.0
    assert limiter.try_acquire(9).allowed is True


def test_buckets_are_per_member_not_one_global():
    """M7 的靶：会员 1 打满不许连坐会员 2，运营票（负号段）也自成一体。"""
    limiter = MemberRateLimiter(max_requests=1, window_seconds=60.0, clock=lambda: 500.0)
    limiter.try_acquire(1)
    assert limiter.try_acquire(1).allowed is False
    assert limiter.try_acquire(2).allowed is True
    assert limiter.try_acquire(-1).allowed is True, "运营票是负号段，必须自成一体（否则一个被拦的运营饿死别人）"


def test_lru_bound_drops_oldest_bucket():
    """M8 的靶：`max_tracked` 是真边界，不是注释里写着好看。"""
    now = [0.0]
    limiter = MemberRateLimiter(max_requests=5, window_seconds=60.0, max_tracked=8,
                                clock=lambda: now[0])
    for member in range(200):
        now[0] += 1.0                       # 每次前进一点，别让窗口滚动把桶洗掉
        limiter.try_acquire(member)
    assert len(limiter._buckets) <= 8
    assert limiter.stats()["tracked_members"] <= 8
    assert 199 in limiter._buckets, "丢的必须是最久没来过的那个，不是最近的"


def test_decision_is_frozen_and_machine_readable():
    got = Decision(allowed=False, reason="member-rpm-limited", retry_after_seconds=3, count=2)
    assert got.reason == "member-rpm-limited"
    with pytest.raises(Exception):
        got.count = 9      # type: ignore[misc]


# ===== 端点档：/chat/stream =====


async def test_chat_stream_returns_real_429_with_42901_and_retry_after(build_app):
    """M1 + M9 的靶：真 HTTP 429（⛔ 不是 200 + code，D18 保留原生码），码 = 42901。"""
    app = build_app(member_rpm=2)
    for _ in range(2):
        status, _, _ = await open_stream(app)
        assert status == 200
    status, headers, text = await open_stream(app)
    assert status == 429, f"第三发该被拦，实得 {status}"
    assert int(headers.get("retry-after", "0")) > 0
    assert headers.get("x-trace-id"), "这一族响应都要带 traceId（与 401/403 同口径）"
    assert '"code":42901' in text.replace(" ", ""), f"body 要能对着日志读，实得 {text[:120]}"


async def test_limited_turn_costs_zero_llm_calls(build_app, monkeypatch):
    """M2 的靶（这批最有牙的一条）：被拦的那一发**一次模型都不调**、账上一个字节都不涨。

    🔴 两条形状是修出来的，不是天生对的：
    ① 计数版 `stream_text` 必须在 `build_app()` **之后**再 patch —— 夹具里的 `install_llm` 也
       patch 同一个类属性，先 patch 会被它盖掉，于是 `calls` 恒空、这条断言**恒真**
       （§6.2 抓的就是"摘掉守卫照样绿"）；
    ② `before` 必须取在**放行那一轮之后** —— 放行轮本来就该记 1 次 chat，取在它前面会把
       正常记账读成"没花钱"。
    """
    app = build_app(member_rpm=1)
    calls: list[int] = []

    async def counting_stream(self, messages, max_tokens=None):
        calls.append(1)
        yield "好"

    monkeypatch.setattr(app_main.LlmStream, "stream_text", counting_stream)
    LEDGER.reset()
    assert (await open_stream(app))[0] == 200
    assert calls == [1], "计数 patch 必须真的生效（否则下面那条断言是恒真的）"
    before = LEDGER.snapshot()["chat"]["calls"]
    calls.clear()
    assert (await open_stream(app))[0] == 429
    assert calls == [], "红的那一发不许碰到模型"
    assert LEDGER.snapshot()["chat"]["calls"] == before, "被拦的轮次不进成本账"


async def test_within_limit_frame_shape_is_unchanged(build_app):
    """R3 阳性对照：限额内仍是 `delta×N + done` 那套帧序（R1/R2 不是恒真分支）。"""
    app = build_app(member_rpm=5)
    status, headers, text = await open_stream(app, content="你好呀")
    assert status == 200
    assert headers.get("content-type", "").startswith("text/event-stream")
    assert "event: done" in text


async def test_bucket_keys_on_member_across_two_different_tickets(build_app):
    """M3 的靶：同会员换一张票（新 sessionId）仍被拦 —— 这条钉的是发票就换 session 那个事实。"""
    app = build_app(member_rpm=1, session_id=SESSION_ID)
    assert (await open_stream(app))[0] == 200
    # 换一票：member 不变、session 变（真环境里 POST /ticket 每次都是这个形状）
    await app.state.http.aclose()
    app.state.http = httpx.AsyncClient(
        transport=portal_transport(member_id=997_611, session_id="brand-new-session"))
    status, _, _ = await open_stream(app, ticket="another-ticket", session_id="brand-new-session")
    assert status == 429, "按会话限流等于让人调一次换票就重置配额"


async def test_rejected_ticket_and_scope_denied_do_not_consume_quota(build_app):
    """M6 的靶：闸在票与权限**之后** ⇒ 坏票/缺 scope 都不进桶，配额留给真请求。"""
    app = build_app(member_rpm=1, valid=False)
    for _ in range(10):
        assert (await open_stream(app))[0] == 401
    assert app.state.member_limiter.stats()["tracked_members"] == 0, "未验身份的请求不许建桶"
    await app.state.http.aclose()
    app.state.http = httpx.AsyncClient(transport=portal_transport())
    assert (await open_stream(app))[0] == 200, "坏票那十发没消耗掉唯一的额度"

    # 另一半：403（有票但没 chat scope）同样不耗配额
    app2 = build_app(member_rpm=1, scope=("search",))
    assert (await open_stream(app2))[0] == 403
    assert app2.state.member_limiter.stats()["tracked_members"] == 0


# ===== 端点档：/retrieval/insight 与会员桶共用 =====


async def _post_insight(app, *, ticket: str = GOOD_TICKET) -> int:
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                 base_url="http://ai.invalid") as c:
        resp = await c.post("/retrieval/insight", headers={"X-AI-Ticket": ticket},
                            json={"query": "跑步耳机", "corpus": "product", "hits": []})
        return resp.status_code


async def test_insight_shares_the_member_bucket(build_app):
    """两口径共用一桶：分端点限额会被"换个口打"绕开（钱是同一本账）。"""
    app = build_app(member_rpm=2, scope=("chat", "search"))
    assert (await open_stream(app))[0] == 200
    assert await _post_insight(app) == 200
    assert (await open_stream(app))[0] == 429
    assert await _post_insight(app) == 429


# ===== 码位与配置面 =====


def test_rate_limited_code_does_not_borrow_existing_codes():
    assert app_main.RATE_LIMITED_CODE not in {app_main.TICKET_EXPIRED_CODE,
                                              app_main.SCOPE_DENIED_CODE,
                                              app_main.BAD_REQUEST_CODE}
    assert app_main.RATE_LIMITED_CODE == 42901, "这个句柄出自 D18（docs/decisions.md:87），不许改数"


def test_limiter_defaults_when_keys_absent():
    """未配也必须有天花板（缺省 20/60）—— 与 `ai_cost_alert_*` 那两枚「0=关闭」的区别就在这格。"""
    s = parse_config(GOOD_YAML, env=ENV_OK)
    assert s.member_requests_per_minute == 20
    assert s.rate_limit_window_seconds == 60.0


def test_limiter_values_come_from_the_data_id():
    """阳性对照（同 `test_config.py` 那对形状）：配了就必须读到，⛔ 不许恒回默认值。"""
    tuned = GOOD_YAML + """    rate-limit:
      member:
        requests-per-minute: 3
      window-seconds: 120
"""
    s = parse_config(tuned, env=ENV_OK)
    assert s.member_requests_per_minute == 3
    assert s.rate_limit_window_seconds == 120.0


def test_fingerprint_reports_config_not_runtime_counters():
    fp = make_settings().fingerprint()
    assert fp["memberRpm"] == "20"
    assert fp["rateLimitWindowSeconds"] == "60.0"
    assert "tracked_members" not in str(fp), "指纹是配置形状读数，运行计数不许进 /health"
