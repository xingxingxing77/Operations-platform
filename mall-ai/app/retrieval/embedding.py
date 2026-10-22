"""本地 embedding：只调用本机 Ollama 的 bge-m3，不使用云端 embedding 服务（用户明确要求）。

单条端点是 Ollama 的 `/api/embeddings`，实测 `bge-m3:latest` 输出 1024 维，
与 ES 索引声明的向量维度一致。批量端点是 `/api/embed`（`input` 传数组），
实测 64 条一批比逐条快约 8~9.5 倍，向量对齐作业走批量端点。
httpx 客户端由调用方注入，不在请求路径内临时创建和关闭。
"""

from __future__ import annotations

from typing import Sequence

import httpx

BGE_M3_DIMS = 1024
#: 批量端点单片的条数。64 是实测吞吐最优值（bs=32 时 57.93 doc/s、bs=64 时 67.02 doc/s）。
#: 这是代码常量而不是配置中心键（配置里没有对应项），调整需要改代码发布。
EMBED_BATCH_SIZE = 64


class EmbeddingError(RuntimeError):
    pass


class Embedder:
    def __init__(self, client: httpx.AsyncClient, base_url: str, model: str = 'bge-m3:latest',
                 batch_size: int = EMBED_BATCH_SIZE) -> None:
        base = base_url.rstrip('/')
        self._client = client
        self._url = base + '/api/embeddings'
        self._batch_url = base + '/api/embed'
        self.model = model
        self.batch_size = batch_size

    async def embed(self, text: str) -> list[float]:
        resp = await self._client.post(self._url, json={'model': self.model, 'prompt': text}, timeout=120.0)
        if resp.status_code != 200:
            raise EmbeddingError(f'embedding 返回 HTTP {resp.status_code}：{resp.text[:120]}')
        vector = resp.json().get('embedding')
        if not vector:
            raise EmbeddingError('响应里没有 embedding 字段')
        if len(vector) != BGE_M3_DIMS:
            raise EmbeddingError(f'维度不是 {BGE_M3_DIMS} 而是 {len(vector)} ⇒ 索引 dims 与模型不匹配，换模型要全量重刷')
        return vector

    async def embed_many(self, texts: Sequence[str]) -> list[list[float]]:
        """批量嵌入，按 `batch_size` 分片，返回与 `texts` 逐位对应的向量。

        位置就是数据：`/api/embed` 返回的 `embeddings` 是纯位置数组，错一位就等于向量配错了
        文档，而 `src_hash` 查重建不出这种错误——文档拿到的是"某条"1024 维向量，只是不是它自己那条。
        片内的对应关系已由实测钉住（同一批文本走单条端点与批量端点，逐位余弦一致）；
        这里只守条数与维度两道 fail-loud 闸：对不上就抛，不允许"少一条接着写"。
        某片整体失败时抛给调用方（向量对齐作业因此一条不写、一条不删），不静默丢条目。
        """
        out: list[list[float]] = []
        for start in range(0, len(texts), self.batch_size):
            out.extend(await self._embed_part(list(texts[start:start + self.batch_size])))
        return out

    async def _embed_part(self, texts: list[str]) -> list[list[float]]:
        resp = await self._client.post(self._batch_url, json={'model': self.model, 'input': texts}, timeout=600.0)
        if resp.status_code == 404:
            raise EmbeddingError('这版 ollama 没有 /api/embed ⇒ 批量档跑不了（先核对 ollama 版本，⛔ 不许退回逐条假装成功）')
        if resp.status_code != 200:
            raise EmbeddingError(f'批量 embedding 返回 HTTP {resp.status_code}：{resp.text[:120]}')
        vectors = resp.json().get('embeddings') or []
        if len(vectors) != len(texts):
            raise EmbeddingError(f'批量嵌入回来 {len(vectors)} 条 ≠ 送出 {len(texts)} 条 ⇒ 向量会与文档错位，停')
        for i, vector in enumerate(vectors):
            if len(vector) != BGE_M3_DIMS:
                raise EmbeddingError(f'第 {i} 条向量维度 {len(vector)} ≠ {BGE_M3_DIMS} ⇒ 索引 dims 与模型不匹配，换模型要全量重刷')
        return vectors
