"""批208 判据：检索质量指标（recall@k / MRR）+ 评估器。

口径三条：
- 指标是**信息检索标准口径**（recall@k 的分母是相关文档总数；MRR = 首命中位次倒数），判据①②钉定义；
- 🔴 离线案证明的是「融合+指标」的**数学与形状**（判据③：双路同证的相关文档被 RRF 顶到第 1，
  而任何单通道的 recall@2 都是 0）——⛔ 它不代表真 ES 质量；活体读数要 ES+embedding 窗口（标 🟡）；
- 评估器 rc=3 = 零条跑成（⛔ 不许假装绿——nightly 那次「passed 而退出码 1」的反面教材）。
"""

from __future__ import annotations

import json
from types import SimpleNamespace

import pytest

from evals.retrieval_metrics import aggregate, evaluate_case, mrr, recall_at_k
from app.retrieval.fusion import rrf_merge
from jobs.retrieval_eval import main
from app.retrieval.service import SearchUnavailable


def test_1_recall_at_k_standard_definition():
    """判据① recall@k：分母 = 相关文档总数（不是 k、不是命中数）。"""
    ranked = ["a", "b", "c", "d"]
    assert recall_at_k(ranked, {"a", "b"}, 4) == 1.0
    assert recall_at_k(ranked, {"a", "b"}, 1) == 0.5, "前 1 名只命中 1/2 个相关文档"
    assert recall_at_k(ranked, {"a", "b", "zz"}, 4) == 2 / 3, "分母是相关文档总数 3，⛔ 不是 k=4"
    assert recall_at_k(ranked, {"zz"}, 4) == 0.0
    assert recall_at_k(ranked, set(), 4) == 0.0, "无标注按 0 处理（不假装满分）"


def test_2_mrr_first_hit_reciprocal_rank():
    """判据② MRR：首命中位次倒数；k 截断有效。"""
    ranked = ["a", "b", "c"]
    assert mrr(ranked, {"b"}, 3) == 0.5
    assert mrr(ranked, {"c"}, 2) == 0.0, "k=2 截断 ⇒ 第 3 位不算"
    assert mrr(ranked, {"a"}, 3) == 1.0
    assert mrr(ranked, {"zz"}, 3) == 0.0


def test_3_offline_case_fusion_beats_each_channel():
    """判据③（本批价值位）：双路同证的相关文档被 RRF 顶到融合第 1 ——
    融合 recall@2=1，而 bm25/knn 单通道 recall@2 都是 0。盲调 rrf_k 之前先有这个数。"""
    ranked = [i for i, _ in rrf_merge([["a", "b", "c", "d", "e"], ["f", "g", "c", "d", "h"]], k=60, top_n=5)]
    assert ranked[0] == "c", f"双路都排第 3 的 c 应被融合顶到第 1，实得 {ranked}"
    fused = evaluate_case(ranked, ["c"], 2)
    assert fused["recall"] == 1.0 and fused["mrr"] == 1.0
    for channel in (["a", "b", "c", "d", "e"], ["f", "g", "c", "d", "h"]):
        assert evaluate_case(channel, ["c"], 2)["recall"] == 0.0, "单通道前 2 名都不含 c"


def test_4_aggregate_counts_zero_hit_cases():
    """判据④ 聚合：均值 + zeroHitCases —— 0 命中的案子才是要看的那个数。"""
    per = [evaluate_case(["a"], {"a"}, 5), evaluate_case(["b"], {"c"}, 5)]
    agg = aggregate(per)
    assert agg["cases"] == 2 and abs(agg["recall"] - 0.5) < 1e-9
    assert agg["zeroHitCases"] == 1
    assert aggregate([]) == {"cases": 0, "recall": 0.0, "mrr": 0.0, "zeroHitCases": 0}


def test_5_runner_end_to_end_offline(tmp_path):
    """判据⑤ 评估器端到端（离线案）：cases → 报告落盘，融合聚合与单通道聚合分开。"""
    cases = tmp_path / "cases.json"
    cases.write_text(json.dumps({"version": 1, "note": "n", "cases": [
        {"id": "c1", "lists": {"bm25": ["a", "b", "c", "d", "e"], "knn": ["f", "g", "c", "d", "h"]},
         "relevant": ["c"]}]}, ensure_ascii=False), encoding="utf-8")
    out = tmp_path / "report.json"
    # 🔴 批236 · T-46 连带改动：`main(settings=None)` 会 `load_settings()` 去连真 Nacos —— 这条名叫「离线案」的
    # 判据一直暗连活体。T-46 之后那份 dataId 少了三键 ⇒ 当场抛 ConfigError。离线案走的就是「lists 已给全」
    # 那条路（`search` 只服务活体通道）⇒ 显式传 search=None，把这条判据真正收成零网络。
    rc = main(["--cases", str(cases), "--k", "2", "--out", str(out)], settings=SimpleNamespace(search=None))
    assert rc == 0
    report = json.loads(out.read_text(encoding="utf-8"))
    assert report["aggregate"]["cases"] == 1
    assert report["aggregate"]["recall"] == 1.0, "离线案 c 被融合顶到第 1"
    assert report["aggregateBm25Only"]["recall"] == 0.0, "同报告里单通道对照是 0"
    assert report["rows"][0]["offline"] is True


def test_6_live_case_without_config_reports_rc3(tmp_path):
    """判据⑥：活体案但检索未配置 ⇒ 恰当的**失败码 3**，⛔ 不许假装绿（rc=0 只留给真跑成）。"""
    cases = tmp_path / "cases.json"
    cases.write_text(json.dumps({"version": 1, "note": "n", "cases": [
        {"id": "live-1", "query": "耳机", "corpus": "product", "relevant": ["26"]}]},
        ensure_ascii=False), encoding="utf-8")
    out = tmp_path / "report.json"

    class _NoSearch:            # settings 替身：没配检索
        search = None

    rc = main(["--cases", str(cases), "--out", str(out)], settings=_NoSearch())
    assert rc == 3, "零条跑成必须 rc=3"
    report = json.loads(out.read_text(encoding="utf-8"))
    assert report["rows"][0]["skipped"] and report["aggregate"]["cases"] == 0


def test_7_live_case_search_unavailable_is_a_skip_not_a_crash():
    """判据⑦：ES 停 ⇒ 该条记 skip（带 reason），评估器不炸 —— 可达性只影响形状（nightly 同口径）。"""
    from jobs.retrieval_eval import evaluate_live_case

    class _DownSearch:
        async def search(self, query, corpus):
            raise SearchUnavailable("ConnectError: es down")

    import asyncio

    row = asyncio.run(evaluate_live_case(_DownSearch(), {"id": "x", "query": "q", "relevant": ["1"]}, k=5))
    assert row["skipped"] and "search-unavailable" in row["reason"]


def test_8_live_int_ids_must_match_string_annotations():
    """判据⑧（批211 活体枪抓出来的口径缺陷）：真检索回来的 id 是 **int**，标注文件写的是 **str**。

    不归一就是 `{26} & {"26"} = ∅` ⇒ **每条活体案 recall 恒 0**，那会被读成"检索质量差"，
    而真因是评估器的类型口径。变异：删掉 `evaluate_case` 里的两处 `str()` ⇒ 本条第一格红。
    反向格（⛔ 归一不许把不相关判成命中）：标注一个不在榜上的 id，读数仍必须是 0。
    """
    ints = [26, 42, 28, 41, 45]
    strings = ["26", "42", "28", "41", "45"]
    from_ints = evaluate_case(ints, ["26"], 5)
    from_strings = evaluate_case(strings, ["26"], 5)
    assert from_ints == from_strings
    assert from_ints["recall"] == 1.0 and from_ints["mrr"] == 1.0 and from_ints["hitCount"] == 1
    negative = evaluate_case(ints, ["99"], 5)
    assert negative["recall"] == 0.0 and negative["mrr"] == 0.0 and negative["hitCount"] == 0


if __name__ == "__main__":                     # noqa: 只给手工单跑用
    raise SystemExit(pytest.main([__file__, "-q"]))
