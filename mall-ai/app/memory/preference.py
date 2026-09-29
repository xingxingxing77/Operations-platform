"""会员 AI 跨会话偏好的读写（§3.4 记忆接缝）。

三条硬约束（D43，卡上原文）：
  1. 🔴 **表是真相**：读写的唯一归宿是 portal 的 `ums_member_ai_preference`（经内部口）。
     ⛔ Redis / 本地 json / checkpoint 都**不许**当它的替身 —— 那正是这条红线要防的形状。
  2. 🔴 **`member_id` 只能来自票**：调用方（图节点）从 `grant.member_id` 拿，本模块只照传。
  3. 🔴 **可丢**：读不到 / 超时 / 通道断 ⇒ **不抛**，回 `(空偏好, degraded=True)`；
     整条对话照常进行（对外 200），只是没有画像可用 —— 与 A5/FA3 那条"下游不可用不翻 500"同形。

⚠️ 画像**不进 State/checkpoint**：本模块只把结果交给图节点当"这一轮的依据"，
   ⛔ 绝不写进 `MallState`（`tests/test_preference_snapshot.py` 用哨兵值在 SQLite 里查 0 命中）。
"""

from __future__ import annotations

import asyncio

from app.java_client import FallbackLevel, JavaClient

# 单次读取的等待上限（判据⑥ 的闸）：画像慢了就不等它，先答这一轮
DEFAULT_DEADLINE_SECONDS = 2.0


class PreferenceStore:
    """读写入口。`deadline_seconds` 是**读取**的等待上限（写是尽力而为，不挡用户）。"""

    def __init__(self, java: JavaClient | None, *, deadline_seconds: float = DEFAULT_DEADLINE_SECONDS) -> None:
        self._java = java
        self._deadline = deadline_seconds

    async def load(self, member_id: int | None) -> tuple[dict, bool]:
        """回 `(preferences, degraded)`。`degraded=True` ⇒ 调用方要把这一轮标成降级（对外 200 + `X-AI-Fallback`）。"""
        if self._java is None or member_id is None:
            return {}, True
        try:
            result = await asyncio.wait_for(self._java.member_ai_preference(member_id), timeout=self._deadline)
        except asyncio.TimeoutError:
            return {}, True
        except Exception:  # noqa: BLE001 - 通道断/形状怪都算"这一轮没有画像"，⛔ 不许把对话打断
            return {}, True
        if not result.ok or result.fallback is not FallbackLevel.NONE:
            return {}, True
        data = result.data if isinstance(result.data, dict) else {}
        return {str(k): v for k, v in data.items()}, False

    async def save(self, member_id: int | None, preferences: dict) -> bool:
        """尽力写。⛔ 返回 False 不抛 —— 存偏好失败不该让用户看见错误。"""
        if self._java is None or member_id is None or not preferences:
            return False
        try:
            result = await asyncio.wait_for(self._java.member_ai_preference_write(member_id, preferences),
                                            timeout=self._deadline * 2)
        except Exception:  # noqa: BLE001
            return False
        return bool(result.ok)
