"""检索结果缓存（默认 TTL 10 分钟）。

缓存键只用 NormalizedQuery.cache_key() 生成的归一化键，不用原始 query，
否则同义写法会各占一份缓存。进程内 TTL 足够（本服务是单实例侧车），
没有引入 Redis：缓存内容随时可以从 ES 重新算出，丢了不影响正确性，不值得多一个运行时依赖。
"""

from __future__ import annotations

import asyncio
import threading
import time
from concurrent.futures import Future as SyncFuture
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
        # 合并同一键的并发未命中：同一查询在计算期间只让第一个请求去算，其余等同一次结果。
        self._guard = threading.RLock()
        self._sync_inflight: dict[str, SyncFuture] = {}
        self._async_inflight: dict[str, asyncio.Future] = {}

    def _lookup(self, key: str, now: float) -> tuple[bool, Any]:
        item = self._items.get(key)
        if item is not None:
            if item[0] > now:
                return True, item[1]
            del self._items[key]  # 过期条目顺手清掉，别占着容量
        return False, None

    def _store(self, key: str, expires_at: float, value: Any) -> None:
        """写入并控制容量：超上限时先清过期条目，仍超再按插入顺序丢最旧的一条（dict 保序，近似 FIFO）。"""
        with self._guard:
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

        请求合并：同一个键并发未命中时只有一个请求调用 fill，其余请求等它算完拿到同一结果；
        计算抛异常时等待者也拿到同一个异常，登记会清掉，下一次请求可以重试。
        """
        with self._guard:
            now = self._clock()
            hit, value = self._lookup(key, now)
            if hit:
                self.hits += 1
                return value
            future = self._sync_inflight.get(key)
            owner = future is None
            if owner:
                future = SyncFuture()
                self._sync_inflight[key] = future
        if not owner:
            return future.result()
        try:
            self.misses += 1
            value = fill()
            self._store(key, now + self.ttl, value)
            future.set_result(value)
            return value
        except BaseException as exc:
            future.set_exception(exc)
            raise
        finally:
            with self._guard:
                if self._sync_inflight.get(key) is future:
                    del self._sync_inflight[key]

    async def aget_or_fill(self, key: str, afill: Callable[[], Awaitable[Any]]) -> Any:
        """`get_or_fill` 的异步版（检索链路本身是 async，同步版会把协程当值存进去）。

        请求合并：同一键的并发未命中共享一个「正在进行」的登记，只算一次；等待方用
        `asyncio.shield` 等同一个结果，某个等待方被取消不会把其他人的共享结果一起取消。
        """
        with self._guard:
            now = self._clock()
            hit, value = self._lookup(key, now)
            if hit:
                self.hits += 1
                return value
            future = self._async_inflight.get(key)
            owner = future is None
            if owner:
                future = asyncio.get_running_loop().create_future()
                self._async_inflight[key] = future
        if not owner:
            return await asyncio.shield(future)
        try:
            self.misses += 1
            value = await afill()
            self._store(key, now + self.ttl, value)
            future.set_result(value)
            return value
        except BaseException as exc:
            if not future.done():
                future.set_exception(exc)
                # 没有等待方时把异常标记为已读取，避免事件循环退出时刷「未取回异常」日志；
                # 有等待方时它们 await 同一个 future 仍会拿到同一个异常。
                future.exception()
            raise
        finally:
            with self._guard:
                if self._async_inflight.get(key) is future:
                    del self._async_inflight[key]

    def expire(self, key: str) -> None:
        with self._guard:
            self._items.pop(key, None)

    def __len__(self) -> int:
        return len(self._items)
