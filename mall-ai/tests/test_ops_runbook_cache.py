# -*- coding: utf-8 -*-
"""操作手册检索的短缓存判据（`jobs/ops_diagnose.py` 的 `_TtlCache` 与 `_runbook_retrieve`）。

对齐的规则：
- TTL 内同一查询不再打 ES（进程内共享，跨诊断任务生效）；
- 过期后重新查；
- **只缓存成功结果**（有 chunks 且无 reason）——失败不缓存，通道恢复后下一个查询立即正常；
- 业务事实查询不走这里（跨任务缓存旧业务数据是正确性问题，见 `_TtlCache` 注释）。
"""

from __future__ import annotations

import asyncio
from types import SimpleNamespace

from app.retrieval import runbook
from jobs import ops_diagnose


class _Resp:
    def __init__(self, status: int, data: dict):
        self.status = status
        self.data = data


class _FakeRunbookClient:
    search_calls = 0
    detail_calls = 0
    search_status = 200

    def __init__(self, es_base_url: str):
        self.es_base_url = es_base_url

    async def search(self, query: str, page_size: int = 3):
        type(self).search_calls += 1
        if type(self).search_status != 200:
            return _Resp(type(self).search_status, {"reason": "search-down", "index_revision": "r1"})
        return _Resp(200, {"items": [{"chunk_id": "c1", "version": "v1", "content_hash": "h"}],
                          "index_revision": "r1", "observed_at": "t"})

    async def detail(self, chunk_id: str, *, version: str, index_revision: str):
        type(self).detail_calls += 1
        return _Resp(200, {"content_hash": "h", "text": "操作手册正文"})

    async def close(self):
        return None


def _retrieve_with(cache):
    settings = SimpleNamespace(es_base_url="http://es.test")
    return ops_diagnose._runbook_retrieve(settings, cache=cache)


def test_ttl_cache_hits_within_ttl_and_expires_after():
    now = [1000.0]
    cache = ops_diagnose._TtlCache(ttl_seconds=300.0, max_entries=8, clock=lambda: now[0])
    cache.put("q", {"items": [1]})
    assert cache.get("q") == {"items": [1]}
    now[0] += 299.0
    assert cache.get("q") == {"items": [1]}
    now[0] += 2.0
    assert cache.get("q") is None


def test_ttl_cache_is_bounded():
    cache = ops_diagnose._TtlCache(ttl_seconds=300.0, max_entries=2, clock=lambda: 0.0)
    cache.put("a", {"items": [1]})
    cache.put("b", {"items": [2]})
    cache.put("c", {"items": [3]})
    assert len(cache) == 2
    assert cache.get("a") is None          # 最久未使用的被淘汰
    assert cache.get("b") is not None and cache.get("c") is not None


def test_runbook_query_is_cached_across_calls(monkeypatch):
    _FakeRunbookClient.search_calls = 0
    _FakeRunbookClient.detail_calls = 0
    _FakeRunbookClient.search_status = 200
    monkeypatch.setattr(runbook, "RunbookClient", _FakeRunbookClient)

    retrieve = _retrieve_with(ops_diagnose._TtlCache(ttl_seconds=300.0, clock=lambda: 0.0))
    first = asyncio.run(retrieve("退款失败怎么办"))
    second = asyncio.run(retrieve("退款失败怎么办"))

    assert first["items"] and second == first
    assert _FakeRunbookClient.search_calls == 1
    assert _FakeRunbookClient.detail_calls == 1


def test_runbook_cache_expires_and_requeries(monkeypatch):
    _FakeRunbookClient.search_calls = 0
    _FakeRunbookClient.search_status = 200
    monkeypatch.setattr(runbook, "RunbookClient", _FakeRunbookClient)

    now = [0.0]
    retrieve = _retrieve_with(ops_diagnose._TtlCache(ttl_seconds=300.0, clock=lambda: now[0]))
    asyncio.run(retrieve("退款失败怎么办"))
    now[0] += 301.0
    asyncio.run(retrieve("退款失败怎么办"))
    assert _FakeRunbookClient.search_calls == 2


def test_failed_search_is_not_cached(monkeypatch):
    _FakeRunbookClient.search_calls = 0
    _FakeRunbookClient.search_status = 503
    monkeypatch.setattr(runbook, "RunbookClient", _FakeRunbookClient)

    retrieve = _retrieve_with(ops_diagnose._TtlCache(ttl_seconds=300.0, clock=lambda: 0.0))
    first = asyncio.run(retrieve("退款失败怎么办"))
    second = asyncio.run(retrieve("退款失败怎么办"))

    assert first.get("reason") == "search-down" and first["items"] == []
    assert second.get("reason") == "search-down"
    assert _FakeRunbookClient.search_calls == 2
