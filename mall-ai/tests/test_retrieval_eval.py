"""检索质量指标（recall@k / MRR）与离线评估任务的测试。

要点：
- 指标采用标准信息检索定义：recall@k 的分母是相关文档总数，MRR 是首个命中位次倒数；
- 离线用例只能证明「融合 + 指标」的数学行为（双路都被检出的相关文档会被 RRF 顶到第 1 名，
  而任一单路的 recall@2 都是 0），不代表真实 ES 的检索质量——真实质量需要 ES + embedding 环境在线测量；
- 评估器退出码 3 表示没有任何用例真正跑成，不允许在没跑成的情况下返回 0。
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
    """recall@k：分母是相关文档总数，不是 k、也不是命中数。"""
    ranked = ["a", "b", "c", "d"]
    assert recall_at_k(ranked, {"a", "b"}, 4) == 1.0
    assert recall_at_k(ranked, {"a", "b"}, 1) == 0.5, "前 1 名只命中 1/2 个相关文档"
    assert recall_at_k(ranked, {"a", "b", "zz"}, 4) == 2 / 3, "分母是相关文档总数 3，⛔ 不是 k=4"
    assert recall_at_k(ranked, {"zz"}, 4) == 0.0
    assert recall_at_k(ranked, set(), 4) == 0.0, "无标注按 0 处理（不假装满分）"


def test_2_mrr_first_hit_reciprocal_rank():
    """MRR：首个命中位次的倒数，且按 k 截断生效。"""
    ranked = ["a", "b", "c"]
    assert mrr(ranked, {"b"}, 3) == 0.5
    assert mrr(ranked, {"c"}, 2) == 0.0, "k=2 截断 ⇒ 第 3 位不算"
    assert mrr(ranked, {"a"}, 3) == 1.0
    assert mrr(ranked, {"zz"}, 3) == 0.0


def test_3_offline_case_fusion_beats_each_channel():
    """两路都被检出的相关文档会被 RRF 顶到融合结果第 1 名：融合 recall@2=1，
    而 bm25/knn 任一单路的 recall@2 都是 0。调 rrf_k 参数之前应先有这个基线数值。"""
    ranked = [i for i, _ in rrf_merge([["a", "b", "c", "d", "e"], ["f", "g", "c", "d", "h"]], k=60, top_n=5)]
    assert ranked[0] == "c", f"双路都排第 3 的 c 应被融合顶到第 1，实得 {ranked}"
    fused = evaluate_case(ranked, ["c"], 2)
    assert fused["recall"] == 1.0 and fused["mrr"] == 1.0
    for channel in (["a", "b", "c", "d", "e"], ["f", "g", "c", "d", "h"]):
        assert evaluate_case(channel, ["c"], 2)["recall"] == 0.0, "单通道前 2 名都不含 c"


def test_4_aggregate_counts_zero_hit_cases():
    """聚合结果：均值 + zeroHitCases——0 命中的用例数才是需要重点关注的指标。"""
    per = [evaluate_case(["a"], {"a"}, 5), evaluate_case(["b"], {"c"}, 5)]
    agg = aggregate(per)
    assert agg["cases"] == 2 and abs(agg["recall"] - 0.5) < 1e-9
    assert agg["zeroHitCases"] == 1
    assert aggregate([]) == {"cases": 0, "recall": 0.0, "mrr": 0.0, "zeroHitCases": 0}


def test_5_runner_end_to_end_offline(tmp_path):
    """评估器端到端（离线用例）：从 cases 文件读到写出报告，融合聚合与单路聚合分开统计。"""
    cases = tmp_path / "cases.json"
    cases.write_text(json.dumps({"version": 1, "note": "n", "cases": [
        {"id": "c1", "lists": {"bm25": ["a", "b", "c", "d", "e"], "knn": ["f", "g", "c", "d", "h"]},
         "relevant": ["c"]}]}, ensure_ascii=False), encoding="utf-8")
    out = tmp_path / "report.json"
    # main(settings=None) 会调用 load_settings() 去连真实的 Nacos，离线用例不应依赖它。
    # 离线路径下各榜单（lists）已在用例里给全，search 参数只服务于在线用例，
    # 所以显式传 search=None，让这个用例真正做到零网络请求。
    rc = main(["--cases", str(cases), "--k", "2", "--out", str(out)], settings=SimpleNamespace(search=None))
    assert rc == 0
    report = json.loads(out.read_text(encoding="utf-8"))
    assert report["aggregate"]["cases"] == 1
    assert report["aggregate"]["recall"] == 1.0, "离线案 c 被融合顶到第 1"
    assert report["aggregateBm25Only"]["recall"] == 0.0, "同报告里单通道对照是 0"
    assert report["rows"][0]["offline"] is True


def test_6_live_case_without_config_reports_rc3(tmp_path):
    """在线用例但检索未配置时返回失败码 3；rc=0 只留给真正跑成的情况。"""
    cases = tmp_path / "cases.json"
    cases.write_text(json.dumps({"version": 1, "note": "n", "cases": [
        {"id": "live-1", "query": "耳机", "corpus": "product", "relevant": ["26"]}]},
        ensure_ascii=False), encoding="utf-8")
    out = tmp_path / "report.json"

    class _NoSearch:            # settings 替身：检索未配置
        search = None

    rc = main(["--cases", str(cases), "--out", str(out)], settings=_NoSearch())
    assert rc == 3, "零条跑成必须 rc=3"
    report = json.loads(out.read_text(encoding="utf-8"))
    assert report["rows"][0]["skipped"] and report["aggregate"]["cases"] == 0


def test_7_live_case_search_unavailable_is_a_skip_not_a_crash():
    """ES 不可用时该用例记为 skip（带 reason），评估器整体不崩溃——检索可达性只影响报告内容。"""
    from jobs.retrieval_eval import evaluate_live_case

    class _DownSearch:
        async def search(self, query, corpus):
            raise SearchUnavailable("ConnectError: es down")

    import asyncio

    row = asyncio.run(evaluate_live_case(_DownSearch(), {"id": "x", "query": "q", "relevant": ["1"]}, k=5))
    assert row["skipped"] and "search-unavailable" in row["reason"]


def test_8_live_int_ids_must_match_string_annotations():
    """真实检索返回的 id 是 int，而标注文件里写的是 str，两者必须归一后才能比对。

    不做归一时 {26} 与 {"26"} 的交集为空，每条在线用例的 recall 会恒为 0，
    这会被误读成「检索质量差」，实际问题出在评估器的类型处理。
    最后一组断言同时防止过度归一：标注一个不在榜单里的 id，结果仍必须是 0。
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
