"""scope 权限校验与审计记录。

权限只按票上的 scope 判断，不按 Agent、不按接口路径分权。
scope 不含所需权限时明确拒绝（:class:`ScopeDenied`），并同时留下一条审计记录——
拒绝和留痕必须同时成立，不是只抛异常。

审计不写数据库表（本服务没有 AI 审计表），落成结构化日志行；
:class:`Auditor` 同时把记录收进内存列表，让测试可以直接读取，不必解析日志文本。
"""

from __future__ import annotations

import logging
from dataclasses import dataclass, field

from app.security.ai_ticket import Claims

LOGGER = logging.getLogger("mall-ai.audit")

# 对话通道需要的权限串。契约里 scope 是数组，目前只有这一个取值。
SCOPE_CHAT = "chat"
# /retrieval/search 需要的权限。单独定义而不是复用 chat：
# 复用会把"能对话"当成"能拉全库检索结果"，正是要避免的越权面。
SCOPE_SEARCH = "search"
# 营销建议（运营动作）需要的权限，必须与 chat 分开——
# 会员拿着 chat 票就能让 AI 出券建议、再骗运营去点确认，等于把"能聊天"当成了"能发起营销动作"。
SCOPE_OPERATIONS = "ai:operations"

#: 运营票在票里没有独立字段：`sub` 仍是整数，负号段保留给运营（`sub = -adminId`）。
#: 选它而不是给 `Claims` 加一个 `operator_id` 字段，两条理由：
#: ① 会员 id 是自增主键、恒为正，负段不可能与会员撞号；
#: ② 失败方向安全——万一哪处漏了会员域守卫，拿 `-3` 去查会员只会查到空，不会查到别人的数据。
#: 判定只此一处（:func:`is_operator_id`），不要在别处再写一遍 `< 0`。
OPERATOR_ID_MAX = -1


def is_operator_id(member_id: int | None) -> bool:
    """票上的 `sub` 落在保留负段，说明这是运营票而不是会员票。

    `None` 不算运营：那是票里压根没有身份，属于坏票，应该在验票那层就被挡掉。
    """
    return member_id is not None and member_id <= OPERATOR_ID_MAX


class ScopeDenied(Exception):
    """票上的 scope 缺少所需权限时抛出，携带需要的权限与票上实际 granted 的列表。"""

    def __init__(self, needed: str, granted: tuple[str, ...]) -> None:
        super().__init__(f"scope {needed!r} not granted: {granted!r}")
        self.needed = needed
        self.granted = granted


@dataclass
class Auditor:
    """一条审计对应一次权限判定。``records`` 供测试直接读取，``emit`` 同时写日志。"""

    records: list[dict[str, object]] = field(default_factory=list)

    def emit(self, event: str, **fields: object) -> None:
        record: dict[str, object] = {"event": event, **fields}
        self.records.append(record)
        LOGGER.info("audit %s", " ".join(f"{k}={v}" for k, v in record.items()))

    def denied(self, needed: str, claims: Claims, **extra: object) -> None:
        # 只记 memberId 与会话号，不记票本身：票在有效期内就等于凭据
        self.emit("scope.denied", needed=needed, memberId=claims.member_id,
                  sessionId=claims.session_id, scope=list(claims.scope), **extra)


def require_scope(claims: Claims, needed: str, auditor: Auditor | None = None) -> None:
    """含则放行；不含则记审计 + 抛 :class:`ScopeDenied`。"""
    if needed in claims.scope:
        if auditor is not None:
            auditor.emit("scope.granted", needed=needed, memberId=claims.member_id,
                         sessionId=claims.session_id)
        return
    if auditor is not None:
        auditor.denied(needed, claims)
    raise ScopeDenied(needed, claims.scope)
