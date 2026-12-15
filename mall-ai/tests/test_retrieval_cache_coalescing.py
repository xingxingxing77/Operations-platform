# -*- coding: utf-8 -*-
"""R-P7 检索缓存请求合并判据：同一个键并发未命中只算一次。"""

from __future__ import annotations

import asyncio
import threading
import time
from concurrent.futures import ThreadPoolExecutor

import pytest

from app.retrieval.cache import QueryCache


def test_sync_twenty_concurrent_misses_fill_once():
    cache = QueryCache()
    calls = []
    results = []
    lock = threading.Lock()
    start = threading.Barrier(20)

    def fill():
        calls.append(1)
        time.sleep(0.03)
        return ["sku-1"]

    def worker():
        start.wait(timeout=5)
        value = cache.get_or_fill("same-key", fill)
        with lock:
            results.append(value)

    with ThreadPoolExecutor(max_workers=20) as pool:
        futures = [pool.submit(worker) for _ in range(20)]
        for future in futures:
            future.result(timeout=10)

    assert calls == [1], f"计算函数应只被调用 1 次，实际 {len(calls)}"
    assert results == [["sku-1"]] * 20


def test_async_twenty_concurrent_misses_fill_once():
    cache = QueryCache()
    calls = []

    async def afill():
        calls.append(1)
        await asyncio.sleep(0.03)
        return ["sku-2"]

    async def main():
        return await asyncio.gather(*(cache.aget_or_fill("same-key", afill) for _ in range(20)))

    results = asyncio.run(main())

    assert calls == [1], f"异步计算函数应只被调用 1 次，实际 {len(calls)}"
    assert results == [["sku-2"]] * 20


def test_different_keys_do_not_wait_for_each_other():
    cache = QueryCache()
    key_a_entered = threading.Event()
    key_a_release = threading.Event()

    def fill_a():
        key_a_entered.set()
        assert key_a_release.wait(timeout=5)
        return "A"

    with ThreadPoolExecutor(max_workers=2) as pool:
        future_a = pool.submit(cache.get_or_fill, "key-a", fill_a)
        assert key_a_entered.wait(timeout=5)
        # key-a 还在算，key-b 必须能在不等待 key-a 的情况下完成
        assert cache.get_or_fill("key-b", lambda: "B") == "B"
        assert not future_a.done()
        key_a_release.set()
        assert future_a.result(timeout=5) == "A"


def test_async_different_keys_do_not_wait_for_each_other():
    cache = QueryCache()

    async def main():
        entered = asyncio.Event()
        release = asyncio.Event()

        async def afill_a():
            entered.set()
            await release.wait()
            return "A"

        task_a = asyncio.create_task(cache.aget_or_fill("key-a", afill_a))
        await asyncio.wait_for(entered.wait(), timeout=5)
        assert await asyncio.wait_for(cache.aget_or_fill("key-b", lambda: _async_value("B")), timeout=1) == "B"
        assert not task_a.done()
        release.set()
        assert await asyncio.wait_for(task_a, timeout=5) == "A"

    asyncio.run(main())


async def _async_value(value):
    return value


def test_expired_entry_is_recomputed_after_ttl():
    now = {"t": 1000.0}
    cache = QueryCache(ttl_seconds=10.0, clock=lambda: now["t"])
    assert cache.get_or_fill("k", lambda: "v1") == "v1"
    now["t"] += 11
    assert cache.get_or_fill("k", lambda: "v2") == "v2"

    async def main():
        assert await cache.aget_or_fill("ak", lambda: _async_value("v1")) == "v1"
        now["t"] += 11
        assert await cache.aget_or_fill("ak", lambda: _async_value("v2")) == "v2"

    asyncio.run(main())


def test_sync_fill_exception_is_shared_and_registry_cleared():
    cache = QueryCache()
    calls = []
    errors = []
    start = threading.Barrier(20)
    lock = threading.Lock()

    def boom():
        calls.append(1)
        time.sleep(0.03)
        raise RuntimeError("es down")

    def worker():
        start.wait(timeout=5)
        try:
            cache.get_or_fill("k", boom)
        except RuntimeError as exc:
            with lock:
                errors.append(str(exc))

    with ThreadPoolExecutor(max_workers=20) as pool:
        futures = [pool.submit(worker) for _ in range(20)]
        for future in futures:
            future.result(timeout=10)

    assert calls == [1], "并发失败时也只有一个请求调用计算函数"
    assert errors == ["es down"] * 20
    assert cache.get_or_fill("k", lambda: "ok") == "ok", "登记被清掉后下一次请求能重试"


def test_async_fill_exception_is_shared_and_registry_cleared():
    cache = QueryCache()
    calls = []

    async def aboom():
        calls.append(1)
        await asyncio.sleep(0.03)
        raise RuntimeError("es down")

    async def main():
        results = await asyncio.gather(
            *(cache.aget_or_fill("k", aboom) for _ in range(20)),
            return_exceptions=True,
        )
        assert all(isinstance(item, RuntimeError) and str(item) == "es down" for item in results)
        assert await cache.aget_or_fill("k", lambda: _async_value("ok")) == "ok"

    asyncio.run(main())
    assert calls == [1], "并发失败时也只有一个请求调用异步计算函数"
