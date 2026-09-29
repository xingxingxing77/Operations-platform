"""检索结果缓存（A2.1 用 · TTL 10min）。

键**只吃 `NormalizedQuery.cache_key()`**，不吃原始 query —— 这是 §6.5 ④ 那条改动的落点。
进程内 TTL 即可（侧车单实例）；⛔ 不引 Redis 依赖：D43 的口径是「表是真相、缓存可丢」，
而这里连表都不是（检索结果本身可从 ES 重算），所以没必要为它多一个运行时依赖。
"""

from __future__ import annotations

import time
from typing import Any, Awaitable, Callable

DEFAULT_TTL_SECONDS = 600.0


class QueryCache:
    def __init__(self, ttl_seconds: float = DEFAULT_TTL_SECONDS,
                 clock: Callable[[], float] = time.monotonic) -> None:
        self.ttl = ttl_seconds
        self._clock = clock
        self._items: dict[str, tuple[float, Any]] = {}
        self.hits = 0
        self.misses = 0

    def get_or_fill(self, key: str, fill: Callable[[], Any]) -> Any:
        """命中返回旧值；未命中算一次并写入。`fill` 抛异常时**不写缓存**（免得把故障钉住 10 分钟）。"""
        now = self._clock()
        item = self._items.get(key)
        if item is not None and item[0] > now:
            self.hits += 1
            return item[1]
        self.misses += 1
        value = fill()
        self._items[key] = (now + self.ttl, value)
        return value

    async def aget_or_fill(self, key: str, afill: Callable[[], Awaitable[Any]]) -> Any:
        """`get_or_fill` 的异步版（检索链路本身是 async，同步版会把协程当值存进去）。"""
        now = self._clock()
        item = self._items.get(key)
        if item is not None and item[0] > now:
            self.hits += 1
            return item[1]
        self.misses += 1
        value = await afill()
        self._items[key] = (now + self.ttl, value)
        return value

    def expire(self, key: str) -> None:
        self._items.pop(key, None)

    def __len__(self) -> int:
        return len(self._items)
