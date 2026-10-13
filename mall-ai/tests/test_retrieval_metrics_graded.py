"""阶段0-2 判据：分级检索指标（nDCG@k / noanswer / 切片聚合）。

既有那四个函数（`recall_at_k` / `mrr` / `evaluate_case` / `aggregate`）的判据在
`tests/test_retrieval_eval.py`，⛔ 本文件不动它们 —— 它们的读数已经进过 `evals/retrieval_report.json`，
改形状会让批208 的旧读数不可比。
"""

from __future__ import annotations

from evals.retrieval_metrics import (aggregate, aggregate_by, evaluate_graded, ndcg_at_k,
                                     noanswer_score, precision_at_k, recall_ceiling)

GAINS = {"a": 3.0, "b": 2.0, "c": 1.0}


def test_ndcg_perfect_ranking_is_one():
    assert ndcg_at_k(["a", "b", "c"], GAINS, k=3) == 1.0


def test_ndcg_penalises_order_not_just_membership():
    """🔴 这条是 nDCG 存在的**全部理由**：同一批文档、只换顺序，recall 读不出差别，nDCG 必须能。"""
    best = ndcg_at_k(["a", "b", "c"], GAINS, k=3)
    worst = ndcg_at_k(["c", "b", "a"], GAINS, k=3)
    assert worst < best
    # 变异证明的对照：二元口径下这两种排序**完全等价**
    rel = {"a", "b", "c"}
    assert sorted(rel & {"a", "b", "c"}) == sorted(rel & {"c", "b", "a"})


def test_ndcg_partial_and_irrelevant():
    assert ndcg_at_k(["a"], GAINS, k=3) < 1.0          # 只召到一条 ⇒ 不满分
    assert ndcg_at_k(["x", "y"], GAINS, k=3) == 0.0    # 全不相关
    assert ndcg_at_k(["x", "a"], GAINS, k=3) > 0.0


def test_ndcg_without_labels_is_zero_not_one():
    """⛔ 不假装满分：无标注 ⇒ 0.0（与 `recall_at_k` 同口径），否则"没测"会被读成"测得满分"。"""
    assert ndcg_at_k(["a", "b"], {}, k=3) == 0.0
    assert ndcg_at_k(["a"], GAINS, k=0) == 0.0


def test_noanswer_scores_restraint():
    assert noanswer_score([], k=5) == 1.0
    assert noanswer_score(["900001"], k=5) == 0.0
    assert noanswer_score(["x"] * 5, k=1) == 0.0


def test_evaluate_graded_normalises_id_types():
    """🔴 复现批211 那族坑：真 ES 回 int、标注文件写 str ⇒ 不归一就是每条 recall 假 0。"""
    got = evaluate_graded([900001, 900002], {"900001": 3, "900002": 1}, k=5)
    assert got["recall"] == 1.0 and got["hitCount"] == 2 and got["relevantCount"] == 2
    assert got["ndcg"] == 1.0 and got["expectZero"] is False and got["noanswer"] is None


def test_evaluate_graded_expect_zero_keeps_directions_apart():
    """该说"没有"的那一类：recall/mrr/ndcg 一律 0，读数只在 `noanswer` 那一格 —— ⛔ 不许互相抵消。"""
    silent = evaluate_graded([], {}, k=5, expect_zero=True)
    noisy = evaluate_graded(["900001"], {}, k=5, expect_zero=True)
    assert silent["noanswer"] == 1.0 and noisy["noanswer"] == 0.0
    assert silent["recall"] == noisy["recall"] == 0.0


def test_aggregate_by_slices_instead_of_averaging_away_the_signal():
    """🔴 切片聚合的牙：exact 全对 + noanswer 全错时，**总体** recall 被拉平看不出问题，
    切片之后两格各自显形。若 `aggregate_by` 退化成 `aggregate`，这条红。"""
    cases, slices = [], []
    for _ in range(3):
        cases.append(evaluate_graded(["1"], {"1": 3}, k=5))
        slices.append("exact")
    for _ in range(3):
        cases.append(evaluate_graded(["999"], {}, k=5, expect_zero=True))
        slices.append("noanswer")

    by = aggregate_by(cases, slices)
    assert set(by) == {"exact", "noanswer"}
    assert by["exact"]["recall"] == 1.0 and by["exact"]["ndcg"] == 1.0
    # 批346：纯 noanswer 切片 ⇒ 增益均值不适用（None）；克制栏照旧
    assert by["noanswer"]["noanswer"] == 0.0 and by["noanswer"]["recall"] is None
    assert "noanswer" not in by["exact"], "反方向的量不许并进正方向的切片"
    # 对照：总体聚合读不出"哪一类坏了"
    assert aggregate(cases)["recall"] < 1.0


def test_aggregate_by_keeps_slice_order_and_skips_empty():
    cases = [evaluate_graded(["1"], {"1": 3}, k=5)]
    by = aggregate_by(cases, ["typo"])
    assert list(by) == ["typo"]
    assert aggregate_by([], ["a", "b"]) == {}


def test_aggregate_by_duplicate_slice_names_are_merged():
    cases = [evaluate_graded(["1"], {"1": 3}, k=5), evaluate_graded(["2"], {"1": 3}, k=5)]
    by = aggregate_by(cases, ["attr", "attr"])
    assert by["attr"]["cases"] == 2
    assert by["attr"]["recall"] == 0.5


def test_aggregate_by_slice_order_follows_first_appearance():
    """切片顺序必须稳定（跨轮对比读数靠的就是同一顺序），⛔ 不许随 dict/集合的偶然顺序漂。"""
    cases = [evaluate_graded(["1"], {"1": 3}, k=5)] * 3
    assert list(aggregate_by(cases, ["typo", "exact", "typo"])) == ["typo", "exact"]


# —— 🔴 批262（标注形状）补的两栏：`precision@k` 与 `recallCeiling`。
#    它们存在的理由：标注集改成**同词面全池**之后，池子几百条而返回位只有 k 个 ⇒ recall@k 的结构上限
#    就是 k/|pool|（1 万条基准索引上 `attr` 观测 0.0413 / 预测 0.033 全是这一档），
#    拿它当 A/B 判据会把"位子已经给满"读成"检索很差"。⇒ 刻度要落在不受分母绑住的那两栏上。


def test_precision_at_k_divides_by_the_slots_not_by_the_pool():
    """🔴 变异位：把分母写成 `len(relevant_ids)` ⇒ 0.5 变 0.02，这条当场红。"""
    pool = {f"d{i}" for i in range(250)}
    top = [f"d{i}" for i in range(5)] + ["x"] * 5
    assert precision_at_k(top, pool, k=10) == 0.5
    assert precision_at_k(top, pool, k=5) == 1.0        # 前 5 名全在池内
    assert precision_at_k([], pool, k=10) == 0.0
    assert precision_at_k(["a"], set(), k=3) == 0.0     # 空标注 ⇒ 0，⛔ 不假装满分
    assert precision_at_k(["a"], pool, k=0) == 0.0


def test_recall_ceiling_exposes_the_structural_bound():
    """🔴 变异位：摘掉 `min(1.0, ...)` ⇒ 池子比 k 小时上限读出 >1（"recall 120%" 那种荒读数）。"""
    assert recall_ceiling(250, 10) == 0.04
    assert recall_ceiling(10, 10) == 1.0
    assert recall_ceiling(3, 10) == 1.0                 # 上限封顶在 1，不是 k/N
    assert recall_ceiling(0, 10) == 0.0                 # 无标注 ⇒ 没有上限可谈（与 recall 同口径）
    assert recall_ceiling(250, 0) == 0.0


def test_full_pool_topk_reads_at_ceiling_not_as_bad_ranking():
    """🔴 这一条是批262 的落点：前 10 名**全在池内**时 recall 只有 0.04，而 nDCG/precision 读满分。

    后半段是要的对照：把 5 条池外文档塞进前 10，recall 只从 0.04 掉到 0.02（刻度 0.02 一档），
    precision 从 1.0 掉到 0.5 ⇒ **同一次退步，recall 那栏几乎不动**。
    这就是"为什么 A/B 不许看 recall"的读数证明，⛔ 不是文档口径上的主张。
    """
    gains = {f"d{i}": 3.0 for i in range(250)}
    inside = [f"d{i}" for i in range(10)]
    got = evaluate_graded(inside, gains, k=10)
    assert got["recall"] == 0.04 and got["recallCeiling"] == 0.04
    assert got["ndcg"] == 1.0 and got["precision"] == 1.0 and got["relevantCount"] == 250

    leaked = [f"d{i}" for i in range(5)] + [f"x{i}" for i in range(5)]
    bad = evaluate_graded(leaked, gains, k=10)
    assert bad["recall"] == 0.02 and bad["precision"] == 0.5
    assert bad["ndcg"] < got["ndcg"]
    assert abs(got["recall"] - bad["recall"]) < abs(got["precision"] - bad["precision"]) / 10, \
        "recall 的刻度必须明显比 precision 粗（否则这条判据没在证明任何事）"


def test_expect_zero_cases_leave_out_the_pool_columns():
    """`noanswer` 是反方向的量 ⇒ precision/recallCeiling 一律 **None**，⛔ 不许被均值吃掉。"""
    silent = evaluate_graded([], {}, k=5, expect_zero=True)
    assert silent["precision"] is None and silent["recallCeiling"] is None


def test_aggregate_by_exposes_ceiling_and_precision_per_slice():
    gains = {f"d{i}": 3.0 for i in range(250)}
    cases = [evaluate_graded([f"d{i}" for i in range(10)], gains, k=10),
             evaluate_graded(["x"] * 10, gains, k=10)]
    by = aggregate_by(cases + [evaluate_graded([], {}, k=10, expect_zero=True)],
                      ["attr", "attr", "noanswer"])
    assert by["attr"]["precision"] == 0.5               # (1.0 + 0.0) / 2
    assert by["attr"]["recallCeiling"] == 0.04
    assert by["attr"]["relevantAvg"] == 250.0           # 池子大小：一眼看出 recall 为什么只有 0.04
    assert "precision" not in by["noanswer"], "反方向的切片里不许出现池内刻度"
    assert "recallCeiling" not in by["noanswer"]
