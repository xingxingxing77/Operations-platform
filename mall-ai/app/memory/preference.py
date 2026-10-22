"""会员 AI 跨会话偏好的读写。

三条硬约束：
  1. 数据库是唯一事实来源：读写的唯一归宿是 portal 库的 `ums_member_ai_preference` 表（经内部接口）。
     Redis、本地 json、checkpoint 都不允许作为它的替代品 —— 用别的存储顶替正是这条约束要防的。
  2. `member_id` 只能来自票据：调用方（图节点）从 `grant.member_id` 取值传入，本模块只照传。
  3. 偏好可丢：读不到 / 超时 / 通道断开时不抛异常，返回 `(空偏好, degraded=True)`；
     整条对话照常进行（对外仍是 200），只是这一轮没有画像可用 ——
     与其他下游依赖一致：不可用时降级，不返回 500。

画像不进 State/checkpoint：本模块只把结果交给图节点作为"这一轮的依据"，
绝不写入 `MallState`（`tests/test_preference_snapshot.py` 用哨兵值在 SQLite 中验证查不到）。
"""

from __future__ import annotations

import asyncio

from app.java_client import FallbackLevel, JavaClient

# 单次读取的等待上限：画像慢了就不等它，先答这一轮
DEFAULT_DEADLINE_SECONDS = 2.0


class PreferenceStore:
    """偏好读写入口。`deadline_seconds` 是读取的等待上限（写入是尽力而为，不挡用户）。"""

    def __init__(self, java: JavaClient | None, *, deadline_seconds: float = DEFAULT_DEADLINE_SECONDS) -> None:
        self._java = java
        self._deadline = deadline_seconds

    async def load(self, member_id: int | None) -> tuple[dict, bool]:
        """返回 `(preferences, degraded)`。`degraded=True` 时调用方要把这一轮标成降级（对外 200 + `X-AI-Fallback`）。"""
        if self._java is None or member_id is None:
            return {}, True
        try:
            result = await asyncio.wait_for(self._java.member_ai_preference(member_id), timeout=self._deadline)
        except asyncio.TimeoutError:
            return {}, True
        except Exception:  # noqa: BLE001 - 通道断开/响应形状异常都算"这一轮没有画像"，不允许打断对话
            return {}, True
        if not result.ok or result.fallback is not FallbackLevel.NONE:
            return {}, True
        data = result.data if isinstance(result.data, dict) else {}
        return {str(k): v for k, v in data.items()}, False

    async def save(self, member_id: int | None, preferences: dict) -> bool:
        """尽力写入。失败只返回 False、不抛异常 —— 存偏好失败不该让用户看见错误。"""
        if self._java is None or member_id is None or not preferences:
            return False
        try:
            result = await asyncio.wait_for(self._java.member_ai_preference_write(member_id, preferences),
                                            timeout=self._deadline * 2)
        except Exception:  # noqa: BLE001
            return False
        return bool(result.ok)
