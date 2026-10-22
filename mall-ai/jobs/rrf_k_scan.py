"""`rrf_k` 多档扫描：跑一趟真实检索链路取回两路结果 id，之后离线在生产同款 `rrf_merge` 上换 k 重算。

为什么允许离线扫：`rrf_k` 只影响 `service.py` 里融合那一步，两路的请求体与 k 无关，
一趟真链路（999 条查询 × 一次嵌入 + 两次 ES）足以算出所有 k 档的结果，成本与单档相同。
代价是离线重算可能与真链路不等（趟取与融合之间还有精排在动顺序，而同分裁定取决于 id 的类型），
所以本脚本自带一致性校验：base 档离线重算出的 top-10 要逐位等于真链路返回的 `hits`
（`baseVsReal` 栏），不等就整份报告作废，不能拿去当 A/B 对比读数。

约束三条：
  1. 前后用同一份查询集（`bench/out/queries.json`，999 条九类），只换 k；
  2. 可比的是 `ndcg` 与 `precision`：同词面全池标注下 `recall@10` 被 `k/|池|` 的规模比绑住，反映不了排序质量；
  3. 通过条件：目标切片相对涨 ≥5% 且其余任一切片不跌 >2%；`noanswer` 的克制栏单独算，不许变差。

用法：
    ./.venv/Scripts/python.exe jobs/rrf_k_scan.py --bench-index ai_bench_product_vector \\
        --out bench/out/rrf_k_scan.json
"""

from __future__ import annotations

import argparse
import asyncio
import json
import re
import sys
import time
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.retrieval.fusion import DEFAULT_RRF_K, rrf_merge  # noqa: E402
from evals.retrieval_metrics import aggregate_by, evaluate_graded  # noqa: E402
from jobs.bench_eval import _mean, build_search, load_cases, score_case  # noqa: E402

# 扫描网格：60 = 现网默认值（基准档），两端各留开一档看单调性，中间密取防止只测了相邻两档
DEFAULT_GRID = (1, 3, 10, 20, 30, 45, 60, 80, 100, 150, 250, 500)


def fused_ids(bm25_ids: list[Any], knn_ids: list[Any], *, rrf_k: int, size: int) -> list[Any]:
    """用生产同款 `rrf_merge` 融出一档 top-`size`。

    两个不能"顺手改一下"的点：
      - 不在这里重写公式——另写一份就等于在量另一个东西；
      - 不把 id 先转成 str：真链路里 `service.py` 拿到的是 `es_hybrid` 返回的 int 列表，
        而同分裁定按 id 比大小，换类型就是换顺序（`fusion.py` 的 tie-break 规则必须原样生效）。
    """
    return [doc for doc, _ in rrf_merge([list(bm25_ids), list(knn_ids)], k=rrf_k, top_n=size)]


def scan_tiers(records: list[dict], *, grid: tuple[int, ...] | list[int], size: int,
               top_k: int) -> dict[int, dict]:
    """逐档 k 重算指标。`records` = 一趟真链路取回的两路 id + 标注。

    两路归因栏（`bm25Leg*` / `knnLeg*`）按构造与 k 无关（两路请求体里没有 rrf_k），
    所以每条只算一次、逐档复用同一个值——摆进报告后它就成了"只有融合那一步在动"的不变量：
    哪一档这两栏跟着变了，说明离线重算被趟取污染，读数当场不可信。
    """
    for rec in records:
        zero = rec['expectZero']
        bm25 = evaluate_graded([str(i) for i in rec['bm25']], rec['gains'], top_k, expect_zero=zero)
        knn = evaluate_graded([str(i) for i in rec['knn']], rec['gains'], top_k, expect_zero=zero)
        rec['legs'] = {'bm25Recall': bm25['recall'], 'bm25Precision': bm25['precision'],
                       'knnRecall': knn['recall'], 'knnPrecision': knn['precision']}
    tiers: dict[int, dict] = {}
    for rrf_k in grid:
        per_case, slices, orders = [], [], {}
        for rec in records:
            ids = fused_ids(rec['bm25'], rec['knn'], rrf_k=rrf_k, size=size)
            got = evaluate_graded(ids, rec['gains'], top_k, expect_zero=rec['expectZero'])
            got.update(rec['legs'])                    # 与 k 无关的两路读数，逐档同值
            got['id'], got['type'] = rec['id'], rec['type']
            per_case.append(got)
            slices.append(rec['type'])
            orders[rec['id']] = ids
        tiers[rrf_k] = {'overall': _mean(per_case), 'byType': aggregate_by(per_case, slices),
                        'orders': orders}
    return tiers


def blast_radius(base_orders: dict[str, list], cand_orders: dict[str, list],
                 type_of: dict[str, str]) -> dict:
    """改 k 的影响面（动手之前先量这个）：多少条查询的 top-`size` 真变了、变在哪些类、逐位换掉几个席位。
    全 0 说明这份语料上 k 根本不动顺序，指标门槛达不到是构造性结果。

    两栏分母不同、不能混着引：`changedCases` 数的是顺序变了（同分裁定与两路权重都随 k 走），
    `setChangedCases` 数的是前 `size` 个位置里的文档集合变了。只有前者在动、后者不动时，
    `precision`（读的是"位置有没有花在标注池内"）按构造不可能变，能动的只有 nDCG/MRR 这类顺序量。
    """
    changed = set_changed = slots = 0
    by_type: dict[str, int] = {}
    for cid, base_ids in base_orders.items():
        cand = cand_orders[cid]
        if list(base_ids) != list(cand):
            changed += 1
            by_type[type_of[cid]] = by_type.get(type_of[cid], 0) + 1
            slots += sum(1 for b, c in zip(base_ids, cand) if b != c)
            if set(base_ids) != set(cand):
                set_changed += 1
    return {'changedCases': changed, 'changedByType': dict(sorted(by_type.items())),
            'changedSlots': slots, 'setChangedCases': set_changed}


def leg_union_stats(records: list[dict], *, size: int) -> dict:
    """两路并集的大小分布——解释 precision 一栏为什么整档不动。
    并集 ≤ `size` 时融合只是给同一批文档换个顺序，"位置有没有花在池内"按构造不可能变，
    能变的只剩 nDCG / MRR 这类顺序量（`setChangedCases` 那一栏是它的对偶证明）。"""
    sizes = [len(set(r['bm25']) | set(r['knn'])) for r in records]
    return {'cases': len(sizes), 'unionMin': min(sizes), 'unionMax': max(sizes),
            'unionMean': round(sum(sizes) / len(sizes), 2),
            'casesUnionLeSize': sum(1 for s in sizes if s <= size)}


def slice_deltas(base_by_type: dict, cand_by_type: dict,
                 metrics: tuple[str, ...] = ('ndcg', 'precision', 'mrr')) -> dict:
    """逐切片算相对增减。基数为 0 时 `rel` 记 None（不可比），不写成 0 或 inf。"""
    out: dict[str, dict] = {}
    for typ, row in base_by_type.items():
        cand = cand_by_type.get(typ) or {}
        d: dict[str, Any] = {}
        for m in metrics:
            b, c = row.get(m), cand.get(m)
            if b is None or c is None:
                continue
            d[m] = {'base': round(b, 6), 'cand': round(c, 6),
                    'rel': round((c - b) / b, 6) if b else None}
        if 'noanswer' in row or 'noanswer' in cand:
            b, c = row.get('noanswer'), cand.get('noanswer')
            d['noanswer'] = {'base': b, 'cand': c}
        out[typ] = d
    return out


def gate_verdict(deltas: dict, targets: tuple[str, ...], *, metric: str = 'ndcg',
                 min_gain: float = 0.05, max_drop: float = 0.02) -> dict:
    """判定是否通过改动门槛：目标切片相对涨 ≥ `min_gain`，目标之外的切片全部当护栏，跌不得超过 `max_drop`
    （含没标注增益的那一档）。

    `noanswer` 那一档不参与 `metric` 的增减判定（它的 ndcg/recall 按构造恒 0，是反方向的量），
    改成单独看它的克制栏：`noanswer` 均值不许低于基准。
    """
    reasons: list[str] = []
    target_gains: dict[str, Any] = {}
    for typ in targets:
        rel = (deltas.get(typ) or {}).get(metric, {}).get('rel')
        target_gains[typ] = rel
        if rel is None or rel < min_gain:
            reasons.append(f'目标档 {typ} 的 {metric} 相对涨 {rel} < {min_gain}')
    guard_worst = None
    for typ, row in deltas.items():
        if typ in targets:
            continue
        if typ == 'noanswer':
            na = row.get('noanswer') or {}
            if na.get('cand') is not None and na.get('base') is not None \
                    and na['cand'] < na['base']:
                reasons.append(f"noanswer 克制栏下降 {na['base']} → {na['cand']}")
            continue
        rel = row.get(metric, {}).get('rel')
        if rel is None:
            continue
        if guard_worst is None or rel < guard_worst[1]:
            guard_worst = (typ, rel)
        if rel < -max_drop:
            reasons.append(f'护栏档 {typ} 的 {metric} 相对跌 {rel} > {max_drop}')
    return {'pass': not reasons, 'targetGains': target_gains,
            'guardWorst': (list(guard_worst) if guard_worst else None), 'reasons': reasons}


async def collect_legs(search: Any, cases: list[dict], *, top_k: int, limit: int | None) -> dict:
    """一趟真链路：每条查询取回两路 id + 真链路自己的 top-10 + 真链路读数。
    后两者是 base 档一致性校验的原料，不能省。"""
    records, real_rows, real_orders, slices = [], [], {}, []
    skipped, errors = 0, []
    for case in (cases[:limit] if limit else cases):
        try:
            result = await search.search(case['text'], case.get('corpus') or 'product', top_k=top_k)
        except Exception as e:  # noqa: BLE001 - 环境类失败整条计入 skip，不按 0 分计算
            skipped += 1
            if len(errors) < 3:
                errors.append(f"{case['id']}: {type(e).__name__}: {str(e)[:120]}")
            continue
        got = score_case(result, case, k=top_k)
        records.append({'id': case['id'], 'type': case['type'],
                        'gains': {str(d): float(g) for d, g in (case.get('relevant') or {}).items()},
                        'expectZero': bool(case.get('expectZero')),
                        'bm25': list(result.get('bm25Ids') or []),
                        'knn': list(result.get('knnIds') or [])})
        real_orders[case['id']] = [h['id'] for h in result.get('hits') or []]
        real_rows.append(got)
        slices.append(case['type'])
    return {'records': records, 'realRows': real_rows, 'realOrders': real_orders,
            'slices': slices, 'skipped': skipped, 'errors': errors}


async def run(args) -> dict:
    cases = load_cases(Path(args.queries))
    grid = tuple(sorted({args.base_rrf_k, *args.grid}))
    search, client = build_search(args.es, args.ollama, args.bench_index or None,
                                  top_k=args.k, rrf_k=args.base_rrf_k)
    t0 = time.monotonic()
    try:
        legs = await collect_legs(search, cases, top_k=args.k, limit=args.limit or None)
    finally:
        await client.aclose()
    wall = round(time.monotonic() - t0, 2)
    records, real_rows, real_orders = legs['records'], legs['realRows'], legs['realOrders']
    slices, skipped, errors = legs['slices'], legs['skipped'], legs['errors']
    if not records:
        raise SystemExit(f'零条跑成（环境不可用）：{errors}')

    type_of = {r['id']: r['type'] for r in records}
    tiers = scan_tiers(records, grid=grid, size=args.size, top_k=args.k)
    base = tiers[args.base_rrf_k]

    # 一致性校验一：base 档离线重算的 top-`size` 前 k 位要等于真链路 `hits`（不等则离线档不可信）
    order_mismatch = sum(1 for cid, ids in base['orders'].items()
                         if [str(x) for x in ids[:args.k]] != [str(x) for x in real_orders[cid]])
    # 一致性校验二：base 档离线重算的逐案 ndcg 要等于真链路 score_case 的 ndcg
    ndcg_mismatch = 0
    for rec, got in zip(records, real_rows):
        off = tiers[args.base_rrf_k]['orders'][rec['id']]
        m = evaluate_graded([str(x) for x in off[:args.k]], rec['gains'], args.k,
                            expect_zero=rec['expectZero'])
        if round(m['ndcg'], 9) != round(got['ndcg'], 9):
            ndcg_mismatch += 1

    targets = tuple(t for t in args.targets.split(',') if t)
    out = {'k': args.k, 'size': args.size, 'baseRrfK': args.base_rrf_k, 'grid': list(grid),
           'benchIndex': args.bench_index or '(生产索引：阳性对照档)', 'targets': list(targets),
           'queriesFile': args.queries, 'evaluated': len(records), 'skippedEnv': skipped,
           'errorsSample': errors, 'wallSeconds': wall,
           'legUnionStats': leg_union_stats(records, size=args.size),
           'baseVsReal': {'orderMismatches': order_mismatch, 'ndcgMismatches': ndcg_mismatch,
                          'cases': len(records)},
           'realBase': {'overall': _mean(real_rows), 'byType': aggregate_by(real_rows, slices),
                        'perCase': [{'id': c['id'], 'type': c['type'], 'ndcg': c['ndcg'],
                                     'precision': c['precision'], 'recall': c['recall'],
                                     'mrr': c['mrr']} for c in real_rows]},
           'tiers': {}}
    for rrf_k, tier in tiers.items():
        out['tiers'][str(rrf_k)] = {
            'overall': tier['overall'], 'byType': tier['byType'],
            'blast': blast_radius(base['orders'], tier['orders'], type_of),
            'deltas': slice_deltas(base['byType'], tier['byType']),
            'gate': gate_verdict(slice_deltas(base['byType'], tier['byType']), targets),
        }
    return out


def main(argv: list[str] | None = None) -> int:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(errors="replace")      # Windows 控制台 GBK
    ap = argparse.ArgumentParser(description="B4-1 rrf_k 扫描（一趟真链路 + 离线换 k）")
    ap.add_argument("--queries", default="bench/out/queries.json")
    ap.add_argument("--es", default="http://localhost:9200")
    ap.add_argument("--ollama", default="http://127.0.0.1:11434")
    ap.add_argument("--bench-index", default="ai_bench_product_vector")
    ap.add_argument("--k", type=int, default=10, help="交出去的条数（与 bench_eval 同一个口径）")
    ap.add_argument("--size", type=int, default=10, help="融合后保留的候选长度（= rrf_merge 的 top_n）")
    ap.add_argument("--base-rrf-k", type=int, default=DEFAULT_RRF_K)
    ap.add_argument("--grid", type=int, nargs='*', default=list(DEFAULT_GRID))
    ap.add_argument("--targets", default="longtail",
                    help="逗号分隔的目标切片；其余全部当护栏（批262：longtail 是最大的排序深度缺口）")
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--out", default="bench/out/rrf_k_scan.json")
    args = ap.parse_args(argv)

    try:
        report = asyncio.run(run(args))
    except (OSError, ValueError, json.JSONDecodeError, re.error) as e:
        print(f"输入错：{type(e).__name__}: {e}", file=sys.stderr)
        return 2

    Path(args.out).parent.mkdir(parents=True, exist_ok=True)
    Path(args.out).write_text(json.dumps(report, ensure_ascii=False, indent=1), encoding="utf-8")
    print(json.dumps({'evaluated': report['evaluated'], 'skippedEnv': report['skippedEnv'],
                      'wallSeconds': report['wallSeconds'], 'baseVsReal': report['baseVsReal'],
                      'legUnionStats': report['legUnionStats'], 'targets': report['targets'],
                      'tiers': {k: {'overallNdcg': t['overall']['ndcg'],
                                    'overallPrecision': t['overall']['precision'],
                                    'changedCases': t['blast']['changedCases'],
                                    'setChangedCases': t['blast']['setChangedCases'],
                                    'changedSlots': t['blast']['changedSlots'],
                                    'targetGains': t['gate']['targetGains'],
                                    'guardWorst': t['gate']['guardWorst'],
                                    'pass': t['gate']['pass']}
                                for k, t in report['tiers'].items()}},
                     ensure_ascii=False, indent=1))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
