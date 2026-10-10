"""批293 判据：分段延迟探针 `probes/p13_stage_latency.py` 的**计时归属**（不是延迟数字本身）。

🔴 这批要买的可信度只有一件事：**每段的数字真的是那一段花的**。真实延迟读数来自活体一枪
（`bench/out/stage_latency.json`，本机 ES + 本机 ollama + 本机 sidecar），本文件⛔不引用它任何一个毫秒数
—— 毫秒数不可复现，归属可以。所以这里全用**注入时钟 + 假件**：每段自己声明花多少，
探针报出来必须逐段对得上；把任一段的收尾挪到隔壁段之后，数字就会串味，本文件当场红。

八条：① 分段归属（各段独立取起止）② 分段之和 = 整趟跨度（结构自检）③ 没装精排报 `None` 不报 0
④ `recall` 两档与生产 `service.py:166` 同式 ⑤ `pct` 与 `p12` 同口径 ⑥ 每段恰好被调一次（阳性对照）
⑦ 发给 BM25 的是拼装检索式、发给嵌入的是**原话**（`service.py:177` 就是这么调的，喂错了量的不是同一件事）
⑧ 探针没往生产热路径里塞东西。
"""

from __future__ import annotations

import asyncio
import importlib.util
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from probes.p13_stage_latency import (  # noqa: E402  (探针目录不是包，靠上面的 sys.path 取)
    Legs,
    Prepared,
    measure_one,
    pct,
    recall_for,
    summarize,
)

PROBE_SRC = (ROOT / "probes" / "p13_stage_latency.py").read_text(encoding="utf-8")


class FakeClock:
    """只在假件里推进的时钟 ⇒ 每段的毫秒数完全由脚本决定，读数可复现（真探针注入的是 `time.monotonic`）。"""

    def __init__(self) -> None:
        self.now = 0.0

    def __call__(self) -> float:
        return self.now

    def advance_ms(self, ms: float) -> None:
        self.now += ms / 1000.0


def make_legs(clock: FakeClock, dur: dict, calls: dict, capture: dict, *, with_rerank: bool = True):
    def normalize(text: str) -> Prepared:
        calls["normalize"] += 1
        clock.advance_ms(dur["normalize"])
        return Prepared(search_text="NORM " + text, gates=[{"term": {"g": 1}}],
                        cache_key="product|k", text=text)

    async def bm25(search_text, size, gates):
        calls["bm25"] += 1
        capture["bm25"] = {"searchText": search_text, "size": size, "gates": gates}
        clock.advance_ms(dur["bm25"])
        return [11, 12, 13]

    async def embed(text):
        calls["embed"] += 1
        capture["embedArg"] = text
        clock.advance_ms(dur["embed"])
        return [0.1] * 1024

    async def knn(vector, size, gates):
        calls["knn"] += 1
        capture["knn"] = {"len": len(vector), "size": size, "gates": gates}
        clock.advance_ms(dur["knn"])
        return [13, 21]

    def rrf(lists, k, top_n):
        calls["rrf"] += 1
        capture["rrf"] = {"lists": lists, "k": k, "topN": top_n}
        clock.advance_ms(dur["rrf"])
        return [(11, 0.9), (13, 0.8), (21, 0.7)]

    async def fetch_texts(ids):
        calls["fetch"] += 1
        clock.advance_ms(dur["fetch"])
        return {i: f"doc-{i}" for i in ids}

    async def rerank(query, docs, k):
        calls["rerank"] += 1
        capture["rerankDocs"] = len(docs)
        clock.advance_ms(dur["model"])

        class Outcome:
            applied = True
            ids = [i for i, _ in docs]
            scores = {i: 1.0 for i, _ in docs}
        return Outcome()

    legs = Legs(normalize=normalize, bm25=bm25, embed=embed, knn=knn, rrf=rrf,
                fetch_texts=fetch_texts if with_rerank else None,
                rerank=rerank if with_rerank else None)
    return legs


DUR = {"normalize": 4.0, "bm25": 30.0, "embed": 140.0, "knn": 25.0, "rrf": 2.0,
       "fetch": 8.0, "model": 900.0}


def fresh(with_rerank: bool = True):
    clock = FakeClock()
    calls = dict.fromkeys(("normalize", "bm25", "embed", "knn", "rrf", "fetch", "rerank"), 0)
    capture: dict = {}
    legs = make_legs(clock, DUR, calls, capture, with_rerank=with_rerank)
    return clock, calls, capture, legs


def test_stage_ms_are_attributed_to_their_own_call():
    """① 每段各自取起止：脚本说各花多少，报出来就是多少（收尾挪到隔壁段之后 ⇒ 串味 ⇒ 红）。"""
    clock, calls, capture, legs = fresh()
    out = asyncio.run(measure_one("原始 话术", legs, clock=clock, k=10, recall=20, rrf_k=60, pool=20))
    assert out["stagesMs"]["normalize"] == 4.0
    assert out["stagesMs"]["bm25"] == 30.0
    assert out["stagesMs"]["embed"] == 140.0
    assert out["stagesMs"]["knn"] == 25.0
    assert out["stagesMs"]["rrf"] == 2.0
    assert out["stagesMs"]["rerank"] == 8.0 + 900.0      # 精排那一段 = 取文本 + 模型两小格之和
    assert out["rerankSplitMs"] == {"fetchTextsMs": 8.0, "modelMs": 900.0}


def test_sum_of_stages_equals_the_span():
    """② 结构自检：分段之和必须等于整趟跨度（生产代码里塞进一次未计时的 await 就会露出来）。"""
    clock, calls, capture, legs = fresh()
    out = asyncio.run(measure_one("原始 话术", legs, clock=clock, k=10, recall=20, rrf_k=60, pool=20))
    assert out["sumStagesMs"] == out["totalMs"] == 4.0 + 30.0 + 140.0 + 25.0 + 2.0 + 908.0


def test_absent_rerank_is_none_not_zero():
    """③ 没装精排 = 这一段不存在，⛔ 不许报 0.0（那读起来像"精排不花钱"，是这批最像结论的假绿）。"""
    clock, calls, capture, legs = fresh(with_rerank=False)
    out = asyncio.run(measure_one("原始 话术", legs, clock=clock, k=10, recall=10, rrf_k=60, pool=20))
    assert out["stagesMs"]["rerank"] is None
    assert out["rerankApplied"] is None
    assert calls["fetch"] == 0 and calls["rerank"] == 0
    agg = summarize([out])
    assert agg["stages"]["rerank"]["n"] == 0            # 分母为 0，聚合格子不许被当数字引用
    assert agg["rerankAppliedCases"] == 0


def test_recall_width_follows_the_production_branch():
    """④ `service.py:166`：装了精排才把两路放宽到候选池；没装 = 恒等于 k（变异：改成恒 max ⇒ 红）。"""
    assert recall_for(k=10, pool=20, reranker_present=True) == 20
    assert recall_for(k=10, pool=20, reranker_present=False) == 10
    assert recall_for(k=30, pool=20, reranker_present=True) == 30      # 池比 k 小时以 k 为准
    clock, calls, capture, legs = fresh(with_rerank=False)
    out = asyncio.run(measure_one("原始 话术", legs, clock=clock, k=10,
                                  recall=recall_for(10, 20, False), rrf_k=60, pool=20))
    assert capture["bm25"]["size"] == 10 and capture["knn"]["size"] == 10
    assert capture["rrf"]["topN"] == 20                 # 融合宽度照生产：top_n = max(k, pool) 与档位无关


def test_pct_is_the_p12_convention():
    """⑤ 与 `probes/p12_embed_throughput.py:75-78` 同口径（最近秩、不插值）；空样本回 0 且分母另报。"""
    samples = [float(i) for i in range(1, 101)]         # 1..100
    assert pct(samples, 50) == 50.0
    assert pct(samples, 95) == 95.0
    assert pct(samples, 99) == 99.0
    assert pct([], 95) == 0.0
    assert pct([7.0], 99) == 7.0


def test_every_stage_is_exercised_once_per_case():
    """⑥ 阳性对照：七次调用（含精排两小格）一次都不能少，否则"数字很小"可能只是压根没发。"""
    clock, calls, capture, legs = fresh()
    asyncio.run(measure_one("原始 话术", legs, clock=clock, k=10, recall=20, rrf_k=60, pool=20))
    assert calls == {"normalize": 1, "bm25": 1, "embed": 1, "knn": 1, "rrf": 1, "fetch": 1, "rerank": 1}


def test_bm25_gets_the_assembled_query_and_embed_gets_the_raw_text():
    """⑦ 生产就是这两副面孔（`service.py:161` 拼检索式给 BM25，`:177` 把**原话**喂嵌入头）。

    探针要是图省事把同一串塞两处，量的就不是生产那条链路了 —— 这条断言钉住"喂错请求体"这件事。
    """
    clock, calls, capture, legs = fresh()
    asyncio.run(measure_one("原始 话术", legs, clock=clock, k=10, recall=20, rrf_k=60, pool=20))
    assert capture["bm25"]["searchText"] == "NORM 原始 话术"
    assert capture["embedArg"] == "原始 话术"
    assert capture["knn"]["len"] == 1024                # 向量真的从嵌入段传进了 kNN 段（断了就整段假绿）
    assert capture["bm25"]["gates"] == [{"term": {"g": 1}}]     # 一份闸门喂两路（批267 那条口径）
    assert capture["knn"]["gates"] == capture["bm25"]["gates"]


def test_probe_touches_nothing_on_the_hot_path():
    """⑧ 探针是**读**生产件，⛔ 不往生产链路里塞计时钩子（简报点名的那条红线）。"""
    import re

    app_src = "\n".join(p.read_text(encoding="utf-8") for p in (ROOT / "app").rglob("*.py"))
    assert "p13_stage_latency" not in app_src
    # ⛔ 只钉"有没有 import 探针"，不钉"有没有出现 probes 这个词"——
    #    `app/retrieval/faq_face.py:3` 的 docstring 里本来就有那句史实（批273 写的），那是引用不是依赖。
    assert re.search(r"^\s*(from|import)\s+probes", app_src, re.M) is None
    # 探针自己也不许改语义：只准调公开的检索件，⛔ 不构造生产门面（`HybridSearch` 会带进缓存那一层，
    # 缓存一命中，BM25/嵌入/kNN 三段就全读成 0 —— 那正是本探针要量的东西）
    assert "HybridSearch(" not in PROBE_SRC
    assert "QueryCache" not in PROBE_SRC
    assert "monkeypatch" not in PROBE_SRC and "setattr(" not in PROBE_SRC
    assert "from app.retrieval.service import FACES" in PROBE_SRC
