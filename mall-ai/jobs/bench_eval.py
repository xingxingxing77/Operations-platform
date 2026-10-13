"""阶段0-3b：基准检索评测器 —— 999 条标注查询 × 9 类难度 → 「优化前」全切片基线。

与 `jobs/retrieval_eval.py`（批208）的分工：那件量的是**融合数学**（离线案 + 5 条活体案），
本件量的是**大规模标注集上的相对改进** —— 战役阶段1 每一个调参点（`rrf_k`、候选池、字段权重、
价格下推、kNN 补 filter、精排开关、查询改写）都要在这份读数上留下"改前 / 改后"两栏，
⛔ 没有这份基线就不许动手（`plan/04` §7.3 那条铁律，也是 AGENTS.md §6.2「变异证明」的同一条口径）。

三条口径：
  1. **走真链路**：`HybridSearch.search()`（归一 → 缓存 → BM25 + kNN 两次独立请求 → RRF → L1 精排）。
     离线假列表证不了这些环节，⛔ 本件不吃 `lists` 那种合成输入。
  2. **切片是主角，总体只是脚注**：`aggregate_by` 按 `type` 分列。总体 recall 0.90 没有可行动性 ——
     它可能是「exact 1.00 / typo 0.95 / crosslingual 0.20」，两种病根修法完全不同。
  3. **零命中 ≠ 失败**：`noanswer` 那 111 条**期望**是零召回（量的是克制）。⛔ 不许把它们并进 recall 的均值。
  4. 🔴 **哪些栏能当 A/B 判据（批262 起的口径，写在报告抬头是因为它会过期）**：标注集现在是**同词面全池**
     （几百条量级，见每片 `relevantAvg`），k=10 时 `recall@10` 的结构上限只有 `k/|pool|`，那一档就摆在
     `recallCeiling` 栏里。⇒ 可比的是 **`ndcg`** 与 **`precision`**（分母 = k，不受池子大小绑），
     `recall` 只用来和 `recallCeiling` 对着看（贴住上限 = 位子给满了，⛔ 不是"检索差"）。
     两路归因同理：`bm25LegPrecision` / `knnLegPrecision` 才是分得清哪一路在漏池外文档的那一栏。

退出码沿用批208：0 = 至少评了一条｜3 = 环境不可用**零条**跑成（⛔ 假装绿是 nightly 那次的反面教材）｜2 = 输入错。
索引选择：`--bench-index` 给了就只把**商品面**指到基准索引（faq/comment 仍走生产名）；不给就走生产三面
—— 这正是判据②那条阳性对照的开关：同一批查询打在 20 条的生产索引上必须显著更差，否则说明它没真打到基准索引。

用法：
    python jobs/bench_eval.py --queries bench/out/queries.json --bench-index ai_bench_product_vector \\
        --es http://localhost:9200 --ollama http://127.0.0.1:11434 --out bench/out/baseline_report.json
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import re
import sys
import time
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from evals.retrieval_metrics import aggregate_by, evaluate_graded  # noqa: E402

RC_OK, RC_BAD_INPUT, RC_ENV_DOWN = 0, 2, 3


def load_cases(path: Path) -> list[dict]:
    """读标注集。形状不符就是**输入错**（rc=2），⛔ 不许当成"零条跑成"混进 rc=3。"""
    data = json.loads(path.read_text(encoding="utf-8"))
    cases = data["cases"] if isinstance(data, dict) else data
    if not isinstance(cases, list) or not cases:
        raise ValueError("queries 文件里没有 cases")
    for c in cases:
        if "text" not in c or "relevant" not in c:
            raise ValueError(f"标注案缺 text/relevant：{c.get('id')}")
    return cases


def score_case(result: dict[str, Any], case: dict, *, k: int) -> dict:
    """一条案的读数：排序取 `hits[].id`，相关性取 `relevant`（gain 分级）。"""
    ids = [str(h["id"]) for h in result.get("hits") or []]
    gains = {str(d): float(g) for d, g in (case.get("relevant") or {}).items()}
    got = evaluate_graded(ids, gains, k, expect_zero=bool(case.get("expectZero")))
    got["id"] = case["id"]
    got["type"] = case["type"]
    got["query"] = case["text"]
    # 🔴 两路单通道读数：调参点改的是哪一路，要靠这几栏归因（只看融合后的顺序就分不清了）。
    #    每路各留 recall 与 precision 两栏：批262 之后标注是同词面全池 ⇒ 路的 recall 同样被 `k/|pool|` 绑住，
    #    precision 那一栏才是「这一路召回的东西在不在池内」的可比读数。
    zero = bool(case.get("expectZero"))
    bm25 = evaluate_graded([str(i) for i in result.get("bm25Ids") or []], gains, k, expect_zero=zero)
    knn = evaluate_graded([str(i) for i in result.get("knnIds") or []], gains, k, expect_zero=zero)
    got["bm25Recall"] = bm25["recall"]
    got["bm25Precision"] = bm25["precision"]
    got["knnRecall"] = knn["recall"]
    got["knnPrecision"] = knn["precision"]
    return got


async def run_eval(search: Any, cases: list[dict], *, k: int, limit: int | None = None,
                   sleep_between: float = 0.0) -> dict:
    """逐条走真链路。`SearchUnavailable` ⇒ 整批不评（返回 `ran=0` ⇒ 调用方落 rc=3）。"""
    per_case: list[dict] = []
    slices: list[str] = []
    skipped = 0
    errors: list[str] = []
    rerank_applied = 0
    rerank_candidates: list[int] = []
    targets = cases[:limit] if limit else cases
    t0 = time.monotonic()
    for case in targets:
        try:
            result = await search.search(case["text"], case.get("corpus") or "product", top_k=k)
        except Exception as e:  # noqa: BLE001 - 环境类失败整条计入 skip，⛔ 不算 0 分
            skipped += 1
            if len(errors) < 3:
                errors.append(f"{case['id']}: {type(e).__name__}: {str(e)[:120]}")
            continue
        got = score_case(result, case, k=k)
        per_case.append(got)
        slices.append(case["type"])
        if result.get("rerankApplied"):
            rerank_applied += 1
        if result.get("rerankCandidates"):
            rerank_candidates.append(int(result["rerankCandidates"]))
        if sleep_between:
            await asyncio.sleep(sleep_between)
    return {
        "k": k, "queried": len(targets), "evaluated": len(per_case), "skippedEnv": skipped,
        "wallSeconds": round(time.monotonic() - t0, 2),
        "errorsSample": errors,
        # 🔴 B4-3 的证据栏：精排真生效的条数 + 候选池分布（全 0 ⇒ "精排没接上"，⛔ 别把"没差别"读成"没用"）
        "rerankAppliedCases": rerank_applied,
        "rerankCandidates": ({"min": min(rerank_candidates), "max": max(rerank_candidates),
                              "mean": round(sum(rerank_candidates) / len(rerank_candidates), 2)}
                             if rerank_candidates else None),
        "overall": _mean(per_case),
        "byType": aggregate_by(per_case, slices),
        "perCase": per_case,
    }


def _mean(per_case: list[dict]) -> dict:
    """总体脚注（⛔ 不是结论）。`noanswer` 单列，⛔ 不并进 recall。"""
    if not per_case:
        return {"cases": 0, "recall": 0.0, "mrr": 0.0, "ndcg": 0.0}
    n = len(per_case)

    def _avg(key: str) -> float:
        vals = [c[key] for c in per_case if c.get(key) is not None]
        return round(sum(vals) / len(vals), 4) if vals else None

    # 批346（E 段复核）：**增益均值只算 expectZero=False 的案** —— docstring 写着"⛔ 不并进"，
    # 改前却把 noanswer 例的 0 一并拉进来（113 行注释的历史读数因此被压低）。全批都是 expectZero ⇒ None（不适用）。
    scored = [c for c in per_case if not c.get("expectZero")]
    m = len(scored) or 1  # 仅用于防止除零；m==0 时下面各格统一 None
    def _mean_scored(key: str):
        if not scored:
            return None
        return round(sum(c[key] for c in scored) / m, 4)
    na = [c["noanswer"] for c in per_case if c.get("noanswer") is not None]
    return {"cases": n, "scored": len(scored),
            "recall": _mean_scored("recall"), "mrr": _mean_scored("mrr"), "ndcg": _mean_scored("ndcg"),
            "noanswer": round(sum(na) / len(na), 4) if na else None,
            "bm25LegRecall": _mean_scored("bm25Recall"), "knnLegRecall": _mean_scored("knnRecall"),
            "precision": _avg("precision"), "recallCeiling": _avg("recallCeiling"),
            "bm25LegPrecision": _avg("bm25Precision"), "knnLegPrecision": _avg("knnPrecision"),
            "relevantAvg": (round(sum(c["relevantCount"] for c in scored) / m, 1) if scored else None)}


def pool_filter_overrides(pool_min_id: int) -> dict[str, list[dict]] | None:
    """`--pool-min-id` ⇒ 商品面候选池的 id 下限闸（①-1 / 批321）。

    0 = 关（返回 `None`，请求体与生产逐字相同）；>0 ⇒ **只给 product 面**加 `range(product_id >= min)`。
    动机（D100 / 批318 四臂）：标注集引用的合成 id 全在 900001~910000，生产池里那 20 条真商品
    （id 26-45）**没有标注**却会占 top-k 席位 ⇒ 对照被系统性压低（colloquial -9.02%）。
    闸只追加在评测器这一侧，⛔ 生产检索不带它（`app/main.py` 从不传 `filter_overrides`）。
    """
    if not pool_min_id:
        return None
    return {'product': [{'range': {'product_id': {'gte': pool_min_id}}}]}


def build_search(es: str, ollama: str, bench_index: str | None, *, top_k: int,
                 rrf_k: int | None = None, field_overrides: dict[str, list[str]] | None = None,
                 filter_overrides: dict[str, list[dict]] | None = None,
                 rerank_base: str | None = None, rerank_pool: int = 10,
                 rerank_token: str = ""):
    """装配真检索层。类目词表取不到 ⇒ 空表起步（能力降级，看得见），⛔ 不许内置硬编码表。

    `rrf_k` 给了才覆盖（B4-1 扫描那一格），缺省 = `fusion.DEFAULT_RRF_K` ⇒ 与生产装配点同值。
    `field_overrides` 同理给 B4-2 用（字段权重写在 BM25 请求体里 ⇒ 只能走真链路换）；
    ⛔ 本函数**不自己决定权重**，原样透传给 `HybridSearch`，缺省 `None` = 逐字走 `FACES`。
    `filter_overrides` 给 ①-1 / 批321 用（候选池限制到标注 id 空间），缺省 `None` = 逐字走生产的
    两把在售闸；⛔ 同样不自己发明闸，原样透传。
    `rerank_base` 给了才装 L1 精排（B4-3 那一格），缺省 `None` = 不装 ⇒ 与批261 起的基线逐字同形；
    `rerank_pool` = 融合后保留的候选池（= `rrf_merge` 的 top_n、也是两路 recall 宽度），
    ⛔ 只在装了精排时才有意义（`service.py:166`：不装精排时 recall 恒 = k）。
    """
    import httpx

    from app.retrieval.fusion import DEFAULT_RRF_K
    from app.retrieval.service import HybridSearch
    overrides = {"product": bench_index} if bench_index else None
    client = httpx.AsyncClient(timeout=httpx.Timeout(60.0, connect=5.0), trust_env=False)
    reranker = None
    if rerank_base:
        from app.retrieval.rerank import CrossEncoderReranker
        reranker = CrossEncoderReranker(client, rerank_base, rerank_token)
    return HybridSearch(client, es, ollama, top_k=top_k,
                        rrf_k=DEFAULT_RRF_K if rrf_k is None else rrf_k,
                        index_overrides=overrides,
                        field_overrides=field_overrides,
                        filter_overrides=filter_overrides,
                        reranker=reranker, rerank_pool=rerank_pool), client


def main(argv: list[str] | None = None) -> int:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(errors="replace")      # Windows 控制台 GBK（批204 同款缺陷）
    ap = argparse.ArgumentParser(description="基准检索评测器（全切片基线）")
    ap.add_argument("--queries", default="bench/out/queries.json")
    ap.add_argument("--es", default="http://localhost:9200")
    ap.add_argument("--ollama", default="http://127.0.0.1:11434")
    ap.add_argument("--bench-index", default="", help="空 = 走生产三面索引名（阳性对照那一档）")
    ap.add_argument("--pool-min-id", type=int, default=0,
                    help="商品面候选池 id 下限（标注空间 = 900000 起；0 = 关 ⇒ 生产形状，①-1 / 批321）")
    ap.add_argument("--k", type=int, default=10)
    ap.add_argument("--rrf-k", type=int, default=0,
                    help="RRF 常数 k；0 = 用 fusion.DEFAULT_RRF_K（生产缺省）")
    ap.add_argument("--rerank-base", default="",
                    help="L1 精排 sidecar 基址（如 http://127.0.0.1:8011）；空 = 不装精排（B4-3 扫那一格才传）")
    ap.add_argument("--rerank-pool", type=int, default=10,
                    help="精排候选池（融合后保留长度）；只在 --rerank-base 非空时有意义")
    ap.add_argument("--limit", type=int, default=0, help="只评前 N 条（抽样用；0 = 全量）")
    ap.add_argument("--out", default="bench/out/baseline_report.json")
    args = ap.parse_args(argv)

    try:
        cases = load_cases(Path(args.queries))
    except (OSError, ValueError, json.JSONDecodeError, re.error) as e:
        print(f"输入错：{type(e).__name__}: {e}", file=sys.stderr)
        return RC_BAD_INPUT

    # 🔴 sidecar 的内部凭据只从环境变量读（⛔ 不进 CLI/报告/日志 —— 命令行与会话存档都会落盘）。
    token = os.environ.get("MALL_INTERNAL_TOKEN", "")
    if args.rerank_base and not token:
        print("--rerank-base 已给但 MALL_INTERNAL_TOKEN 未配（sidecar 是 fail-closed）", file=sys.stderr)
        return RC_BAD_INPUT
    search, client = build_search(args.es, args.ollama, args.bench_index or None,
                                  top_k=args.k, rrf_k=args.rrf_k or None,
                                  filter_overrides=pool_filter_overrides(args.pool_min_id),
                                  rerank_base=args.rerank_base or None,
                                  rerank_pool=args.rerank_pool, rerank_token=token)

    # 🔴 评测与关连接必须在**同一枚 event loop**里（批261 第一枪现证）：`httpx.AsyncClient` 的连接绑在
    #    建立它的那枚 loop 上，而 `asyncio.run()` 一返回就把 loop 关掉 —— 再拿第二个 `asyncio.run(client.aclose())`
    #    去关，Windows 的 proactor 后端直接抛 `RuntimeError: Event loop is closed`，且因为它在 `finally` 里
    #    **会把已经评完的报告一起吞掉**（999 条跑完、`--out` 一个字节没落，症状看着像 ES 坏了）。
    async def _run_and_close():
        try:
            return await run_eval(search, cases, k=args.k, limit=args.limit or None)
        finally:
            await client.aclose()

    report = asyncio.run(_run_and_close())
    report["benchIndex"] = args.bench_index or "(生产索引：阳性对照档)"
    report["queriesFile"] = args.queries
    report["rrfK"] = search.rrf_k          # 🔴 存档要写清是哪一档 k 跑出来的（B4 扫描之后这几份档案互相之间就差这一个数）
    report["poolMinId"] = args.pool_min_id  # 池闸档位（0 = 关）—— 同 rrfK 的理由：档案要自证是哪一档
    report["rerankBase"] = args.rerank_base or "(未装精排)"
    report["rerankPool"] = args.rerank_pool if args.rerank_base else None
    Path(args.out).parent.mkdir(parents=True, exist_ok=True)
    Path(args.out).write_text(json.dumps(report, ensure_ascii=False, indent=1), encoding="utf-8")

    print(json.dumps({"k": report["k"], "rrfK": report["rrfK"], "evaluated": report["evaluated"],
                      "skippedEnv": report["skippedEnv"], "benchIndex": report["benchIndex"],
                      "poolMinId": report["poolMinId"],
                      "rerankBase": report["rerankBase"], "rerankPool": report["rerankPool"],
                      "rerankAppliedCases": report["rerankAppliedCases"],
                      "rerankCandidates": report["rerankCandidates"],
                      "overall": report["overall"],
                      "byType": {t: {m: row[m] for m in ("recall", "recallCeiling", "precision",
                                                         "ndcg", "relevantAvg", "noanswer")
                                    if m in row and row[m] is not None}
                                 for t, row in report["byType"].items()}},
                     ensure_ascii=False, indent=1))
    if report["evaluated"] == 0:
        print(f"🔴 零条跑成（环境不可用）：{report['errorsSample']}", file=sys.stderr)
        return RC_ENV_DOWN
    return RC_OK


if __name__ == "__main__":
    raise SystemExit(main())
