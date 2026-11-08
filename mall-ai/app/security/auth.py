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

# /retrieval/search 需要的权限（检索侧拉全量结果）。
# 历史上它与对话 scope（chat）分立，防"能聊天"被当成"能拉全库检索结果"的越权面；
# 对话链剔除后会员票只签发这一个 scope，分立语义仍在（见 docs/decisions.md）。
SCOPE_SEARCH = "search"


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
