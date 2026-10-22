"""检索结果缓存（默认 TTL 10 分钟）。

缓存键只用 NormalizedQuery.cache_key() 生成的归一化键，不用原始 query，
否则同义写法会各占一份缓存。进程内 TTL 足够（本服务是单实例侧车），
没有引入 Redis：缓存内容随时可以从 ES 重新算出，丢了不影响正确性，不值得多一个运行时依赖。
"""

from __future__ import annotations

import time
from typing import Any, Awaitable, Callable

DEFAULT_TTL_SECONDS = 600.0

#: 条目数上限。此前 _items 无上限且过期条目不清理，而键来自任意用户查询，
#: 进程会随流量只涨不降（rate_limit.py 中对同类问题有相同约定）。
#: 取 1024：单实例、TTL 10 分钟，1024 条检索结果（每条几 KB）约十几 MB，
#: 足够覆盖一个窗口内的热门查询；超限时先清过期条目，再按插入顺序丢弃最旧的。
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
        """写入并控制容量：超上限时先清过期条目，仍超再按插入顺序丢最旧的一条（dict 保序，近似 FIFO）。"""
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
        """命中返回旧值；未命中调用 fill 计算一次并写入。fill 抛异常时不写缓存，
        避免把一次故障的结果钉住 10 分钟。
        """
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
