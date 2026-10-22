"""票据校验的选路逻辑（`resolve_ticket`）：本地验签和回源 Java 各按一个条件生效。

配置里有 ticket-secret 时，本地签发的 JWT 直接验签；票是不透明随机串时只能回源问 mall-portal。
两个条件缺一个都会出问题：如果只按"有没有密钥"选路而没有本地验签实现，没起 portal 时任何请求都会
被判成 Java 通道不可用并降级，模型那一段就永远测不到。
"""

from __future__ import annotations

import json
import time

import httpx
import pytest

from app.security.ai_ticket import sign_ticket
from app.ticket import Grant, TicketRejected, resolve_ticket

SECRET = 'x' * 40          # 测试用密钥，不是真实凭据（长度 ≥32 字节是 sign/verify 的入参要求）
INTERNAL = 'internal-token-for-test'


class _PortalCalls:
    """假 httpx 传输层：记录请求次数，并按脚本返回 valid 或非 200。"""

    def __init__(self, body: dict | None = None, status: int = 200) -> None:
        self.calls: list[str] = []
        self.body = body if body is not None else {'code': 200, 'data': {
            'valid': True, 'memberId': 7, 'sessionId': 'S-portal', 'scope': ['chat'], 'expiresIn': 300}}
        self.status = status

    def handler(self) -> httpx.MockTransport:
        def _handle(request: httpx.Request) -> httpx.Response:
            self.calls.append(str(request.url))
            if self.status != 200:
                return httpx.Response(self.status, text='nope')
            return httpx.Response(200, json=self.body)
        return httpx.MockTransport(_handle)

    def client(self) -> httpx.AsyncClient:
        return httpx.AsyncClient(transport=self.handler(), base_url='http://portal.test')


def _signed(scope: tuple[str, ...] = ('chat',), ttl: int = 300) -> str:
    return sign_ticket(SECRET, 42, 'S-signed', scope, ttl_seconds=ttl)


# ---------- 正向：两条路各走各的门 ----------

async def test_jwt_with_secret_verifies_locally_without_calling_portal():
    portal = _PortalCalls()
    async with portal.client() as client:
        grant, via = await resolve_ticket(SECRET, client, 'http://portal.test', INTERNAL, _signed())
    assert (via, grant.member_id, grant.session_id, grant.scope) == ('signed', 42, 'S-signed', ('chat',))
    assert portal.calls == []          # 本地能验的票，一条请求都不该发出去


async def test_opaque_ticket_still_goes_to_portal_even_when_secret_is_set():
    """配了密钥也要按票的形状选路：Java 换发的票是不透明随机串，送去 HMAC 验签会一律 401。
    只看"有没有密钥"来决定走本地验签的实现，会在这条上失败。"""
    portal = _PortalCalls()
    async with portal.client() as client:
        grant, via = await resolve_ticket(SECRET, client, 'http://portal.test', INTERNAL, 'opaque-ticket-abc123')
    assert via == 'portal' and grant.member_id == 7 and grant.scope == ('chat',)
    assert len(portal.calls) == 1


async def test_jwt_without_secret_goes_to_portal():
    """没配 ticket-secret 时，即使是 JWT 也回源校验，对应配置里那条约定。"""
    portal = _PortalCalls()
    async with portal.client() as client:
        grant, via = await resolve_ticket(None, client, 'http://portal.test', INTERNAL, _signed())
    assert via == 'portal' and grant.session_id == 'S-portal'
    assert len(portal.calls) == 1


# ---------- 反向：票坏在哪一环 ----------

async def test_tampered_signature_is_rejected_not_fallback():
    portal = _PortalCalls()
    tampered = _signed()[:-3] + 'AAA'
    async with portal.client() as client:
        with pytest.raises(TicketRejected) as got:
            await resolve_ticket(SECRET, client, 'http://portal.test', INTERNAL, tampered)
    assert got.value.reason.startswith('signed-')     # main.py 据此返回 401 + code:40101
    assert portal.calls == []                         # 本地就该挡掉，不该去问 Java


async def test_expired_signed_ticket_is_rejected():
    portal = _PortalCalls()
    expired = _signed(ttl=-5)                          # exp 已经过了（sign_ticket 按 now+ttl 计算）
    async with portal.client() as client:
        with pytest.raises(TicketRejected) as got:
            await resolve_ticket(SECRET, client, 'http://portal.test', INTERNAL, expired)
    assert 'expired' in got.value.reason


@pytest.mark.parametrize('blank', ['', '   '])
async def test_missing_or_blank_header_is_missing_header(blank):
    portal = _PortalCalls()
    async with portal.client() as client:
        with pytest.raises(TicketRejected) as got:
            await resolve_ticket(SECRET, client, 'http://portal.test', INTERNAL, blank)
    assert got.value.reason == 'missing-header'


async def test_wrong_secret_rejects_signature():
    portal = _PortalCalls()
    async with portal.client() as client:
        with pytest.raises(TicketRejected):
            await resolve_ticket('y' * 40, client, 'http://portal.test', INTERNAL, _signed())


async def test_portal_business_code_not_200_is_unreachable_not_rejected():
    """Java 响应了但业务码不是 code:200，属于 `PortalUnreachable`（对外走降级）；
    不能翻成 401，否则前端会以为是票无效而不断重新换票。"""
    from app.ticket import PortalUnreachable
    portal = _PortalCalls(body={'code': 500, 'message': 'boom'})
    async with portal.client() as client:
        with pytest.raises(PortalUnreachable):
            await resolve_ticket(SECRET, client, 'http://portal.test', INTERNAL, 'opaque-abc')


async def test_grant_shape_matches_downstream_contract():
    """`main.py` 之后的流程只用这四个字段（scope 参与权限判定、session_id 用作 thread_id），
    所以把结构固定下来。"""
    grant = Grant(member_id=1, session_id='s', scope=('chat',), expires_in=300)
    assert (grant.member_id, grant.session_id, grant.scope, grant.expires_in) == (1, 's', ('chat',), 300)
