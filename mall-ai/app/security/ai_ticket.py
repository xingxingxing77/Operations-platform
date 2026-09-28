"""自签短期票（批70-1）：HS256 JSON Web Token 的签发与验签。

与批66 的「不透明串 + 回调 Java 校验」相比，这一套把**签名**变成承重件：
claims 里唯一能防伪的就是签名，所以判据①的变异打在「跳不跳签名校验」上 ——
把 :func:`verify_signed_ticket` 的密钥换成错的（或让它只 decode 不 verify），
一张形状完全合法、claims 全对的票必须被拒。

claims 口径（与 FA0 冻结契约对齐，不新增字段语义）：
``sub`` = memberId（字符串）、``sid`` = 服务端权威 sessionId、``scope`` = 权限串列表、
``exp``/``iat`` = 过期/签发时刻（秒）、``jti`` = 单次票号（审计用）。
🔴 ``member_id`` 只从签名后的 claims 取 —— 请求参数里带什么都不参与授权判定（D43 第 6 条）。
"""

from __future__ import annotations

import time
import uuid
from dataclasses import dataclass

import jwt

ALGORITHM = "HS256"
DEFAULT_TTL_SECONDS = 300


class TicketError(Exception):
    """票这一侧的失败。调用方把它翻译成 401 + code:40101（B-F2：401 不再表达别的语义）。"""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


@dataclass(frozen=True)
class Claims:
    member_id: int
    session_id: str
    scope: tuple[str, ...]
    expires_in: int


def looks_like_jwt(token: str) -> bool:
    """三段点分且都非空 —— 只用来选路（JWT 还是回源给 Java），**不是**合法性判定。"""
    if not token:
        return False
    parts = token.split(".")
    return len(parts) == 3 and all(parts)


def sign_ticket(secret: str, member_id: int, session_id: str, scope: tuple[str, ...],
                ttl_seconds: int = DEFAULT_TTL_SECONDS) -> str:
    now = int(time.time())
    payload = {
        "sub": str(member_id),
        "sid": session_id,
        "scope": list(scope),
        "iat": now,
        "exp": now + ttl_seconds,
        "jti": uuid.uuid4().hex,
    }
    return jwt.encode(payload, secret, algorithm=ALGORITHM)


def verify_signed_ticket(secret: str, token: str) -> Claims:
    if not looks_like_jwt(token):
        raise TicketError("not-a-jwt")
    try:
        # algorithms 显式只给 HS256：``alg: none`` 与算法混淆（RS256 公钥当 HMAC 密钥）都在这里被挡掉
        payload = jwt.decode(token, secret, algorithms=[ALGORITHM], options={"require": ["exp", "sub", "sid"]})
    except jwt.ExpiredSignatureError as e:
        raise TicketError("expired") from e
    except jwt.InvalidTokenError as e:
        # 签名错、形状错、算法不符都收敛到这一支；消息里不带 token 本体
        raise TicketError("bad-signature") from e

    scope = payload.get("scope") or []
    if isinstance(scope, str):
        scope = [scope]
    if not isinstance(scope, (list, tuple)):
        raise TicketError("bad-scope")
    now = int(time.time())
    return Claims(
        member_id=int(str(payload["sub"])),
        session_id=str(payload["sid"]),
        scope=tuple(str(s) for s in scope),
        expires_in=max(0, int(payload["exp"]) - now),
    )
