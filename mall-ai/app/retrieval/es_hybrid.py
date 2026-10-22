"""混合召回：向 ES 发两路独立查询，再在应用侧用 RRF 融合结果。

两路各发一次独立请求，是因为这套 ES 版本不支持 retriever 查询语法：
`retriever.rrf` 和只含 `standard` 的请求体都报 `Unknown key for a START_OBJECT in [retriever]`。
`num_candidates >= 10 × top-k` 是召回余量的硬性要求，在代码里断言，不依赖调用方自觉。
第一阶段不设任何分数下限，分数只用于排序和"证据不足"的判断。
"""

from __future__ import annotations

import httpx

INDEX = 'ai_product_vector'

MAPPING = {
    'mappings': {
        'properties': {
            'product_id': {'type': 'long'},
            'name': {'type': 'text', 'analyzer': 'ik_max_word', 'search_analyzer': 'ik_smart'},
            'sub_title': {'type': 'text', 'analyzer': 'ik_max_word', 'search_analyzer': 'ik_smart'},
            'keywords': {'type': 'text', 'analyzer': 'ik_max_word', 'search_analyzer': 'ik_smart'},
            # 源字段指纹：`jobs/embedding_job.py` 靠它判断哪些文档需要重新 embed，只处理有变化的那部分
            'src_hash': {'type': 'keyword'},
            'category_name': {'type': 'keyword'},
            'price': {'type': 'scaled_float', 'scaling_factor': 100},
            # 卡片渲染字段：只存不索引，检索结果的卡片需要它（见 `shopping_guide.card_items`）
            'pic': {'type': 'keyword', 'index': False},
            'publish_status': {'type': 'integer'},
            'delete_status': {'type': 'integer'},
            'vec': {'type': 'dense_vector', 'dims': 1024, 'similarity': 'cosine',
                    'index': True, 'index_options': {'type': 'int8_hnsw', 'm': 16, 'ef_construction': 100}},
        }
    }
}


class EsError(RuntimeError):
    pass


class EsHybrid:
    def __init__(self, client: httpx.AsyncClient, base_url: str, index: str = INDEX,
                 rrf_k: int = 60, top_k: int = 50, id_field: str = 'product_id') -> None:
        self._client = client
        self._base = base_url.rstrip('/')
        self.index = index
        self.rrf_k = rrf_k
        self.top_k = top_k
        # 业务主键字段名，按语料面传入。刻意不复用 ES 的 `_id`：faq 面的 `_id` 是分块键，一条 FAQ 会被切成多块
        self.id_field = id_field

    async def _call(self, method: str, path: str, body: dict | None = None) -> tuple[int, dict]:
        resp = await self._client.request(method, f'{self._base}{path}', json=body, timeout=60.0)
        try:
            return resp.status_code, resp.json()
        except Exception:  # noqa: BLE001 - ES 的错误体偶尔不是 JSON
            return resp.status_code, {'raw': resp.text[:300]}

    async def ensure_index(self, mapping: dict | None = None) -> dict:
        """幂等建索引：索引已存在就只回读状态，不重建（重建会丢掉已经写好的向量）。

        `mapping` 不传时用商品面那份；`faq` / `comment` 面的字段各不相同，由调用方把整份 mappings 传进来。
        """
        code, _ = await self._call('GET', f'/{self.index}')
        if code == 200:
            return {'created': False, 'status': code}
        code, body = await self._call('PUT', f'/{self.index}', mapping or MAPPING)
        if code != 200:
            raise EsError(f'建索引失败 HTTP {code}：{str(body)[:200]}')
        return {'created': True, 'status': code}

    async def drop_index(self) -> int:
        code, _ = await self._call('DELETE', f'/{self.index}')
        return code

    async def upsert(self, product_id: int, doc: dict) -> int:
        code, _ = await self._call('PUT', f'/{self.index}/_doc/{product_id}?refresh=true', doc)
        return code

    async def count(self) -> int:
        code, body = await self._call('GET', f'/{self.index}/_count')
        if code != 200:
            raise EsError(f'数文档失败 HTTP {code}：{str(body)[:160]}')
        return int(body.get('count', -1))

    async def bm25(self, text: str, size: int | None = None,
                   fields: list[str] | None = None, filters: list[dict] | None = None) -> list[int]:
        """BM25 这一路。`fields` 和 `filters` 由各语料面分别传入（商品面默认带 publish/delete 过滤条件）。

        `fields` 必传：这里原来还留着一份 `['name^3', ...]` 兜底值，与
        `service.FACES['product'].fields` 是同一件事的两份副本，调权重时改一处漏一处，
        评测读到的和线上跑的就分叉。兜底值已删除，权重只保留 `FACES` 一处来源。

        取的是 `_source` 里的 `self.id_field`（构造时按语料面传入），不复用 ES 的 `_id`：
        faq 面的 `_id` 是分块键（一条 FAQ 切成三块），业务主键是 `faq_id`。
        """
        if not fields:
            raise EsError('bm25 必须显式传 fields（权重单一来源 = service.FACES，⛔ 这里不许有兜底值）')
        code, body = await self._call('POST', f'/{self.index}/_search', {
            'size': size or self.top_k,
            '_source': [self.id_field],
            'query': {'bool': {
                'filter': filters if filters is not None else [{'term': {'publish_status': 1}},
                                                               {'term': {'delete_status': 0}}],
                'should': [{'multi_match': {'query': text, 'fields': fields}}],
                'minimum_should_match': 1}},
        })
        if code != 200:
            raise EsError(f'BM25 路失败 HTTP {code}：{str(body)[:200]}')
        return [int(h['_source'][self.id_field]) for h in body['hits']['hits']]

    async def knn(self, vector: list[float], k: int | None = None,
                  num_candidates: int | None = None,
                  filters: list[dict] | None = None) -> list[int]:
        """向量这一路。`filters` 是附加到 `knn.filter` 的前置过滤条件（ES 8 在 knn 对象里支持 `filter`）。
        多个条件之间是 AND 语义，所以同时传几把互相矛盾的闸门会得到 0 命中，而不是"看起来筛过了"。

        缺省 `None` 表示不带任何过滤条件，请求体与引入该参数之前逐字相同。
        在售过滤条件由调用方传入（`service.py` 里 BM25 和 kNN 两路共用同一份 `gates`）；
        这里不再写一份默认值，两路各存一份就允许它们分叉。
        """
        k = k or self.top_k
        nc = num_candidates or max(k * 10, k)          # 召回余量：num_candidates 至少是 top_k 的 10 倍
        if nc < 10 * k:
            raise EsError(f'num_candidates={nc} 低于 10×top_k({k}) ⇒ 召回余量没生效')
        body = {
            'size': k,
            '_source': [self.id_field],
            'knn': {'field': 'vec', 'query_vector': vector, 'k': k, 'num_candidates': nc},
        }
        if filters:
            body['knn']['filter'] = filters
        code, resp = await self._call('POST', f'/{self.index}/_search', body)
        if code != 200:
            raise EsError(f'kNN 路失败 HTTP {code}：{str(resp)[:200]}')
        return [int(h['_source'][self.id_field]) for h in resp['hits']['hits']]

    async def fetch_fields(self, ids: list[int], fields: list[str]) -> dict[int, dict]:
        """按业务主键批量取指定字段的原值（不做拼接）。结果卡片需要 `price` 这类元数据，不能混进精排文本。"""
        if not ids:
            return {}
        code, body = await self._call('POST', f'/{self.index}/_search', {
            'size': len(ids),
            '_source': [self.id_field, *fields],
            'query': {'terms': {self.id_field: ids}},
        })
        if code != 200:
            raise EsError(f'取字段失败 HTTP {code}：{str(body)[:200]}')
        out: dict[int, dict] = {}
        for hit in body['hits']['hits']:
            src = hit.get('_source') or {}
            out[int(src[self.id_field])] = {f: src.get(f) for f in fields}
        return out

    async def fetch_texts(self, ids: list[int], fields: list[str]) -> dict[int, str]:
        """按业务主键批量取拼接后的文本，供精排使用；`fields` 由各语料面分别传入。

        用 `terms` 查 `id_field` 而不是 `_mget`：faq/comment 面的 ES `_id` 是分块键，业务主键在 `_source` 里，
        这样与 `bm25` / `knn` 取 id 的方式保持一致，少一套对不上的假设。
        取不到的 id 不会出现在返回结果里，调用方按原顺序跳过它，不要拿空串去精排。
        """
        raw = await self.fetch_fields(ids, fields)
        return {doc_id: ' '.join(str(v or '') for v in values.values()).strip()
                for doc_id, values in raw.items()}
