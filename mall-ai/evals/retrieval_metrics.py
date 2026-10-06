"""批208 · 检索质量指标（recall@k / MRR）—— 纯函数层，零服务依赖。

为什么要有这层：`retrieval/` 那条链（normalize → BM25/kNN → `fusion.rrf_merge` → rerank）的
`rrf_k` / `top_k` / rerank 池深都是**调参点**，没有指标就是盲调。指标定义（信息检索标准口径）：

- `recall@k`：前 k 个结果里命中的相关文档数 ÷ 相关文档总数（相关文档数 > k 时上限 < 1，属口径不是 bug）；
- `mrr`：第一个命中位次的倒数（0 = 前 k 名全没命中）；全案聚合用均值（MRR）。

🔴 纯函数只认「已排好序的 id 列表」—— 它不关心这些列表来自真 ES 还是标注夹具。
跑真检索链的评估器在 `jobs/retrieval_eval.py`（要 ES + embedding 在线，标 🟡 见该文件头）。
"""

from __future__ import annotations


def recall_at_k(ranked_ids: list[str], relevant_ids: set[str], k: int) -> float:
    """前 k 名命中率。`relevant_ids` 为空 = 无标注 ⇒ 按 0.0 处理并让调用方显式看到（不假装满分）。"""
    if not relevant_ids or k <= 0:
        return 0.0
    top = ranked_ids[:k]
    return len(relevant_ids & set(top)) / len(relevant_ids)


def mrr(ranked_ids: list[str], relevant_ids: set[str], k: int | None = None) -> float:
    """第一个命中位次的倒数（1-based）；`k` 给了就只在前 k 名里找。"""
    if not relevant_ids:
        return 0.0
    top = ranked_ids[:k] if k else ranked_ids
    for rank, doc_id in enumerate(top, start=1):
        if doc_id in relevant_ids:
            return 1.0 / rank
    return 0.0


def evaluate_case(ranked_ids: list[str], relevant_ids: list[str], k: int) -> dict:
    """一条评估的读数形状（评估器与判据共用）。`relevant` 去重后进集合。

    🔴 两侧一律 `str()` 归一：真 ES/kNN 回来的 id 是 **int**（批211 活体现证），标注文件写的是字符串
    ⇒ 不归一就是 `{26} & {"26"} = ∅`，**每条活体案 recall 假 0** —— 那会被读成"检索质量差"，其实是口径不匹配。
    """
    ids = [str(x) for x in ranked_ids]
    rel = {str(x) for x in relevant_ids}
    return {"k": k, "recall": recall_at_k(ids, rel, k), "mrr": mrr(ids, rel, k),
            "relevantCount": len(rel), "hitCount": len(rel & set(ids[:k]))}


def aggregate(per_case: list[dict]) -> dict:
    """全案聚合：recall@k 与 MRR 的均值 + 零命中案数（0 命中的案子才是要看的）。"""
    if not per_case:
        return {"cases": 0, "recall": 0.0, "mrr": 0.0, "zeroHitCases": 0}
    n = len(per_case)
    return {"cases": n,
            "recall": sum(c["recall"] for c in per_case) / n,
            "mrr": sum(c["mrr"] for c in per_case) / n,
            "zeroHitCases": sum(1 for c in per_case if c["hitCount"] == 0)}
