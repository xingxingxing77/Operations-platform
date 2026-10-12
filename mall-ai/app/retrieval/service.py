"""混合检索的装配层（A2.1 + A2.3 接进主干的那一层）。

一条链路：**归一 → 缓存键 → embedding → BM25 与 kNN 两次独立请求 → 客户端 RRF → 结果**。
🔴 三件事在这里钉死，不是散在调用方：
  1. 缓存键只吃归一后的东西（§6.5 ④），同一意图不同措辞命中同一项；
  2. `num_candidates ≥ 10 × top-k`（卡上硬要求），且把实际用的 `k`/`num_candidates` **随结果回显**（判据⑤-2 要"从配置读并打日志"）；
  3. 下游（ES / embedding）任何不可用都收敛成 `SearchUnavailable` ⇒ 对外是 200 + fallback，不是 500（D72 与批70 同一形状）。
"""

from __future__ import annotations

from dataclasses import dataclass

import httpx

from app.retrieval.cache import QueryCache
from app.retrieval.embedding import Embedder, EmbeddingError
from app.retrieval.es_hybrid import EsError, EsHybrid
from app.retrieval.comment_face import COMMENT_INDEX  # 索引名单一来源（对齐作业也读它，别抄第二遍）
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
    # A2.2 L1：精排要的是**纯文本**，所以这里是不带任何修饰的字段名（`fields` 那一栏才允许写 multi_match 的 `名^权重`）
    rerank_fields: list[str]
    # 这一面**有没有数值价格列**：有 ⇒ 归一层解出的预算区间能下推成 ES filter（批266 / B1）；
    # 空 = 该面没这列 ⇒ ⛔ 不下推（range 打在未映射字段上会把该面全部文档筛掉，是"筛没了"不是"筛准了"）。
    price_field: str = ''


FACES: dict[str, Face] = {
    # 🔴 批270 / B4-2：商品面**不再 boost**。`multi_match` 没写 `type` ⇒ ES 缺省 `best_fields`
    #    = 取各字段里**最高**的那一个（不是相加），所以 `^3/^2/^2` 的作用不是"信息更多"而是"让 name 更容易胜出"。
    #    999 条同一份标注集实测：剥掉 boost 后 `longtail` nDCG 0.297333 → 0.339281（**+14.11%**）、
    #    `crosslingual` 0.832176 → 0.907633（+9.07%），最差护栏片 `paraphrase` -0.21%；把 `name` 加到 ^6
    #    则 `crosslingual` **-31.31%**（品牌/型号词面在 sub_title 与 keywords 里）。读数见 `docs/testing.md` §89。
    'product': Face('product', 'ai_product_vector', 'product_id',
                    ['name', 'sub_title', 'keywords', 'category_name'],
                    [{'term': {'publish_status': 1}}, {'term': {'delete_status': 0}}],
                    ['name', 'sub_title', 'keywords'], 'price'),
    'faq': Face('faq', FAQ_INDEX, 'faq_id',
                ['title^3', 'chunk_text^2', 'category'], [],
                ['title', 'chunk_text']),
    # 评价面（A2.1 第三张面）：检索字段是正文与商品名 —— 用户问"这个手机续航怎么样"时，
    # 命中的应该是**评价正文**，所以 content 权重最高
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
        """`index_overrides` = `{语料面: 索引名}`，**只给评测器用**（阶段0-3：基准语料灌在专用索引里，
        ⛔ 不碰生产的 `ai_*_vector`）。缺省 `None` = 逐字走 `FACES` 里那份生产索引名 ⇒ 线上行为一字不变。
        生产装配点（`app/main.py`）从不传它，所以线上请求不可能打到基准索引。

        `field_overrides` = `{语料面: multi_match 的 fields}`，**同样只给评测器用**（B4-2 字段权重扫描：
        权重写在 BM25 请求体里 ⇒ 换权重只能走真链路，接缝必须在这一层）。缺省 `None` = 用 `FACES` 那份，
        生产装配点同样从不传它；⛔ 不许在这里再写一份默认权重（`FACES` 是线上单一来源）。

        `filter_overrides` = `{语料面: [ES filter 子句]}`，**同样只给评测器用**（①-1 / 批321：把候选池
        限制到标注 id 空间 —— 合成标注 id 全 ≥ 900000，生产池里那 20 条无标注真商品会占 top-k 席位，
        D100 的 -9.02% 就是这个效应）。缺省 `None` = 一道闸都不追加 ⇒ 请求体与生产逐字相同；
        生产装配点同样从不传它。
        """
        self.rrf_k = rrf_k
        self.top_k = top_k
        self.nc_factor = nc_factor
        self.rerank_pool = max(rerank_pool, top_k)      # 候选池不能比要交的条数还小
        self._rerank = reranker                         # None = L1 未启用（没配 sidecar 基址）
        self._cache = cache or QueryCache()
        self._lexicon = lexicon or {}
        # 类目词表真来源 = portal 的 /product/categoryTreeList（启动期取一次）。取不到就是空表 ⇒
        # 复合词不拆、某些措辞 BM25 召 0，这是**能力降级**；⛔ 不许内置硬编码表去凑判据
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
        """BM25 那一路的 `fields`（B4-2 的接缝）：这一面有覆盖就用覆盖，否则用 `FACES` 那份。

        🔴 取的是**副本** ⇒ 调用方改它不会把 `FACES` 里的生产权重写脏（那是唯一一份线上真值）。
        """
        return list(self.field_overrides.get(face.key, face.fields))

    @staticmethod
    def price_filters(face: Face, normalized) -> list[dict]:
        """归一层解出的 `price_min/price_max` ⇒ ES `range` filter（批266 / B1 的下推点）。

        口径与 A4 卡片那道后筛**逐字同一把尺**：`card_items` 丢的是 `price > budget`（= 保 `<=`），
        这里发的就是 `lte`；只有一处发明边界，否则两处的边界一旦分叉，"预算筛住了"就读不出来了。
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
        """检索并**把命中的原文一起带回来**（A3 客服要拿 `cms_help` 那行原文答政策问题）。

        为什么不让调用方自己再取一次：调用方拿不到"哪个字段是正文"（`Face.rerank_fields`）这个内部约定，
        复刻一遍就会长出第二份知识 —— 与 `FACES` 单一来源那条同因。

        `meta_fields` 是要**另外带出的元数据**（如商品面的 `price`）：它们**不并进** `text`
        （并进去会污染精排与原文），而是放在 `hit['meta']` 里 —— A4 的卡片靠它筛预算。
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
        face = self.face(corpus)                       # ValueError ⇒ 调用方翻 400，这是用法错不是故障
        k = top_k or self.top_k
        normalized = normalize_query(raw_query, self._lexicon, self._categories)
        # 🔴 BM25 的检索式 = 残余词 + **被抽走的字面词**，⛔ 不放规范类目名。
        #    两条各管一件事：缓存键按规范词（`categories`）归并同义，检索式按字面词保住 ES 的字面召回。
        #    反例（我上一版的写法）：把 `T恤` 换成类目 `服装` 去搜，字面上那件衣服就再也搜不到。
        search_text = ' '.join(x for x in [normalized.text, *normalized.recalled] if x) or raw_query
        key = f'{corpus}|{normalized.cache_key()}'
        # 🔴 召回宽度：**只有启用精排时才放宽**到候选池大小 —— 否则 RRF 的池子就是两路各 k 条、
        #    去重后往往只剩 6~10 条，精排再准也只在这么小的集合里挑（本批第一版就是这么现证的：
        #    `rerankCandidates=6`）。不启用精排时 recall == k ⇒ 与既有行为逐字相同。
        recall = max(k, self.rerank_pool) if self._rerank is not None else k
        price_filters = self.price_filters(face, normalized)
        # 一份闸门喂两路：两路各写一遍就允许它们分叉（批267 / B2，与批266 / B1 同一条口径）
        # 评测器专属的池闸**追加**在最后（①-1 / 批321）：缺省是空表 ⇒ 这一行与加参数之前逐字同形
        gates = [*face.filters, *price_filters, *self.filter_overrides.get(face.key, [])]

        async def fill() -> dict:
            try:
                # 🔴 两路都要带**同一套**闸（在售闸 + 价格闸）：只筛 BM25 那一路，超预算与下架/已删照样从 kNN 混进 RRF（融合层分不出来源）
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
        # A2.2 L1 精排：只改顺序不改候选集；不可用就回落成 RRF 顺序（⛔ 不翻 500）
        applied, reason, score_kind, pairs = False, None, 'rrf', 0
        scored = dict(merged)
        if self._rerank is not None and len(merged) > 1:
            try:
                texts = await self._es[face.key].fetch_texts([i for i, _ in merged], face.rerank_fields)
                docs = [(i, texts[i]) for i, _ in merged if texts.get(i)]
                outcome = await self._rerank.rerank(raw_query, docs, k)
            except (EsError, httpx.HTTPError) as e:   # 取文本那一步坏了也要降级，不是让整次检索失败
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
            # 🔴 精排可观测三件：有没有生效 / 没生效的原因 / 候选池多大（判据② 与"熔断回落"都读这里）
            'rerankApplied': applied,
            'rerankReason': reason,
            'rerankCandidates': pairs,
            # 🔴 `score` 的含义随 `scoreKind` 变：rrf = Σ1/(k+rank)（名次导出的量，不是相似度）；
            #    rerank = cross-encoder 的 sigmoid 分。⛔ 别拿 rrf 那档去当"分数阈值"用（FA3 判据⑤-6 的结论）。
            'scoreKind': score_kind,
            'hits': [{'id': i, 'score': round(scored.get(i, 0.0), 6)} for i, _ in merged[:k]],
        }
