"""阶段0-3b 判据：基准检索评测器。

`search` 用假对象注入（真链路的形状判据在 `tests/test_retrieval_service.py`）——
这里测的是**评测器的口径**：切片归属、期望零召回那一类不污染均值、环境性失败不许记 0 分。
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
    with pytest.raises(ValueError, match="relevant"):      # 缺标注 = 输入错，⛔ 不许当成"零条跑成"
        be.load_cases(p)


def test_score_case_normalises_id_types():
    """真 ES 回 int、标注写 str ⇒ 不归一就是每条 recall 假 0（批211 同族坑，评测器这一层也要钉）。"""
    got = be.score_case({"hits": [{"id": 7}], "bm25Ids": [7], "knnIds": [7]},
                        {"id": "a", "type": "exact", "text": "t", "relevant": {"7": 3},
                         "expectZero": False}, k=5)
    assert got["recall"] == 1.0 and got["hitCount"] == 1


def test_score_case_expect_zero_keeps_directions_apart():
    got = be.score_case({"hits": [{"id": 99}], "bm25Ids": [], "knnIds": []},
                        CASES[2], k=5)
    assert got["noanswer"] == 0.0 and got["recall"] == 0.0     # 有召回 = 没克制住，但⛔ 不算 recall 分


def test_score_case_exposes_leg_precision_for_large_pools():
    """🔴 批262：两路归因各带一栏 `precision`（分母 = k，⛔ 不是池子大小）。

    读数形状：池 20 条、k=10 ⇒ recall 的上限就是 0.5（`recallCeiling` 同栏摆出来），
    融合后前 10 名全在池内 ⇒ recall 0.5 与 precision 1.0 **同时成立**，此时拿 recall 判优会误读。
    两路分得开才是这一栏的价值：BM25 路全在池内、kNN 路全在池外 ⇒ 1.0 对 0.0。
    变异位：把 `score_case` 里 `bm25Precision` / `knnPrecision` 的接线摘掉 ⇒ KeyError，红。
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
    assert report["byType"]["attr"]["ndcg"] < 1.0              # gain 3 排在 gain 1 后面 ⇒ 顺序有牙
    assert report["errorsSample"], "环境性失败必须留样本，⛔ 不许静默"


@pytest.mark.asyncio
async def test_run_eval_zero_evaluated_is_visible_not_faked():
    """全批都失败 ⇒ `evaluated=0`（调用方据此落 rc=3）。这里不许出现"总体 0 分但看着像跑完了"。"""
    search = FakeSearch({}, raise_on={"耐克外套", "T恤 纯棉", "有没有卖火箭的"})
    report = await be.run_eval(search, CASES, k=5)
    assert report["evaluated"] == 0 and report["overall"]["cases"] == 0


@pytest.mark.asyncio
async def test_gain_means_exclude_expect_zero_cases():
    """批346（E 段复核）：总体/切片的增益均值只算可答案 —— noanswer 的 0 不再压低 recall。
    阳性对照：同一批**去掉** noanswer 案单跑，均值逐位相同（排除语义 == 精确地把这类案移出分母）。"""
    search = FakeSearch({"耐克外套": [7], "T恤 纯棉": [3], "有没有卖火箭的": [1]})
    report = await be.run_eval(search, CASES, k=5)
    control = await be.run_eval(search, CASES[:2], k=5)

    assert report["overall"]["scored"] == 2
    assert report["overall"]["recall"] == pytest.approx((1.0 + 0.5) / 2, abs=1e-4)
    assert control["overall"]["recall"] == report["overall"]["recall"]
    assert report["overall"]["noanswer"] == 0.0                # 克制栏仍单列在算


@pytest.mark.asyncio
async def test_noanswer_slice_reports_restraint_only():
    search = FakeSearch({"有没有卖火箭的": [1, 2, 3]})
    report = await be.run_eval(search, [CASES[2]], k=5)
    na = report["byType"]["noanswer"]
    # 批346：全切片都是 expectZero ⇒ 增益均值不适用（None），克制栏与案数照旧可读
    assert na["noanswer"] == 0.0 and na["recall"] is None and na["scored"] == 0 and na["cases"] == 1


@pytest.mark.asyncio
async def test_overall_averages_do_not_mix_opposite_directions():
    """exact 全对 + attr 只召到一半 + noanswer 没收住：三个方向各读各的。"""
    search = FakeSearch({"耐克外套": [7], "T恤 纯棉": [3], "有没有卖火箭的": [1]})
    report = await be.run_eval(search, CASES, k=5)
    assert report["byType"]["attr"]["recall"] == 0.5          # 相关集有 2 条，只召到 1 条
    assert report["overall"]["noanswer"] == 0.0               # 反方向那一格单列，⛔ 不并进 recall
    # 🔴 批346 口径更正：改前这里断的是 `(1.0 + 0.5 + 0.0) / 3` —— 把 noanswer 例的 0.0 也拉进了 recall 均值
    #    （与 113 行注释/docstring 的「⛔ 不并进」矛盾）。现只对 expectZero=False 的案取均值。
    #    ⚠️ 历史 overall/byType 读数按旧口径（含 noanswer 份额，偏低）——跨批对比须换基线。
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
    assert search2._es["product"].index == "ai_product_vector"   # 阳性对照：不给就是生产三面
    asyncio.run(client.aclose())
    asyncio.run(client2.aclose())


@pytest.mark.asyncio
async def test_main_closes_client_on_the_same_loop_that_ran_the_eval(tmp_path, monkeypatch):
    """🔴 批261 现证的缺陷（第一枪就撞上了）：`main()` 里评测跑完 loop 已被 `asyncio.run` 关掉，
    再用**第二枚** `asyncio.run(client.aclose())` 去关连接 ⇒ Windows proactor 抛
    `RuntimeError: Event loop is closed`。因为它在 `finally` 里，**会把已经评完的报告一起吞掉**
    （60 条真跑完了、`--out` 一个字节没落，症状看着像 ES 坏了）。
    不变式 = 关连接必须发生在跑评测的那枚 loop 上，⛔ 不许换一枚 loop 去关。
    """
    loops: dict[str, asyncio.AbstractEventLoop] = {}

    class LoopRecordingSearch:
        rrf_k = 45          # 真的 `HybridSearch` 一定有这一栏；批269 起报告要把它写进存档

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
    # 🔴 批269：存档里的 `rrfK` 取的是**检索对象实际生效那一栏**，不是命令行回显
    # （本判据没传 `--rrf-k`，若写成 `args.rrf_k or DEFAULT` 这里就是 60 而不是 45）
    assert data["rrfK"] == 45
