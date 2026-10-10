"""批71 真链路探针⑧：bge-m3 + ES `p8_probe_vector`（**探针专用索引**）双路召回 + 客户端 RRF 的一手读数。

🔴 索引名是探针**自己的**（批273 改）：本探针是「DELETE → ensure_index → embed 20 → 跑判据 → drop」的
**破坏性流程** —— 2026-10-10 批273 盲跑时它还在用生产名 `ai_product_vector`，跑完把生产索引**净删掉**了
（恢复 = 跑 `jobs.embedding_job` 的 product 面：`run_tick` 检测空态 → 建索引 + 从 `pms` 重 embed 20 条）。
真链路语义与索引名无关（同一条 归一→BM25+kNN→RRF 链路），⛔ 别再换回生产名。

判据覆盖：⑤-2 排序确定 / ⑤-3 product 面召得回 / ⑦-① num_candidates 单调 / ⑦-② 两路真不同路（阳性对照）
         + 归一缓存端到端（同义两条措辞只算一次 embed）。
"""
from __future__ import annotations

import asyncio
import json
import os
import sys
import time
from pathlib import Path

import httpx

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from app.retrieval.cache import QueryCache                     # noqa: E402
from app.retrieval.embedding import Embedder                   # noqa: E402
from app.retrieval.es_hybrid import EsHybrid                   # noqa: E402
from app.retrieval.fusion import rrf_merge                     # noqa: E402
from app.retrieval.normalize import normalize_query            # noqa: E402
from app.retrieval.service import FACES                        # noqa: E402  批270：权重单一来源

ES = 'http://127.0.0.1:9200'
OLLAMA = 'http://127.0.0.1:11434'
LEXICON = {'蓝牙耳机': '耳机', '耳麦': '耳机', '耳机': '耳机', '移动电话': '手机', '手机': '手机'}
OUT = Path('.qoder-tmp/p8-hybrid-real.json')
#: 🔴 探针专用索引（批273）：破坏性流程（删/建/灌/删）只许碰这一个名字，⛔ 不是 `ai_product_vector`。
INDEX = 'p8_probe_vector'


async def main() -> int:
    r: dict = {}
    async with httpx.AsyncClient(trust_env=False) as client:   # 见 main.py 同处注释：系统代理会劫持本机隧道端口
        emb = Embedder(client, OLLAMA)
        es = EsHybrid(client, ES, index=INDEX, rrf_k=60, top_k=20)

        # --- 1. 取商品源（ES `pms`，不依赖任何 Java 服务）---
        resp = await client.post(f'{ES}/pms/_search',
                                 json={'size': 100, '_source': ['id', 'name', 'subTitle', 'keywords'],
                                       'query': {'match_all': {}}}, timeout=60.0)
        hits = resp.json()['hits']['hits']
        products = [{'product_id': int(h['_source']['id']),
                     'name': h['_source'].get('name') or '',
                     'sub_title': h['_source'].get('subTitle') or '',
                     'keywords': h['_source'].get('keywords') or '',
                     'publish_status': 1, 'delete_status': 0} for h in hits]
        r['source_products'] = len(products)
        r['sample_fields'] = sorted(hits[0]['_source'].keys()) if hits else []
        print(f'PMS source docs={len(products)} fields={r["sample_fields"]}')

        # --- 2. 建索引（幂等）+ embed + upsert ---
        pre = await client.request('DELETE', f'{ES}/{INDEX}', timeout=30.0)
        code = pre.status_code
        print(f'pre-clean DELETE {INDEX} -> {code} (200=删掉了上一轮的、404=本来就没有)')
        print('ensure_index ->', await es.ensure_index())
        t0 = time.time()
        dims = None
        for p in products:
            text = f"{p['name']} {p['sub_title']} {p['keywords']}".strip()
            vec = await emb.embed(text)
            dims = len(vec)
            p['vec'] = vec
            p['category_name'] = ''
            await es.upsert(p['product_id'], p)
        r['embed_seconds'] = round(time.time() - t0, 2)
        r['embed_dims'] = dims
        r['indexed_docs'] = await es.count()
        print(f'embedded {len(products)} docs dims={dims} in {r["embed_seconds"]} s -> indexed={r["indexed_docs"]}')

        # --- 3. 判据⑤-3 + ⑤-2：product 面召得回 + 两次逐位相同 ---
        async def hybrid(query_text: str, k: int = 20):
            q = normalize_query(query_text, LEXICON)
            bm = await es.bm25(q.text or query_text, size=k, fields=FACES['product'].fields)
            kv = await es.knn(await emb.embed(query_text), k=k)
            return q, bm, kv, [d for d, _ in rrf_merge([bm, kv], k=es.rrf_k, top_n=k)]

        q1, bm1, kv1, merged1 = await hybrid('500 以内的蓝牙耳机')
        _, bm2, kv2, merged2 = await hybrid('500 以内的蓝牙耳机')
        r['j5_3_bm25_hits'] = len(bm1)
        r['j5_3_knn_hits'] = len(kv1)
        r['j5_3_merged'] = merged1
        r['j5_2_identical_across_two_calls'] = merged1 == merged2
        r['j5_2_rrf_k'] = es.rrf_k
        print(f'J5-3 bm25={len(bm1)} knn={len(kv1)} merged={len(merged1)}  (corpus=product 召得回)')
        print(f'J5-2 两次 top-{len(merged1)} 序列逐位相同 = {r["j5_2_identical_across_two_calls"]} | rrf_k={es.rrf_k}（从配置读并打日志）')

        # --- 4. 判据⑦-①：num_candidates 单调（允许变多、不许变少）---
        vec_q = await emb.embed('无线降噪耳机')
        small = set(await es.knn(vec_q, k=5, num_candidates=50))
        large = set(await es.knn(vec_q, k=5, num_candidates=500))
        r['j7_1_small'] = sorted(small)
        r['j7_1_large'] = sorted(large)
        r['j7_1_monotonic'] = small.issubset(large)
        print(f'J7-1 nc=50 -> {sorted(small)} | nc=500 -> {sorted(large)} | 单调（小集 ⊆ 大集）= {r["j7_1_monotonic"]}')

        # --- 5. 判据⑦-②：两路必须真不同路（阳性对照：各有一路独有的命中）---
        diverged = {}
        for probe_q in ('跑步时戴的防水耳机', '送长辈的大屏手机', '办公用降噪设备', '夏天轻薄透气', '学生党平价耳机'):
            bm = await es.bm25(normalize_query(probe_q, LEXICON).text or probe_q, size=20,
                               fields=FACES['product'].fields)
            kv = await es.knn(await emb.embed(probe_q), k=20)
            only_bm, only_knn = set(bm) - set(kv), set(kv) - set(bm)
            diverged[probe_q] = {'bm25': len(bm), 'knn': len(kv),
                                 'only_bm25': len(only_bm), 'only_knn': len(only_knn),
                                 'same_order': bm == kv}
            print(f'J7-2 "{probe_q}" bm25={len(bm)} knn={len(kv)} 只BM25有={len(only_bm)} 只kNN有={len(only_knn)} 两路逐位相同={bm == kv}')
        r['j7_2_divergence'] = diverged
        r['j7_2_two_paths_really_differ'] = any(v['only_knn'] > 0 and v['bm25'] > 0 for v in diverged.values())
        print(f'J7-2 存在"kNN 召到而 BM25 召不到、且 BM25 那路非空"的措辞 = {r["j7_2_two_paths_really_differ"]}')

        # --- 6. 归一缓存端到端：同义两条措辞只算一次 embed ---
        cache: QueryCache = QueryCache()
        embed_calls = []
        real_embed = emb.embed

        async def counting_embed(text):
            embed_calls.append(text)
            return await real_embed(text)

        async def run(query_text):
            key = normalize_query(query_text, LEXICON).cache_key()

            async def fill():
                bm = await es.bm25(normalize_query(query_text, LEXICON).text or query_text, size=20,
                                   fields=FACES['product'].fields)
                kv = await es.knn(await counting_embed(query_text), k=20)
                return [d for d, _ in rrf_merge([bm, kv], k=es.rrf_k, top_n=20)]
            return await cache.aget_or_fill(key, fill)

        a = await run('500 以内的蓝牙耳机')
        b = await run('≤五百的耳麦')
        r['cache_end_to_end'] = {'same_result': a == b, 'fills': len(embed_calls),
                                 'hits': cache.hits, 'misses': cache.misses, 'entries': len(cache)}
        print(f'CACHE 同义两条措辞：结果相同={a == b} embed 只算 {len(embed_calls)} 次 '
              f'hits={cache.hits} misses={cache.misses} entries={len(cache)}')

        # --- 7. 收口：删掉本探针建的索引（不留在共享 ES 上）；P_KEEP=1 时留给 in-situ 用，用完必须手工删并回读 ---
        r['cleanup_drop_http'] = 'skipped(P_KEEP)' if os.environ.get('P_KEEP') == '1' else await es.drop_index()
        cat = await client.get(f'{ES}/_cat/indices?format=json', timeout=30.0)
        r['indices_after_cleanup'] = sorted(x['index'] for x in cat.json())
        print(f'CLEANUP drop={r["cleanup_drop_http"]} indices -> {r["indices_after_cleanup"]}')

    OUT.write_text(json.dumps(r, ensure_ascii=False, indent=1), encoding='utf-8')
    print('WROTE', OUT)
    return 0


if __name__ == '__main__':
    sys.exit(asyncio.run(main()))
