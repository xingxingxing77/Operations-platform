"""L1 精排候选池（rerank_pool）扫描工具：每个档位都走真实链路 + 真实精排 sidecar 做对比。

理解结果时必须带着的机理（否则会误把"只改顺序"读成"精排没用"）：
接缝在 `HybridSearch` 构造处（`reranker` + `rerank_pool` 参数，service.py:70/84）。
候选池参数同时决定三件事：
  1. 两路召回宽度 = `max(k, rerank_pool)`（service.py:166，只有配置了精排才会放宽）；
  2. 融合后保留长度 = `rrf_merge` 的 `top_n`（service.py:191）；
  3. 精排的输入池大小。
因此 `pool == k` 时精排只能改变顺序：输入池就是融合 top-10，成员集合与 base 档相同，
precision 按构造不会变，会变的是 nDCG/MRR 这类顺序相关的指标；
`pool > k` 时精排可以更换成员（RRF 排第 11..pool 名的文档能被 cross-encoder 提进 top-10），
`setChangedCases` 有了变化空间，`precision@10` 才可能变化。

本工具特有的两种失效模式，各配一栏自证字段：
  1. 精排 sidecar 没接上或已宕机（所有档 `rerankApplied=false`），此时"各档没差别"说明量具坏了。
     自证 = 每档 `rerank.appliedCases`：候选档全为 0 时 `seam.suspect=true`，整份报告只能当作"没测到"。
  2. 宽池档与 base 档两路结果的前缀漂移：bm25 是确定性打分，pool>k 只应让结果变长、
     前 k 位应逐字相同，自证 = `legPrefix.bm25PrefixDiff`。knn 走 HNSW 近似检索
     （`num_candidates` 随宽度变化），同样如实记录读数，但不设硬性门槛——近似检索的
     前缀差异不能直接归因，此前实测过 40/40 逐字相同的情况。

使用约束三条：
  1. 各档使用同一份查询集（`bench/out/queries.json`，999 条、九个类别），只换候选池；
  2. 可比的是 `ndcg` 与 `precision`（`recall@10` 被 `k/|池|` 绑定，不可比）；
  3. 通过标准 = 目标切片相对上涨 >=5% 且其余任一切片下跌不超过 2%，`noanswer` 的指标单独看。
     目标切片在跑之前声明为 `longtail`（九个类别中 nDCG 最低、排序深度缺口最大的一类），
     不允许跑完之后挑涨得最多的那一档当作目标。

token：从 `MALL_INTERNAL_TOKEN` 环境变量读取（sidecar 缺少令牌时拒绝服务；令牌不写入命令行参数、报告或日志）。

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
from jobs.rrf_k_scan import (  # noqa: E402  影响面、门槛、切片增减、并集四个统计函数与 rrf_k 扫描工具共用同一实现
    blast_radius, gate_verdict, leg_union_stats, slice_deltas,
)
from evals.retrieval_metrics import aggregate_by  # noqa: E402

DEFAULT_POOLS = (10, 20, 30, 50)


def tier_names(pools: tuple[int, ...] | list[int]) -> list[str]:
    return ['base'] + [f'pool_{p}' for p in pools]


async def collect_legs_rr(search: Any, cases: list[dict], *, top_k: int, limit: int | None,
                          concurrency: int = 1) -> dict:
    """收集两路召回 id、真实链路 top-k 结果与逐条得分，外加精排状态一栏。

    与 jobs/rrf_k_scan.py 里的 collect_legs 相似但刻意不合并：那份的字段形状被已有的存档报告
    和测试依赖，这里只做增量收集、不改动它。

    `concurrency` = 同时在飞的查询数。链路每条查询要等 3 次 ES 请求 + 1 次嵌入 + 1 次精排（全是 IO 等待），
    串行跑完一档 999 条要按小时计，因此这里做 IO 并发；并发不改变任何一次请求的内容：
      - 每条查询仍是一次独立的 `search()`（各自的 cache 键、各自的两路请求、各自的精排请求）；
      - 结果按输入顺序组装（`asyncio.gather` 保序），记录顺序与串行完全相同；
      - 同一条查询只执行一次，不存在同一查询并发执行的竞态。
    """
    targets = cases[:limit] if limit else cases
    sem = asyncio.Semaphore(max(1, int(concurrency)))

    async def one(case: dict) -> dict:
        async with sem:
            try:
                result = await search.search(case['text'], case.get('corpus') or 'product',
                                             top_k=top_k)
            except Exception as e:  # noqa: BLE001 - 环境类失败整条计入 skip，不计为 0 分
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
    """汇总精排生效情况：`appliedCases` 证明精排接缝真的被走到（应等于评到的条数），`reasons` 记录未生效的回退原因。"""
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
    """判断精排接缝是否真的生效：只要所有候选档的 appliedCases 都为 0，就认定 sidecar 没接上，整份报告不能作为对比结论。"""
    suspects = [name for name, s in stats_by_tier.items() if s['appliedCases'] == 0]
    return {'candidateTiers': len(stats_by_tier), 'tiersWithNoRerank': suspects,
            'suspect': bool(stats_by_tier) and len(suspects) == len(stats_by_tier),
            'reason': ('精排一条都没生效（sidecar 没起/凭据不对/接缝没落到构造处）⇒ '
                       '各档"没差别"是量具坏了，不是候选池没用'
                       if stats_by_tier and len(suspects) == len(stats_by_tier) else '')}


def leg_prefix_compare(base_records: list[dict], cand_records: list[dict], *, k: int) -> dict:
    """把候选档两路结果的前 k 条与 base 档结果（长度即 k）逐条比较。

    `pool == k` 的档前缀就是全部结果（等价于严格比较）。bm25 是确定性打分，前缀差异应为 0；
    knn 走 HNSW 近似检索（`num_candidates` 随宽度变化），如实上报差异，但不设硬性门槛。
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
        # 每个档位新建一枚 HybridSearch（service.py:81 的 QueryCache 是进程内缓存）
        # 和一枚新的 sidecar 客户端实例。如果跨档共用，后跑的档会命中前一个档的缓存结果，档间对比必然失真。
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
