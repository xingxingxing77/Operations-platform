"""`jobs/embedding_job.py` —— 商品面向量索引的**增量对齐**（A2.1 的 ⑤-4）。

为什么不监听 `product.change`：那个 exchange 在 Java 侧**不存在**（本轮 `grep` 现证），
商品→ES 的同步自批58 起走的是「异步 HTTP + 失败账表」那条乙案轨道（D53/D54）。
凭空造一套没人发布的拓扑，只会得到一个永远不干的消费者（本仓刚为这件事立过可达性判据）。

所以这里对齐的是**轨道的下游**：`pms`（由既有同步刷新）→ `ai_product_vector`。

🆕 A2.1 的第二张面（faq）：源是 admin 的**内部只读口** `GET /internal/help/faq`（`cms_help` 的可见行，带解析好的类目名）→ 按段切块 → `ai_faq_vector`。为什么源不是 ES：FAQ 没有 `pms` 那样的读模型，而 Python 侧车既没有 DB 驱动、也不该拿库口令。块级增量：一条 FAQ 改一个字只重刷那一块。
一趟 tick 做三件事，且只 embed 真正变了的那些：
  1. 缺的补上（pms 有、向量索引没有）；
  2. 变的刷新（内容指纹 `src_hash` 不同）；
  3. 🔴 多的删掉（向量索引有、pms 没有 = 下架/删除，`importAll` 的 `publish_status=1 and delete_status=0` 闸门把它挤出去了）。
"""

from __future__ import annotations

import argparse
import asyncio
import hashlib
import json
import logging
import time
from dataclasses import dataclass
from typing import Any

import httpx

from app.config import Settings, load_settings
from app.retrieval.embedding import Embedder
from app.retrieval.es_hybrid import INDEX, MAPPING
from app.retrieval.faq_face import FAQ_INDEX, FAQ_MAPPING
from app.retrieval.faq_face import chunk_all as faq_chunk_all
from app.retrieval.faq_face import fetch_faq_rows
from app.retrieval.faq_face import src_hash as faq_src_hash

log = logging.getLogger('embedding_job')


def src_hash(name: str, sub_title: str, keywords: str) -> str:
    return hashlib.sha1(f'{name}\n{sub_title}\n{keywords}'.encode('utf-8')).hexdigest()


@dataclass
class TickResult:
    pms_docs: int = 0
    vector_docs: int = 0
    to_embed: int = 0
    embedded: int = 0
    deleted: int = 0
    unchanged: int = 0
    seconds: float = 0.0
    dry_run: bool = False
    # faq 面（A2.1 的第二张面）：源是 admin 的内部只读口，块级增量与商品面同形
    faq_rows: int = 0
    faq_docs: int = 0
    faq_embedded: int = 0
    faq_deleted: int = 0
    faq_unchanged: int = 0


async def _es_get(client: httpx.AsyncClient, base: str, path: str, body: dict | None = None,
                  method: str = 'POST') -> tuple[int, dict[str, Any]]:
    r = await client.request(method, f'{base}{path}', json=body, timeout=60.0)
    try:
        return r.status_code, r.json()
    except Exception:  # noqa: BLE001
        return r.status_code, {'raw': r.text[:200]}


async def fetch_pms(client: httpx.AsyncClient, es: str, size: int = 100) -> dict[int, dict[str, str]]:
    """商品面源 = `pms` 索引（只含上架未删的 20 来条，远小于 size ⇒ 单页够）。"""
    code, body = await _es_get(client, es, '/pms/_search',
                               {'size': size, '_source': ['id', 'name', 'subTitle', 'keywords'],
                                'query': {'match_all': {}}, 'sort': [{'id': 'asc'}]})
    if code != 200:
        raise RuntimeError(f'读 pms 失败 HTTP {code}：{json.dumps(body, ensure_ascii=False)[:160]}')
    out: dict[int, dict[str, str]] = {}
    for h in body['hits']['hits']:
        s = h.get('_source') or {}
        if s.get('id') is None:
            continue
        out[int(s['id'])] = {'name': s.get('name') or '', 'sub_title': s.get('subTitle') or '',
                             'keywords': s.get('keywords') or ''}
    return out


async def fetch_vector_state(client: httpx.AsyncClient, es: str, index: str) -> dict[int, str]:
    code, body = await _es_get(client, es, f'/{index}/_search',
                              {'size': 1000, 'seq_no_primary_term': False, '_source': ['product_id', 'src_hash'],
                               'query': {'match_all': {}}}, method='POST')
    if code == 404:                       # 索引还没建过 ⇒ 空态，下一段会建
        return {}
    if code != 200:
        raise RuntimeError(f'读 {index} 失败 HTTP {code}：{json.dumps(body, ensure_ascii=False)[:160]}')
    out: dict[int, str] = {}
    for h in body['hits']['hits']:
        s = h.get('_source') or {}
        if s.get('product_id') is not None:
            out[int(s['product_id'])] = s.get('src_hash') or ''
    return out


async def run_tick(settings: Settings, *, dry_run: bool = False, es: str | None = None,
                   ollama: str | None = None, index: str = INDEX) -> TickResult:
    """一趟对齐。返回的计数就是判据要的东西（🔴 只 embed 变化集，不是每次全量重刷）。"""
    t0 = time.monotonic()
    res = TickResult(dry_run=dry_run)
    base_es = es or settings.es_base_url
    base_ollama = ollama or settings.ollama_base_url
    if not base_es or not base_ollama:
        raise RuntimeError('缺 mall.ai.es.base-url 或 mall.ai.es.ollama-base-url ⇒ 对齐作业跑不了')
    async with httpx.AsyncClient(trust_env=False) as client:     # 本机隧道端口，⚠️ 别走系统代理
        pms = await fetch_pms(client, base_es)
        vec = await fetch_vector_state(client, base_es, index)
        res.pms_docs, res.vector_docs = len(pms), len(vec)

        def h(row: dict[str, str]) -> str:
            return src_hash(row['name'], row['sub_title'], row['keywords'])

        need = [pid for pid, f in sorted(pms.items()) if vec.get(pid) != h(f)]
        gone = [pid for pid in sorted(vec) if pid not in pms]
        res.to_embed, res.deleted = len(need), len(gone)
        res.unchanged = len(pms) - len(need)
        if dry_run:
            log.info('DRY-RUN pms=%d vector=%d 待embed=%d 待删=%d 未变=%d',
                     res.pms_docs, res.vector_docs, res.to_embed, res.deleted, res.unchanged)
            res.seconds = round(time.monotonic() - t0, 2)
            return res

        if not vec and need:
            code, body = await _es_get(client, base_es, f'/{index}', MAPPING, method='PUT')
            log.info('建索引 %s -> HTTP %d %s', index, code, str(body)[:80])

        embedder = Embedder(client, base_ollama)
        for pid in need:
            f = pms[pid]
            text = f"{f['name']} {f['sub_title']} {f['keywords']}".strip()
            vector = await embedder.embed(text)
            doc = {'product_id': pid, 'name': f['name'], 'sub_title': f['sub_title'],
                   'keywords': f['keywords'], 'category_name': '', 'publish_status': 1,
                   'delete_status': 0, 'vec': vector,
                   'src_hash': src_hash(f['name'], f['sub_title'], f['keywords'])}
            code, _ = await _es_get(client, base_es, f'/{index}/_doc/{pid}?refresh=true', doc, method='PUT')  # noqa: E501
            if code not in (200, 201):
                raise RuntimeError(f'upsert 商品 {pid} 失败 HTTP {code}')
            res.embedded += 1
        for pid in gone:
            code, _ = await _es_get(client, base_es, f'/{index}/_doc/{pid}?refresh=true', None, method='DELETE')
            if code not in (200, 404):
                raise RuntimeError(f'删除商品 {pid} 失败 HTTP {code}')
    res.seconds = round(time.monotonic() - t0, 2)
    log.info('tick 完成 pms=%d vector=%d embedded=%d deleted=%d unchanged=%d 用时=%ss',
             res.pms_docs, res.vector_docs, res.embedded, res.deleted, res.unchanged, res.seconds)
    return res


async def fetch_faq_state(client: httpx.AsyncClient, es: str, index: str = FAQ_INDEX) -> dict[str, str]:
    """faq 面的向量现状：键是**块级文档 id**（`{faq_id}-{chunk_no}`），值是块指纹。
    ⚠️ 索引不存在回 404 ⇒ 空态（下一段会建索引），与商品面同口径。"""
    code, body = await _es_get(client, es, f'/{index}/_search',
                               {'size': 1000, 'seq_no_primary_term': False, '_source': ['src_hash'],
                                'query': {'match_all': {}}}, method='POST')
    if code == 404:
        return {}
    if code != 200:
        raise RuntimeError(f'读 {index} 失败 HTTP {code}：{json.dumps(body, ensure_ascii=False)[:160]}')
    out: dict[str, str] = {}
    for h in body['hits']['hits']:
        s = h.get('_source') or {}
        out[str(h['_id'])] = s.get('src_hash') or ''
    return out


async def run_faq_tick(settings: Settings, *, dry_run: bool = False, es: str | None = None,
                       ollama: str | None = None, admin_base: str | None = None,
                       index: str = FAQ_INDEX) -> TickResult:
    """faq 面一趟对齐：admin 内部口取全量可见 FAQ → 切块 → 与 `ai_faq_vector` 比差集 → 只 embed 变过的块。

    🔴 与商品面的三处形状差异，都是这一面的性质决定的：
      1. 源是** HTTP 口**（admin `/internal/help/faq`）而不是 ES 读模型 —— 商品面有 `pms` 那份读模型，FAQ 没有；
      2. 文档粒度是**块**（一条 FAQ 切多块）⇒ 文档 id 必须带 `chunk_no`，否则同一条的多块互相覆盖；
      3. 一条 FAQ 改一个字，**只有那一块**重刷（块级指纹），不是整条重刷。
    """
    t0 = time.monotonic()
    res = TickResult(dry_run=dry_run)
    base_es = es or settings.es_base_url
    base_ollama = ollama or settings.ollama_base_url
    base_admin = admin_base or settings.admin_base_url
    if not base_es or not base_ollama:
        raise RuntimeError('缺 mall.ai.es.base-url 或 mall.ai.es.ollama-base-url ⇒ 对齐作业跑不了')
    if not base_admin:
        # 没配源地址 = 这一面没开，⛔ 不是故障：商品面照常跑（与 /retrieval/search 缺配置时的降级同形）
        log.warning('未配 mall.ai.admin.base-url ⇒ faq 面跳过（商品面照常）')
        return res
    async with httpx.AsyncClient(trust_env=False) as client:
        rows = await fetch_faq_rows(client, base_admin, settings.internal_token)
        chunks = faq_chunk_all(rows)
        want = {c['doc_id']: faq_src_hash(c['title'], c['chunk_text']) for c in chunks}
        have = await fetch_faq_state(client, base_es, index)
        res.faq_rows, res.faq_docs = len(rows), len(have)
        need = [c for c in chunks if have.get(c['doc_id']) != want[c['doc_id']]]
        gone = [d for d in sorted(have) if d not in want]
        res.faq_embedded, res.faq_deleted = len(need), len(gone)
        res.faq_unchanged = len(want) - len(need)
        if dry_run:
            log.info('DRY-RUN faq rows=%d chunks=%d vector=%d 待embed=%d 待删=%d 未变=%d',
                     res.faq_rows, len(want), res.faq_docs, res.faq_embedded, res.faq_deleted, res.faq_unchanged)
            res.seconds = round(time.monotonic() - t0, 2)
            return res

        if not have and want:
            code, body = await _es_get(client, base_es, f'/{index}', FAQ_MAPPING, method='PUT')
            log.info('建索引 %s -> HTTP %d %s', index, code, str(body)[:80])

        embedder = Embedder(client, base_ollama)
        for c in need:
            vector = await embedder.embed(c['embed_text'])
            doc = {'faq_id': c['faq_id'], 'chunk_no': c['chunk_no'], 'category': c['category'],
                   'title': c['title'], 'chunk_text': c['chunk_text'], 'vec': vector,
                   'src_hash': want[c['doc_id']]}
            code, _ = await _es_get(client, base_es, f'/{index}/_doc/{c["doc_id"]}?refresh=true', doc, method='PUT')
            if code not in (200, 201):
                raise RuntimeError(f'upsert FAQ 块 {c["doc_id"]} 失败 HTTP {code}')
        for d in gone:
            code, _ = await _es_get(client, base_es, f'/{index}/_doc/{d}?refresh=true', None, method='DELETE')
            if code not in (200, 404):
                raise RuntimeError(f'删除 FAQ 块 {d} 失败 HTTP {code}')
    res.seconds = round(time.monotonic() - t0, 2)
    log.info('faq tick 完成 rows=%d chunks=%d vector=%d embedded=%d deleted=%d unchanged=%d 用时=%ss',
             res.faq_rows, res.faq_unchanged + res.faq_embedded, res.faq_docs, res.faq_embedded,
             res.faq_deleted, res.faq_unchanged, res.seconds)
    return res


async def run_faces(face: str, settings: Settings, *, dry_run: bool = False) -> list[TickResult]:
    """按 `--face` 跑对应的面。两个面**各自独立**：一面抛异常由循环统一兜住，不影响下一趟。"""
    out: list[TickResult] = []
    if face in ('all', 'product'):
        out.append(await run_tick(settings, dry_run=dry_run))
    if face in ('all', 'faq'):
        out.append(await run_faq_tick(settings, dry_run=dry_run))
    return out


async def loop(interval: float, once: bool = False, face: str = 'all') -> None:
    settings = load_settings()
    while True:
        try:
            await run_faces(face, settings)
        except Exception as e:  # noqa: BLE001 单趟失败不许拖死常驻循环
            log.error('tick 失败：%s: %s', type(e).__name__, str(e)[:200])
        if once:
            return
        await asyncio.sleep(interval)


def main() -> int:
    ap = argparse.ArgumentParser(description='向量索引增量对齐（product: pms→ai_product_vector；faq: cms_help→ai_faq_vector）')
    ap.add_argument('--interval', type=float, default=30.0, help='秒。判据⑤-4 要求 ≤60')
    ap.add_argument('--once', action='store_true', help='只跑一趟（测量用）')
    ap.add_argument('--dry-run', action='store_true')
    ap.add_argument('--face', choices=['all', 'product', 'faq'], default='all', help='跑哪张面（默认两张都跑）')
    args = ap.parse_args()
    logging.basicConfig(level=logging.INFO, format='%(asctime)s %(levelname)s %(name)s %(message)s')
    if args.dry_run:
        asyncio.run(run_faces(args.face, load_settings(), dry_run=True))
        return 0
    asyncio.run(loop(args.interval, once=args.once, face=args.face))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
