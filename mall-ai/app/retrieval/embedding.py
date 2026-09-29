"""本地 embedding（A2.1 前置 · 🔴 只用本机 bge-m3，云端那把 embedding 用户明令不用）。

端点是 Ollama 的 `/api/embeddings`（实测 `bge-m3:latest` 出 **1024 维**，与 §6.5 定的 `dims=1024` 对得上）。
httpx 客户端**由调用方注入**（判据⑦：请求内不现建现关）。
"""

from __future__ import annotations

import httpx

BGE_M3_DIMS = 1024


class EmbeddingError(RuntimeError):
    pass


class Embedder:
    def __init__(self, client: httpx.AsyncClient, base_url: str, model: str = 'bge-m3:latest') -> None:
        self._client = client
        self._url = base_url.rstrip('/') + '/api/embeddings'
        self.model = model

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
