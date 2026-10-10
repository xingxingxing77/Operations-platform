"""A2.1 混合召回（ES 双路 + 客户端 RRF）。

🔴 两路各发一次**独立请求**再在应用里融合，是因为服务端没有 retriever（批71 探针⑤ 现证：
`retriever.rrf` 与只含 `standard` 的形状同报 `Unknown key for a START_OBJECT in [retriever]`）。
`num_candidates ≥ 10 × top-k`（卡上硬要求）在 `_knn` 里断言，不靠调用方自觉。
阶段一**不设任何分数下限**（卡原文）⇒ 分数只用于排序与「证据不足」判断。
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
            # 源字段指纹：`jobs/embedding_job.py` 靠它判断「这条要不要重 embed」（🔴 只 embed 变化集）
            'src_hash': {'type': 'keyword'},
            'category_name': {'type': 'keyword'},
            'price': {'type': 'scaled_float', 'scaling_factor': 100},
            # 卡片渲染字段：只存不索引（A4 的卡片要它，见 `shopping_guide.card_items`）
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
        # 业务主键字段名，按语料面传。🔴 故意不复用 ES 的 `_id`：faq 面的 `_id` 是 chunk 键（一条切三块）
        self.id_field = id_field

    async def _call(self, method: str, path: str, body: dict | None = None) -> tuple[int, dict]:
        resp = await self._client.request(method, f'{self._base}{path}', json=body, timeout=60.0)
        try:
            return resp.status_code, resp.json()
        except Exception:  # noqa: BLE001 - ES 的错误体偶尔不是 JSON
            return resp.status_code, {'raw': resp.text[:300]}

    async def ensure_index(self, mapping: dict | None = None) -> dict:
        """幂等建索引：已存在就只回读状态，不重建（重建会丢已 embed 的向量）。

        `mapping` 省参 = 商品面那份；`faq`/`comment` 面各自的字段不同，由调用方传整份 mappings 进来。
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
        """BM25 那一路。`fields` / `filters` 由语料面各自传（商品面默认带 publish/delete 闸门）。

        🔴 `fields` **必传**（批270 / B4-2）：这里原来还写着一份 `['name^3', ...]` 兜底值 ⇒ 与
        `service.FACES['product'].fields` 是**同一件事的两份副本**，调权重时改一处漏一处，
        读数与线上就分叉（与批267 那条"两路各存一份闸门"同族）。兜底删掉，副本归一到 `FACES` 一份。

        🔴 取的是 `_source` 里的 `self.id_field`（构造时按语料面传）——不复用 ES 的 `_id`：
           faq 面的 `_id` 是 chunk 键（一条 FAQ 切三块），业务主键是 `faq_id`。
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
        """向量那一路。`filters` = 附加到 `knn.filter` 的**前置闸**（ES 8 在 knn 对象里支持 `filter`，
        而数组是 **AND** 语义 ⇒ 批267 只读现证：同传三把自相矛盾的闸 = 0 命中，所以它不是「看着像筛了」。

        ⚠️ 缺省 `None` = 不带任何闸 ⇒ 请求体与批266 之前逐字相同。
        🔴 在售闸由**调用方**传（`service.py` 里与 BM25 那一路共用同一份 `gates` = 批267 / B2）；
        ⛔ 不在这里再写一份默认值 —— 两路各存一份就允许它们分叉。
        """
        k = k or self.top_k
        nc = num_candidates or max(k * 10, k)          # 🔴 卡上硬要求 ≥ 10 × top-k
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
        """按业务主键批量取**命名字段**（原值，不拼接）。A4 的卡片要 `price` 这类元数据，不能混进精排文本。"""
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
        """按业务主键批量取**精排用的文本**（A2.2 L1）；`fields` 由语料面各自传。

        🔴 用 `terms` 查 `id_field` 而不是 `_mget`：faq/comment 面的 ES `_id` 是 chunk 键、业务主键在 `_source` 里
        （与 `bm25`/`knn` 取 id 的姿势保持一致，少一套对不上的假设）。
        ⛔ 取不到的行**不出现**在返回里 ⇒ 调用方按原顺序跳过它，别拿空串去精排。
        """
        raw = await self.fetch_fields(ids, fields)
        return {doc_id: ' '.join(str(v or '') for v in values.values()).strip()
                for doc_id, values in raw.items()}
