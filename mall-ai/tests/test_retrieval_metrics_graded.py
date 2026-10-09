"""阶段0-2 判据：分级检索指标（nDCG@k / noanswer / 切片聚合）。

既有那四个函数（`recall_at_k` / `mrr` / `evaluate_case` / `aggregate`）的判据在
`tests/test_retrieval_eval.py`，⛔ 本文件不动它们 —— 它们的读数已经进过 `evals/retrieval_report.json`，
改形状会让批208 的旧读数不可比。
"""

from __future__ import annotations

from evals.retrieval_metrics import (aggregate, aggregate_by, evaluate_graded,
                                     ndcg_at_k, noanswer_score)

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
    assert by["noanswer"]["noanswer"] == 0.0 and by["noanswer"]["recall"] == 0.0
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
