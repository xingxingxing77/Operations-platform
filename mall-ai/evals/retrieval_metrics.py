"""批208 · 检索质量指标（recall@k / MRR）—— 纯函数层，零服务依赖。

为什么要有这层：`retrieval/` 那条链（normalize → BM25/kNN → `fusion.rrf_merge` → rerank）的
`rrf_k` / `top_k` / rerank 池深都是**调参点**，没有指标就是盲调。指标定义（信息检索标准口径）：

- `recall@k`：前 k 个结果里命中的相关文档数 ÷ 相关文档总数（相关文档数 > k 时上限 < 1，属口径不是 bug）；
- `mrr`：第一个命中位次的倒数（0 = 前 k 名全没命中）；全案聚合用均值（MRR）。

🔴 纯函数只认「已排好序的 id 列表」—— 它不关心这些列表来自真 ES 还是标注夹具。
跑真检索链的评估器在 `jobs/retrieval_eval.py`（要 ES + embedding 在线，标 🟡 见该文件头）。
"""

from __future__ import annotations

import math
from collections.abc import Sequence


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


# —— 下面三个是「大数据量证伪」那一层补的（阶段0-2）。⛔ 上面四个既有函数一字未动：
#    它们的读数已经进过 `evals/retrieval_report.json` 与批208 的判据，改形状会让旧读数不可比。


def _dcg(gains: Sequence[float]) -> float:
    return sum(g / math.log2(i + 2) for i, g in enumerate(gains))


def ndcg_at_k(ranked_ids: list[str], gains: dict[str, float], k: int) -> float:
    """**分级**相关性的 nDCG@k（`gains = {doc_id: 3/2/1}`）。

    🔴 为什么必须要它而不能只看 recall@k：二元标注下 nDCG 退化成 recall 的变体，
    而"完全对题的那条排第 1"与"弱相关的那条排第 1"在 recall 上**读出来一样** —— 精排（L1/L2）
    的价值恰恰全在顺序上，没有分级指标就量不到精排有没有用（这正是批208 那三个调参点盲调的根因）。
    `gains` 空 = 无标注 ⇒ **0.0**（与 `recall_at_k` 同口径：⛔ 不假装满分）。
    """
    if not gains or k <= 0:
        return 0.0
    ids = [str(x) for x in ranked_ids[:k]]
    ideal = _dcg(sorted((float(g) for g in gains.values()), reverse=True)[:k])
    return _dcg([float(gains.get(i, 0.0)) for i in ids]) / ideal if ideal else 0.0


def noanswer_score(ranked_ids: list[str], k: int) -> float:
    """「该说没有」的查询（标注 relevant 为空）：前 k 名一条都不该有 ⇒ 1.0，有一条就是 0.0。

    🔴 方向与 recall **相反**：它量的是**克制**，不是召回。这一格是防幻觉判据在检索层的落点 ——
    `cs.py:54` 那条 `SHOP_NOT_FOUND_PHRASE` 的由来（2026-10-01 活体现证：库里 0 耳机，kNN 仍给 5 条，
    端出了耐克运动鞋 + T 恤）在这里变成可持续回归的读数，⛔ 不再靠一次现场撞见。
    """
    return 0.0 if list(ranked_ids)[:k] else 1.0


def precision_at_k(ranked_ids: list[str], relevant_ids: set[str], k: int) -> float:
    """前 k 名里有多少条落在标注池内（**分母 = k**）。🔴 阶段0-3c（批262）补的这一栏是干什么用的：
    同词面全池标注之后，池子有几百条而返回位只有 k 个 ⇒ `recall@k` 的结构上限只有 `k/|pool|`
    （见 `recall_ceiling`），改好改坏都挤在那点刻度里；`precision@k` 不受分母绑住，
    读的是「给我的 k 个位子有没有都花在池内」⇒ 这一栏与 nDCG@k 才是大规模集上能当 A/B 的判据。
    空标注 ⇒ 0.0（⛔ 不假装满分，与 `recall_at_k` 同口径）。
    """
    if not relevant_ids or k <= 0:
        return 0.0
    return len(relevant_ids & set(ranked_ids[:k])) / float(k)


def recall_ceiling(relevant_count: int, k: int) -> float:
    """`recall@k` 在这份标注形状下的**结构上限** = `min(1, k/|relevant|)`。

    🔴 为什么要把它摆出来：没有这一栏，「recall 0.04」有两种完全不同的解释 ——
    ①检索很差；②标注池 250 条而返回位只有 10 个（上限就是 0.04）。两者修法相反
    （②那种改检索参数改到天黑也读不出差别），而批261 的五档恰恰全在第②种里。
    读数只要贴着上限就说明「能给的位子已经给满了」⇒ 那一档该换 nDCG / precision 当判据。
    """
    if relevant_count <= 0 or k <= 0:
        return 0.0
    return min(1.0, k / float(relevant_count))


def evaluate_graded(ranked_ids: list[str], gains: dict[str, float], k: int, *,
                    expect_zero: bool = False) -> dict:
    """一条**分级**评估的读数形状（阶段0-2 起用；与 `evaluate_case` 并存，不改它的形状）。

    批262 起多出三栏：`precision`（分母 = k）、`recallCeiling`、`relevantCount` 保持原义（= 标注池大小）。
    `noanswer` 那一档是反方向的量 ⇒ `precision`/`recallCeiling` 一律 **None**（⛔ 不进 recall 的均值）。
    """
    ids = [str(x) for x in ranked_ids]
    rel = {str(d) for d, g in gains.items() if float(g) > 0}
    out = {"k": k, "expectZero": expect_zero,
           "relevantCount": len(rel), "hitCount": len(rel & set(ids[:k]))}
    if expect_zero:
        out.update({"recall": 0.0, "mrr": 0.0, "ndcg": 0.0, "precision": None,
                    "recallCeiling": None, "noanswer": noanswer_score(ids, k)})
        return out
    out.update({"recall": recall_at_k(ids, rel, k), "mrr": mrr(ids, rel, k),
                "ndcg": ndcg_at_k(ids, gains, k),
                "precision": precision_at_k(ids, rel, k),
                "recallCeiling": recall_ceiling(len(rel), k), "noanswer": None})
    return out


def aggregate_by(per_case: list[dict], slices: Sequence[str]) -> dict[str, dict]:
    """**按难度/类型切片**聚合。

    `slices` 与 `per_case` **等长**、逐案给出切片名（如 `["exact", "exact", "typo", ...]`）。
    🔴 为什么要切片：「总体 recall 0.90」这种读数**没有可行动性** —— 它可能是
    "exact 1.00 / typo 0.95 / crosslingual 0.20" 也可能是"每类都 0.90"，而两者的修法完全不同。
    切片之后每个调参点改的是哪一类查询，读数上看得出来（A/B 才有意义）。
    `noanswer` 类单列 `noanswer` 均值，⛔ 不并进 recall（它是反方向的量，并进去会互相抵消）。
    """
    out: dict[str, dict] = {}
    for name, cases in _group(per_case, slices).items():
        if not cases:
            continue
        n = len(cases)
        # 批346（E 段复核）：**增益均值只算 expectZero=False 的案** —— 与 docstring 的「⛔ 不并进」对齐。
        # 改前把 noanswer 例的 recall=0.0 也拉进均值（代码与自述口径矛盾；历史 overall/byType 读数
        # 因此被 noanswer 份额压低，跨批对比须按新口径换基线）。全切片都是 expectZero ⇒ 增益均值 = None（不适用），
        # 但 cases/zeroHitCases/noanswer 三列照旧可读。
        scored_cases = [c for c in cases if not c.get("expectZero")]
        m = len(scored_cases)
        row = {"cases": n,
               "scored": m,
               "recall": (sum(c["recall"] for c in scored_cases) / m) if m else None,
               "mrr": (sum(c["mrr"] for c in scored_cases) / m) if m else None,
               "ndcg": (sum(c["ndcg"] for c in scored_cases) / m) if m else None,
               "relevantAvg": (sum(c["relevantCount"] for c in scored_cases) / m) if m else None,
               "zeroHitCases": sum(1 for c in cases if c["hitCount"] == 0)}
        # 🔴 批262 那两栏：**只在本切片真有标注池时**算（`noanswer` 的 precision/ceiling 是 None ⇒ 不进均值，
        #    与上面 `noanswer` 单列同一条口径：方向相反的量⛔不许互相抵消）。
        prec = [c["precision"] for c in cases if c.get("precision") is not None]
        ceil = [c["recallCeiling"] for c in cases if c.get("recallCeiling") is not None]
        if prec:
            row["precision"] = sum(prec) / len(prec)
        if ceil:
            row["recallCeiling"] = sum(ceil) / len(ceil)
        scored = [c["noanswer"] for c in cases if c.get("noanswer") is not None]
        if scored:
            row["noanswer"] = sum(scored) / len(scored)
        out[name] = row
    return out


def _group(per_case: list[dict], slices: Sequence[str]) -> dict[str, list[dict]]:
    """按切片名分组，**保持首次出现的顺序**（读数是给人看的，顺序随机就没法逐轮对比）。"""
    buckets: dict[str, list[dict]] = {}
    for name, case in zip(slices, per_case):
        buckets.setdefault(name, []).append(case)
    return buckets

