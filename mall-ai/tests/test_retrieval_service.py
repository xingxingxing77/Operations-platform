"""混合检索服务（HybridSearch 装配层）的单元测试。

覆盖点：BM25 与 kNN 两次独立请求及请求体形状、num_candidates >= 10×k、查询归一与缓存命中、
故障收敛。全部使用 mock 传输（不访问真实 ES 或 Ollama）：这里验证的是发出的请求形状与编排逻辑；
真实语料上的召回质量由评估脚本（probes/p8_hybrid_real.py、p11_faq_face.py）另行度量。
"""

from __future__ import annotations

import json

import httpx
import pytest

from app.retrieval.service import FACES, HybridSearch, SearchUnavailable

EMBED = [0.0] * 1024


def _hits(ids: list[int]) -> dict:
    return {'hits': {'total': {'value': len(ids)}, 'hits': [{'_id': str(i), '_source': {'product_id': i}}
                                                            for i in ids]}}


class Recorder:
    """一个传输层同时扮 ES 与 Ollama，并把每次请求的 body 记下来。"""

    def __init__(self, bm25_ids=(), knn_ids=(), es_status=200, embed_status=200):
        self.requests: list[tuple[str, dict]] = []
        self.bm25_ids, self.knn_ids = list(bm25_ids), list(knn_ids)
        self.es_status, self.embed_status = es_status, embed_status
        self.faces_returning = {'product': _hits(bm25_ids), 'faq': _hits(bm25_ids)}

    def transport(self) -> httpx.MockTransport:
        def handle(request: httpx.Request) -> httpx.Response:
            body = json.loads(request.content.decode()) if request.content else {}
            path = request.url.path
            self.requests.append((path, body))
            if path.endswith('/api/embeddings'):
                if self.embed_status != 200:
                    return httpx.Response(self.embed_status, text='ollama down')
                return httpx.Response(200, json={'embedding': EMBED})
            # ES 的 BM25 与 kNN 两路请求都经过 _search 端点：请求体带 knn 时返回 knn 结果，否则返回 BM25 结果
            if self.es_status != 200:
                return httpx.Response(self.es_status, text='es down')
            if 'knn' in body:
                ids = self.knn_ids
                src = self.knn_ids
            else:
                ids = self.bm25_ids
                src = self.bm25_ids
            return httpx.Response(200, json={'hits': {'hits': [
                {'_id': str(i), '_source': {('product_id' if 'product' in path else 'faq_id'): i}}
                for i in src]}})
        return httpx.MockTransport(handle)


LEXICON = {'蓝牙耳机': '耳机', '耳麦': '耳机', '耳机': '耳机'}


def _service(recorder: Recorder, **kw) -> HybridSearch:
    client = httpx.AsyncClient(transport=recorder.transport())
    kw.setdefault('lexicon', LEXICON)     # 不配同义词表时，"同义不同措辞"的查询无法归一到同一键，缓存命中相关断言就不会生效
    return HybridSearch(client, 'http://es.test', 'http://ollama.test', **kw)


def _searches(recorder: Recorder) -> list[dict]:
    return [b for p, b in recorder.requests if p.endswith('/_search')]


# ---------- 编排与请求形状 ----------

async def test_two_independent_requests_and_merge():
    rec = Recorder(bm25_ids=[1, 2, 3], knn_ids=[3, 4])
    svc = _service(rec, top_k=5)
    out = await svc.search('降噪耳机', 'product')
    searches = _searches(rec)
    assert len(searches) == 2, '🔴 BM25 与 kNN 必须是两次独立请求（探针⑤ 现证服务端没有 retriever）'
    assert any('knn' in b for b in searches) and any('query' in b for b in searches)
    assert out['hits'][0]['id'] == 3                      # 两路都有的 3 号名次最好 ⇒ 融合后第一
    assert [h['id'] for h in out['hits']] == [3, 1, 2, 4]
    assert out['bm25Ids'] == [1, 2, 3] and out['knnIds'] == [3, 4]


async def test_num_candidates_is_at_least_ten_times_k():
    for k in (5, 8, 20):
        rec = Recorder(bm25_ids=[1], knn_ids=[2])
        svc = _service(rec, top_k=k)
        out = await svc.search('耳机', 'product')
        knn_body = [b for b in _searches(rec) if 'knn' in b][0]
        assert knn_body['knn']['num_candidates'] >= 10 * k
        assert out['numCandidates'] == knn_body['knn']['num_candidates']   # 响应回显的 numCandidates 必须等于实际发出的值


def test_default_rerank_pool_is_twenty():
    """构造 HybridSearch 时不传参，候选池缺省值也必须是 20，与 Settings.rerank_candidates 的缺省一致。
    两处不一致会让不传参的调用方静默拿到旧的宽度。这里只验证类构造缺省；
    从配置接线（main.py 传参）在别处测试。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    assert _service(rec).rerank_pool == 20


async def test_rrf_k_and_topk_are_echoed_from_config_not_hardcoded():
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    svc = _service(rec, rrf_k=42, top_k=7)
    out = await svc.search('手机', 'product')
    assert (out['rrfK'], out['topK']) == (42, 7)
    score = out['hits'][0]['score']
    # rrf_k 只参与我方本地融合、不进请求体，所以用分数反证：两路都排第 1 ⇒ 得分 = 2/(42+1)
    assert score == pytest.approx(2 / 43, abs=1e-6)
    # 再加一条区分度：若实现把 k 写死为 60，得分会是 2/61 = 0.032787，与上面的期望值相差明显
    assert abs(score - 2 / 61) > 1e-3, '分数与 rrf_k=60 无法区分 ⇒ 说明 k 没真从配置走'


async def test_product_face_carries_publish_and_delete_filters():
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    svc = _service(rec)
    await svc.search('耳机', 'product')
    bm25_body = [b for b in _searches(rec) if 'knn' not in b][0]
    filters = bm25_body['query']['bool']['filter']
    assert {'term': {'publish_status': 1}} in filters and {'term': {'delete_status': 0}} in filters


async def test_faq_face_targets_its_own_index_and_id_field():
    rec = Recorder(bm25_ids=[11], knn_ids=[11])
    svc = _service(rec)
    out = await svc.search('退款要多久', 'faq')
    assert any('/ai_faq_vector/_search' in p for p, _ in rec.requests), 'faq 面不许打到商品索引'
    assert out['hits'][0]['id'] == 11
    assert set(FACES) == {'product', 'faq', 'comment'}   # 三张检索面：product、faq、comment


# ---------- 归一 + 缓存端到端 ----------

async def test_two_synonyms_cost_only_one_round_trip():
    rec = Recorder(bm25_ids=[1, 2], knn_ids=[2, 3])
    svc = _service(rec)
    first = await svc.search('500 以内的蓝牙耳机', 'product')
    after_first = len(rec.requests)
    second = await svc.search('≤五百的耳麦', 'product')
    assert len(rec.requests) == after_first, '🔴 命中缓存后一条下游请求都不该再发（embed 也算下游）'
    assert first['cacheHit'] is False and second['cacheHit'] is True
    assert first['hits'] == second['hits']
    assert first['cacheKey'] == second['cacheKey']


async def test_cache_key_is_over_normalized_text_not_raw():
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    svc = _service(rec)
    out = await svc.search('500 以内的蓝牙耳机', 'product')
    assert out['cacheKey'].startswith('product|')
    # canonical() 的字段顺序 = 文本|类目|price_min|price_max；原始措辞（"以内"、阿拉伯/中文数字）不参与键计算
    assert out['normalized'] == '|耳机||500.0'
    import hashlib
    assert out['cacheKey'].endswith(hashlib.sha1(out['normalized'].encode()).hexdigest())


# ---------- 故障与用法 ----------

async def test_unknown_corpus_is_value_error_not_fallback():
    rec = Recorder()
    svc = _service(rec)
    with pytest.raises(ValueError):
        # 早期版本用 comment 当"未知语料"，comment 面实现后那样就测不到未知面了；
        # 现在换成真实不存在的面名，保证这条仍然在测"未知面抛 ValueError"
        await svc.search('耳机', 'no-such-face')          # 未知检索面 ⇒ 属于用法错误，应抛异常而不是静默返回空
    assert rec.requests == []                            # 且不应发出任何下游请求


async def test_es_failure_converges_to_search_unavailable():
    rec = Recorder(es_status=503)
    svc = _service(rec)
    with pytest.raises(SearchUnavailable):
        await svc.search('耳机', 'product')


async def test_embedding_failure_converges_to_search_unavailable():
    rec = Recorder(embed_status=500)
    svc = _service(rec)
    with pytest.raises(SearchUnavailable):
        await svc.search('耳机', 'product')


async def test_failed_search_is_not_cached():
    """失败的结果不写缓存：同一个实例上下游恢复后，下一次查询必须真正重新访问下游。

    如果写成"新建一个 service 再试"，新实例的缓存本来就是空的，断言不成立；
    所以这里在同一个 recorder 上把故障状态改回正常。
    """
    rec = Recorder(es_status=503)
    svc = _service(rec)
    with pytest.raises(SearchUnavailable):
        await svc.search('耳机', 'product')
    assert len(rec.requests) == 1                       # 只发了一次（第二路没走完就抛了）

    rec.es_status = 200                                 # 下游修好，同一个实例、同一条 query
    out = await svc.search('耳机', 'product')
    assert out['cacheHit'] is False, '故障结果被缓存住了 ⇒ 降级会被钉死 10 分钟'
    assert len(rec.requests) >= 3


# ---------- 类目词表拆分复合词 ----------

async def test_compound_word_is_split_and_category_goes_back_into_bm25_query():
    """「蓝牙耳机」在只有类目词表、没有别名表时：拆成 类目=耳机 + 残余词=蓝牙。
    发给 ES 的 BM25 检索式必须两个词都带上——只发残余词会无谓地损失召回。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    client = httpx.AsyncClient(transport=rec.transport())
    svc = HybridSearch(client, 'http://es.test', 'http://ollama.test',
                       categories=['耳机', '手机'], top_k=5)
    out = await svc.search('500 以内的蓝牙耳机', 'product')
    bm25_body = [b for p_, b in rec.requests if p_.endswith('/_search') and 'knn' not in b][0]
    matcher = bm25_body['query']['bool']['should'][0]['multi_match']
    # 缓存键里放规范类目，检索式里放字面词：两者用途不同。把规范词塞进检索式会匹配不到 ES 中的原词面
    assert matcher['query'] == '蓝牙 耳机', matcher['query']
    assert out['normalized'] == '蓝牙|耳机||500.0'
    import hashlib
    # 键 = 归一化文本的 sha1（不是字面词、也不是整个原始查询串）；格式为 corpus|sha1hex
    assert out['cacheKey'] == f'product|{hashlib.sha1(out["normalized"].encode()).hexdigest()}'


async def test_no_category_vocab_degrades_to_raw_query_not_crash():
    """词表取不到（例如 portal 服务没起）⇒ 以空词表起步：检索式退回原始查询串，服务不崩溃，也不假装做过拆词。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    client = httpx.AsyncClient(transport=rec.transport())
    svc = HybridSearch(client, 'http://es.test', 'http://ollama.test', top_k=5)
    out = await svc.search('蓝牙耳机', 'product')
    assert out['normalized'].startswith('蓝牙耳机|')          # 没有词表 ⇒ 不拆词，复合词原样保留在文本里
    bm25_body = [b for p_, b in rec.requests if p_.endswith('/_search') and 'knn' not in b][0]
    assert bm25_body['query']['bool']['should'][0]['multi_match']['query'] == '蓝牙耳机'


async def test_alias_table_still_wins_over_substring_split():
    """有别名表时优先做整词映射（`蓝牙耳机`→`耳机`，不留残余 `蓝牙`）：最长匹配优先的规则不应被类目拆词覆盖。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    client = httpx.AsyncClient(transport=rec.transport())
    svc = HybridSearch(client, 'http://es.test', 'http://ollama.test',
                       lexicon={'蓝牙耳机': '耳机'}, categories=['耳机'], top_k=5)
    out = await svc.search('500 以内的蓝牙耳机', 'product')
    assert out['normalized'] == '|耳机||500.0'


async def test_alias_path_pins_surface_to_bm25_and_canonical_to_cache_key():
    """单独验证别名路径下"字面词 / 规范词"的分工（此前只有类目路径有对应测试，别名路径没有）。

    映射 `智能手机 → 手机通讯`（规范词取真实类目名）：
    发给 ES 的 BM25 检索式必须是字面词 `智能手机`（ES 索引里存储的就是这个词面），
    不能用规范词 `手机通讯`；缓存键则只用规范词。
    两者弄反会匹配不到文档或让同义词无法共享缓存。
    """
    import hashlib
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    client = httpx.AsyncClient(transport=rec.transport())
    svc = HybridSearch(client, 'http://es.test', 'http://ollama.test',
                       lexicon={'智能手机': '手机通讯'}, top_k=5)
    out = await svc.search('智能手机', 'product')
    body = [b for p_, b in rec.requests if p_.endswith('/_search') and 'knn' not in b][0]
    matcher = body['query']['bool']['should'][0]['multi_match']
    # 检索式应使用字面词；规范词不应出现在检索式里（只出现在缓存键一侧）
    assert matcher['query'] == '智能手机', matcher['query']
    assert '手机通讯' not in matcher['query'], matcher['query']
    # 缓存键一侧：只包含规范词，不包含字面词
    assert out['normalized'] == '|手机通讯||', out['normalized']
    assert out['cacheKey'] == f'product|{hashlib.sha1(out["normalized"].encode()).hexdigest()}'


async def test_category_with_latin_letters_still_splits_after_case_folding():
    """查询文本会经 NFKC + 小写折叠，类目名如果不做同样处理，含拉丁字母的类目（如 `T恤`）将永远匹配不上，
    拆词会静默失效。修法：词表先过同一个折叠函数再比对（键折叠，值原样保留）。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    client = httpx.AsyncClient(transport=rec.transport())
    svc = HybridSearch(client, 'http://es.test', 'http://ollama.test',
                       categories=['T恤', '男鞋'], top_k=5)
    out = await svc.search('短袖T恤男', 'product')
    assert 'T恤' in out['normalized'], out['normalized']          # 规范类目名进入缓存键
    bm25_body = [b for p_, b in rec.requests if p_.endswith('/_search') and 'knn' not in b][0]
    # 检索式使用折叠后的字面词 `t恤`（ES 索引里存的就是这个词面），不是规范名
    assert 't恤' in bm25_body['query']['bool']['should'][0]['multi_match']['query'], \
        bm25_body['query']['bool']['should'][0]['multi_match']['query']


# ---------- 价格区间下推 ES filter ----------

RANGE_500 = {'range': {'price': {'lte': 500.0}}}


def _both_bodies(rec: Recorder) -> tuple[dict, dict]:
    searches = _searches(rec)
    bm25 = [b for b in searches if 'knn' not in b][0]
    knn = [b for b in searches if 'knn' in b][0]
    return bm25, knn


async def test_price_upper_bound_pushes_range_into_both_legs():
    """归一层早已解析出 price_max，但早期版本只把它写进缓存键、不写进请求体。
    价格过滤必须两路（BM25 与 kNN）都带：只筛 BM25 一路时，超预算文档照样会从 kNN 路混进 RRF，
    融合层无法区分来源。
    """
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    svc = _service(rec)
    await svc.search('500元以内的耳机', 'product')
    bm25, knn = _both_bodies(rec)
    assert RANGE_500 in bm25['query']['bool']['filter'], bm25['query']['bool']['filter']
    assert RANGE_500 in knn['knn']['filter'], knn['knn']


async def test_price_range_pushes_both_bounds_and_min_only_gets_gte():
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    svc = _service(rec)
    await svc.search('300到800的耳机', 'product')
    both = [{'range': {'price': {'gte': 300.0, 'lte': 800.0}}}]
    bm25, knn = _both_bodies(rec)
    assert bm25['query']['bool']['filter'].count(both[0]) == 1
    # 按当前实现，kNN 一路同时带 range 与在售过滤 ⇒ filter 数组是两者并存。
    #    这里断言的是过滤条件变严格（增加在售过滤），range 条件本身仍必须逐字在数组里。
    assert knn['knn']['filter'] == [*LIVE, *both]
    rec2 = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(rec2).search('500元以上的耳机', 'product')
    bm25, knn = _both_bodies(rec2)
    assert {'range': {'price': {'gte': 500.0}}} in bm25['query']['bool']['filter']
    assert knn['knn']['filter'] == [*LIVE, {'range': {'price': {'gte': 500.0}}}]


async def test_query_without_price_expression_gets_no_filter_at_all():
    """对照用例：查询里没有价格表达 ⇒ 请求体里不应出现 range 条件。
    不应发送 `{'lte': None}` 这类无效过滤——它会把所有文档（有 price 列的和没有该列的）都筛掉。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(rec).search('耳机', 'product')
    assert not any('range' in json.dumps(b) for b in _searches(rec)), _searches(rec)


async def test_faq_face_gets_no_price_range():
    """faq / comment 面没有 price 列（`Face.price_field` 为空）⇒ 不做价格下推：
    range 打在未映射字段上会把该面全部文档筛掉，那是"全筛没了"而不是"筛准了"。
    同一条查询打商品面必须带 range——没有这半条对照，前面那句"没有"就证明不了任何事。
    """
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    svc = _service(rec)
    await svc.search('500元以内的退款政策', 'faq')
    faq_searches = [b for p, b in rec.requests if p.endswith('/_search') and 'faq' in p]
    assert faq_searches, 'faq 面没打到 ai_faq_vector'
    assert not any('range' in json.dumps(b) for b in faq_searches), faq_searches
    prod = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(prod).search('500元以内的退款政策', 'product')
    assert any(RANGE_500 in b['query']['bool']['filter'] for b in _searches(prod) if 'knn' not in b), \
        '同句在商品面也没下推 ⇒ 上面那条 faq 断言是假的'


def test_price_filters_are_gated_by_the_face_and_by_the_parsed_bounds():
    """单独验证 `price_filters()` 的两个前置条件：该面是否有 price 列 + 归一化是否真的解析出价格。"""
    from app.retrieval.normalize import normalize_query
    nq = normalize_query('500元以内的耳机')
    assert HybridSearch.price_filters(FACES['product'], nq) == [RANGE_500]
    assert HybridSearch.price_filters(FACES['faq'], nq) == []
    assert HybridSearch.price_filters(FACES['comment'], nq) == []
    assert HybridSearch.price_filters(FACES['product'], normalize_query('耳机')) == []


async def test_price_range_is_anded_with_the_status_gates():
    """价格过滤必须和 `publish/delete` 状态过滤落在同一个 `filter` 数组（AND 语义）。
    如果放进 `should`，就变成"满足任意一条即算命中"，预算过滤形同虚设，而指标读数上看不出来。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(rec).search('500元以内的耳机', 'product')
    bm25, _ = _both_bodies(rec)
    bools = bm25['query']['bool']
    assert {'term': {'publish_status': 1}} in bools['filter']
    assert {'term': {'delete_status': 0}} in bools['filter']
    assert RANGE_500 in bools['filter']
    assert 'range' not in json.dumps(bools.get('should', [])), bools['should']


async def test_different_budgets_do_not_share_a_cache_entry():
    """价格下推之后，缓存键与请求体必须同时区分价格区间：两个预算共用一项缓存，
    等于拿 500 元的结果回答 300 元的问题；而且缓存命中不产生新请求，指标读数会稳定地"看起来正常"，
    ES 侧的过滤是否生效反而量不出来。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    svc = _service(rec)
    first = await svc.search('500元以内的耳机', 'product')
    after_first = len(rec.requests)
    second = await svc.search('300元以内的耳机', 'product')
    assert second['cacheHit'] is False and first['cacheKey'] != second['cacheKey']
    # 一次缓存填充 = BM25 + embed + kNN 共三次下游请求
    assert len(rec.requests) == after_first + 3, '新预算没重新问下游 ⇒ 拿的是 500 那一项的缓存'
    latest_bm25 = [b for b in _searches(rec) if 'knn' not in b][-1]   # 取最近一次 BM25 请求，不是 500 元那次
    assert {'range': {'price': {'lte': 300.0}}} in latest_bm25['query']['bool']['filter'], latest_bm25
    third = await svc.search('500元以内的耳机', 'product')      # 同预算再问 ⇒ 命中，且一条下游都不发
    assert third['cacheHit'] is True and len(rec.requests) == after_first + 3


# ---------- 在售状态过滤应用于 kNN 路 ----------

LIVE = [{'term': {'publish_status': 1}}, {'term': {'delete_status': 0}}]


def _knn_body(rec: Recorder) -> dict:
    return [b for b in _searches(rec) if 'knn' in b][0]


def _bm25_body(rec: Recorder) -> dict:
    return [b for b in _searches(rec) if 'knn' not in b][0]


async def test_product_knn_leg_now_carries_the_live_gate():
    """早期版本只有 `bm25()` 带在售过滤 ⇒ 下架/已删除文档会从向量路混进 RRF。
    本用例验证 kNN 路现在也带同样的过滤；在 10000 条基准语料上，此前漏进 352 条下架结果。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(rec).search('耳机', 'product')
    assert _knn_body(rec)['knn']['filter'] == LIVE
    assert _bm25_body(rec)['query']['bool']['filter'] == LIVE


async def test_both_legs_get_the_identical_gate_list():
    """防止两路过滤条件分叉：BM25 与 kNN 的 filter 必须出自同一处定义，不是各写一遍。
    带价格区间时也要逐字相等——一路筛预算、另一路不筛，融合层看不出差别。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(rec).search('500元以内的耳机', 'product')
    assert _bm25_body(rec)['query']['bool']['filter'] == _knn_body(rec)['knn']['filter'] \
        == [*LIVE, RANGE_500]


async def test_gate_content_has_one_source_only_the_face_declaration():
    """过滤条件内容只有一处定义 = `FACES['product'].filters`，两路不应各自复制一份字面量。
    这条断言"请求体里的 filter == Face 定义里的 filters"⇒ 以后新增过滤列（如 `new_status`）只改 Face 定义即可。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(rec).search('耳机', 'product')
    assert _knn_body(rec)['knn']['filter'] == FACES['product'].filters
    assert _knn_body(rec)['knn']['filter'].count({'term': {'publish_status': 1}}) == 1, '同一把闸发两遍'


async def test_faq_knn_leg_still_gets_no_filter_key_at_all():
    """faq / comment 面的 `face.filters` 是空列表 ⇒ 生成不出任何过滤 ⇒ 连请求体的 `filter` 字段都不发送
    （"不传过滤时请求体逐字不变"这个对外契约必须保持）。
    对照用例：同一条查询打商品面必须带过滤，否则上面这句"没有 filter"证明不了任何事。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(rec).search('退款政策', 'faq')
    faq_knn = [b for p, b in rec.requests if p.endswith('/_search') and 'faq' in p and 'knn' in b]
    assert faq_knn, 'faq 面没打到 ai_faq_vector 的 kNN 那一路'
    assert all('filter' not in b['knn'] for b in faq_knn), faq_knn
    prod = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(prod).search('退款政策', 'product')
    assert _knn_body(prod)['knn']['filter'] == LIVE, '同句在商品面也没带闸 ⇒ 上面那条"没有"是假的'


async def test_knn_without_filters_still_sends_a_bare_knn_body():
    """`es_hybrid.knn()` 不传 `filters` 参数时，默认请求体不应多出任何新字段（评测器和旧调用方依赖这一形状）。
    顺带确认 `num_candidates >= 10×k` 的约定仍然有效。"""
    from app.retrieval.es_hybrid import EsHybrid
    rec = Recorder(bm25_ids=[1], knn_ids=[7])
    es = EsHybrid(httpx.AsyncClient(transport=rec.transport()), 'http://es.test')
    assert await es.knn([0.0] * 1024, k=3) == [7]
    body = _knn_body(rec)
    assert 'filter' not in body['knn'], body['knn']
    assert body['knn']['num_candidates'] >= 10 * body['knn']['k']


class _FilterHonoringEs:
    """会真正按请求里的 `publish_status` 过滤条件筛选结果的假 ES。
    （`Recorder` 不看请求体内容，测不出"过滤条件是否真的生效"，所以另立这一个假件。）"""

    def __init__(self, live_ids, off_ids):
        self.ids = list(live_ids) + list(off_ids)
        self.off = set(off_ids)

    def transport(self) -> httpx.MockTransport:
        def handle(request: httpx.Request) -> httpx.Response:
            body = json.loads(request.content.decode()) if request.content else {}
            path = request.url.path
            if path.endswith('/api/embeddings'):
                return httpx.Response(200, json={'embedding': EMBED})
            gates = (body.get('knn') or {}).get('filter') or \
                ((body.get('query') or {}).get('bool') or {}).get('filter') or []
            gated = any(isinstance(g, dict) and (g.get('term') or {}).get('publish_status') == 1
                        for g in gates)
            kept = [i for i in self.ids if not (i in self.off and gated)]
            return httpx.Response(200, json={'hits': {'hits': [
                {'_id': str(i), '_source': {'product_id': i}} for i in kept]}})
        return httpx.MockTransport(handle)


async def test_a_filter_honoring_es_keeps_the_off_shelf_doc_out_of_the_merged_hits():
    """行为验证（不只是请求体形状）：用"会真过滤的假 ES"跑完整链路 ⇒ 下架商品不会进入融合后的前 10 条。
    对照用同一个假 ES：不带 filters 调用 `knn()` 必须能取到下架商品，否则上面那句"取不到"就与实现无关、永远成立。"""
    from app.retrieval.es_hybrid import EsHybrid
    fake = _FilterHonoringEs(live_ids=[1, 2, 3], off_ids=[98, 99])
    svc = HybridSearch(httpx.AsyncClient(transport=fake.transport()),
                       'http://es.test', 'http://ollama.test', lexicon=LEXICON, top_k=5)
    out = await svc.search('耳机', 'product')
    got = [h['id'] for h in out['hits']]
    assert not (set(got) & fake.off), got
    assert not (set(out['knnIds']) & fake.off), 'kNN 那一路还在交下架品 ⇒ B2 没生效'
    bare = EsHybrid(httpx.AsyncClient(transport=fake.transport()), 'http://es.test')
    assert 99 in await bare.knn([0.0] * 1024, k=5), '假 ES 根本没在筛 ⇒ 上面的断言恒真'
    assert 99 not in await bare.knn([0.0] * 1024, k=5, filters=LIVE)
