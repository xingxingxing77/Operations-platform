"""分级检索指标的测试：nDCG@k、noanswer（该答"没有"时的克制度）、按切片聚合。

既有那四个函数（`recall_at_k` / `mrr` / `evaluate_case` / `aggregate`）已由
`tests/test_retrieval_eval.py` 覆盖，本文件不动它们 —— 它们的读数已经写进
`evals/retrieval_report.json`，改测试形状会让历史读数之间不可比。
"""

from __future__ import annotations

from evals.retrieval_metrics import (aggregate, aggregate_by, evaluate_graded, ndcg_at_k,
                                     noanswer_score, precision_at_k, recall_ceiling)

GAINS = {"a": 3.0, "b": 2.0, "c": 1.0}


def test_ndcg_perfect_ranking_is_one():
    assert ndcg_at_k(["a", "b", "c"], GAINS, k=3) == 1.0


def test_ndcg_penalises_order_not_just_membership():
    """这条是 nDCG 存在的核心理由：同一批文档、只换顺序，recall 读不出差别，nDCG 必须能。"""
    best = ndcg_at_k(["a", "b", "c"], GAINS, k=3)
    worst = ndcg_at_k(["c", "b", "a"], GAINS, k=3)
    assert worst < best
    # 对照组：二元相关性标准下这两种排序完全等价
    rel = {"a", "b", "c"}
    assert sorted(rel & {"a", "b", "c"}) == sorted(rel & {"c", "b", "a"})


def test_ndcg_partial_and_irrelevant():
    assert ndcg_at_k(["a"], GAINS, k=3) < 1.0          # 只召回到一条，不满分
    assert ndcg_at_k(["x", "y"], GAINS, k=3) == 0.0    # 全不相关
    assert ndcg_at_k(["x", "a"], GAINS, k=3) > 0.0


def test_ndcg_without_labels_is_zero_not_one():
    """不假装满分：无标注时返回 0.0（与 `recall_at_k` 同一约定），否则"没测"会被读成"测得满分"。"""
    assert ndcg_at_k(["a", "b"], {}, k=3) == 0.0
    assert ndcg_at_k(["a"], GAINS, k=0) == 0.0


def test_noanswer_scores_restraint():
    assert noanswer_score([], k=5) == 1.0
    assert noanswer_score(["900001"], k=5) == 0.0
    assert noanswer_score(["x"] * 5, k=1) == 0.0


def test_evaluate_graded_normalises_id_types():
    """命中 id 与标注 id 的类型不一致（真实 ES 返回 int、标注文件写 str）时，
    必须归一后再比较，否则每条 recall 都会假 0。"""
    got = evaluate_graded([900001, 900002], {"900001": 3, "900002": 1}, k=5)
    assert got["recall"] == 1.0 and got["hitCount"] == 2 and got["relevantCount"] == 2
    assert got["ndcg"] == 1.0 and got["expectZero"] is False and got["noanswer"] is None


def test_evaluate_graded_expect_zero_keeps_directions_apart():
    """该说"没有"的那一类（expect_zero）：recall/mrr/ndcg 一律记 0，读数只写在 `noanswer` 字段，
    正反向的量不许互相抵消。"""
    silent = evaluate_graded([], {}, k=5, expect_zero=True)
    noisy = evaluate_graded(["900001"], {}, k=5, expect_zero=True)
    assert silent["noanswer"] == 1.0 and noisy["noanswer"] == 0.0
    assert silent["recall"] == noisy["recall"] == 0.0


def test_aggregate_by_slices_instead_of_averaging_away_the_signal():
    """按切片聚合的价值：exact 全对 + noanswer 全错时，总体 recall 被平均拉平看不出问题，
    切片之后两格各自显形。若 `aggregate_by` 退化成 `aggregate`，这条会失败。"""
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
    # 纯 noanswer 切片：增益均值不适用（None）；克制度（noanswer）照常统计
    assert by["noanswer"]["noanswer"] == 0.0 and by["noanswer"]["recall"] is None
    assert "noanswer" not in by["exact"], "反方向的量不许并进正方向的切片"
    # 对照组：总体聚合读不出"哪一类坏了"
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
    """切片顺序必须稳定（多次运行对比读数依赖同一顺序），不许随 dict/集合的偶然顺序漂移。"""
    cases = [evaluate_graded(["1"], {"1": 3}, k=5)] * 3
    assert list(aggregate_by(cases, ["typo", "exact", "typo"])) == ["typo", "exact"]


# —— 补充的两栏评测指标：`precision@k` 与 `recallCeiling`。
#    它们存在的理由：标注集改成同词面全池之后，池子有几百条而返回位只有 k 个，
#    recall@k 的结构上限就是 k/|pool|（1 万条基准索引上 `attr` 观测 0.0413、预测 0.033，正是这一档）；
#    拿它做 A/B 对比会把"返回位已经给满"误读成"检索很差"。因此对比要落在不受池子分母绑住的这两栏上。


def test_precision_at_k_divides_by_the_slots_not_by_the_pool():
    """钉住分母的选择：分母若误写成 `len(relevant_ids)`，0.5 会变成 0.02，这条当场失败。"""
    pool = {f"d{i}" for i in range(250)}
    top = [f"d{i}" for i in range(5)] + ["x"] * 5
    assert precision_at_k(top, pool, k=10) == 0.5
    assert precision_at_k(top, pool, k=5) == 1.0        # 前 5 名全在池内
    assert precision_at_k([], pool, k=10) == 0.0
    assert precision_at_k(["a"], set(), k=3) == 0.0     # 空标注返回 0，不假装满分
    assert precision_at_k(["a"], pool, k=0) == 0.0


def test_recall_ceiling_exposes_the_structural_bound():
    """上限必须封顶在 1：摘掉 `min(1.0, ...)` 后，池子比 k 小时上限会读出大于 1（"recall 120%" 那种荒谬读数）。"""
    assert recall_ceiling(250, 10) == 0.04
    assert recall_ceiling(10, 10) == 1.0
    assert recall_ceiling(3, 10) == 1.0                 # 上限封顶在 1，不是 k/N
    assert recall_ceiling(0, 10) == 0.0                 # 无标注时不谈上限，与 recall 的约定一致
    assert recall_ceiling(250, 0) == 0.0


def test_full_pool_topk_reads_at_ceiling_not_as_bad_ranking():
    """本组测试的落点：前 10 名全部在池内时 recall 只有 0.04，而 nDCG/precision 读满分。

    后半段是对照：把 5 条池外文档塞进前 10，recall 只从 0.04 掉到 0.02（一格刻度 0.02），
    precision 从 1.0 掉到 0.5，同一次退步在 recall 那栏几乎看不出来。
    这就是"A/B 对比不许只看 recall"的数据依据，不只是文字主张。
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
    """`noanswer` 是反方向的量，precision/recallCeiling 一律记 None，不让它们被均值吸收。"""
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
