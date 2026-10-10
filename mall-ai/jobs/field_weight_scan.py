"""B4-2 · 商品面 BM25 **字段权重**扫描 —— 每档都走真链路（与 B4-1 不同族，这一条决定了量具形状）。

🔴 为什么不能像 `rrf_k` 那样离线重算：权重写在 **BM25 请求体**里（`app/retrieval/es_hybrid.py:99-102`
的 `multi_match.fields`，值来自 `service.py:46` 的 `FACES['product'].fields`），
它改变的是**那一路召回哪些文档**，不是融合怎么排两路 ⇒ 每档必须真发一次 ES 查询。
接缝落在 `HybridSearch.bm25_fields()`（评测器传 `field_overrides`，生产装配点不传 ⇒ 线上请求体一字不变）。

机理（读结果时必须带着，否则会把"没动"读成"权重没用"）：`multi_match` 没写 `type` ⇒ ES 缺省
`best_fields` = 各字段里**最高**的那一个（不是相加），且默认 `or` 语义 + `minimum_should_match: 1`。
所以调权重改的是「哪个字段赢」，而 ⛔ 不是「总分变高」。`category_name` 是 `keyword` 型（映射见
`es_hybrid.py:24`）⇒ 它的匹配是**整值相等**，不是分词命中，这一档（`no_category`）量的是它到底有没有在贡献。

两条只属于本量具的失效模式，各配一栏自证：
  1. **覆盖没落到请求体**（接缝写坏了）⇒ 四档读出来逐字相同，看着像"权重无关"（等价变异体假绿）。
     自证 = 每档的 `legs.bm25DiffCases`（与 base 档 BM25 腿不同的条数）全为 0 ⇒ `seam.suspect=true`，
     整份报告只当"没测到"，⛔ 不许当 A/B 读数。
  2. **kNN 那一路被顺手动了**（档位之间还差别的变量）⇒ 自证 = `legs.knnMismatches`：
     kNN 请求体里没有 `fields`（`es_hybrid.py:122-128`），按构造与权重无关 ⇒ 跨档非零就是量具坏了。

口径三条（沿用战役 §7.3 / 批262 / 批269）：
  1. 前后**同一份**查询集（`bench/out/queries.json`，999 条九档），只换一组权重；
  2. 可比的是 `ndcg` 与 `precision`（`recall@10` 被 `k/|池|` 绑住）；
  3. 门槛① = 目标切片相对涨 ≥5% **且**其余任一切片不跌 >2%，`noanswer` 的克制栏另算。
     🔴 目标切片**跑前声明** = `longtail`（九档里 nDCG 最低 = 排序深度缺口最大，批262 的同一把尺；
     ⛔ 不许跑完再挑涨得多的那一档当目标）。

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
from jobs.rrf_k_scan import (  # noqa: E402  🔴 影响面/门槛/切片增减三把尺与 B4-1 **共用同一份实现**
    blast_radius, collect_legs, gate_verdict, leg_union_stats, slice_deltas,
)
from evals.retrieval_metrics import aggregate_by  # noqa: E402

PROD_FACE = 'product'          # 本批只动商品面一组权重（战役 §7.3：一次一个点）

# 🔴 批270 落码之前的商品面权重（`service.py:46` 的原值）。它现在是**候选档**而不是基准档：
#    基准 = `FACES` 那份（扁平），这一档 = 把 boost 加回去 ⇒ 复跑扫描读到的 `pre_batch270` 应当是
#    `longtail` **-12.36%**（本批 +14.11% 的反向，同一把尺同一个查询集）。
#    一手读数见 `.qoder-tmp/b270-full.json` 与 `docs/testing.md` §89。
PRE_BATCH270_FIELDS = ['name^3', 'sub_title^2', 'keywords^2', 'category_name']


def build_tiers(production: list[str]) -> dict[str, list[str] | None]:
    """四档 = `base` + 三条**各只动一个轴**的候选档。

    🔴 `base` 的值是 **None**（不传覆盖 ⇒ 走 `FACES` 那份），这样"基准档 = 现网"是结构性事实，
    ⛔ 不是我抄了一份权重当基准（抄的那份会跟着 `FACES` 漂移而对不上）。
    其余三档里只有 `pre_batch270` 是常量（它必须钉死成历史值，⛔ 不许跟着 `FACES` 走，
    否则落码之后它会变成基准自己），另外两档从 `production` **推导** ⇒ 每档相对基准只差一个可陈述的东西：
      - `pre_batch270`：批270 摘掉的那组 boost（轴 = boost 到底赚没赚到）
      - `name_6`：只把 `name` 的 boost 抬到 6（轴 = 标题独裁，`best_fields` 取最高 ⇒ 更常由标题胜出）
      - `no_category`：去掉 `keyword` 型的 `category_name`（轴 = 整值相等那种命中是不是噪声）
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
    """与基准档逐条对读两路腿（只比**两档都跑成**的那些条）。

    🔴 两栏方向相反、都不许省：`bm25DiffCases` 是接缝的证据（应当 > 0，否则覆盖没落地），
    `knnMismatches` 是不变量（应当 == 0，否则档间还混进了别的变量）。
    条数不等 = 环境类失败在不同档间跳了，单独记 `skippedDifferential`，⛔ 不许静默按交集当全量。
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
    """接缝判定：**所有**候选档的 BM25 腿都与基准档逐字相同 ⇒ 覆盖没落到请求体（等价变异体假绿）。"""
    suspects = [name for name, legs in legs_by_tier.items() if legs['bm25DiffCases'] == 0]
    return {'candidateTiers': len(legs_by_tier), 'tiersWithNoBm25Change': suspects,
            'suspect': bool(legs_by_tier) and len(suspects) == len(legs_by_tier),
            'reason': ('覆盖没落到 BM25 请求体 ⇒ 各档"没差别"是量具坏了，不是权重没用'
                       if legs_by_tier and len(suspects) == len(legs_by_tier) else '')}


async def run_tier(search: Any, cases: list[dict], *, k: int, limit: int | None) -> dict:
    """一档 = 一趟真链路（归一 → 嵌入 → BM25 + kNN → RRF），读数与顺序都取自真链路自己。

    🔴 与 B4-1 的分工差异：那里是"离线换 k + 与真链路对撞"，这里每档**都是**真链路，
    所以 `orders` 直接就是链路交出去的 top-k（⛔ 不需要也不许在这里重算融合）。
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
        # 🔴 每档**新建**一枚 HybridSearch ⇒ 各自的 QueryCache（`service.py:81`）。
        #    共用一台缓存的话第二条档会命中第一条档存进去的腿，四档读出来必然逐字相同。
        search, client = build_search(args.es, args.ollama, args.bench_index or None,
                                      top_k=args.k, field_overrides=None if fields is None
                                      else {PROD_FACE: fields})
        try:
            tier = await run_tier(search, cases, k=args.k, limit=args.limit or None)
        finally:
            await client.aclose()
        tier['fields'] = production if fields is None else list(fields)
        tier['isProductionPath'] = fields is None
        tier['rrfK'] = search.rrf_k                  # 与现网同值（本批不动融合常数）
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
