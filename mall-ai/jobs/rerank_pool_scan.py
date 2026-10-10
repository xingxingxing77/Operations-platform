"""B4-3 · L1 精排**候选池**扫描 —— 每档 = 真链路 + 真 sidecar（与 B4-2 同族：都只能走真链路）。

机理（读结果时必须带着，否则会把"只改顺序"读成"精排没用"）：接缝在 `HybridSearch` 构造处
（`reranker` + `rerank_pool`，`service.py:70/84`）。候选池参数**同时**决定三件事：
  1. 两路 recall 宽度 = `max(k, rerank_pool)`（`service.py:166`，只有装了精排才放宽）；
  2. 融合后保留长度 = `rrf_merge` 的 `top_n`（`service.py:191`）；
  3. 精排输入池大小。
⇒ `pool == k` 时精排**只改顺序**（输入池就是融合 top-10，成员集合与 base 相同）——这是 B4-1
   `rrf_k` 的同族格：precision 按构造动不了，能动的是 nDCG/MRR 这类顺序量；
   `pool > k` 时精排**可以换成员**（rrf 排 11..pool 名的文档能被 cross-encoder 提进 top-10）
   ⇒ `setChangedCases` 打开空间，`precision@10` 才可能动。这也正是批269 留的 🟡②
   「`--size`（融合后保留长度）× k 的交互」那一格。

只属于本量具的失效模式，各配一栏自证：
  1. **sidecar 没接上 / 挂了**（全档 `rerankApplied=false`）⇒ 各档"没差别"是量具坏了。
     自证 = 每档 `rerank.appliedCases`，候选档全 0 ⇒ `seam.suspect=true`，整份报告只当"没测到"。
  2. **池宽档与 base 的腿前缀漂移**（bm25 是确定性打分 ⇒ pool>k 只该让腿变长，前 k 位应逐字相同）：
     自证 = `legPrefix.bm25PrefixDiff`。knn 走 HNSW approx（`num_candidates` 随宽度变）⇒ 同样收读数，
     ⚠️ 但**不设硬 gate**（归因强度不得超过证据：批267 那次的"近似噪声"假设被 40/40 逐字相同的探针推翻过）。

口径三条（沿用战役 §7.3 / 批262 / 批269）：
  1. 前后**同一份**查询集（`bench/out/queries.json`，999 条九档），只换候选池；
  2. 可比的是 `ndcg` 与 `precision`（`recall@10` 被 `k/|池|` 绑住）；
  3. 门槛① = 目标切片相对涨 ≥5% **且**其余任一片不跌 >2%，`noanswer` 的克制栏另算。
     🔴 目标切片**跑前声明** = `longtail`（九档里 nDCG 最低 = 排序深度缺口最大，批262 的同一把尺；
     ⛔ 不许跑完再挑涨得多的那一档当目标）。

token：`MALL_INTERNAL_TOKEN` 环境变量（sidecar 是 fail-closed，⛔ 不进 CLI/报告/日志）。

用法：
    MALL_INTERNAL_TOKEN=... ./.venv/Scripts/python.exe jobs/rerank_pool_scan.py \\
        --bench-index ai_bench_product_vector --rerank-base http://127.0.0.1:8011 \\
        --out bench/out/rerank_pool_scan.json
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

from jobs.bench_eval import _mean, build_search, load_cases, score_case  # noqa: E402
from jobs.rrf_k_scan import (  # noqa: E402  🔴 影响面/门槛/切片增减/并集四把尺与 B4-1 **共用同一份实现**
    blast_radius, gate_verdict, leg_union_stats, slice_deltas,
)
from evals.retrieval_metrics import aggregate_by  # noqa: E402

DEFAULT_POOLS = (10, 20, 30, 50)


def tier_names(pools: tuple[int, ...] | list[int]) -> list[str]:
    return ['base'] + [f'pool_{p}' for p in pools]


async def collect_legs_rr(search: Any, cases: list[dict], *, top_k: int, limit: int | None,
                          concurrency: int = 1) -> dict:
    """镜像批269 `collect_legs`（两路 id + 真链路 top-k + 真链路读数），另收**精排栏**。

    ⛔ 与批269 那份不合并：那份的字段形状被 B4-1 的存档与判据钉着，这里只多收不改动。

    `concurrency` = 同时在飞的查询数。链路每查询要等 3 次 ES + 1 次嵌入 + 1 次精排（全是 IO 等待），
    串行跑一档 999 条要按小时记 ⇒ 这里是 IO 并发、⛔ 不改任何一次请求的**形状**：
      - 每条查询仍是一次独立的 `search()`（自家 cache 键、自家两路请求、自家精排请求）；
      - 结果**按输入序**组装（`gather` 保序），记录顺序与串行逐字相同；
      - 同一查询只跑一次 ⇒ ⛔ 不存在"同查询并发"的竞态面。
    """
    targets = cases[:limit] if limit else cases
    sem = asyncio.Semaphore(max(1, int(concurrency)))

    async def one(case: dict) -> dict:
        async with sem:
            try:
                result = await search.search(case['text'], case.get('corpus') or 'product',
                                             top_k=top_k)
            except Exception as e:  # noqa: BLE001 - 环境类失败整条计入 skip，⛔ 不算 0 分
                return {'ok': False, 'error': f"{case['id']}: {type(e).__name__}: {str(e)[:120]}"}
            return {'ok': True, 'case': case, 'result': result,
                    'got': score_case(result, case, k=top_k)}

    outs = await asyncio.gather(*(one(c) for c in targets))
    records, real_rows, real_orders, slices, rerank_rows = [], [], {}, [], []
    skipped, errors = 0, []
    for out in outs:
        if not out['ok']:
            skipped += 1
            if len(errors) < 3:
                errors.append(out['error'])
            continue
        case, result = out['case'], out['result']
        records.append({'id': case['id'], 'type': case['type'],
                        'gains': {str(d): float(g) for d, g in (case.get('relevant') or {}).items()},
                        'expectZero': bool(case.get('expectZero')),
                        'bm25': list(result.get('bm25Ids') or []),
                        'knn': list(result.get('knnIds') or [])})
        real_orders[case['id']] = [h['id'] for h in result.get('hits') or []]
        real_rows.append(out['got'])
        slices.append(case['type'])
        rerank_rows.append({'id': case['id'], 'applied': bool(result.get('rerankApplied')),
                            'candidates': result.get('rerankCandidates'),
                            'reason': result.get('rerankReason'),
                            'scoreKind': result.get('scoreKind')})
    return {'records': records, 'realRows': real_rows, 'realOrders': real_orders,
            'slices': slices, 'skipped': skipped, 'errors': errors, 'rerank': rerank_rows}


def rerank_stats(rerank_rows: list[dict]) -> dict:
    """精排生效栏：`appliedCases` 是接缝证据（应 == 评到的条数），`reasons` 是回落归因。"""
    applied = sum(1 for r in rerank_rows if r['applied'])
    cands = [int(r['candidates']) for r in rerank_rows if r['candidates']]
    kinds = sorted({r['scoreKind'] for r in rerank_rows if r['scoreKind']})
    reasons = sorted({r['reason'] for r in rerank_rows if r['reason']})
    return {'cases': len(rerank_rows), 'appliedCases': applied,
            'notAppliedCases': len(rerank_rows) - applied,
            'candidates': ({'min': min(cands), 'max': max(cands),
                            'mean': round(sum(cands) / len(cands), 2)} if cands else None),
            'scoreKinds': kinds, 'reasons': reasons}


def seam_verdict(stats_by_tier: dict[str, dict]) -> dict:
    """精排接缝判定：**所有**候选档 appliedCases == 0 ⇒ sidecar 没接上 ⇒ 整份报告不是 A/B 读数。"""
    suspects = [name for name, s in stats_by_tier.items() if s['appliedCases'] == 0]
    return {'candidateTiers': len(stats_by_tier), 'tiersWithNoRerank': suspects,
            'suspect': bool(stats_by_tier) and len(suspects) == len(stats_by_tier),
            'reason': ('精排一条都没生效（sidecar 没起/凭据不对/接缝没落到构造处）⇒ '
                       '各档"没差别"是量具坏了，不是候选池没用'
                       if stats_by_tier and len(suspects) == len(stats_by_tier) else '')}


def leg_prefix_compare(base_records: list[dict], cand_records: list[dict], *, k: int) -> dict:
    """候选档两路腿的**前 k 位**与 base 腿（= k 长）逐条比。

    `pool == k` 档 ⇒ 前缀就是全腿（严格 diff）。bm25 是确定性打分 ⇒ 应 0；
    knn 走 HNSW approx（`num_candidates` 随宽度变）⇒ 如实报、⛔ 不设硬 gate。
    """
    base_by_id = {r['id']: r for r in base_records}
    compared = bm25_pref = knn_pref = 0
    for rec in cand_records:
        b = base_by_id.get(rec['id'])
        if b is None:
            continue
        compared += 1
        if list(rec['bm25'][:k]) != list(b['bm25'][:k]):
            bm25_pref += 1
        if list(rec['knn'][:k]) != list(b['knn'][:k]):
            knn_pref += 1
    return {'comparedCases': compared, 'bm25PrefixDiff': bm25_pref, 'knnPrefixDiff': knn_pref,
            'skippedDifferential': len(base_by_id) - compared}


async def run(args) -> dict:
    cases = load_cases(Path(args.queries))
    if not args.rerank_base:
        raise SystemExit('--rerank-base 必传（B4-3 就是量这个接缝，空跑无意义）')
    token = os.environ.get('MALL_INTERNAL_TOKEN', '')
    if not token:
        raise SystemExit('MALL_INTERNAL_TOKEN 未配（sidecar fail-closed）⇒ 全档 applied=0，先配再跑')
    names = tier_names(args.pools)
    pools = {name: (args.k if name == 'base' else int(name.split('_')[1])) for name in names}

    out = {'k': args.k, 'benchIndex': args.bench_index or '(生产索引：阳性对照档)',
           'queriesFile': args.queries, 'rerankBase': args.rerank_base,
           'pools': list(args.pools), 'targetSlices': list(args.targets.split(',')),
           'concurrency': args.concurrency, 'tiers': {}, 'tiersRun': names}
    results: dict[str, dict] = {}
    stats_by_tier: dict[str, dict] = {}
    for name in names:
        pool = pools[name]
        # 🔴 每档**新建**一枚 HybridSearch（`service.py:81` 的 QueryCache 是进程内的）
        #    与一枚新 sidecar 客户端实例。共用的话第二条档会命中第一条档的红利，档间读数必然失真。
        search, client = build_search(args.es, args.ollama, args.bench_index or None,
                                      top_k=args.k,
                                      rerank_base=None if name == 'base' else args.rerank_base,
                                      rerank_pool=pool, rerank_token=token)
        t0 = time.monotonic()
        try:
            legs = await collect_legs_rr(search, cases, top_k=args.k, limit=args.limit or None,
                                         concurrency=args.concurrency)
        finally:
            await client.aclose()
        wall = round(time.monotonic() - t0, 2)
        rows, slices, records = legs['realRows'], legs['slices'], legs['records']
        if not rows:
            raise SystemExit(f'「{name}」档零条跑成（环境不可用）：{legs["errors"]}')
        stats = rerank_stats(legs['rerank'])
        stats_by_tier[name] = stats
        results[name] = {'pool': pool, 'records': records, 'orders': legs['realOrders'],
                         'overall': _mean(rows), 'byType': aggregate_by(rows, slices),
                         'rerank': stats, 'evaluated': len(rows), 'skippedEnv': legs['skipped'],
                         'errorsSample': legs['errors'], 'wallSeconds': wall,
                         'perCase': [{'id': c['id'], 'type': c['type'], 'ndcg': c['ndcg'],
                                      'precision': c['precision'], 'recall': c['recall'],
                                      'mrr': c['mrr'], 'bm25Precision': c['bm25Precision'],
                                      'knnPrecision': c['knnPrecision']} for c in rows]}

    base = results['base']
    cand_stats = {n: s for n, s in stats_by_tier.items() if n != 'base'}
    seam = seam_verdict(cand_stats)
    out['seam'] = seam
    out['rerankStats'] = stats_by_tier
    for name, tier in results.items():
        deltas = slice_deltas(base['byType'], tier['byType'])
        out['tiers'][name] = {
            'pool': tier['pool'], 'overall': tier['overall'], 'byType': tier['byType'],
            'perCase': tier['perCase'], 'rerank': tier['rerank'],
            'blast': ({'changedCases': 0, 'changedByType': {}, 'changedSlots': 0, 'setChangedCases': 0}
                      if name == 'base' else blast_radius(base['orders'], tier['orders'],
                                                          {r['id']: r['type'] for r in tier['records']})),
            'legPrefix': ({'comparedCases': len(base['records']), 'bm25PrefixDiff': 0,
                           'knnPrefixDiff': 0, 'skippedDifferential': 0} if name == 'base'
                          else leg_prefix_compare(base['records'], tier['records'], k=args.k)),
            'legUnion': leg_union_stats(tier['records'], size=args.k),
            'deltas': deltas,
            'gate': gate_verdict(deltas, tuple(out['targetSlices'])),
            'evaluated': tier['evaluated'], 'skippedEnv': tier['skippedEnv'],
            'errorsSample': tier['errorsSample'], 'wallSeconds': tier['wallSeconds'],
        }
    return out


def main(argv: list[str] | None = None) -> int:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(errors="replace")      # Windows 控制台 GBK
    ap = argparse.ArgumentParser(description="B4-3 L1 精排候选池扫描（每档 = 真链路 + 真 sidecar）")
    ap.add_argument("--queries", default="bench/out/queries.json")
    ap.add_argument("--es", default="http://localhost:9200")
    ap.add_argument("--ollama", default="http://127.0.0.1:11434")
    ap.add_argument("--bench-index", default="ai_bench_product_vector")
    ap.add_argument("--k", type=int, default=10, help="交出去的条数（与 bench_eval 同一个口径）")
    ap.add_argument("--pools", type=int, nargs='*', default=list(DEFAULT_POOLS),
                    help="候选池档位（融合后保留长度）；`k` 那档在语义上等于 B4-1 的 size=k")
    ap.add_argument("--rerank-base", default="http://127.0.0.1:8011",
                    help="L1 sidecar 基址（token 走 MALL_INTERNAL_TOKEN 环境变量）")
    ap.add_argument("--targets", default="longtail",
                    help="逗号分隔的目标切片；其余全部当护栏。跑前声明，⛔ 不许跑完再挑")
    ap.add_argument("--limit", type=int, default=0, help="只评前 N 条（冒烟用；0 = 全量）")
    ap.add_argument("--concurrency", type=int, default=4,
                    help="IO 并发（每查询只跑一次、结果按输入序组装；1 = 串行，等同旧行为）")
    ap.add_argument("--out", default="bench/out/rerank_pool_scan.json")
    args = ap.parse_args(argv)

    try:
        report = asyncio.run(run(args))
    except (OSError, ValueError, json.JSONDecodeError, re.error) as e:
        print(f"输入错：{type(e).__name__}: {e}", file=sys.stderr)
        return 2

    Path(args.out).parent.mkdir(parents=True, exist_ok=True)
    Path(args.out).write_text(json.dumps(report, ensure_ascii=False, indent=1), encoding="utf-8")
    print(json.dumps({'rerankBase': report['rerankBase'], 'seam': report['seam'],
                      'targets': report['targetSlices'],
                      'rerankStats': report['rerankStats'],
                      'tiers': {n: {'pool': t['pool'],
                                    'overallNdcg': t['overall']['ndcg'],
                                    'overallPrecision': t['overall']['precision'],
                                    'changedCases': t['blast']['changedCases'],
                                    'setChangedCases': t['blast']['setChangedCases'],
                                    'changedSlots': t['blast']['changedSlots'],
                                    'bm25PrefixDiff': t['legPrefix']['bm25PrefixDiff'],
                                    'knnPrefixDiff': t['legPrefix']['knnPrefixDiff'],
                                    'legUnionMean': t['legUnion']['unionMean'],
                                    'targetGains': t['gate']['targetGains'],
                                    'guardWorst': t['gate']['guardWorst'],
                                    'pass': t['gate']['pass'],
                                    'evaluated': t['evaluated'], 'skippedEnv': t['skippedEnv'],
                                    'wallSeconds': t['wallSeconds']}
                                for n, t in report['tiers'].items()}},
                     ensure_ascii=False, indent=1))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
