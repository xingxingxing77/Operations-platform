"""客户端实现的 RRF 融合：BM25 与 kNN 各自召回，再在本地合并排序。

为什么在客户端做：本项目使用的 ES 8.12.0 没有服务端 retriever——
`retriever.rrf` 与只含 `standard` 的 `retriever` 两种请求形状都报
`Unknown key for a START_OBJECT in [retriever]`（同一索引发普通 `query` 返回 200，
证明不是索引或连接问题）。所以 BM25 与 kNN 各发一次独立请求，融合在这里做。

分数公式是标准 RRF：`score(d) = Σ_lists 1 / (k + rank)`，rank 从 1 起。
同分时按 `doc_id` 升序裁定：不固定 tie-break 的话，同一查询连打两次，
结果可能因 dict 顺序或分数并列而换序；固定之后两次结果逐位一致。
"""

from __future__ import annotations

DEFAULT_RRF_K = 60


def rrf_merge(ranked_lists: list[list[str]], k: int = DEFAULT_RRF_K,
              top_n: int | None = None) -> list[tuple[str, float]]:
    """`ranked_lists` 每一路是**已按相关性降序排好的 id 列表**（未进该路 = 不贡献分数）。"""
    scores: dict[str, float] = {}
    for ids in ranked_lists:
        for rank, doc_id in enumerate(ids, start=1):
            scores[doc_id] = scores.get(doc_id, 0.0) + 1.0 / (k + rank)
    ordered = sorted(scores.items(), key=lambda item: (-item[1], item[0]))
    return ordered if top_n is None else ordered[:top_n]
