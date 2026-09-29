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


class SearchUnavailable(RuntimeError):
    """ES 或 embedding 不可用。调用方翻成 200 + `X-AI-Fallback: true`。"""


@dataclass(frozen=True)
class Face:
    key: str
    index: str
    id_field: str
    fields: list[str]
    filters: list[dict]


FACES: dict[str, Face] = {
    'product': Face('product', 'ai_product_vector', 'product_id',
                    ['name^3', 'sub_title^2', 'keywords^2', 'category_name'],
                    [{'term': {'publish_status': 1}}, {'term': {'delete_status': 0}}]),
    'faq': Face('faq', FAQ_INDEX, 'faq_id',
                ['title^3', 'chunk_text^2', 'category'], []),
    # 评价面（A2.1 第三张面）：检索字段是正文与商品名 —— 用户问"这个手机续航怎么样"时，
    # 命中的应该是**评价正文**，所以 content 权重最高
    'comment': Face('comment', COMMENT_INDEX, 'comment_id',
                    ['content^3', 'product_name'], []),
}


class HybridSearch:
    def __init__(self, client: httpx.AsyncClient, es_base_url: str, ollama_base_url: str, *,
                 rrf_k: int = 60, top_k: int = 5, nc_factor: int = 10,
                 cache: QueryCache | None = None, lexicon: dict[str, str] | None = None,
                 categories: list[str] | None = None) -> None:
        self.rrf_k = rrf_k
        self.top_k = top_k
        self.nc_factor = nc_factor
        self._cache = cache or QueryCache()
        self._lexicon = lexicon or {}
        # 类目词表真来源 = portal 的 /product/categoryTreeList（启动期取一次）。取不到就是空表 ⇒
        # 复合词不拆、某些措辞 BM25 召 0，这是**能力降级**；⛔ 不许内置硬编码表去凑判据
        self._categories = list(categories or [])
        self._es = {face.key: EsHybrid(client, es_base_url, index=face.index,
                                       rrf_k=rrf_k, top_k=top_k, id_field=face.id_field)
                    for face in FACES.values()}
        self._embed = Embedder(client, ollama_base_url)

    @staticmethod
    def face(corpus: str) -> Face:
        face = FACES.get(corpus)
        if face is None:
            raise ValueError(f'未知语料面 {corpus!r}，可选 {sorted(FACES)}')
        return face

    async def search(self, raw_query: str, corpus: str = 'product', *, top_k: int | None = None) -> dict:
        face = self.face(corpus)                       # ValueError ⇒ 调用方翻 400，这是用法错不是故障
        k = top_k or self.top_k
        normalized = normalize_query(raw_query, self._lexicon, self._categories)
        # 🔴 BM25 的检索式 = 残余词 + **被抽走的字面词**，⛔ 不放规范类目名。
        #    两条各管一件事：缓存键按规范词（`categories`）归并同义，检索式按字面词保住 ES 的字面召回。
        #    反例（我上一版的写法）：把 `T恤` 换成类目 `服装` 去搜，字面上那件衣服就再也搜不到。
        search_text = ' '.join(x for x in [normalized.text, *normalized.recalled] if x) or raw_query
        key = f'{corpus}|{normalized.cache_key()}'

        async def fill() -> dict:
            try:
                bm25_ids = await self._es[face.key].bm25(search_text, size=k,
                                                         fields=face.fields, filters=face.filters)
                vector = await self._embed.embed(raw_query)
                knn_ids = await self._es[face.key].knn(vector, k=k)
            except (EsError, EmbeddingError, httpx.HTTPError) as e:
                raise SearchUnavailable(f'{type(e).__name__}: {str(e)[:160]}') from e
            return {'bm25_ids': bm25_ids, 'knn_ids': knn_ids}

        was_hit = self._cache.hits
        try:
            fetched = await self._cache.aget_or_fill(key, fill)
        except SearchUnavailable:
            raise
        cache_hit = self._cache.hits > was_hit

        merged = rrf_merge([fetched['bm25_ids'], fetched['knn_ids']], k=self.rrf_k, top_n=k)
        return {
            'corpus': corpus,
            'queryRaw': raw_query,
            'normalized': normalized.canonical(),
            'cacheKey': key,
            'cacheHit': cache_hit,
            'topK': k,
            'rrfK': self.rrf_k,
            'numCandidates': max(self.nc_factor * k, k),   # es_hybrid 里真正发给服务端的那个数
            'bm25Ids': fetched['bm25_ids'],
            'knnIds': fetched['knn_ids'],
            'hits': [{'id': i, 'score': round(s, 6)} for i, s in merged],
        }
