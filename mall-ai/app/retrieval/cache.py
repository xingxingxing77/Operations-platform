"""检索结果缓存（A2.1 用 · TTL 10min）。

键**只吃 `NormalizedQuery.cache_key()`**，不吃原始 query —— 这是 §6.5 ④ 那条改动的落点。
进程内 TTL 即可（侧车单实例）；⛔ 不引 Redis 依赖：D43 的口径是「表是真相、缓存可丢」，
而这里连表都不是（检索结果本身可从 ES 重算），所以没必要为它多一个运行时依赖。
"""

from __future__ import annotations

import time
from typing import Any, Awaitable, Callable

DEFAULT_TTL_SECONDS = 600.0

#: 批342 · 台账 B 段 22 行：`_items` 原先**无上限、过期不清**（key = 任意用户查询）⇒ 驻留进程只涨不减。
#: 同仓 `rate_limit.py:32` 自己就写着「⛔ 无界增长」这条口径。上限取 1024：单实例侧车、TTL 10 分钟，
#: 1024 条检索结果（每条几 KB）≈ 十几 MB 量级，够覆盖一个窗口里的热查询；超了先清过期、再按插入序丢最老。
DEFAULT_MAX_ITEMS = 1024


class QueryCache:
    def __init__(self, ttl_seconds: float = DEFAULT_TTL_SECONDS,
                 max_items: int = DEFAULT_MAX_ITEMS,
                 clock: Callable[[], float] = time.monotonic) -> None:
        if max_items < 1:
            raise ValueError("max_items 必须 >= 1")
        self.ttl = ttl_seconds
        self.max_items = int(max_items)
        self._clock = clock
        self._items: dict[str, tuple[float, Any]] = {}
        self.hits = 0
        self.misses = 0

    def _store(self, key: str, expires_at: float, value: Any) -> None:
        """写入 + 收容量：先清过期，仍超再按插入序丢最老的一条（dict 保序 ⇒ 近似 FIFO）。"""
        self._items[key] = (expires_at, value)
        if len(self._items) > self.max_items:
            self._purge_expired()
        while len(self._items) > self.max_items:
            self._items.pop(next(iter(self._items)))

    def _purge_expired(self) -> None:
        now = self._clock()
        for k in [k for k, (expires_at, _) in self._items.items() if expires_at <= now]:
            del self._items[k]

    def get_or_fill(self, key: str, fill: Callable[[], Any]) -> Any:
        """命中返回旧值；未命中算一次并写入。`fill` 抛异常时**不写缓存**（免得把故障钉住 10 分钟）。"""
        now = self._clock()
        item = self._items.get(key)
        if item is not None:
            if item[0] > now:
                self.hits += 1
                return item[1]
            del self._items[key]  # 过期条目顺手清掉，别占着容量
        self.misses += 1
        value = fill()
        self._store(key, now + self.ttl, value)
        return value

    async def aget_or_fill(self, key: str, afill: Callable[[], Awaitable[Any]]) -> Any:
        """`get_or_fill` 的异步版（检索链路本身是 async，同步版会把协程当值存进去）。"""
        now = self._clock()
        item = self._items.get(key)
        if item is not None:
            if item[0] > now:
                self.hits += 1
                return item[1]
            del self._items[key]
        self.misses += 1
        value = await afill()
        self._store(key, now + self.ttl, value)
        return value

    def expire(self, key: str) -> None:
        self._items.pop(key, None)

    def __len__(self) -> int:
        return len(self._items)
