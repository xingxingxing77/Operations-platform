"""商品面 BM25 字段权重扫描：每组权重都走一遍真实检索链路。

为什么不能像 `rrf_k` 那样离线重算：字段权重写在 BM25 请求体里
（`app/retrieval/es_hybrid.py` 的 `multi_match.fields`，取值来自 `app/retrieval/service.py` 的
`FACES['product'].fields`），它改变的是这一路召回哪些文档，而不是融合阶段怎么排两路结果，
所以每组权重都必须真的向 ES 发一次查询。接缝在 `HybridSearch.bm25_fields()`：
评测器传 `field_overrides`，生产装配点不传，因此线上请求体不变。

理解结果时必须知道的机理，否则会把"没起作用"读成"权重没用"：`multi_match` 没写 `type`，
ES 默认用 `best_fields`，即取各字段里最高的那一个得分（不是相加），再配上默认 or 语义和
`minimum_should_match: 1`。因此调权重改变的是"哪个字段胜出"，而不是"总分变高"。
`category_name` 是 `keyword` 类型，匹配要求整值相等而不是分词命中，
`no_category` 这组权重量的是它到底有没有在贡献结果。

这个脚本自身有两种失效方式，各配一个自检字段：
  1. 覆盖没落到请求体（接缝写坏）：四组权重读出来逐字相同，看起来像"权重无关"。
     自检 = 每组的 `legs.bm25DiffCases`（与 base 组 BM25 腿不同的条数）全为 0 时置 `seam.suspect=true`，
     整份报告只能当作"没测到"，不能当 A/B 结论。
  2. kNN 那一路被连带改动（组之间还差别的变量）：自检 = `legs.knnMismatches`。
     kNN 请求体里没有 `fields`，按构造与权重无关，跨组非零就说明工装坏了。

比较的前提三条：
  1. 前后用同一份查询集（`bench/out/queries.json`，999 条，覆盖九种查询类型），只换一组权重；
  2. 可比的是 `ndcg` 与 `precision`（`recall@10` 受 `k/|候选池|` 限制）；
  3. 通过条件 = 目标切片相对涨幅 ≥5%，且其余任一切片跌幅不超过 2%，`noanswer` 的抑制项单独统计。
     目标切片在跑之前就定为 `longtail`（九种类型里 nDCG 最低，排序深度缺口最大），
     不允许跑完之后再挑涨得多的那类当目标。

用法：
    ./.venv/Scripts/python.exe jobs/field_weight_scan.py --bench-index ai_bench_product_vector \\
        --out bench/out/field_weight_scan.json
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

from app.retrieval.service import FACES  # noqa: E402
from jobs.bench_eval import _mean, build_search, load_cases  # noqa: E402
from jobs.rrf_k_scan import (  # noqa: E402  影响面、通过条件、切片增减这几处计算与 rrf_k_scan 共用同一份实现
    blast_radius, collect_legs, gate_verdict, leg_union_stats, slice_deltas,
)
from evals.retrieval_metrics import aggregate_by  # noqa: E402

PROD_FACE = 'product'          # 只扫描商品面这一组权重，一次只改一个变量

# 加上字段 boost 之前的商品面权重（`service.py` 里 `FACES['product'].fields` 的旧值）。
# 常量名和候选组名 `pre_batch270` 里的 270 只是历史标记，指"改权重之前"那一份配置。
# 它现在是候选组之一，而不是基准组：基准 = `FACES` 当前那份（不带 boost），这一组 = 把 boost 加回去。
# 因此重跑扫描时 `pre_batch270` 在 `longtail` 上的相对变化应当约为 -12.36%
# （与当初去掉 boost 得到的 +14.11% 互为反向，用的是同一套查询集和同一个算法）。
PRE_BATCH270_FIELDS = ['name^3', 'sub_title^2', 'keywords^2', 'category_name']


def build_tiers(production: list[str]) -> dict[str, list[str] | None]:
    """返回 base 组加三组候选权重，每组只改一个变量。

    `base` 的值是 None（不传覆盖，直接用 `FACES` 那份），这样"基准组就是现网配置"是结构性事实，
    而不是抄了一份权重当基准（抄的那份会跟着 `FACES` 漂移而对不上）。
    三组候选里只有 `pre_batch270` 是常量：它必须钉死成历史值，不跟着 `FACES` 走，
    否则改完权重之后它就变成基准组自己。另外两组从 `production` 推导，
    因此每组相对基准组只差一个可以说清楚的东西：
      - `pre_batch270`：改权重之前的那组 boost（验证 boost 到底有没有带来收益）
      - `name_6`：只把 `name` 的 boost 抬到 6（验证标题独裁：`best_fields` 取最高分，标题会更常胜出）
      - `no_category`：去掉 `keyword` 类型的 `category_name`（验证整值相等那种命中是不是噪声）
    """

    def _reboost(field: str, weight: int) -> list[str]:
        return [f'{field}^{weight}' if f.split('^')[0] == field else f for f in production]

    tiers: dict[str, list[str] | None] = {
        'base': None,
        'pre_batch270': list(PRE_BATCH270_FIELDS),
        'name_6': _reboost('name', 6),
        'no_category': [f for f in production if f.split('^')[0] != 'category_name'],
    }
    degenerate = [n for n, f in tiers.items() if f is not None and f == production]
    if degenerate:
        raise SystemExit(f'候选档与基准档逐字相同（轴没 isolate）：{degenerate} ⇒ FACES 形状变了，'
                         f'本量具的推导式要先跟着改，⛔ 不许把这几档的"没差别"当读数')
    return tiers


def leg_compare(base_records: list[dict], cand_records: list[dict]) -> dict:
    """与基准组逐条对比两路召回结果（只比两组都跑成功的那些条）。

    两个字段方向相反，都不能省：`bm25DiffCases` 证明覆盖真的生效了（应当大于 0，否则覆盖没落到请求体），
    `knnMismatches` 是不变量（应当等于 0，否则两组之间还混进了别的变量）。
    条数不等说明环境类失败在各组之间分布不同，单独记 `skippedDifferential`，
    不能静默地只按交集当成全量结果。
    """
    base_by_id = {r['id']: r for r in base_records}
    compared = bm25_diff = knn_diff = 0
    for rec in cand_records:
        b = base_by_id.get(rec['id'])
        if b is None:
            continue
        compared += 1
        if list(rec['bm25']) != list(b['bm25']):
            bm25_diff += 1
        if list(rec['knn']) != list(b['knn']):
            knn_diff += 1
    return {'comparedCases': compared, 'bm25DiffCases': bm25_diff, 'knnMismatches': knn_diff,
            'skippedDifferential': len(base_by_id) - compared}


def seam_verdict(legs_by_tier: dict[str, dict]) -> dict:
    """接缝自检：只要所有候选组的 BM25 结果都与基准组逐字相同，就说明覆盖没落到请求体，读数不可信。"""
    suspects = [name for name, legs in legs_by_tier.items() if legs['bm25DiffCases'] == 0]
    return {'candidateTiers': len(legs_by_tier), 'tiersWithNoBm25Change': suspects,
            'suspect': bool(legs_by_tier) and len(suspects) == len(legs_by_tier),
            'reason': ('覆盖没落到 BM25 请求体 ⇒ 各档"没差别"是量具坏了，不是权重没用'
                       if legs_by_tier and len(suspects) == len(legs_by_tier) else '')}


async def run_tier(search: Any, cases: list[dict], *, k: int, limit: int | None) -> dict:
    """一组权重 = 一趟真实链路（归一 → 嵌入 → BM25 + kNN → RRF），指标和排序都取自链路本身。

    与 rrf_k_scan 的分工差别：那里是离线换个 k 值再与真链路结果对撞，这里每一组都是真链路，
    所以 `orders` 直接就是链路返回的 top-k，不在这里重算融合。
    """
    t0 = time.monotonic()
    legs = await collect_legs(search, cases, top_k=k, limit=limit)
    rows, slices, records = legs['realRows'], legs['slices'], legs['records']
    if not rows:
        raise SystemExit(f'一档里零条跑成（环境不可用）：{legs["errors"]}')
    return {'records': records, 'orders': legs['realOrders'],
            'overall': _mean(rows), 'byType': aggregate_by(rows, slices),
            'evaluated': len(rows), 'skippedEnv': legs['skipped'], 'errorsSample': legs['errors'],
            'wallSeconds': round(time.monotonic() - t0, 2),
            'perCase': [{'id': c['id'], 'type': c['type'], 'ndcg': c['ndcg'],
                         'precision': c['precision'], 'recall': c['recall'], 'mrr': c['mrr'],
                         'bm25Precision': c['bm25Precision'], 'knnPrecision': c['knnPrecision']}
                        for c in rows]}


async def run(args) -> dict:
    cases = load_cases(Path(args.queries))
    production = list(FACES[PROD_FACE].fields)
    tiers = build_tiers(production)
    names = [n for n in args.tiers if n in tiers] or list(tiers)
    if 'base' not in names:
        names.insert(0, 'base')

    out = {'k': args.k, 'benchIndex': args.bench_index or '(生产索引：阳性对照档)',
           'queriesFile': args.queries, 'productionFields': production,
           'targetSlices': list(args.targets.split(',')), 'tiers': {}, 'tiersRun': names}
    results: dict[str, dict] = {}
    for name in names:
        fields = tiers[name]
        # 每组权重新建一枚 HybridSearch，因此各自持有自己的 QueryCache（`service.py` 里的 `QueryCache`）。
        #    共用一台缓存的话，第二组会命中第一组写进去的召回结果，四组读出来必然逐字相同。
        search, client = build_search(args.es, args.ollama, args.bench_index or None,
                                      top_k=args.k, field_overrides=None if fields is None
                                      else {PROD_FACE: fields})
        try:
            tier = await run_tier(search, cases, k=args.k, limit=args.limit or None)
        finally:
            await client.aclose()
        tier['fields'] = production if fields is None else list(fields)
        tier['isProductionPath'] = fields is None
        tier['rrfK'] = search.rrf_k                  # 与现网同值，本脚本不改融合常数
        results[name] = tier

    base = results['base']
    legs_by_tier = {n: leg_compare(base['records'], t['records']) for n, t in results.items()
                    if n != 'base'}
    seam = seam_verdict(legs_by_tier)
    out['seam'] = seam
    out['legsByTier'] = legs_by_tier
    for name, tier in results.items():
        deltas = slice_deltas(base['byType'], tier['byType'])
        out['tiers'][name] = {
            'fields': tier['fields'], 'isProductionPath': tier['isProductionPath'],
            'rrfK': tier['rrfK'], 'overall': tier['overall'], 'byType': tier['byType'],
            'perCase': tier['perCase'],
            'blast': ({'changedCases': 0, 'changedByType': {}, 'changedSlots': 0, 'setChangedCases': 0}
                      if name == 'base' else blast_radius(base['orders'], tier['orders'],
                                                          {r['id']: r['type'] for r in tier['records']})),
            'legs': ({'comparedCases': len(base['records']), 'bm25DiffCases': 0,
                      'knnMismatches': 0, 'skippedDifferential': 0} if name == 'base'
                     else legs_by_tier[name]),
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
    ap = argparse.ArgumentParser(description="B4-2 商品面 BM25 字段权重扫描（每档走真链路）")
    ap.add_argument("--queries", default="bench/out/queries.json")
    ap.add_argument("--es", default="http://localhost:9200")
    ap.add_argument("--ollama", default="http://127.0.0.1:11434")
    ap.add_argument("--bench-index", default="ai_bench_product_vector")
    ap.add_argument("--k", type=int, default=10, help="交出去的条数（与 bench_eval 同一个口径）")
    ap.add_argument("--tiers", nargs='*', default=list(build_tiers(list(FACES[PROD_FACE].fields))))
    ap.add_argument("--targets", default="longtail",
                    help="逗号分隔的目标切片；其余全部当护栏。跑前声明，⛔ 不许跑完再挑")
    ap.add_argument("--limit", type=int, default=0, help="只评前 N 条（冒烟用；0 = 全量）")
    ap.add_argument("--out", default="bench/out/field_weight_scan.json")
    args = ap.parse_args(argv)

    try:
        report = asyncio.run(run(args))
    except (OSError, ValueError, json.JSONDecodeError, re.error) as e:
        print(f"输入错：{type(e).__name__}: {e}", file=sys.stderr)
        return 2

    Path(args.out).parent.mkdir(parents=True, exist_ok=True)
    Path(args.out).write_text(json.dumps(report, ensure_ascii=False, indent=1), encoding="utf-8")
    print(json.dumps({'productionFields': report['productionFields'], 'seam': report['seam'],
                      'targets': report['targetSlices'],
                      'tiers': {n: {'fields': t['fields'], 'overallNdcg': t['overall']['ndcg'],
                                    'overallPrecision': t['overall']['precision'],
                                    'changedCases': t['blast']['changedCases'],
                                    'setChangedCases': t['blast']['setChangedCases'],
                                    'changedSlots': t['blast']['changedSlots'],
                                    'bm25DiffCases': t['legs']['bm25DiffCases'],
                                    'knnMismatches': t['legs']['knnMismatches'],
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
