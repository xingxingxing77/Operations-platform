"""检索质量评估器：读取标注好的查询集，计算 recall@k / MRR，并对比融合结果与单通道结果。

两类用例（同一份 cases 文件里混排，按字段自动区分）：
- **离线用例**（带 `lists` 字段：`{"bm25": [...], "knn": [...]}` 的合成排序列表）：
  只验证 RRF 融合与指标计算的数学正确性，不代表真实 ES 的检索质量；
- **活体用例**（只有 `query`/`corpus` 字段）：走真实 `HybridSearch`，需要 ES 与 embedding 服务在线；
  ES 不可用时该条记 skip。标注集需要人工维护：每条要人写 `relevant`（哪些 productId 算命中）。

退出码：0 = 至少评估了一条；2 = 文件/参数错误；3 = 环境或配置不可用导致零条完成
（一条都没评时不得返回 0）。
另外：Windows 控制台默认 GBK，`main()` 开头先 `reconfigure(errors="replace")`，
避免打印不可编码字符导致退出码失真。
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from evals.retrieval_metrics import aggregate, evaluate_case  # noqa: E402
from app.retrieval.fusion import DEFAULT_RRF_K, rrf_merge  # noqa: E402
from app.retrieval.service import SearchUnavailable  # noqa: E402

RC_OK, RC_BAD_INPUT, RC_ENV_DOWN = 0, 2, 3


def _fused_ids_offline(lists: dict[str, list[str]], k: int, rrf_k: int) -> list[str]:
    """离线用例：把各通道的合成列表做 RRF 融合，取前 k 个文档 id。"""
    merged = rrf_merge(list(lists.values()), k=rrf_k, top_n=k)
    return [doc_id for doc_id, _ in merged]


def _fused_ids_live(result: dict) -> list[str]:
    return [h["id"] for h in result["hits"]]


async def evaluate_live_case(search: object, case: dict, *, k: int, rrf_k: int = DEFAULT_RRF_K) -> dict:
    """活体用例：真实检索一次，同一次检索分别产出融合结果与 BM25/kNN 两个单通道结果的指标读数，便于对比。"""
    try:
        result = await search.search(case["query"], case.get("corpus", "product"))  # type: ignore[attr-defined]
    except SearchUnavailable as e:
        return {"id": case.get("id"), "skipped": True, "reason": f"search-unavailable: {e}"}
    fused = _fused_ids_live(result)
    return {"id": case.get("id"), "query": case["query"], "corpus": case.get("corpus", "product"),
            "cacheHit": result.get("cacheHit"), "rerankApplied": result.get("rerankApplied"),
            "fused": evaluate_case(fused, case["relevant"], k),
            "bm25Only": evaluate_case(list(result.get("bm25Ids") or []), case["relevant"], k),
            "knnOnly": evaluate_case(list(result.get("knnIds") or []), case["relevant"], k)}


def evaluate_offline_case(case: dict, *, k: int, rrf_k: int = DEFAULT_RRF_K) -> dict:
    fused = _fused_ids_offline(case["lists"], k, rrf_k)
    row = {"id": case.get("id"), "offline": True,
           "fused": evaluate_case(fused, case["relevant"], k)}
    for name, ids in case["lists"].items():
        row[f"{name}Only"] = evaluate_case(list(ids), case["relevant"], k)
    return row


async def _run(cases: list[dict], *, k: int, rrf_k: int, search: object | None) -> tuple[list[dict], int]:
    rows: list[dict] = []
    skipped = 0
    for case in cases:
        if case.get("lists"):
            rows.append(evaluate_offline_case(case, k=k, rrf_k=rrf_k))
        elif search is not None:
            row = await evaluate_live_case(search, case, k=k, rrf_k=rrf_k)
            skipped += 1 if row.get("skipped") else 0
            rows.append(row)
        else:
            rows.append({"id": case.get("id"), "skipped": True,
                         "reason": "live-case-but-no-search-configured"})
            skipped += 1
    return rows, skipped


def main(argv: list[str] | None = None, *, settings: object | None = None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(errors="replace")
        sys.stderr.reconfigure(errors="replace")
    ap = argparse.ArgumentParser(description="检索质量评估：recall@k / MRR（融合 vs 单通道）")
    ap.add_argument("--cases", default="evals/retrieval_cases.json")
    ap.add_argument("--k", type=int, default=5)
    ap.add_argument("--rrf-k", type=int, default=DEFAULT_RRF_K)
    ap.add_argument("--out", default=None, help="报告 JSON 落点（缺省 = cases 同目录 retrieval_report.json）")
    args = ap.parse_args(argv)

    try:
        cases = json.loads(Path(args.cases).read_text(encoding="utf-8")).get("cases") or []
    except (OSError, json.JSONDecodeError) as e:
        print(f"retrieval_eval: cases 文件读不出（{type(e).__name__}: {e}）", file=sys.stderr)
        return RC_BAD_INPUT
    if not cases:
        print("retrieval_eval: cases 为空 ⇒ 没什么可评（标注集是人工活，格式见文件 note）")
        return RC_BAD_INPUT

    search = None
    if settings is None:
        from app.config import load_settings
        from app.retrieval.service import HybridSearch
        import httpx
        s = load_settings()
        if s.es_base_url:
            search = HybridSearch(httpx.AsyncClient(timeout=10.0, trust_env=False), s.es_base_url,
                                  s.ollama_base_url, rrf_k=args.rrf_k, top_k=args.k,
                                  categories=[], lexicon=s.retrieval_lexicon)
    else:
        search = getattr(settings, "search", None)

    import asyncio

    rows, skipped = asyncio.run(_run(cases, k=args.k, rrf_k=args.rrf_k, search=search))
    evaluated = [r for r in rows if not r.get("skipped")]
    report = {
        "version": 1,
        "k": args.k,
        "rrfK": args.rrf_k,
        "aggregate": aggregate([r["fused"] for r in evaluated]),
        "aggregateBm25Only": aggregate([r["bm25Only"] for r in evaluated if "bm25Only" in r]),
        "aggregateKnnOnly": aggregate([r["knnOnly"] for r in evaluated if "knnOnly" in r]),
        "skipped": skipped,
        "rows": rows,
    }
    out = Path(args.out) if args.out else Path(args.cases).with_name("retrieval_report.json")
    out.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    agg = report["aggregate"]
    print(f"retrieval_eval: cases={agg['cases']} skipped={skipped} k={args.k} "
          f"⇒ recall@{args.k}={agg['recall']:.3f} mrr={agg['mrr']:.3f} "
          f"zeroHit={agg['zeroHitCases']} ⇒ {out}")
    return RC_OK if evaluated else RC_ENV_DOWN


if __name__ == "__main__":
    raise SystemExit(main())
