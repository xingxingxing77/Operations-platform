"""A2.2 L1 精排（`CrossEncoderReranker`）与它在检索装配里那一步的判据。

全部走假传输：sidecar 用一个 MockTransport 扮，ES/Ollama 用另一个 —— 这里测的是**编排与降级口径**，
真模型上的 CPU 读数在探针⑦（`probes/`、一手读数落 `logs/`）。

四条口径各自有牙：① 只改顺序不改候选集；② 不可用 ⇒ 回落 RRF 顺序、**对外仍是 200**；
③ 熔断打开后**不再发请求**（不是每发都白等一次超时）；④ 成功一次就复位失败计数（不因历史失败误开）。
"""

from __future__ import annotations

import json

import httpx
import pytest

from app.retrieval.rerank import CrossEncoderReranker
from app.retrieval.service import HybridSearch

EMBED = [0.0] * 1024


def _reranker(handler, **kw) -> CrossEncoderReranker:
    return CrossEncoderReranker(httpx.AsyncClient(transport=httpx.MockTransport(handler)),
                                'http://rerank.test', 'tok', **kw)


def _ok(scores: list[float]):
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={'code': 200, 'scores': scores})
    return handler


def _err(status: int):
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(status, text='boom')
    return handler


# ---------- 口径① 只改顺序 ----------

async def test_scores_reorder_and_truncate_to_top_k():
    r = _reranker(_ok([0.1, 0.9, 0.5]))
    out = await r.rerank('降噪', [(1, 'a'), (2, 'b'), (3, 'c')], 2)
    assert out.applied is True and out.reason is None
    assert out.ids == [2, 3]                      # 按分降序，且**只截 top_k**、没引入新 id
    assert set(out.scores) == {1, 2, 3}           # 全量分都留着（调用方拿它填 hits[].score）


async def test_tie_breaks_by_id_so_result_is_stable():
    r = _reranker(_ok([0.7, 0.7, 0.7]))
    out = await r.rerank('q', [(9, 'a'), (3, 'b'), (5, 'c')], 3)
    assert out.ids == [3, 5, 9]


# ---------- 口径② 不可用即回落 ----------

@pytest.mark.parametrize('status', [500, 503, 401])
async def test_http_error_degrades_instead_of_raising(status):
    r = _reranker(_err(status))
    out = await r.rerank('q', [(1, 'a')], 5)
    assert out.applied is False and out.reason == f'http-{status}'
    assert out.ids == []                          # 空 → 调用方保留 RRF 顺序


async def test_timeout_degrades():
    def handler(request: httpx.Request) -> httpx.Response:
        raise httpx.ReadTimeout('too slow', request=request)
    out = await _reranker(handler).rerank('q', [(1, 'a')], 5)
    assert out.applied is False and out.reason == 'ReadTimeout'


async def test_score_count_mismatch_is_not_trusted():
    out = await _reranker(_ok([0.5, 0.4])).rerank('q', [(1, 'a'), (2, 'b'), (3, 'c')], 3)
    assert out.applied is False and out.reason == 'shape-2!=3'


async def test_empty_candidates_short_circuits_without_calling_sidecar():
    called = []

    def handler(request: httpx.Request) -> httpx.Response:
        called.append(request)
        return httpx.Response(200, json={'scores': []})
    out = await _reranker(handler).rerank('q', [], 5)
    assert out.reason == 'no-candidates' and called == []


# ---------- 口径③ 熔断：打开后不再发请求 ----------

async def test_circuit_opens_after_threshold_and_stops_calling():
    hits = []

    def handler(request: httpx.Request) -> httpx.Response:
        hits.append(request)
        return httpx.Response(500, text='down')
    r = _reranker(handler, failure_threshold=2, cooldown_seconds=60.0, clock=lambda: 1000.0)
    assert (await r.rerank('q', [(1, 'a')], 5)).reason == 'http-500'
    assert (await r.rerank('q', [(1, 'a')], 5)).reason == 'http-500'
    assert len(hits) == 2
    out = await r.rerank('q', [(1, 'a')], 5)      # 第 3 发：熔断期内直接跳过
    assert out.reason == 'circuit-open'
    assert len(hits) == 2                         # 🔴 没有第三次真请求 —— 熔断的意义就在这里


async def test_circuit_closes_after_cooldown():
    now = {'t': 1000.0}
    hits = []

    def handler(request: httpx.Request) -> httpx.Response:
        hits.append(request)
        return httpx.Response(500, text='down')
    r = _reranker(handler, failure_threshold=1, cooldown_seconds=30.0, clock=lambda: now['t'])
    await r.rerank('q', [(1, 'a')], 5)
    now['t'] += 31.0                              # 冷却过去
    await r.rerank('q', [(1, 'a')], 5)
    assert len(hits) == 2                         # 冷却后重新试（不是永久熔断）


# ---------- 口径④ 成功即复位 ----------

async def test_success_resets_failure_counter():
    state = {'fail': True}

    def handler(request: httpx.Request) -> httpx.Response:
        if state['fail']:
            return httpx.Response(500, text='down')
        return httpx.Response(200, json={'scores': [0.9]})
    r = _reranker(handler, failure_threshold=2, clock=lambda: 1000.0)
    await r.rerank('q', [(1, 'a')], 5)
    state['fail'] = False
    assert (await r.rerank('q', [(1, 'a')], 5)).applied is True
    state['fail'] = True
    await r.rerank('q', [(1, 'a')], 5)             # 计数已复位 ⇒ 这一发还不到阈值
    assert r.circuit_open is False


# ---------- 装配层：精排接进去之后的两侧读数 ----------

class _Stub:
    """一个传输层扮 ES + Ollama + 精排 sidecar：ES 回**带正文**的 _source（精排要吃文本）。"""

    def __init__(self, rerank_status=200, scores=(0.1, 0.9)):
        self.requests: list[tuple[str, dict]] = []
        self.rerank_status, self.scores = rerank_status, list(scores)

    def transport(self) -> httpx.MockTransport:
        def handle(request: httpx.Request) -> httpx.Response:
            path = request.url.path
            body = json.loads(request.content.decode()) if request.content else {}
            self.requests.append((path, body))
            if path.endswith('/api/embeddings'):
                return httpx.Response(200, json={'embedding': EMBED})
            if path.endswith('/rerank'):
                if self.rerank_status != 200:
                    return httpx.Response(self.rerank_status, text='sidecar down')
                return httpx.Response(200, json={'code': 200, 'scores': self.scores})
            if 'terms' in body.get('query', {}):           # 精排取文本那一发
                ids = body['query']['terms']['product_id']
                return httpx.Response(200, json={'hits': {'hits': [
                    {'_id': str(i), '_source': {'product_id': i, 'name': f'商品{i}',
                                                'sub_title': '副标题', 'keywords': '关键词'}}
                    for i in ids]}})
            ids = [1, 2] if 'knn' in body else [2, 1]
            return httpx.Response(200, json={'hits': {'hits': [
                {'_id': str(i), '_source': {'product_id': i}} for i in ids]}})

        return httpx.MockTransport(handle)

    def rerank_calls(self) -> list[dict]:
        return [b for p, b in self.requests if p.endswith('/rerank')]


def _wired(stub: _Stub, **kw) -> HybridSearch:
    client = httpx.AsyncClient(transport=stub.transport())
    reranker = CrossEncoderReranker(client, 'http://rerank.test', 'tok')
    return HybridSearch(client, 'http://es.test', 'http://ollama.test',
                        reranker=reranker, rerank_pool=10, top_k=2, **kw)


async def test_default_pool_widens_recall_to_twenty():
    """批271：不传 `rerank_pool` 时（新缺省 20），启用精排会把 BM25 那一路的召回宽度从 `k` 放宽到 **20**。
    钉的是"缺省值真的走到召回宽度上"（不是只钉一个属性）—— 旧缺省 10、或没启用精排（宽度=k=2）都会让这条红。"""
    stub = _Stub(scores=(0.6, 0.4))
    client = httpx.AsyncClient(transport=stub.transport())
    reranker = CrossEncoderReranker(client, 'http://rerank.test', 'tok')
    svc = HybridSearch(client, 'http://es.test', 'http://ollama.test', reranker=reranker, top_k=2)
    await svc.search('降噪耳机', 'product')
    bm25 = [b for p, b in stub.requests if p.endswith('/_search') and 'knn' not in b][0]
    assert bm25['size'] == 20


async def test_applied_rerank_reorders_hits_and_flags_score_kind():
    stub = _Stub(scores=(0.95, 0.05))
    out = await _wired(stub).search('降噪耳机', 'product')
    assert out['rerankApplied'] is True and out['rerankReason'] is None
    assert out['scoreKind'] == 'rerank'
    assert out['rerankCandidates'] == 2
    assert out['hits'][0]['score'] > out['hits'][1]['score']
    pairs = stub.rerank_calls()[0]
    assert pairs['documents'] == ['商品1 副标题 关键词', '商品2 副标题 关键词']   # 真的是正文，不是 id


async def test_sidecar_down_keeps_rrf_order_and_still_returns_200():
    stub = _Stub(rerank_status=503)
    out = await _wired(stub, rrf_k=60, lexicon={}).search('降噪耳机', 'product')
    assert out['rerankApplied'] is False and out['rerankReason'] == 'http-503'
    assert out['scoreKind'] == 'rrf'
    assert out['rerankCandidates'] == 0
    ids = [h['id'] for h in out['hits']]
    assert len(ids) == 2                          # 🔴 精排坏了不影响结果集大小
