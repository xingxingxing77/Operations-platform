"""`jobs/embedding_job.py` 的离线判据：🔴 **只重刷变化集**（这是 ⑤-4 能不能进 1 分钟的关键形状）。

假 ES 是有状态的（PUT/DELETE 真的改内存里的索引），所以第二趟必须量到 0 次 embed；
若把 `src_hash` 比对摘掉，第二趟就会全量重 embed ⇒ 判据当场红。
"""

from __future__ import annotations

import json

import httpx
import pytest

from app.config import Settings
from jobs import embedding_job as job

PMS = {1: {'name': '小米8 全面屏游戏智能手机', 'subTitle': '6GB+64GB 黑色', 'keywords': '小米 手机'},
       2: {'name': 'HLA海澜之家短袖T恤', 'subTitle': '基础款', 'keywords': 'T恤 男装'}}


def _settings(tmp_url: str) -> Settings:
    return Settings(llm_base_url='http://x/v1', llm_model='m', llm_api_key='k', internal_token='t',
                    portal_base_url='http://p', es_base_url=tmp_url, ollama_base_url=tmp_url)


class FakeEs:
    """一个传输层同时扮 ES 与 Ollama，向量索引是有状态的 dict。"""

    def __init__(self, pms: dict[int, dict[str, str]]):
        self.pms = pms
        self.index: dict[int, dict] = {}
        self.embed_calls = 0
        self.put_calls = 0
        self.delete_calls = 0
        self.created = 0

    def transport(self) -> httpx.MockTransport:
        def handle(req: httpx.Request) -> httpx.Response:
            path, method = req.url.path, req.method
            if path.endswith('/api/embeddings'):
                self.embed_calls += 1
                return httpx.Response(200, json={'embedding': [0.5] * 1024})
            if path == '/pms/_search':
                return httpx.Response(200, json={'hits': {'hits': [
                    {'_source': {'id': pid, 'name': f['name'], 'subTitle': f['subTitle'], 'keywords': f['keywords']}}
                    for pid, f in sorted(self.pms.items())]}})
            if path.startswith('/ai_product_vector/_search'):
                if not self.index and not self.created:
                    return httpx.Response(404, json={'error': 'index_not_found'})
                return httpx.Response(200, json={'hits': {'hits': [
                    {'_source': {'product_id': pid, 'src_hash': d['src_hash']}} for pid, d in sorted(self.index.items())]}})
            if path.startswith('/ai_product_vector/_doc/'):
                pid = int(path.rsplit('/', 1)[1])
                if method == 'PUT':
                    self.put_calls += 1
                    self.index[pid] = json.loads(req.content.decode())
                    return httpx.Response(201, json={'result': 'created'})
                if method == 'DELETE':
                    self.delete_calls += 1
                    self.index.pop(pid, None)
                    return httpx.Response(200, json={'result': 'deleted'})
            if method == 'PUT' and path.rstrip('/') == '/ai_product_vector':
                self.created += 1
                return httpx.Response(200, json={'acknowledged': True})
            raise AssertionError(f'未预期的请求 {method} {path}')
        return httpx.MockTransport(handle)


@pytest.fixture()
def env(monkeypatch):
    fake = FakeEs(dict(PMS))

    class Client(httpx.AsyncClient):
        pass

    real = httpx.AsyncClient

    def factory(*a, **kw):
        return real(transport=fake.transport())
    monkeypatch.setattr(httpx, 'AsyncClient', factory)
    return fake


async def _tick(env, dry: bool = False):
    return await job.run_tick(_settings('http://fake'), dry_run=dry)


async def test_first_tick_embeds_all_and_creates_index(env):
    res = await _tick(env)
    assert (res.pms_docs, res.embedded, res.to_embed) == (2, 2, 2)
    assert env.created == 1 and env.put_calls == 2 and env.embed_calls == 2


async def test_second_tick_embeds_nothing(env):
    """🔴 全篇最要紧的一条：没变化就一次 embed 都不许发（否则每次全量重刷，⑤-4 必然超时）。"""
    await _tick(env)
    env.embed_calls = env.put_calls = 0
    res = await _tick(env)
    assert (res.to_embed, res.embedded, res.unchanged) == (0, 0, 2)
    assert env.embed_calls == 0 and env.put_calls == 0


async def test_only_the_changed_product_is_reembedded(env):
    await _tick(env)
    env.embed_calls = env.put_calls = 0
    env.pms[2]['name'] = 'HLA海澜之家短袖T恤 男基础款'      # 只改 2 号
    res = await _tick(env)
    assert res.to_embed == 1 and res.unchanged == 1
    assert env.embed_calls == 1 and env.put_calls == 1
    assert env.index[2]['src_hash'] != env.index[1]['src_hash']


async def test_unpublished_product_gets_deleted_from_vector_index(env):
    """下架的商品在 `pms` 里已经没了（importAll 有 publish 闸门）⇒ 向量索引必须跟着删，⛔ 不许留脏向量。"""
    await _tick(env)
    env.pms.pop(1)
    res = await _tick(env)
    assert res.deleted == 1 and env.delete_calls == 1
    assert set(env.index) == {2}


async def test_dry_run_touches_nothing(env):
    res = await _tick(env, dry=True)
    assert res.pms_docs == 2 and res.to_embed == 2
    assert env.put_calls == 0 and env.embed_calls == 0 and env.created == 0


async def test_missing_endpoints_fail_loud(monkeypatch):
    s = _settings('http://fake')
    s = Settings(**{**s.__dict__, 'es_base_url': None})
    with pytest.raises(RuntimeError):
        await job.run_tick(s)
