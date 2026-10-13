"""B4-1 量具（`jobs/rrf_k_scan.py`）自身的判据 —— 战役 Wave B / B4 第一格。

这件量具量的是**融合常数 `rrf_k`**：一趟真链路取回两路 id，离线在生产同一枚 `rrf_merge` 上换 k。
它有两个只属于自己的失效模式，判据就照着它们摆：
  1. **离线重算与真链路不等**（趟取与融合之间还有精排在动顺序 / id 类型换了 tie-break）⇒ 整份读数作废，
     所以 `fused_ids` 的类型保真与手算顺序各钉一发；
  2. **门槛函数恒真**（`gate_verdict` 写成永远 pass，B4 就变成"自我盖章"）⇒ 四发各有牙。

变异位（收口时逐发跑过，见 `logs/2026-10-10-批269-*.md`）：
  M1 `fused_ids` 里把 id 先 `str()` 再融合 ⇒ 换序那条红（int 与 str 的 tie-break 在 9/10 这对上分岔）
  M2 `fused_ids` 改成自己重推一遍公式（按插入序裁定同分） ⇒ 手算那两发的 tie-break 断言红
  M3 `gate_verdict` 的 pass 写成恒真 ⇒ 门槛四发全红
  M4 `slice_deltas` 把基数 0 的 `rel` 写成 0.0（看着"没涨"）或 inf ⇒ 不可比那发红
  M5 `scan_tiers` 的两路归因栏改成"拿融合后的列表当 bm25 腿" ⇒ 跨档同值那条红（腿与 k 无关是构造事实）
  M6 `jobs/bench_eval.py:build_search` 忽略 `rrf_k` 形参 ⇒ 透传那发红
  M7 `blast_radius` 的席位集合判定恒不计数（`if False`）⇒ 「换人必记」那发红（⛔ 只留"重排不记"就成空判据）

读数与门槛的完整过程见 `logs/2026-10-10-批269-rrf_k十二档扫描-999条只动顺序而席位只变3条.md`。
"""

from __future__ import annotations

import asyncio
import math
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.retrieval.fusion import DEFAULT_RRF_K  # noqa: E402
from evals.retrieval_metrics import evaluate_graded  # noqa: E402
from jobs.bench_eval import build_search  # noqa: E402
from jobs.rrf_k_scan import (  # noqa: E402
    blast_radius, fused_ids, gate_verdict, leg_union_stats, scan_tiers, slice_deltas,
)

# 一对**按构造**对 k 敏感的腿：X=100 在两路都排第 5，Y=101 只在 BM25 排第 1。
#   score(100) = 2/(k+5)，score(101) = 1/(k+1) ⇒ 100 领先的条件是 k > 3
# ⇒ k=1 时 top-2 = [101, 201]，k=60 与 k=100 时 top-2 = [100, 101]。手算可用，⛔ 不是"跑一遍抄下来"。
BM25 = [101, 102, 103, 104, 100]
KNN = [201, 202, 203, 204, 100]
GAINS = {'100': 3, '101': 1}


def _record(cid: str = 'x-1', ctype: str = 'longtail') -> dict:
    return {'id': cid, 'type': ctype, 'gains': dict(GAINS), 'expectZero': False,
            'bm25': list(BM25), 'knn': list(KNN)}


# —— 一、离线融合必须与生产那枚 rrf_merge 同序同裁定 ——————————————————————————

def test_fused_ids_order_is_hand_computed_not_replayed_from_the_function():
    """k=1 与 k=60 的完整顺序手算得到 ⇒ 钉住"离线重算 = 生产融合"这件事本身。"""
    assert fused_ids(BM25, KNN, rrf_k=1, size=9) == [101, 201, 100, 102, 202, 103, 203, 104, 204]
    assert fused_ids(BM25, KNN, rrf_k=60, size=9) == [100, 101, 201, 102, 202, 103, 203, 104, 204]


def test_fused_ids_breaks_ties_by_ascending_id_not_by_which_leg_came_first():
    """同分裁定：两路各自第 1 ⇒ 并列，按 id 升序（`fusion.py:8-9`，判据⑤-2 的落点）。
    反例 = 按"先 bm25 后 knn"的插入序裁定 ⇒ 会读成 [300010, 300004]。"""
    assert fused_ids([300010], [300004], rrf_k=60, size=10) == [300004, 300010]


def test_fused_ids_keeps_id_types_so_the_tie_break_matches_production():
    """🔴 类型保真：`service.py:172` 递进去的是 `es_hybrid` 的 **int 列表**。
    若这里先转成 str，9 与 10 这对的同分裁定就从 `[9, 10]` 翻成 `[10, '9']` ⇒ 顺序静默变了，
    而离线档与真链路的对撞（`baseVsReal`）读不出来的是"哪一层"错的。"""
    fused = fused_ids([10], [9], rrf_k=60, size=10)
    assert fused == [9, 10], f'同分裁定按字符串比会给出 [10, 9] ⇒ 离线档与生产档已经不是一个东西：{fused}'
    assert all(isinstance(i, int) for i in fused)


# —— 二、影响面栏（动手前先量这一格，批266/267 同一条纪律） ——————————————————

def test_blast_radius_is_zero_for_the_same_k_positive_control():
    """阳性对照：同一份腿、同一个 k ⇒ 一条都不许算成"变了"。
    没有这一发，`changedCases` 恒 0 与"判定写坏了"读起来一模一样。"""
    base = {'a': [1, 2, 3], 'b': [4, 5]}
    same = {k: list(v) for k, v in base.items()}
    assert blast_radius(base, same, {'a': 'exact', 'b': 'typo'}) == {
        'changedCases': 0, 'changedByType': {}, 'changedSlots': 0, 'setChangedCases': 0}


def test_blast_radius_counts_cases_per_slice_and_swapped_slots():
    """逐位换掉的席位单独计（`changedSlots`）：一位挪动会造成多位不等，两栏分母不同、⛔ 不许混引。"""
    base = {'a': [1, 2, 3], 'b': [4, 5], 'c': [7, 8]}
    cand = {'a': [2, 1, 3], 'b': [4, 5], 'c': [8, 7]}
    out = blast_radius(base, cand, {'a': 'longtail', 'b': 'exact', 'c': 'longtail'})
    assert out['changedCases'] == 2 and out['changedByType'] == {'longtail': 2}
    assert out['changedSlots'] == 4                       # a 换 2 位 + c 换 2 位；b 一字未动


def test_reordering_within_the_same_batch_of_docs_is_not_a_set_change():
    """🔴 两栏的分母不一样：换了顺序但**还是那批文档** ⇒ `changedCases` 记、`setChangedCases` 不记。
    这一发是 `precision` 整档不动的机理证明（位子花在池内 = 与顺序无关的量）。"""
    base = {'a': [1, 2, 3], 'b': [4, 5, 6]}
    cand = {'a': [3, 1, 2], 'b': [4, 5, 6]}
    out = blast_radius(base, cand, {'a': 'longtail', 'b': 'attr'})
    assert out['changedCases'] == 1 and out['changedSlots'] == 3
    assert out['setChangedCases'] == 0


def test_a_different_batch_of_docs_does_count_as_a_set_change():
    """反例档：真把池外文档换进位子 ⇒ 必须记进 `setChangedCases`（缺了这一发上一发就是恒真）。"""
    out = blast_radius({'a': [1, 2, 3]}, {'a': [1, 2, 9]}, {'a': 'longtail'})
    assert out['setChangedCases'] == 1


def test_leg_union_size_explains_whole_slices_cannot_move():
    """并集 ≤ `size` ⇒ 融合只是重排同一批文档。手算两例：一条并集 3（截断前就给满了）、
    一条并集 5 > size=2（真有文档被挤掉）。"""
    small = {'id': 's', 'type': 'exact', 'gains': {}, 'expectZero': False,
             'bm25': [1, 2], 'knn': [2, 3]}
    wide = {'id': 'w', 'type': 'longtail', 'gains': {}, 'expectZero': False,
            'bm25': [1, 2, 3], 'knn': [4, 5]}
    out = leg_union_stats([small, wide], size=2)
    assert out == {'cases': 2, 'unionMin': 3, 'unionMax': 5, 'unionMean': 4.0,
                   'casesUnionLeSize': 0}
    assert leg_union_stats([small], size=10)['casesUnionLeSize'] == 1


# —— 三、门槛函数要有牙（B4 最容易变成"自我盖章"的一处） ——————————————————————

def _row(ndcg: float, precision: float = 0.5, mrr: float = 0.5, noanswer=None) -> dict:
    return {'ndcg': ndcg, 'precision': precision, 'mrr': mrr, 'noanswer': noanswer}


def test_gate_needs_five_percent_on_the_target_and_nothing_else_moving_bad():
    """目标档 +6%、护栏不动 ⇒ 过。"""
    base = {'longtail': _row(0.50), 'exact': _row(0.80)}
    cand = {'longtail': _row(0.53), 'exact': _row(0.80)}
    assert gate_verdict(slice_deltas(base, cand), ('longtail',))['pass'] is True


def test_gate_fails_when_target_gain_is_under_five_percent():
    base = {'longtail': _row(0.50), 'exact': _row(0.80)}
    cand = {'longtail': _row(0.52), 'exact': _row(0.80)}      # +4% < 5%
    v = gate_verdict(slice_deltas(base, cand), ('longtail',))
    assert v['pass'] is False and 'longtail' in v['reasons'][0]


def test_gate_fails_when_any_guard_slice_drops_more_than_two_percent():
    base = {'longtail': _row(0.50), 'attr': _row(0.90)}
    cand = {'longtail': _row(0.60), 'attr': _row(0.87)}       # 护栏 −3.33%
    v = gate_verdict(slice_deltas(base, cand), ('longtail',))
    assert v['pass'] is False and 'attr' in v['reasons'][0]


def test_gate_fails_when_the_restraint_column_drops():
    """`noanswer` 的 ndcg 按构造恒 0 ⇒ 它不参与增减，但它的**克制栏**（1.0 = 一条都没端出来）
    掉下基准必须判不过。反例 = 把它当普通切片，0 除 0 会静默"通过"。"""
    base = {'longtail': _row(0.50), 'noanswer': _row(0.0, noanswer=1.0)}
    cand = {'longtail': _row(0.60), 'noanswer': _row(0.0, noanswer=0.0)}
    v = gate_verdict(slice_deltas(base, cand), ('longtail',))
    assert v['pass'] is False and any('noanswer' in r for r in v['reasons'])


def test_slice_deltas_marks_incomparable_rather_than_zero_or_infinity():
    """基数 0 ⇒ `rel` 是 **None**（不可比），⛔ 不许写成 0.0（看着"没涨"）也不许 inf。"""
    d = slice_deltas({'price': _row(0.0)}, {'price': _row(0.4)})['price']['ndcg']
    assert d == {'base': 0.0, 'cand': 0.4, 'rel': None}


# —— 四、扫描与聚合的形状 ——————————————————————————————————————

def test_scan_tiers_moves_the_ranking_and_the_metrics_together():
    """k=1 那档 top-2 = [101, 201]（只有 gain=1 的那条在前），k=60 = [100, 101]（两条都在）
    ⇒ nDCG@2 手算 = 1/IDCG 与 1.0，precision@2 = 0.5 与 1.0。"""
    idcg = 3.0 / math.log2(2) + 1.0 / math.log2(3)
    tiers = scan_tiers([_record()], grid=(1, 60, 100), size=9, top_k=2)
    assert tiers[1]['orders']['x-1'][:2] == [101, 201]
    assert tiers[60]['orders']['x-1'][:2] == [100, 101]
    assert round(tiers[1]['byType']['longtail']['ndcg'], 5) == round(1.0 / idcg, 5)
    assert round(tiers[60]['byType']['longtail']['ndcg'], 5) == 1.0
    assert tiers[1]['byType']['longtail']['precision'] == 0.5
    assert tiers[60]['byType']['longtail']['precision'] == 1.0


def test_two_far_apart_k_can_give_the_identical_ranking():
    """k=60 与 k=100 顺序逐位相同 ⇒ "调了参数"不等于"动了结果"。
    这一发是 `changedCases` 那一栏的存在理由：没有它，B4 只能拿指标均值猜有没有位移。"""
    tiers = scan_tiers([_record()], grid=(60, 100), size=9, top_k=2)
    assert blast_radius(tiers[60]['orders'], tiers[100]['orders'], {'x-1': 'longtail'})['changedCases'] == 0


def test_leg_attribution_columns_are_identical_across_every_tier():
    """两路归因栏按构造与 k 无关（两路请求体里没有 rrf_k）⇒ 跨档必须逐字同值。
    哪一档跟着动了，就说明离线重算把趟取也改了（= 量具坏了，不是检索变了）。"""
    tiers = scan_tiers([_record(), _record('x-2', 'exact')], grid=(1, 30, 60, 500), size=9, top_k=2)
    vals = {k: (t['overall']['bm25LegRecall'], t['overall']['knnLegRecall'],
                t['overall']['bm25LegPrecision'], t['overall']['knnLegPrecision'])
            for k, t in tiers.items()}
    assert len(set(vals.values())) == 1, f'两路栏随 k 动了 ⇒ 离线重算不可信：{vals}'
    # 阳性对照：腿本身确实算出来了（bm25 腿 top-2 里有 1 条对题），否则"跨档同值"是恒真的空判据
    assert tiers[60]['overall']['bm25LegPrecision'] == 0.5
    assert tiers[60]['overall']['knnLegPrecision'] == 0.0     # 这对手算腿里 knn 的 top-2 全在池外


def test_expect_zero_cases_never_enter_the_gain_means():
    """`noanswer`（expectZero）那批的 recall/ndcg 恒 0、precision/ceiling 是 None ⇒
    离线档必须沿用同一个 `evaluate_graded`，⛔ 自己再写一份口径。"""
    rec = {'id': 'n-1', 'type': 'noanswer', 'gains': {}, 'expectZero': True,
           'bm25': [101, 102], 'knn': [201]}
    tiers = scan_tiers([rec], grid=(60,), size=9, top_k=2)
    row = tiers[60]['byType']['noanswer']
    # 批346：全切片 expectZero ⇒ 增益均值不适用（None）；克制栏照旧
    assert row['recall'] is None and row['ndcg'] is None and 'precision' not in row
    assert row['noanswer'] == 0.0                      # 端出了东西 ⇒ 克制栏 0（不是满分）
    ref = evaluate_graded(['101', '102'], {}, 2, expect_zero=True)
    assert ref['noanswer'] == 0.0 and ref['precision'] is None


def test_bench_eval_passes_the_scanned_rrf_k_into_the_retrieval_layer():
    """`--rrf-k` 得真落到 `HybridSearch`，否则扫描档打的是现网 k=60（变异 M6）。"""
    search, client = build_search('http://es.invalid', 'http://ollama.invalid',
                                 'ai_bench_product_vector', top_k=10, rrf_k=123)
    try:
        assert search.rrf_k == 123
        assert search.index_overrides == {'product': 'ai_bench_product_vector'}
    finally:
        asyncio.run(client.aclose())
    default, client2 = build_search('http://es.invalid', 'http://ollama.invalid',
                                    None, top_k=10, rrf_k=None)
    try:
        assert default.rrf_k == DEFAULT_RRF_K          # 缺省 = 生产装配点同一个数
        assert default.index_overrides == {}
    finally:
        asyncio.run(client2.aclose())
