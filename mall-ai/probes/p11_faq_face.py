"""探针⑧的姊妹篇：`faq` 面（批68 语料 → 按「标题+段落」切块 → bge-m3 → `ai_faq_vector`）。

补两块读数：
  ① 判据⑤-3 的第二张面（`corpus=faq` 召得回）；
  ② 判据⑦-② 的**双向**可证 —— 商品面那轮 k=20 == 语料数 ⇒ BM25 独有方向永远不可证，
     这一面 48 块、k 收到 5，两个方向才都有牙（这是上一轮自己登记的债，本轮还）。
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

from app.retrieval.embedding import Embedder        # noqa: E402
from app.retrieval.es_hybrid import EsHybrid        # noqa: E402
from app.retrieval.fusion import rrf_merge          # noqa: E402

ES = 'http://127.0.0.1:9200'
OLLAMA = 'http://127.0.0.1:11434'
IDX = 'ai_faq_vector'
REPO = Path(__file__).resolve().parents[2]      # 探针从 mall-ai/ 起，但工装产物在仓根的 .qoder-tmp/（路径写死成相对 cwd 会找不到）
ROWS = REPO / '.qoder-tmp/faq-rows.json'
K = 5                       # 🔴 必须小于语料块数，否则「BM25 独有」那一半不可证（商品面那轮的教训）
QUERIES = ['退款要多久到账', '秒杀取消以后还能不能再抢', '发票能不能开', '订单自动取消是怎么一回事',
           '偏远地区包邮吗']

FAQ_MAPPING = {'mappings': {'properties': {
    'faq_id': {'type': 'long'},
    'chunk_no': {'type': 'integer'},
    'category': {'type': 'keyword'},
    'title': {'type': 'text', 'analyzer': 'ik_max_word', 'search_analyzer': 'ik_smart'},
    'chunk_text': {'type': 'text', 'analyzer': 'ik_max_word', 'search_analyzer': 'ik_smart'},
    'vec': {'type': 'dense_vector', 'dims': 1024, 'similarity': 'cosine',
            'index': True, 'index_options': {'type': 'int8_hnsw', 'm': 16, 'ef_construction': 100}},
}}}


def chunk_all(rows) -> list[dict]:
    out = []
    for r in rows:
        paras = [p.strip() for p in r['content'].splitlines() if p.strip()]
        for i, para in enumerate(paras):
            out.append({'faq_id': r['id'], 'chunk_no': i, 'category': r['category'],
                        'title': r['title'], 'chunk_text': para,
                        '_doc': f"{r['id']}-{i}", 'embed_text': f"{r['title']}｜{para}"})
    return out


async def main() -> int:
    r: dict = {}
    rows = json.loads(ROWS.read_text(encoding='utf-8'))
    chunks = chunk_all(rows)
    r['faq_rows'], r['chunks'] = len(rows), len(chunks)
    print(f'FAQ rows={len(rows)} -> chunks={len(chunks)}（按「标题+段落」切，一条 3 段）')

    async with httpx.AsyncClient(trust_env=False) as client:
        emb = Embedder(client, OLLAMA)
        es = EsHybrid(client, ES, index=IDX, rrf_k=60, top_k=K, id_field='faq_id')

        print('pre-clean ->', (await client.request('DELETE', f'{ES}/{IDX}', timeout=30.0)).status_code)
        print('ensure_index ->', await es.ensure_index(FAQ_MAPPING))
        t0 = time.time()
        for c in chunks:
            c['vec'] = await emb.embed(c['embed_text'])
            await es.upsert(hash_of(c), {k: v for k, v in c.items() if k not in ('_doc', 'embed_text')})
        r['embed_seconds'] = round(time.time() - t0, 2)
        r['indexed'] = await es.count()
        print(f'embedded {len(chunks)} chunks in {r["embed_seconds"]} s -> indexed={r["indexed"]}')

        # ---- ① 判据⑤-3：faq 面召得回 + ② 位置确定 ----
        divergence, det = {}, {}
        for q in QUERIES:
            bm = await es.bm25(q, size=K, fields=['title^3', 'chunk_text^2', 'category'], filters=[])
            kv = await es.knn(await emb.embed(q), k=K)
            merged = [d for d, _ in rrf_merge([bm, kv], k=60, top_n=K)]
            again = [d for d, _ in rrf_merge(await run_again(client, emb, es, q), k=60, top_n=K)]
            divergence[q] = {'bm25': len(bm), 'knn': len(kv), 'only_bm25': len(set(bm) - set(kv)),
                             'only_knn': len(set(kv) - set(bm)), 'merged': merged}
            det[q] = merged == again
            print(f'  q={q!r} bm25={len(bm)} knn={len(kv)} 只BM25={len(set(bm)-set(kv))} '
                  f'只kNN={len(set(kv)-set(bm))} merged={merged} 两次相同={merged == again}')
        r['divergence'] = divergence
        r['deterministic'] = det
        r['face_recall_ok'] = all(v['bm25'] >= 1 and v['knn'] >= 1 for v in divergence.values())
        both = [q for q, v in divergence.items() if v['only_knn'] > 0 and v['only_bm25'] > 0]
        r['two_way_divergence_queries'] = both
        print(f'⑤-3 faq 面每条两路都 ≥1 = {r["face_recall_ok"]}')
        print(f'⑦-② 双向都有独有的措辞（只BM25>0 且 只kNN>0）= {both or "本轮没有 ⇒ 仍是单向"}')
        print(f'⑤-2 两次逐位相同（全部措辞）= {all(det.values())}')

        r['drop'] = 'skipped(P_KEEP)' if os.environ.get('P_KEEP') == '1' else await es.drop_index()
        cat = await client.get(f'{ES}/_cat/indices?format=json', timeout=30.0)
        r['indices_after'] = sorted(x['index'] for x in cat.json())
        print(f'CLEANUP drop={r["drop"]} indices -> {r["indices_after"]}')

    (REPO / '.qoder-tmp/p11-faq-face.json').write_text(json.dumps(r, ensure_ascii=False, indent=1), encoding='utf-8')
    print('WROTE', REPO / '.qoder-tmp/p11-faq-face.json')
    return 0


async def run_again(client, emb, es, q):
    bm = await es.bm25(q, size=K, fields=['title^3', 'chunk_text^2', 'category'], filters=[])
    kv = await es.knn(await emb.embed(q), k=K)
    return [bm, kv]


def hash_of(chunk: dict) -> int:
    # `_id` 用 faq_id*100+chunk_no（可复算、可肉眼核对），业务主键 faq_id 自己带在 _source 里
    return chunk['faq_id'] * 100 + chunk['chunk_no']


if __name__ == '__main__':
    sys.exit(asyncio.run(main()))
