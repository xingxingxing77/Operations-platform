"""客户端 RRF 融合（A2.1）。

🔴 为什么在客户端：本仓云机那枚 ES 8.12.0 **没有服务端 retriever**（批71 探针⑤ 现证：
`retriever.rrf` 与只含 `standard` 的 `retriever` 两种形状同报 `Unknown key for a START_OBJECT in [retriever]`，
同索引普通 `query` 回 200 作阳性对照）。⇒ BM25 与 kNN 各发一次独立请求，融合在这里做。

分数公式是标准 RRF：`score(d) = Σ_lists 1 / (k + rank)`，rank 从 1 起。
🔴 同分时按 `doc_id` 升序裁定 —— 判据 §6.5 ⑤-2「同 query 连打两次 top-20 逐位相同」靠的就是这一条，
不写死 tie-break 的话两次结果可能因 dict 顺序或分数并列而换序。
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
