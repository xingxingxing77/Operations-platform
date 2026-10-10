"""本地 embedding（A2.1 前置 · 🔴 只用本机 bge-m3，云端那把 embedding 用户明令不用）。

单条端点是 Ollama 的 `/api/embeddings`（实测 `bge-m3:latest` 出 **1024 维**，与 §6.5 定的 `dims=1024` 对得上）；
批量档是 `/api/embed`（`input` 传数组，批252 实测 bs=64 比逐条快 **8~9.5 倍**，批268 落码进对齐作业）。
httpx 客户端**由调用方注入**（判据⑦：请求内不现建现关）。
"""

from __future__ import annotations

from typing import Sequence

import httpx

BGE_M3_DIMS = 1024
#: 批量档一片的条数。取 64 = 批252 实测的最优档（bs=32 57.93 doc/s、bs=64 67.02 doc/s）。
#: ⛔ 不是 Nacos 键（D22 授权范围里没这一把），改它要走批次而不是改配置。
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
        """批量嵌入，按 `batch_size` 分片，返回**与 `texts` 逐位对应**的向量。

        🔴 位置就是数据：`/api/embed` 的 `embeddings` 是纯位置数组，错一位 = 向量张冠李戴，
           而 `src_hash` 查重**看不出来**（文档拿到的是"某条"1024 维向量，只是不是它自己那条）。
           两件事分开钉：片内对应关系由批268 的探针实测钉住（同一批文本 单条档 vs 批量档 逐位余弦），
           这里只守条数与维度这两道 fail-loud 闸 —— 对不上就抛，⛔ 不许"少一条接着写"。
        整批失败 ⇒ 抛给调用方（对齐作业因此一条都不写、一条都不删），⛔ 不静默丢条目。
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
