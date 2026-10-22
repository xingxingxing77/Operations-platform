"""票校验：mall-ai 侧消费 AI 短期票的两条通道。

票本身是不透明随机串，记账在 Java 侧内存里。默认通道是回源问 mall-portal 的内部接口
`POST /internal/ai/ticket/verify`（带 `X-Mall-Internal-Token` 头，该内部令牌守卫自动覆盖
`/internal/**` 全部路径）。这样设计的原因是不新增必需凭据：换票口与校验口都在 Java 侧，
密钥复用已有的 `mall.internal.token`。除回源外还支持本地通道：自签短期 JWT 用 HMAC
本地验签（实现见 `app/security/ai_ticket.py`），不出发票服务。

httpx 客户端由调用方（app.state）持有，本模块绝不在请求内现建现关——
连接池复用是全局要求，这里不留第一笔债。
"""

from __future__ import annotations

from dataclasses import dataclass

import httpx

from app.security.ai_ticket import TicketError, looks_like_jwt, verify_signed_ticket


class TicketRejected(Exception):
    """票校验不通过。mall-ai 把它翻译成 401 + code:40101；这个状态码只用于表达票的问题。"""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


class PortalUnreachable(Exception):
    """Java 侧问不到。这不能翻译成 401，否则前端会当成「票过期」而无限重换票。"""


@dataclass(frozen=True)
class Grant:
    member_id: int
    session_id: str
    scope: tuple[str, ...]
    expires_in: int


async def verify_ticket(client: httpx.AsyncClient, portal_base_url: str, internal_token: str,
                        ticket: str) -> Grant:
    if not ticket or not ticket.strip():
        raise TicketRejected("missing-header")
    url = f"{portal_base_url.rstrip('/')}/internal/ai/ticket/verify"
    try:
        resp = await client.post(url, json={"ticket": ticket},
                                 headers={"X-Mall-Internal-Token": internal_token})
    except httpx.HTTPError as e:
        raise PortalUnreachable(f"{type(e).__name__}") from e
    if resp.status_code != 200:
        # 401/403 = 内部凭据不对（部署问题）；其余 = Java 侧异常。两种都不是「票的问题」
        raise PortalUnreachable(f"verify HTTP {resp.status_code}")
    body = resp.json()
    if body.get("code") != 200:
        raise PortalUnreachable(f"verify code={body.get('code')}")
    data = body.get("data") or {}
    if not data.get("valid"):
        raise TicketRejected("expired" if data.get("expired") else "unknown-ticket")
    scope = data.get("scope")
    return Grant(
        member_id=int(data["memberId"]),
        session_id=str(data["sessionId"]),
        scope=tuple(scope) if isinstance(scope, (list, tuple)) else (str(scope),),
        expires_in=int(data.get("expiresIn") or 0),
    )


async def resolve_ticket(secret: str | None, client: httpx.AsyncClient, portal_base_url: str,
                         internal_token: str, ticket: str) -> tuple[Grant, str]:
    """选路：`ticket_secret` 已配置、且票是三段 JWT 时本地验签；否则回源问 Java。

    两个条件缺一不可。若只按键在不在来选路，Java 换发的不透明票会被送去 HMAC 验签，
    结果一律 401——`config.py` 里"没配 ticket_secret 时票仍走回源校验"说的就是这条约束的反面。
    返回 `(grant, via)`，`via` 进审计日志，标记这次授权来自哪条通道。
    """
    if not ticket or not ticket.strip():
        raise TicketRejected("missing-header")
    if secret and looks_like_jwt(ticket):
        try:
            claims = verify_signed_ticket(secret, ticket)
        except TicketError as e:
            raise TicketRejected(f"signed-{e.reason}") from e
        return Grant(claims.member_id, claims.session_id, claims.scope, claims.expires_in), 'signed'
    return await verify_ticket(client, portal_base_url, internal_token, ticket), 'portal'
