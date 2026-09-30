"""scope 门 + 审计留痕（批70-1 判据②）。

口径（D43 裁决 4）：权限**只按票上的 scope 判**，不按 Agent、不按接口路径分权。
scope 不含所需权限 ⇒ 明确拒绝（:class:`ScopeDenied`）**并且**留一条审计记录 ——
判据②要的是这两件同时成立，不是只抛异常。

审计不落表（本仓无 AI 审计表、建表触 DDL 禁令），落成**结构化日志行**；
:class:`Auditor` 同时把记录收进内存列表，好让判据不必去解析日志文本。
"""

from __future__ import annotations

import logging
from dataclasses import dataclass, field

from app.security.ai_ticket import Claims

LOGGER = logging.getLogger("mall-ai.audit")

# 对话通道需要的权限串。契约里 scope 是数组，目前只有这一个取值（FA0 冻结）。
SCOPE_CHAT = "chat"
# 批71 第四段：/retrieval/search 要的是这条。🔴 单独一个 scope 而不是复用 chat ——
# 复用会把"能对话"当成"能拉全库检索结果"，那正是 D43 裁决 4 与 FA0 权限面要避免的越权面。
SCOPE_SEARCH = "search"
# 批77（A6.2）：营销建议要的是这条。🔴 与 chat **分开**是硬要求 ——
# 会员拿着 chat 票就能让 AI 出券建议、再骗运营去点确认，那是把"能聊天"当成了"能发起营销动作"。
# 出票侧（谁能拿到这个 scope）见 plan/08 批77 卡的「跨服务前置」段。
SCOPE_OPERATIONS = "ai:operations"

#: 运营票在票里**没有独立字段**：`sub` 仍是整数，**负号段保留给运营**（`sub = -adminId`）。
#: 选它而不是给 `Claims` 加一个 `operator_id`，两条理由：① 会员 id 是自增主键、恒正，负段与会员不可能撞；
#: ② **失败方向安全** —— 万一哪处漏了会员域守卫，拿 `-3` 去查会员只会查到空，不会查到别人的数据。
#: 🔴 判定只此一处（:func:`is_operator_id`），⛔ 别在别处再写一遍 `< 0`。
OPERATOR_ID_MAX = -1


def is_operator_id(member_id: int | None) -> bool:
    """票上的 `sub` 落在保留负段 ⇒ 这是**运营票**，不是会员票。

    ⚠️ `None` 不算运营（那是"票里压根没有身份"，属于坏票，该在验票那层就被挡掉）。
    """
    return member_id is not None and member_id <= OPERATOR_ID_MAX


class ScopeDenied(Exception):
    def __init__(self, needed: str, granted: tuple[str, ...]) -> None:
        super().__init__(f"scope {needed!r} not granted: {granted!r}")
        self.needed = needed
        self.granted = granted


@dataclass
class Auditor:
    """一条审计 = 一次判定。``records`` 供判据直接读，``emit`` 同时进日志。"""

    records: list[dict[str, object]] = field(default_factory=list)

    def emit(self, event: str, **fields: object) -> None:
        record: dict[str, object] = {"event": event, **fields}
        self.records.append(record)
        LOGGER.info("audit %s", " ".join(f"{k}={v}" for k, v in record.items()))

    def denied(self, needed: str, claims: Claims, **extra: object) -> None:
        # 🔴 只记 memberId 与会话号，不记票本体（票在有效期里等于凭据）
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
