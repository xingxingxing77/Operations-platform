"""混合检索的装配层。

一条链路：归一 → 缓存键 → embedding → BM25 与 kNN 两次独立请求 → 客户端 RRF 融合 → 结果。
以下三件事集中在这一层保证，而不是散在调用方：
  1. 缓存键只基于归一后的查询，同一意图的不同措辞命中同一缓存项；
  2. `num_candidates >= 10 × top-k`，并把实际使用的 `k`/`num_candidates` 随结果一起返回；
  3. 下游（ES 或 embedding）任何不可用都收敛成 `SearchUnavailable`，对外是 200 加降级标记，而不是 500。
"""

from __future__ import annotations

from dataclasses import dataclass

import httpx

from app.retrieval.cache import QueryCache
from app.retrieval.embedding import Embedder, EmbeddingError
from app.retrieval.es_hybrid import EsError, EsHybrid
from app.retrieval.comment_face import COMMENT_INDEX  # 索引名的唯一来源，其他地方直接引用这里，不另抄一份
from app.retrieval.faq_face import FAQ_INDEX
from app.retrieval.fusion import rrf_merge
from app.retrieval.normalize import normalize_query
from app.retrieval.rerank import CrossEncoderReranker


class SearchUnavailable(RuntimeError):
    """ES 或 embedding 不可用。调用方翻成 200 + `X-AI-Fallback: true`。"""


@dataclass(frozen=True)
class Face:
    key: str
    index: str
    id_field: str
    fields: list[str]
    filters: list[dict]
    # 精排需要纯文本，因此这里是不带修饰的裸字段名；`fields` 一栏才允许写 multi_match 的 `名^权重` 形式
    rerank_fields: list[str]
    # 该面是否有数值价格列：有，归一层解出的预算区间才能下推成 ES 的 range filter；
    # 留空表示该面没有这一列，此时不下推——range 打在未映射字段上会把该面全部文档筛掉。
    price_field: str = ''


FACES: dict[str, Face] = {
    # 商品面不做字段 boost。`multi_match` 不写 `type` 时 ES 默认 `best_fields`，
    # 即取各字段得分最高的一项而不是相加，所以 `^3/^2/^2` 这类权重的作用不是"信息更多"，
    # 而是让 name 更容易胜出。在同一份标注集上实测：去掉 boost 后 `longtail` 与 `crosslingual`
    # 两切的 nDCG 明显提升；反过来把 `name` 权重抬到 ^6 会显著损害 `crosslingual`，
    # 因为品牌/型号词集中在 sub_title 与 keywords。
    'product': Face('product', 'ai_product_vector', 'product_id',
                    ['name', 'sub_title', 'keywords', 'category_name'],
                    [{'term': {'publish_status': 1}}, {'term': {'delete_status': 0}}],
                    ['name', 'sub_title', 'keywords'], 'price'),
    'faq': Face('faq', FAQ_INDEX, 'faq_id',
                ['title^3', 'chunk_text^2', 'category'], [],
                ['title', 'chunk_text']),
    # 评价面：检索字段是评价正文与商品名。用户问"这个手机续航怎么样"时，
    # 命中的应该是评价正文，因此 content 权重最高
    'comment': Face('comment', COMMENT_INDEX, 'comment_id',
                    ['content^3', 'product_name'], [],
                    ['content', 'product_name']),
}


class HybridSearch:
    def __init__(self, client: httpx.AsyncClient, es_base_url: str, ollama_base_url: str, *,
                 rrf_k: int = 60, top_k: int = 5, nc_factor: int = 10,
                 cache: QueryCache | None = None, lexicon: dict[str, str] | None = None,
                 categories: list[str] | None = None,
                 reranker: CrossEncoderReranker | None = None, rerank_pool: int = 20,
                 index_overrides: dict[str, str] | None = None,
                 field_overrides: dict[str, list[str]] | None = None,
                 filter_overrides: dict[str, list[dict]] | None = None) -> None:
        """评测器专用的三组覆盖参数，生产装配点（`app/main.py`）从不传它们，线上行为不受影响。

        `index_overrides` = `{语料面: 索引名}`：基准语料灌在专用索引里，不碰生产的 `ai_*_vector`。
        缺省 `None` 时逐字使用 `FACES` 里的生产索引名。

        `field_overrides` = `{语料面: multi_match 的 fields}`：字段权重写在 BM25 请求体里，
        要扫描权重只能走真实链路，所以接缝开在这一层。缺省 `None` 时用 `FACES` 那份；
        这里不写第二份默认权重，`FACES` 是线上配置的唯一来源。

        `filter_overrides` = `{语料面: [ES filter 子句]}`：把候选池限制到标注 id 空间——
        合成标注 id 全部 >= 900000，不加这道闸时生产池里少量无标注的真商品会挤占 top-k 席位，
        污染对比读数。缺省 `None` 时不追加任何过滤，请求体与生产完全相同。
        """
        self.rrf_k = rrf_k
        self.top_k = top_k
        self.nc_factor = nc_factor
        self.rerank_pool = max(rerank_pool, top_k)      # 候选池不能比要返回的条数还小
        self._rerank = reranker                         # None 表示未启用精排（没有配置精排服务地址）
        self._cache = cache or QueryCache()
        self._lexicon = lexicon or {}
        # 类目词表的真实来源是 portal 的 /product/categoryTreeList，启动期取一次。
        # 取不到时就是空表，后果是复合词不拆分、某些措辞 BM25 召回为 0，属于能力降级；
        # 不内置硬编码词表来掩盖这种降级。
        self._categories = list(categories or [])
        self.index_overrides = dict(index_overrides or {})
        self.field_overrides = {k: list(v) for k, v in (field_overrides or {}).items()}
        self.filter_overrides = {k: list(v) for k, v in (filter_overrides or {}).items()}
        self._es = {face.key: EsHybrid(client, es_base_url,
                                       index=self.index_overrides.get(face.key, face.index),
                                       rrf_k=rrf_k, top_k=top_k, id_field=face.id_field)
                    for face in FACES.values()}
        self._embed = Embedder(client, ollama_base_url)

    @staticmethod
    def face(corpus: str) -> Face:
        face = FACES.get(corpus)
        if face is None:
            raise ValueError(f'未知语料面 {corpus!r}，可选 {sorted(FACES)}')
        return face

    def bm25_fields(self, face: Face) -> list[str]:
        """BM25 一路的 `fields`：该面有覆盖配置就用覆盖，否则用 `FACES` 里的那份。

        返回的是副本，调用方修改它不会污染 `FACES` 中的生产权重（那是唯一一份线上配置）。
        """
        return list(self.field_overrides.get(face.key, face.fields))

    @staticmethod
    def price_filters(face: Face, normalized) -> list[dict]:
        """把归一层解出的 `price_min/price_max` 下推成 ES 的 `range` filter。

        边界与卡片结果的后置过滤保持同一把尺：`card_items` 丢弃的是 `price > budget`
        （即保留 `<=`），这里对应的就是 `lte`。预算边界只允许在一处定义，
        两处各写一遍一旦分叉，"预算到底筛没筛住"就读不出来了。
        """
        if not face.price_field:
            return []
        bounds = {}
        if normalized.price_min is not None:
            bounds['gte'] = normalized.price_min
        if normalized.price_max is not None:
            bounds['lte'] = normalized.price_max
        return [{'range': {face.price_field: bounds}}] if bounds else []

    async def search_texts(self, raw_query: str, corpus: str = 'faq', *, top_k: int | None = None,
                           meta_fields: list[str] | None = None) -> list[dict]:
        """检索并把命中的原文一起返回（客服需要拿 `cms_help` 条目的原文回答政策类问题）。

        不让调用方自己再取一次的原因：正文在哪些字段由 `Face.rerank_fields` 约定，
        调用方各自取一遍就会形成第二份知识，与 `FACES` 唯一来源是同一条理由。

        `meta_fields` 是要额外带出的元数据（如商品面的 `price`）：不并入 `text`
        （并入会污染精排输入与原文），而是放在 `hit['meta']` 里，供按预算筛选卡片结果使用。
        """
        face = self.face(corpus)
        out = await self.search(raw_query, corpus, top_k=top_k)
        ids = [h['id'] for h in out['hits']]
        if not ids:
            return []
        extra = list(meta_fields or [])
        raw = await self._es[face.key].fetch_fields(ids, [*face.rerank_fields, *extra])
        hits = []
        for hit in out['hits']:
            fields = raw.get(hit['id'], {})
            hits.append({**hit,
                         'text': ' '.join(str(fields.get(f) or '') for f in face.rerank_fields).strip(),
                         'meta': {f: fields.get(f) for f in extra}})
        return hits

    async def search(self, raw_query: str, corpus: str = 'product', *, top_k: int | None = None) -> dict:
        face = self.face(corpus)                       # 抛 ValueError 是用法错误而非服务故障，调用方翻成 400
        k = top_k or self.top_k
        normalized = normalize_query(raw_query, self._lexicon, self._categories)
        # BM25 的检索式 = 归一残余词 + 被抽走的字面词，不放规范化后的类目名。
        # 两者分工不同：缓存键按规范类目（categories）归并同义表述，检索式保留字面词以守住 ES 的字面召回。
        # 反例：把 `T恤` 替换成类目 `服装` 去搜，字面上那件衣服就再也搜不到。
        search_text = ' '.join(x for x in [normalized.text, *normalized.recalled] if x) or raw_query
        key = f'{corpus}|{normalized.cache_key()}'
        # 召回宽度只在启用精排时放宽到候选池大小：不放宽时 RRF 的候选只有两路各 k 条，
        # 去重后往往只剩 6~10 条，精排再准也只能在这么小的集合里挑（曾实测到 rerankCandidates=6）。
        # 不启用精排时 recall == k，与既有行为完全一致。
        recall = max(k, self.rerank_pool) if self._rerank is not None else k
        price_filters = self.price_filters(face, normalized)
        # 同一套过滤条件喂给两路检索：两路各写一遍就允许它们分叉。
        # 评测器专用的池过滤追加在最后，缺省是空表，不影响生产请求体。
        gates = [*face.filters, *price_filters, *self.filter_overrides.get(face.key, [])]

        async def fill() -> dict:
            try:
                # 两路都要带同一套过滤（在售过滤 + 价格过滤）：只筛 BM25 一路时，
                # 超预算与下架/已删的商品照样会从 kNN 混进 RRF，融合层分不出来源。
                bm25_ids = await self._es[face.key].bm25(search_text, size=recall,
                                                        fields=self.bm25_fields(face),
                                                        filters=gates)
                vector = await self._embed.embed(raw_query)
                knn_ids = await self._es[face.key].knn(vector, k=recall, filters=gates)
            except (EsError, EmbeddingError, httpx.HTTPError) as e:
                raise SearchUnavailable(f'{type(e).__name__}: {str(e)[:160]}') from e
            return {'bm25_ids': bm25_ids, 'knn_ids': knn_ids}

        was_hit = self._cache.hits
        try:
            fetched = await self._cache.aget_or_fill(key, fill)
        except SearchUnavailable:
            raise
        cache_hit = self._cache.hits > was_hit

        merged = rrf_merge([fetched['bm25_ids'], fetched['knn_ids']], k=self.rrf_k,
                           top_n=max(k, self.rerank_pool))
        # 精排：只调整顺序、不改变候选集；精排服务不可用时回退为 RRF 顺序，不返回 500。
        applied, reason, score_kind, pairs = False, None, 'rrf', 0
        scored = dict(merged)
        if self._rerank is not None and len(merged) > 1:
            try:
                texts = await self._es[face.key].fetch_texts([i for i, _ in merged], face.rerank_fields)
                docs = [(i, texts[i]) for i, _ in merged if texts.get(i)]
                outcome = await self._rerank.rerank(raw_query, docs, k)
            except (EsError, httpx.HTTPError) as e:   # 取正文这一步失败时同样要降级，而不是让整次检索失败
                outcome, reason = None, f'{type(e).__name__}'
            if outcome is not None and outcome.applied:
                pairs = len(docs)
                merged, scored, applied, score_kind = [(i, outcome.scores[i]) for i in outcome.ids], \
                    outcome.scores, True, 'rerank'
            elif outcome is not None:
                reason = outcome.reason
        return {
            'corpus': corpus,
            'queryRaw': raw_query,
            'normalized': normalized.canonical(),
            'cacheKey': key,
            'cacheHit': cache_hit,
            'topK': k,
            'rrfK': self.rrf_k,
            'numCandidates': max(self.nc_factor * recall, recall),   # es_hybrid 里真正发给服务端的那个数
            'bm25Ids': fetched['bm25_ids'],
            'knnIds': fetched['knn_ids'],
            # 精排可观测性三件事：是否生效、未生效的原因、参与精排的候选数（降级与熔断回退都读这里）
            'rerankApplied': applied,
            'rerankReason': reason,
            'rerankCandidates': pairs,
            # `score` 的含义随 `scoreKind` 变化：rrf 是 Σ1/(k+rank)，由名次导出，不是相似度；
            # rerank 是 cross-encoder 的 sigmoid 分。rrf 档的分值不适合当相似度阈值使用。
            'scoreKind': score_kind,
            'hits': [{'id': i, 'score': round(scored.get(i, 0.0), 6)} for i, _ in merged[:k]],
        }
