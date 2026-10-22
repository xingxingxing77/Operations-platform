"""基准检索评测器（`jobs/bench_eval.py`）的测试。

被测的 `search` 是注入的假对象（真检索链路的行为在 `tests/test_retrieval_service.py` 测）——
这里钉的是评测器的统计规则：切片归属、无答案类用例不污染均值、环境性失败不记 0 分。
"""

from __future__ import annotations

import asyncio
import json

import pytest

from jobs import bench_eval as be


class FakeSearch:
    def __init__(self, ids_by_query, *, raise_on=None, legs=()):
        self.ids_by_query = ids_by_query
        self.raise_on = raise_on or set()
        self.legs = legs
        self.calls: list[tuple[str, str, int]] = []

    async def search(self, raw_query, corpus="product", *, top_k=None):
        self.calls.append((raw_query, corpus, top_k))
        if raw_query in self.raise_on:
            raise RuntimeError("SearchUnavailable: es down")
        ids = self.ids_by_query.get(raw_query, [])
        return {"hits": [{"id": i, "score": 1.0} for i in ids],
                "bm25Ids": list(self.legs) or ids, "knnIds": list(self.legs) or ids}


CASES = [
    {"id": "exact-1", "type": "exact", "text": "耐克外套", "relevant": {"7": 3}, "expectZero": False},
    {"id": "attr-1", "type": "attr", "text": "T恤 纯棉", "relevant": {"3": 3, "4": 1}, "expectZero": False},
    {"id": "noanswer-1", "type": "noanswer", "text": "有没有卖火箭的", "relevant": {}, "expectZero": True},
]


def test_load_cases_accepts_wrapped_and_rejects_empty(tmp_path):
    p = tmp_path / "q.json"
    p.write_text(json.dumps({"cases": CASES}), encoding="utf-8")
    assert len(be.load_cases(p)) == 3
    p.write_text(json.dumps({"cases": []}), encoding="utf-8")
    with pytest.raises(ValueError):
        be.load_cases(p)
    p.write_text(json.dumps([{"id": "x", "type": "t", "text": "a"}]), encoding="utf-8")
    with pytest.raises(ValueError, match="relevant"):      # 缺标注是输入错误，不能被当成"正常跑出零条"
        be.load_cases(p)


def test_score_case_normalises_id_types():
    """真 ES 返回 int、标注写 str；ID 类型不归一会导致每条用例的 recall 假 0，评测器这一层也要防。"""
    got = be.score_case({"hits": [{"id": 7}], "bm25Ids": [7], "knnIds": [7]},
                        {"id": "a", "type": "exact", "text": "t", "relevant": {"7": 3},
                         "expectZero": False}, k=5)
    assert got["recall"] == 1.0 and got["hitCount"] == 1


def test_score_case_expect_zero_keeps_directions_apart():
    got = be.score_case({"hits": [{"id": 99}], "bm25Ids": [], "knnIds": []},
                        CASES[2], k=5)
    assert got["noanswer"] == 0.0 and got["recall"] == 0.0     # 有召回 = 没克制住，但不计入 recall 分


def test_score_case_exposes_leg_precision_for_large_pools():
    """两路归因各带一栏 `precision`，分母是 k 而不是候选池大小。

    读数怎么解释：池 20 条、k=10 时 recall 的上限就是 0.5（`recallCeiling` 同栏给出）；
    若融合后前 10 名全在池内，recall 0.5 与 precision 1.0 同时成立，此时只看 recall 会误判。
    两路分开才有价值：BM25 路全在池内、kNN 路全在池外，precision 是 1.0 对 0.0。
    这两栏由 `score_case` 显式接线产出，摘掉接线会 KeyError。
    """
    gains = {str(i): 3 for i in range(20)}
    case = {"id": "attr-9", "type": "attr", "text": "T恤 纯棉", "relevant": gains, "expectZero": False}
    result = {"hits": [{"id": i} for i in range(10)],
              "bm25Ids": list(range(10)), "knnIds": list(range(100, 110))}
    got = be.score_case(result, case, k=10)
    assert got["recall"] == 0.5 == got["recallCeiling"], "recall 贴住上限时要看得见上限"
    assert got["precision"] == 1.0
    assert got["bm25Precision"] == 1.0 and got["knnPrecision"] == 0.0
    assert got["knnRecall"] == 0.0 and got["relevantCount"] == 20


@pytest.mark.asyncio
async def test_run_eval_slices_and_marks_env_failures():
    search = FakeSearch({"耐克外套": [7], "T恤 纯棉": [4, 3]}, raise_on={"有没有卖火箭的"})
    report = await be.run_eval(search, CASES, k=5)
    assert report["evaluated"] == 2 and report["skippedEnv"] == 1
    assert set(report["byType"]) == {"exact", "attr"}          # 环境失败那条不留在切片里
    assert report["byType"]["exact"]["recall"] == 1.0
    assert report["byType"]["attr"]["ndcg"] < 1.0              # gain 3 排在 gain 1 后面 ⇒ ndcg 能反映顺序差异
    assert report["errorsSample"], "环境性失败必须留样本，⛔ 不许静默"


@pytest.mark.asyncio
async def test_run_eval_zero_evaluated_is_visible_not_faked():
    """全部用例都因环境失败 ⇒ `evaluated=0`（调用方据此以 rc=3 退出），不许出现"总体 0 分但看着像跑完了"。"""
    search = FakeSearch({}, raise_on={"耐克外套", "T恤 纯棉", "有没有卖火箭的"})
    report = await be.run_eval(search, CASES, k=5)
    assert report["evaluated"] == 0 and report["overall"]["cases"] == 0


@pytest.mark.asyncio
async def test_gain_means_exclude_expect_zero_cases():
    """总体/切片的增益均值只统计可回答的用例：noanswer 用例的 0 不压低 recall 均值。
    对照：同一批去掉 noanswer 用例单跑，均值逐位相同（排除语义等价于精确地把这类用例移出分母）。"""
    search = FakeSearch({"耐克外套": [7], "T恤 纯棉": [3], "有没有卖火箭的": [1]})
    report = await be.run_eval(search, CASES, k=5)
    control = await be.run_eval(search, CASES[:2], k=5)

    assert report["overall"]["scored"] == 2
    assert report["overall"]["recall"] == pytest.approx((1.0 + 0.5) / 2, abs=1e-4)
    assert control["overall"]["recall"] == report["overall"]["recall"]
    assert report["overall"]["noanswer"] == 0.0                # 克制率一栏仍单独统计


@pytest.mark.asyncio
async def test_noanswer_slice_reports_restraint_only():
    search = FakeSearch({"有没有卖火箭的": [1, 2, 3]})
    report = await be.run_eval(search, [CASES[2]], k=5)
    na = report["byType"]["noanswer"]
    # 切片内全部是 expectZero 用例时，增益均值不适用（None），克制率与用例数照常可读
    assert na["noanswer"] == 0.0 and na["recall"] is None and na["scored"] == 0 and na["cases"] == 1


@pytest.mark.asyncio
async def test_overall_averages_do_not_mix_opposite_directions():
    """exact 全对 + attr 只召到一半 + noanswer 没收住：三个方向各读各的。"""
    search = FakeSearch({"耐克外套": [7], "T恤 纯棉": [3], "有没有卖火箭的": [1]})
    report = await be.run_eval(search, CASES, k=5)
    assert report["byType"]["attr"]["recall"] == 0.5          # 相关集有 2 条，只召到 1 条
    assert report["overall"]["noanswer"] == 0.0               # 反方向那一格单独统计，不并入 recall
    # overall recall 只对 expectZero=False 的用例取均值。旧写法 `(1.0 + 0.5 + 0.0) / 3`
    # 把 noanswer 用例的 0.0 也拉进了均值，与"不并入 recall"的意图矛盾。
    # 注意：按旧统计法产出的历史 overall/byType 读数系统性偏低，跨统计法对比时须换算基线。
    assert report["overall"]["scored"] == 2
    assert report["overall"]["recall"] == pytest.approx((1.0 + 0.5) / 2, abs=1e-4)
    assert report["overall"]["bm25LegRecall"] is not None      # 单路归因栏在场


def test_build_search_routes_only_the_product_face():
    search, client = be.build_search("http://es", "http://ollama", "ai_bench_product_vector", top_k=10)
    assert search._es["product"].index == "ai_bench_product_vector"
    assert search._es["faq"].index == "ai_faq_vector"
    assert search.top_k == 10
    assert client.is_closed is False
    search2, client2 = be.build_search("http://es", "http://ollama", None, top_k=10)
    assert search2._es["product"].index == "ai_product_vector"   # 对照：不指定索引时回落到生产三面
    asyncio.run(client.aclose())
    asyncio.run(client2.aclose())


@pytest.mark.asyncio
async def test_main_closes_client_on_the_same_loop_that_ran_the_eval(tmp_path, monkeypatch):
    """关闭 HTTP 客户端必须复用跑评测的那枚事件循环。

    若在 `main()` 里评测结束后再用第二枚 `asyncio.run(client.aclose())` 关连接：
    第一枚循环已被 `asyncio.run` 关闭，Windows proactor 会抛
    `RuntimeError: Event loop is closed`；它发生在 `finally` 里，会把已经评完的报告
    一起吞掉（症状是 60 条跑完了但 `--out` 一个字节没写，看着像 ES 坏了）。
    """
    loops: dict[str, asyncio.AbstractEventLoop] = {}

    class LoopRecordingSearch:
        rrf_k = 45          # 真的 `HybridSearch` 有这一栏，存档报告要把它记进去

        async def search(self, raw_query, corpus="product", *, top_k=None):
            loops.setdefault("eval", asyncio.get_running_loop())
            return {"hits": [{"id": 7, "score": 1.0}], "bm25Ids": [7], "knnIds": [7]}

    class LoopRecordingClient:
        async def aclose(self):
            loops["close"] = asyncio.get_running_loop()

    monkeypatch.setattr(be, "build_search",
                        lambda *a, **kw: (LoopRecordingSearch(), LoopRecordingClient()))
    q = tmp_path / "q.json"
    q.write_text(json.dumps({"cases": CASES}), encoding="utf-8")
    out = tmp_path / "r.json"
    # `main()` 内部自己 `asyncio.run`，所以要在**另一条线程**上调（不能嵌在这条正在跑的 loop 里）
    rc = await asyncio.to_thread(be.main, ["--queries", str(q), "--out", str(out),
                                           "--bench-index", "ai_bench_product_vector"])
    assert rc == 0
    assert "eval" in loops and "close" in loops
    assert loops["close"] is loops["eval"], "关连接换了 loop ⇒ 就是批261 那颗雷的形状"
    assert out.exists(), "报告必须落盘（旧写法在 finally 里抛，报告永远写不出来）"
    data = json.loads(out.read_text(encoding="utf-8"))
    assert data["evaluated"] == 3
    # 存档里的 `rrfK` 取检索对象实际生效的那一栏，不是命令行参数回显：
    # 本用例没传 `--rrf-k`，若写成 `args.rrf_k or DEFAULT` 这里就会是 60 而不是 45
    assert data["rrfK"] == 45
