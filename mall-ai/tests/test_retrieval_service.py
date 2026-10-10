"""`HybridSearch` 装配层的判据：两次独立请求、`num_candidates ≥ 10×k`、缓存命中、故障收敛。

全部走假传输（不打真 ES / 真 Ollama）：这里测的是**我方发出去的请求形状**与**编排**，
真语料上的召回读数在 `probes/p8_hybrid_real.py`（商品面）与 `p11_faq_face.py`（faq 面）。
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
            # ES 的两路都从 _search 过：带 knn 的那次回 knn_ids，否则回 bm25_ids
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
    kw.setdefault('lexicon', LEXICON)     # 不带词表的话"同义不同措辞"压根归不到一起，那条判据会假红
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
        assert out['numCandidates'] == knn_body['knn']['num_candidates']   # 回显的数 = 真发出去的数


def test_default_rerank_pool_is_twenty():
    """批271：构造缺省的候选池也是 20（与 `Settings.rerank_candidates` 缺省同一个数 —— ⛔ 两处不许不一致，
    否则"不传参的调用方"会静默拿到旧宽度）。这里只钉构造缺省，接线（main.py 从 config 传）在那边。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    assert _service(rec).rerank_pool == 20


async def test_rrf_k_and_topk_are_echoed_from_config_not_hardcoded():
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    svc = _service(rec, rrf_k=42, top_k=7)
    out = await svc.search('手机', 'product')
    assert (out['rrfK'], out['topK']) == (42, 7)
    score = out['hits'][0]['score']
    # k 用在我方融合里（不进请求体），所以用**分数反证**：两路都第 1 ⇒ 2/(42+1)
    assert score == pytest.approx(2 / 43, abs=1e-6)
    # 🔴 硬一点：写死 60 的实现会得 2/61 = 0.032787，与上面差得远 ⇒ 这条不是恒真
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
    assert set(FACES) == {'product', 'faq', 'comment'}   # A2.1 三张面（comment 面 2026-09-29 落码）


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
    # canonical() 的字段顺序 = 文本|类目|price_min|price_max；原始措辞（"以内"、阿拉伯/中文写法）都不参与
    assert out['normalized'] == '|耳机||500.0'
    import hashlib
    assert out['cacheKey'].endswith(hashlib.sha1(out['normalized'].encode()).hexdigest())


# ---------- 故障与用法 ----------

async def test_unknown_corpus_is_value_error_not_fallback():
    rec = Recorder()
    svc = _service(rec)
    with pytest.raises(ValueError):
        # ⚠️ 2026-09-29：这条原先拿 comment 当「未知语料」，而 comment 面已落码 ⇒ 样本换成真不存在的面，
        #    否则它就悄悄不再测「未知面」这件事了（同名不同义的假绿）
        await svc.search('耳机', 'no-such-face')          # 未知面 ⇒ 用法错，不许悄悄回空
    assert rec.requests == []                            # 且**不该发出任何请求**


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
    """故障那一发不许进缓存 ⇒ **同一个实例**上把下游修好后，下一发必须真去问下游。

    写成"换一个新 service 再试"是假判据（新实例的缓存本来就空），所以这里翻 recorder 的状态。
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


# ---------- 类目词表拆复合词（本轮 in-situ 现证 bm25=0 之后补的） ----------

async def test_compound_word_is_split_and_category_goes_back_into_bm25_query():
    """「蓝牙耳机」在只有类目词表、没有别名表时：拆成 类目=耳机 + 残余=蓝牙，
    🔴 而**发给 ES 的 BM25 检索式必须两个都带上** —— 只发残余词等于自己把召回打掉。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    client = httpx.AsyncClient(transport=rec.transport())
    svc = HybridSearch(client, 'http://es.test', 'http://ollama.test',
                       categories=['耳机', '手机'], top_k=5)
    out = await svc.search('500 以内的蓝牙耳机', 'product')
    bm25_body = [b for p_, b in rec.requests if p_.endswith('/_search') and 'knn' not in b][0]
    matcher = bm25_body['query']['bool']['should'][0]['multi_match']
    # 缓存键里是规范类目，检索式里是**字面词**（两件事分开；把规范词塞进检索式会把字面召回打掉）
    assert matcher['query'] == '蓝牙 耳机', matcher['query']
    assert out['normalized'] == '蓝牙|耳机||500.0'
    import hashlib
    # 键 = 归一后的 sha1（🔴 不是字面词、也不是整个原始串）；格式 corpus|sha1hex
    assert out['cacheKey'] == f'product|{hashlib.sha1(out["normalized"].encode()).hexdigest()}'


async def test_no_category_vocab_degrades_to_raw_query_not_crash():
    """词表取不到（portal 没起）⇒ 空表起步：检索式回原始串，服务不炸、也不假装拆过词。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    client = httpx.AsyncClient(transport=rec.transport())
    svc = HybridSearch(client, 'http://es.test', 'http://ollama.test', top_k=5)
    out = await svc.search('蓝牙耳机', 'product')
    assert out['normalized'].startswith('蓝牙耳机|')          # 没词表 ⇒ 不拆，复合词原样进文本
    bm25_body = [b for p_, b in rec.requests if p_.endswith('/_search') and 'knn' not in b][0]
    assert bm25_body['query']['bool']['should'][0]['multi_match']['query'] == '蓝牙耳机'


async def test_alias_table_still_wins_over_substring_split():
    """有别名表时优先整词映射（`蓝牙耳机`→`耳机`，不留残余 `蓝牙`）—— 最长匹配的那条规矩不能被拆词顶掉。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    client = httpx.AsyncClient(transport=rec.transport())
    svc = HybridSearch(client, 'http://es.test', 'http://ollama.test',
                       lexicon={'蓝牙耳机': '耳机'}, categories=['耳机'], top_k=5)
    out = await svc.search('500 以内的蓝牙耳机', 'product')
    assert out['normalized'] == '|耳机||500.0'


async def test_alias_path_pins_surface_to_bm25_and_canonical_to_cache_key():
    """⑪ 别名表残留：别名路径的「字面词 / 规范词」分工**单独**钉一条 ——
    此前这条对子只有**类目**路径有（下面 `T恤` 那条），别名路径没人钉 ⇒ 谁把两者弄反都无人拦。

    映射 `智能手机 → 手机通讯`（规范词取真类目名）：发给 ES 的 BM25 检索式必须是**字面词 `智能手机`**
    （ES 索引里存的就是这个词面），⛔ 不是规范词 `手机通讯`；缓存键则**只吃规范词**。
    把规范词塞进检索式 = 09-29 定稿前那个"自己把字面召回想掉"的错。
    """
    import hashlib
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    client = httpx.AsyncClient(transport=rec.transport())
    svc = HybridSearch(client, 'http://es.test', 'http://ollama.test',
                       lexicon={'智能手机': '手机通讯'}, top_k=5)
    out = await svc.search('智能手机', 'product')
    body = [b for p_, b in rec.requests if p_.endswith('/_search') and 'knn' not in b][0]
    matcher = body['query']['bool']['should'][0]['multi_match']
    # 字面词进检索式；规范词**不**进（它只该出现在缓存键侧）
    assert matcher['query'] == '智能手机', matcher['query']
    assert '手机通讯' not in matcher['query'], matcher['query']
    # 缓存键侧：只有规范词，没有字面词
    assert out['normalized'] == '|手机通讯||', out['normalized']
    assert out['cacheKey'] == f'product|{hashlib.sha1(out["normalized"].encode()).hexdigest()}'


async def test_category_with_latin_letters_still_splits_after_case_folding():
    """🔴 本轮现证的缺陷：文本被 NFKC+小写折叠过，类目名没有 ⇒ 含拉丁字母的类目（`T恤`）永远匹配不上、
    拆词静默不生效。修法 = 词表过同一个折叠函数再比对（键折叠、值原样回显）。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    client = httpx.AsyncClient(transport=rec.transport())
    svc = HybridSearch(client, 'http://es.test', 'http://ollama.test',
                       categories=['T恤', '男鞋'], top_k=5)
    out = await svc.search('短袖T恤男', 'product')
    assert 'T恤' in out['normalized'], out['normalized']          # 规范类目进缓存键
    bm25_body = [b for p_, b in rec.requests if p_.endswith('/_search') and 'knn' not in b][0]
    # 检索式拿的是**折叠后的字面词** `t恤`（ES 里存的就是这个词面），不是规范名
    assert 't恤' in bm25_body['query']['bool']['should'][0]['multi_match']['query'], \
        bm25_body['query']['bool']['should'][0]['multi_match']['query']


# ---------- 价格区间下推 ES filter（批266 · Wave B / B1） ----------

RANGE_500 = {'range': {'price': {'lte': 500.0}}}


def _both_bodies(rec: Recorder) -> tuple[dict, dict]:
    searches = _searches(rec)
    bm25 = [b for b in searches if 'knn' not in b][0]
    knn = [b for b in searches if 'knn' in b][0]
    return bm25, knn


async def test_price_upper_bound_pushes_range_into_both_legs():
    """归一层早已解出 `price_max`，批266 之前它**只进缓存键、不进请求体**。
    🔴 下推必须**两路都带**：只筛 BM25 那一路，超预算文档照样从 kNN 混进 RRF（融合层分不出来源）。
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
    # 🔴 批267 / B2 起 kNN 那一路**同时**带在售闸 ⇒ 这一栏从"只有 range"变成"range 与在售闸同数组"。
    #    改的是加闸，⛔ 不是放宽：range 本身仍逐字必在。
    assert knn['knn']['filter'] == [*LIVE, *both]
    rec2 = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(rec2).search('500元以上的耳机', 'product')
    bm25, knn = _both_bodies(rec2)
    assert {'range': {'price': {'gte': 500.0}}} in bm25['query']['bool']['filter']
    assert knn['knn']['filter'] == [*LIVE, {'range': {'price': {'gte': 500.0}}}]


async def test_query_without_price_expression_gets_no_filter_at_all():
    """阳性对照的另一半：话里没价格 ⇒ 请求体里不许出现 `range`（⛔ 不许发 `{'lte': None}` 那种"什么都不是"的闸，
    它会把有价格列的文档全筛掉、把没列的也筛掉）。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(rec).search('耳机', 'product')
    assert not any('range' in json.dumps(b) for b in _searches(rec)), _searches(rec)


async def test_faq_face_gets_no_price_range():
    """faq / comment 面**没有 price 列**（`Face.price_field` 为空）⇒ 不许下推：range 打在未映射字段上
    会把该面**全部**文档筛掉，那是"筛没了"不是"筛准了"。
    同一句话打商品面必须有 range —— ⛔ 没有这半条，上一句的"没有"证明不了任何事（AGENTS §6.1）。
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
    """`price_filters()` 的两个闸门单钉：面（有无 price 列）+ 归一是否真解出数。"""
    from app.retrieval.normalize import normalize_query
    nq = normalize_query('500元以内的耳机')
    assert HybridSearch.price_filters(FACES['product'], nq) == [RANGE_500]
    assert HybridSearch.price_filters(FACES['faq'], nq) == []
    assert HybridSearch.price_filters(FACES['comment'], nq) == []
    assert HybridSearch.price_filters(FACES['product'], normalize_query('耳机')) == []


async def test_price_range_is_anded_with_the_status_gates():
    """价格闸必须和 `publish/delete` 落在**同一个 `filter` 数组**（AND 语义）。
    塞进 `should` 就变成"可满足即算命中"= 预算筛形同没筛，而指标读数看不出来。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(rec).search('500元以内的耳机', 'product')
    bm25, _ = _both_bodies(rec)
    bools = bm25['query']['bool']
    assert {'term': {'publish_status': 1}} in bools['filter']
    assert {'term': {'delete_status': 0}} in bools['filter']
    assert RANGE_500 in bools['filter']
    assert 'range' not in json.dumps(bools.get('should', [])), bools['should']


async def test_different_budgets_do_not_share_a_cache_entry():
    """下推之后缓存键与请求体**必须一起吃价格区间**：两个预算共用一项 = 拿 500 的结果答 300 的问题，
    而且指标读数会稳定地"看起来对"（缓存命中不产生新请求，ES 侧的闸再严也量不出来）。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    svc = _service(rec)
    first = await svc.search('500元以内的耳机', 'product')
    after_first = len(rec.requests)
    second = await svc.search('300元以内的耳机', 'product')
    assert second['cacheHit'] is False and first['cacheKey'] != second['cacheKey']
    # 一次 fill = BM25 + embed + kNN 三发下游请求
    assert len(rec.requests) == after_first + 3, '新预算没重新问下游 ⇒ 拿的是 500 那一项的缓存'
    latest_bm25 = [b for b in _searches(rec) if 'knn' not in b][-1]   # 最近那一发，不是 500 那发
    assert {'range': {'price': {'lte': 300.0}}} in latest_bm25['query']['bool']['filter'], latest_bm25
    third = await svc.search('500元以内的耳机', 'product')      # 同预算再问 ⇒ 命中，且一条下游都不发
    assert third['cacheHit'] is True and len(rec.requests) == after_first + 3


# ---------- 在售闸接进 kNN 那一路（批267 · Wave B / B2） ----------

LIVE = [{'term': {'publish_status': 1}}, {'term': {'delete_status': 0}}]


def _knn_body(rec: Recorder) -> dict:
    return [b for b in _searches(rec) if 'knn' in b][0]


def _bm25_body(rec: Recorder) -> dict:
    return [b for b in _searches(rec) if 'knn' not in b][0]


async def test_product_knn_leg_now_carries_the_live_gate():
    """批267 之前只有 `bm25()` 带在售闸 ⇒ 下架/已删文档从向量路混进 RRF。
    一万条基准索引上现证漏 **352 席**（`.qoder-tmp/b267-blast.json` 的 `legTotals.knn`），九档全中。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(rec).search('耳机', 'product')
    assert _knn_body(rec)['knn']['filter'] == LIVE
    assert _bm25_body(rec)['query']['bool']['filter'] == LIVE


async def test_both_legs_get_the_identical_gate_list():
    """反分叉钉：两路的闸出自**同一个 `gates`**，不是各写一遍。
    带预算时也要逐字相等 —— 一路筛预算一路不筛，融合层看不出差别（批266 变异 M2 同一条口径）。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(rec).search('500元以内的耳机', 'product')
    assert _bm25_body(rec)['query']['bool']['filter'] == _knn_body(rec)['knn']['filter'] \
        == [*LIVE, RANGE_500]


async def test_gate_content_has_one_source_only_the_face_declaration():
    """闸的**内容**只有一处真值 = `FACES['product'].filters`（⛔ 不许在两路里各抄一份字面量）。
    这条把"请求里那份 == Face 里那份"钉住 ⇒ 以后加一栏（如 `new_status`）只能改 Face。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(rec).search('耳机', 'product')
    assert _knn_body(rec)['knn']['filter'] == FACES['product'].filters
    assert _knn_body(rec)['knn']['filter'].count({'term': {'publish_status': 1}}) == 1, '同一把闸发两遍'


async def test_faq_knn_leg_still_gets_no_filter_key_at_all():
    """faq / comment 面 `face.filters` 是空表 ⇒ `gates` 为空 ⇒ ⛔ 连 `filter` 这一栏都不发
    （批266 立的"缺省请求体逐字不变"这条契约不能被 B2 挤掉）。
    🔴 阳性对照 = 同一条问法打**商品面**必须带闸，否则上面那句"没有"证明不了任何事（AGENTS §6.1）。"""
    rec = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(rec).search('退款政策', 'faq')
    faq_knn = [b for p, b in rec.requests if p.endswith('/_search') and 'faq' in p and 'knn' in b]
    assert faq_knn, 'faq 面没打到 ai_faq_vector 的 kNN 那一路'
    assert all('filter' not in b['knn'] for b in faq_knn), faq_knn
    prod = Recorder(bm25_ids=[1], knn_ids=[1])
    await _service(prod).search('退款政策', 'product')
    assert _knn_body(prod)['knn']['filter'] == LIVE, '同句在商品面也没带闸 ⇒ 上面那条"没有"是假的'


async def test_knn_without_filters_still_sends_a_bare_knn_body():
    """`es_hybrid.knn()` **不传** `filters` 时的缺省形状仍不许长出新栏位（评测器与旧调用方靠这条）。
    顺带钉住 `num_candidates ≥ 10×k` 那张卡没被 B2 挤掉。"""
    from app.retrieval.es_hybrid import EsHybrid
    rec = Recorder(bm25_ids=[1], knn_ids=[7])
    es = EsHybrid(httpx.AsyncClient(transport=rec.transport()), 'http://es.test')
    assert await es.knn([0.0] * 1024, k=3) == [7]
    body = _knn_body(rec)
    assert 'filter' not in body['knn'], body['knn']
    assert body['knn']['num_candidates'] >= 10 * body['knn']['k']


class _FilterHonoringEs:
    """假 ES：**真的按请求里的 `publish_status` 闸筛**（`Recorder` 不看请求体 ⇒ 测不出"闸有没有生效"）。"""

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
    """行为面（不只是请求体形状）：拿"会真筛的假 ES"跑完整条链路 ⇒ 下架品进不了融合后的 top10。
    🔴 阳性对照用同一枚假 ES：不带闸的 `knn()` 必须**能**拿到它，否则上一句"没拿到"是恒真的。"""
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
