"""票校验：回调 mall-portal 的内部接口（批66-1/66-2 接缝）。

批66 的票是**不透明随机串 + Java 侧内存记账**，校验方式是回源问一次
（`POST /internal/ai/ticket/verify`，带 `X-Mall-Internal-Token`，D41 那套守卫自动覆盖
`/internal/**`）。这样做的理由是「不新增必需凭据」：换票口与校验口都在 Java 侧，
密钥面复用已有的 `mall.internal.token`，不动 17 枚存量 IT 的上下文。
自签短期 JWT（PyJWT 验签）在批70 落地，判据 70-1① 是它的变异证明。

🔴 httpx 客户端由调用方（app.state）持有，绝不在请求内现建现关 —— 那是批70 判据⑦
要 grep 自证的形状，这里从第一批就不留债。
"""

from __future__ import annotations

from dataclasses import dataclass

import httpx

from app.security.ai_ticket import TicketError, looks_like_jwt, verify_signed_ticket


class TicketRejected(Exception):
    """票这一侧过不去。mall-ai 只把它翻译成 401 + code:40101（B-F2：401 不再表达别的语义）。"""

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
    """选路：`ticket_secret` 配了**且**票是三段 JWT ⇒ 本地验签；否则回源问 Java。

    🔴 两个条件缺一不可，这是 `config.py` 那句「没 ticket-secret ⇒ 票仍走批66 的回源校验」的反面：
    只按密钥在不在来选路，会把 Java 换发的**不透明票**送去 HMAC 验签 ⇒ 一律 401。
    返回 `(grant, via)`，`via` 进审计日志（「这单权限是哪条通道给的」）。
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
