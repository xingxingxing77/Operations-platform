"""批293 / 战役 C1：检索链六段分段延迟（P50 / P95 / P99）。

**测的是什么**（⛔ 不是端到端墙钟，那个数 `jobs/bench_eval.py` 已有 `wallSeconds`）：
一次商品面检索里的六段各自花多少 —— 归一 / BM25 / 嵌入 / kNN / RRF / L1 精排。
段的划分与**执行顺序**逐字照 `app/retrieval/service.py:154-207`（生产里就是 bm25 先、嵌入次之、kNN 再次），
本文件只负责"各跑一次、各自计时"，⛔ 不改热路径语义：所有请求体由生产类自己拼
（`EsHybrid` / `Embedder` / `CrossEncoderReranker` / `rrf_merge` / `normalize_query` / `FACES`），
索引与字段只走既有接缝 `index_overrides`（评测器专用那一个，缺省不传 = 生产索引）。

🔴 **口径两句（缺一句这读数就会被读歪）**：
1. **本机 ES + 本机 ollama + 本机 L1 sidecar**，⛔ 不含公网、不含反向代理、不含网关与 Java 侧任何一跳；
   所以它是"检索层自身的下界"，不等于用户看到的延迟。
2. **HNSW 是近似最近邻**：`num_candidates / top_k` 的比值本身会改延迟（现值 `nc_factor=10`，
   `es_hybrid.py:123` 那行 `nc = num_candidates or max(k * 10, k)`）⇒ 换 `k` 或换候选宽度不是在换同一把尺。

**三档缺一不算完**（简报点名的那三格）：
- `rerank_on`：装 L1 精排（`recall = max(k, pool)`，与生产 `service.py:166` 同式）；
- `rerank_off`：不装精排（`recall = k`）⇒ 这一档就是**阳性对照**：精排那一段的钱是真的在花，
  两档的 `rerank` 段一条有数一条为 `None`，对不上就是量具坏了；
- `cold_start`：模型刚起来的第一条，**单列**（批252 现证 ollama 冷启首条 3,365.6 ms，
  混进 P50 会把整档数字抹平）。
另加一档 `rerank_off_wide`（生产里不存在的组合：不装精排但候选宽度按 `pool` 拉满）——
它只回答一个问题：**"ON 比 OFF 慢的那截"里有多少是"池子变宽"、多少真是精排本身**。
⛔ 生产装配点从不传 `reranker=None`  yet 又拉宽 recall，所以这一档不许当生产读数引用。

跑法（三件都在本机：ES 9200 / ollama 11434 / L1 sidecar 8011）：
    source ../.qoder-tmp/b236/ai-env.sh && export MALL_INTERNAL_TOKEN="$MALL_AI_INTERNAL_TOKEN"
    ./.venv/Scripts/python.exe probes/p13_stage_latency.py --limit 250
凭据只从环境变量读（⛔ 不进 CLI、不进报告、不进日志 —— sidecar 是 fail-closed 的）。
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import sys
import time
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

# 🔴 六段的名字与顺序 = 生产 `service.py` 的六段；`rerank` 段在报告里再拆 fetch/model 两小格
STAGES: tuple[str, ...] = ("normalize", "bm25", "embed", "knn", "rrf", "rerank")
ARMS: tuple[str, ...] = ("rerank_on", "rerank_off", "rerank_off_wide")


def pct(samples: list[float], p: float) -> float:
    """最近秩百分位（口径逐字同 `probes/p12_embed_throughput.py:75-78`，⛔ 不另发明一种插值）。"""
    if not samples:
        return 0.0
    ordered = sorted(samples)
    rank = max(0, min(len(ordered) - 1, int(round(p / 100.0 * (len(ordered) - 1) + 0.5)) - 1))
    return round(ordered[rank], 3)


def recall_for(k: int, pool: int, reranker_present: bool) -> int:
    """两路的召回宽度：装了精排才放宽到候选池（生产 `service.py:166` 那一行）。

    🔴 变异位：把这条改成恒 `max(k, pool)` ⇒ `rerank_off` 档的 bm25/knn 段会整体变宽、
    与生产的"不装精排时 recall 恒 = k"逐字不同 ⇒ 判据当场红（不是"数字变小一点"那种看不出来）。
    """
    return max(k, pool) if reranker_present else k


@dataclass
class Prepared:
    """归一段的产物（照 `service.py:157-169`：归一 + 检索式拼装 + 缓存键 + 价格闸 + 在售闸）。"""

    search_text: str
    gates: list[dict]
    cache_key: str
    text: str


@dataclass
class Legs:
    """六段的可调用件；`fetch_texts`/`rerank` 为 `None` = 不装精排那一档。"""

    normalize: Callable[[str], Prepared]
    bm25: Callable[[str, int, list[dict]], Awaitable[list[int]]]
    embed: Callable[[str], Awaitable[list[float]]]
    knn: Callable[[list[float], int, list[dict]], Awaitable[list[int]]]
    rrf: Callable[[list[list[int]], int, int], list[tuple[int, float]]]
    fetch_texts: Callable[[list[int]], Awaitable[dict[int, str]]] | None = None
    rerank: Callable[[str, list[tuple[int, str]], int], Awaitable[Any]] | None = None


async def measure_one(text: str, legs: Legs, *, clock: Callable[[], float],
                      k: int, recall: int, rrf_k: int, pool: int) -> dict:
    """按生产顺序跑一遍并**逐段各自取起止**。

    🔴 这里刻意不用"上一段的结束当这一段的开始"那条链：那种写法把任一段的收尾挪位后读数照样加得起来，
    变异就咬不住。每段自己 `t0..t1`，`sum(stages) == total` 才是一条额外的结构约束。
    """
    span_start = clock()
    ms: dict[str, float | None] = {}

    t0 = clock()
    prepared = legs.normalize(text)
    ms["normalize"] = round((clock() - t0) * 1000.0, 3)

    t0 = clock()
    bm25_ids = await legs.bm25(prepared.search_text, recall, prepared.gates)
    ms["bm25"] = round((clock() - t0) * 1000.0, 3)

    t0 = clock()
    vector = await legs.embed(text)
    ms["embed"] = round((clock() - t0) * 1000.0, 3)

    t0 = clock()
    knn_ids = await legs.knn(vector, recall, prepared.gates)
    ms["knn"] = round((clock() - t0) * 1000.0, 3)

    t0 = clock()
    merged = legs.rrf([bm25_ids, knn_ids], rrf_k, max(k, pool))
    ms["rrf"] = round((clock() - t0) * 1000.0, 3)

    split: dict[str, float | None] = {"fetchTextsMs": None, "modelMs": None}
    if legs.rerank is None:
        ms["rerank"] = None                       # 没装 = 不是"零耗时"，是这一段不存在
    else:
        t0 = clock()
        texts = await legs.fetch_texts([i for i, _ in merged]) if legs.fetch_texts else {}
        fetch_ms = round((clock() - t0) * 1000.0, 3)
        docs = [(i, texts[i]) for i, _ in merged if texts.get(i)]
        t1 = clock()
        outcome = await legs.rerank(text, docs, k)
        model_ms = round((clock() - t1) * 1000.0, 3)
        split = {"fetchTextsMs": fetch_ms, "modelMs": model_ms}
        ms["rerank"] = round(fetch_ms + model_ms, 3)
        applied = bool(getattr(outcome, "applied", False))
    total = round((clock() - span_start) * 1000.0, 3)
    counted = [v for v in ms.values() if v is not None]
    return {
        "stagesMs": ms,
        "totalMs": total,
        "sumStagesMs": round(sum(counted), 3),
        "rerankSplitMs": split,
        "recall": recall,
        "mergedLen": len(merged),
        "bm25Len": len(bm25_ids),
        "knnLen": len(knn_ids),
        "zeroHit": not bm25_ids and not knn_ids,
        "rerankApplied": (bool(applied) if legs.rerank is not None else None),
    }


def summarize(samples: list[dict]) -> dict:
    """把逐案读数聚成 P50/P95/P99 + 均值 + 最大值；`rerank=None` 的那些案子不进 rerank 的分母。"""
    out: dict[str, Any] = {"n": len(samples)}
    per: dict[str, dict] = {}
    for stage in STAGES:
        vals = [s["stagesMs"][stage] for s in samples if s["stagesMs"].get(stage) is not None]
        per[stage] = {"n": len(vals), "p50": pct(vals, 50), "p95": pct(vals, 95),
                      "p99": pct(vals, 99), "mean": round(sum(vals) / len(vals), 3) if vals else 0.0,
                      "max": round(max(vals), 3) if vals else 0.0}
    totals = [s["totalMs"] for s in samples]
    out["stages"] = per
    out["totalMs"] = {"n": len(totals), "p50": pct(totals, 50), "p95": pct(totals, 95),
                      "p99": pct(totals, 99), "mean": round(sum(totals) / len(totals), 3) if totals else 0.0}
    # 结构自检：分段之和与整趟墙钟的差 = 计时之外的开销（应当极小；变大说明有段没被计到）
    drift = [abs(s["totalMs"] - s["sumStagesMs"]) for s in samples]
    out["attributionDriftMs"] = {"max": round(max(drift), 3) if drift else 0.0}
    out["rerankAppliedCases"] = sum(1 for s in samples if s.get("rerankApplied"))
    out["zeroHitCases"] = sum(1 for s in samples if s.get("zeroHit"))
    return out


# ---------------- 真件装配（照 service.py 的调用面，⛔ 不在这里加任何语义） ----------------

def build_legs(es_base: str, ollama_base: str, bench_index: str | None, *,
               rerank_base: str | None, rerank_token: str, timeout: float,
               lexicon: dict[str, str] | None = None,
               categories: list[str] | None = None) -> tuple[Legs, Any, Any]:
    """返回 `(Legs, client, state)`；`state` 带着环境读数（版本、doc 数、量化档），报告要钉住它。"""
    import httpx

    from app.retrieval.embedding import Embedder
    from app.retrieval.es_hybrid import EsHybrid
    from app.retrieval.fusion import DEFAULT_RRF_K, rrf_merge
    from app.retrieval.normalize import normalize_query
    from app.retrieval.service import FACES

    face = FACES["product"]
    index = bench_index or face.index
    lexicon = lexicon or {}
    categories = list(categories or [])
    client = httpx.AsyncClient(timeout=httpx.Timeout(timeout, connect=5.0), trust_env=False)
    es = EsHybrid(client, es_base, index=index, rrf_k=DEFAULT_RRF_K, top_k=10, id_field=face.id_field)
    embedder = Embedder(client, ollama_base)
    reranker = None
    if rerank_base:
        from app.retrieval.rerank import CrossEncoderReranker
        reranker = CrossEncoderReranker(client, rerank_base, rerank_token)

    def normalize(text: str) -> Prepared:
        """归一段 = `service.py:157-169` 那五行（归一 + 检索式拼装 + 缓存键 + 价格闸），⛔ 不放规范类目名进检索式。"""
        normalized = normalize_query(text, lexicon, categories)
        search_text = " ".join(x for x in [normalized.text, *normalized.recalled] if x) or text
        bounds = {}
        if normalized.price_min is not None:
            bounds["gte"] = normalized.price_min
        if normalized.price_max is not None:
            bounds["lte"] = normalized.price_max
        price_filters = [{"range": {face.price_field: bounds}}] if (bounds and face.price_field) else []
        gates = [*face.filters, *price_filters]
        return Prepared(search_text=search_text, gates=gates,
                        cache_key=f"product|{normalized.cache_key()}", text=text)

    legs = Legs(
        normalize=normalize,
        bm25=lambda q, size, gates: es.bm25(q, size=size, fields=face.fields, filters=gates),
        embed=lambda q: embedder.embed(q),
        knn=lambda v, size, gates: es.knn(v, k=size, filters=gates),
        rrf=lambda lists, k, top_n: rrf_merge(lists, k=k, top_n=top_n),
        fetch_texts=(lambda ids: es.fetch_texts(ids, face.rerank_fields)) if reranker else None,
        rerank=(lambda q, docs, k: reranker.rerank(q, docs, k)) if reranker else None,
    )
    state = {"client": client, "es": es, "embedder": embedder, "reranker": reranker,
             "index": index, "fields": list(face.fields), "rerankFields": list(face.rerank_fields)}
    return legs, client, state


async def env_readings(client, es_base: str, ollama_base: str, rerank_base: str | None,
                       index: str) -> dict:
    """把"这读数是在什么机器上量的"钉进报告（反向结论四档口径：运行时级三时刻缺一不可）。"""
    out: dict[str, Any] = {"es": None, "indexDocs": None, "ollamaModels": None, "rerank": None}
    r = await client.get(f"{es_base}/")
    out["es"] = r.json()["version"]["number"]
    r = await client.get(f"{es_base}/{index}/_count")
    out["indexDocs"] = r.json().get("count")
    r = await client.get(f"{ollama_base}/api/tags")
    out["ollamaModels"] = [m["name"] for m in r.json().get("models", [])]
    if rerank_base:
        r = await client.get(f"{rerank_base}/health")
        out["rerank"] = r.status_code
    return out


async def run(args) -> int:
    from jobs.bench_eval import load_cases

    cases = load_cases(Path(args.queries))
    # 🔴 **等距抽样，不许取前 N 条**（本批第一枪就是这么错的）：`bench/out/queries.json` 是**按档顺序**排的
    #    （九档各 ~111 条），取前 250 条 = 只覆盖 `exact`/`attr` 与 27 条 `paraphrase`，
    #    **`price` 那 110 条一条没进**（⇒ `range` 闸的成本完全没被量到），`colloquial/crosslingual/typo/longtail/noanswer` 全缺。
    #    等距跨档抽才叫"同一份查询集的一个样本"；档分布随报告一起落盘，让偏置看得见。
    if args.stride > 1:
        cases = cases[::args.stride]
    if args.limit:
        cases = cases[:args.limit]
    import collections
    token = os.environ.get("MALL_INTERNAL_TOKEN", "")
    if args.rerank_base and not token:
        print("给了 --rerank-base 但 MALL_INTERNAL_TOKEN 未配（sidecar fail-closed）", file=sys.stderr)
        return 2

    report: dict[str, Any] = {"startedAt": time.strftime("%Y-%m-%d %H:%M:%S"),
                              "k": args.k, "rrfK": 60, "rerankPool": args.rerank_pool,
                              "benchIndex": args.bench_index or "(生产索引)",
                              "queriesFile": args.queries, "cases": len(cases),
                              "sampleMethod": f"等距 stride={args.stride} 再取 limit={args.limit}"
                                              f"（⛔ 取前 N 条会只覆盖头几档，见上方注释）",
                              "caseTypes": dict(collections.Counter(c.get("type", "?") for c in cases)),
                              "skippedEnv": 0, "arms": {}}

    # 三档各自装一次件（精排装/不装 = 生产装配点的差别就在这里，⛔ 不是一档里手工跳过一段代码）
    builds = {}
    arms_env: dict | None = None
    for arm in ARMS:
        want_rerank = (arm == "rerank_on")
        legs, client, state = build_legs(
            args.es, args.ollama, args.bench_index or None,
            rerank_base=(args.rerank_base or None) if want_rerank else None,
            rerank_token=token, timeout=args.timeout)
        builds[arm] = (legs, client, state)

    # ① 冷启动单列：整个进程的第一条请求（模型载入就在这一下里），⛔ 混进 P50
    #    🔴 起跑前先把 ollama 的**常驻清单**量下来（`/api/ps` 空 = 模型还没进显存，那条才真叫冷启）
    cold_legs, cold_client, _ = builds["rerank_on"]
    ps = await cold_client.get(f"{args.ollama}/api/ps")
    resident = [m.get("name") for m in ps.json().get("models", [])]
    t_cold = time.monotonic()
    cold = await measure_one(cases[0]["text"], cold_legs, clock=time.monotonic, k=args.k,
                             recall=recall_for(args.k, args.rerank_pool, True), rrf_k=60,
                             pool=args.rerank_pool)
    report["coldStart"] = {"caseText": cases[0]["text"], "stagesMs": cold["stagesMs"],
                           "totalMs": cold["totalMs"], "wallSeconds": round(time.monotonic() - t_cold, 2),
                           "ollamaResidentBefore": resident,
                           "note": "第一条含 bge-m3 与 cross-encoder 的载入；批252 现证过冷启单条 3,365.6 ms"}

    for arm in ARMS:
        legs, client, state = builds[arm]
        if arm == "rerank_off_wide":
            # 生产里**不存在**这个组合（不装精排却把两路宽度拉到候选池）；它唯一的用途是把
            # "ON 比 OFF 慢的那一截"拆成 池宽 vs 精排本身 ⇒ ⛔ 不许当生产读数引用
            recall = max(args.k, args.rerank_pool)
        else:
            recall = recall_for(args.k, args.rerank_pool, legs.rerank is not None)
        samples = []
        for case in cases[1:]:        # 冷启动那条已单独量过 ⇒ **每档都跳过它**，三档的 case 集必须相同
            try:                      #    （否则 on 是 249 案、off 是 250 案，跨档比 P95 就是在比两个分母）
                samples.append(await measure_one(case["text"], legs, clock=time.monotonic, k=args.k,
                                                 recall=recall, rrf_k=60, pool=args.rerank_pool))
            except Exception as e:                                # noqa: BLE001 - 环境跳案要看得见
                report["skippedEnv"] += 1
                report.setdefault("skipReasons", []).append(f"{type(e).__name__}: {str(e)[:120]}")
        summary = summarize(samples)
        summary.update({"rerankInstalled": legs.rerank is not None, "recall": recall,
                        "index": state["index"], "bm25Fields": state["fields"]})
        report["arms"][arm] = summary
        report["arms"][arm]["numCandidates"] = max(recall * 10, recall)
        if arms_env is None:                                       # 环境描述的是这台机，与档位无关 ⇒ 只量一次
            report["environment"] = await env_readings(
                client, args.es, args.ollama, args.rerank_base or None, state["index"])
            report["environment"]["pythonProcessStartedAt"] = report["startedAt"]
            arms_env = report["environment"]

    for _, client, _ in builds.values():
        await client.aclose()
    Path(args.out).parent.mkdir(parents=True, exist_ok=True)
    Path(args.out).write_text(json.dumps(report, ensure_ascii=False, indent=1), encoding="utf-8")

    def _p50(arm_summary: dict, stage: str):
        cell = arm_summary["stages"][stage]
        return cell["p50"] if cell["n"] else None      # ⛔ 空分母不许打成 0.0（那读起来像"这一段不花钱"）

    print(json.dumps({"cases": report["cases"], "skippedEnv": report["skippedEnv"],
                      "environment": report["environment"],
                      "p50Ms": {arm: {st: _p50(s, st) for st in STAGES}
                                for arm, s in report["arms"].items()},
                      "p95Ms": {arm: {st: (s["stages"][st]["p95"] if s["stages"][st]["n"] else None)
                                      for st in STAGES} for arm, s in report["arms"].items()},
                      "p99Ms": {arm: {st: (s["stages"][st]["p99"] if s["stages"][st]["n"] else None)
                                      for st in STAGES} for arm, s in report["arms"].items()},
                      "recall": {arm: s["recall"] for arm, s in report["arms"].items()},
                      "totalMsP50": {arm: s["totalMs"]["p50"] for arm, s in report["arms"].items()},
                      "attributionDriftMs": {arm: s["attributionDriftMs"]["max"]
                                             for arm, s in report["arms"].items()},
                      "coldStartMs": cold["totalMs"], "coldStartStages": cold["stagesMs"],
                      "ollamaResidentBeforeCold": report["coldStart"]["ollamaResidentBefore"],
                      "out": args.out}, ensure_ascii=False, indent=1))
    return 0


def main(argv: list[str] | None = None) -> int:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(errors="replace")          # Windows 控制台是 GBK
    ap = argparse.ArgumentParser(description="六段分段延迟探针（本机 ES + 本机 ollama + 本机 L1）")
    ap.add_argument("--queries", default="bench/out/queries.json")
    ap.add_argument("--es", default="http://127.0.0.1:9200")
    ap.add_argument("--ollama", default="http://127.0.0.1:11434")
    ap.add_argument("--rerank-base", default="http://127.0.0.1:8011")
    ap.add_argument("--bench-index", default="ai_bench_product_vector")
    ap.add_argument("--k", type=int, default=10)
    ap.add_argument("--rerank-pool", type=int, default=20, help="生产 mall.ai.rerank.candidates 缺省 20")
    ap.add_argument("--limit", type=int, default=250, help="≥200 是简报的地板；0 = 全量 999")
    ap.add_argument("--stride", type=int, default=4,
                    help="等距抽样步长（4 ⇒ 999 条里取 250 条且九档都覆盖）；1 = 不跨档，只按顺序截断")
    ap.add_argument("--timeout", type=float, default=60.0)
    ap.add_argument("--out", default="bench/out/stage_latency.json")
    args = ap.parse_args(argv)
    return asyncio.run(run(args))


if __name__ == "__main__":
    raise SystemExit(main())
