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
from app.retrieval.comment_face import COMMENT_INDEX, COMMENT_MAPPING
from app.retrieval.comment_face import chunk_all as comment_chunk_all
from app.retrieval.comment_face import fetch_comment_rows

log = logging.getLogger('embedding_job')


def src_hash(name: str, sub_title: str, keywords: str, category_name: str) -> str:
    """源文档指纹。🔴 **四段**（2026-10-12 RAG5 起）：`category_name` 也进指纹。

    为什么非要进：这个指纹是"这条文档要不要重写"的唯一闸门，而 `category_name` **是落进向量索引的字段之一**
    （商品面 BM25 的 `fields` 里有它，见 `service.FACES`）。⚠️ 它**不进嵌入文本**（向量只由 name/sub_title/keywords 决定，
    见 `need_texts`）—— 所以"只改类目"这件事，既不进向量、又不在指纹里的话，d 文档会**永远停在旧值上**。
    ⛔ 三处调用点必须同改（本文件两处 + `jobs/bench_load.py`）。
    """
    return hashlib.sha1(f'{name}\n{sub_title}\n{keywords}\n{category_name}'.encode('utf-8')).hexdigest()


@dataclass
class TickResult:
    pms_docs: int = 0
    vector_docs: int = 0
    to_embed: int = 0
    embedded: int = 0
    deleted: int = 0
    unchanged: int = 0
    # 就地补齐的卡片渲染字段条数（`price`/`pic`，不重算向量）
    payload_filled: int = 0
    seconds: float = 0.0
    dry_run: bool = False
    # faq 面（A2.1 的第二张面）：源是 admin 的内部只读口，块级增量与商品面同形
    faq_rows: int = 0
    faq_docs: int = 0
    faq_embedded: int = 0
    faq_deleted: int = 0
    faq_unchanged: int = 0
    # comment 面（A2.1 第三张面）
    comment_rows: int = 0
    comment_docs: int = 0
    comment_embedded: int = 0
    comment_deleted: int = 0
    comment_unchanged: int = 0


async def _es_get(client: httpx.AsyncClient, base: str, path: str, body: dict | None = None,
                  method: str = 'POST') -> tuple[int, dict[str, Any]]:
    r = await client.request(method, f'{base}{path}', json=body, timeout=60.0)
    try:
        return r.status_code, r.json()
    except Exception:  # noqa: BLE001
        return r.status_code, {'raw': r.text[:200]}


#: 单页拉取条数。判据用 monkeypatch 把它压小来逼出分页路径（假 ES 会照 `search_after` 游标切片）。
_SEARCH_PAGE = 500
#: 写入分片：一次 `_bulk` 最多几条（与 `jobs/bench_load.py` 的 `bulk_chunk` 同档）。
_BULK_CHUNK = 1000
#: 块级面（faq / comment）的游标键：doc_id 是 `{行id}-{块号}` 字符串，字典序 ≠ 数值序，⛔ 不能拿它当 sort。
FAQ_SORT = [{'faq_id': 'asc'}, {'chunk_no': 'asc'}]
COMMENT_SORT = [{'comment_id': 'asc'}, {'chunk_no': 'asc'}]


async def _bulk_write(client: httpx.AsyncClient, es: str, index: str,
                      ops: list[tuple[str, str, dict | None]]) -> int:
    """一次 `_bulk` 写完 `ops`（`('put', doc_id, doc)` / `('delete', doc_id, None)`），返回条数。

    🔴 批274 / B3b：写入段从**逐条 `PUT ?refresh=true`** 换成 `_bulk`（+调用方在写完后显式
    `_refresh` 一次）。三档真 ES 实测（1000 条）：逐条 **51.9 doc/s** vs `_bulk` **2193/2270 doc/s**，
    写后显式 refresh 的**可见性延迟 16 ms**（与逐条档 10 ms 同量级）⇒ ⑤-4「≤60 秒可见」口径不受影响。

    🔴 语义与 embed 档的「批量失败 ⇒ 一条不写」**不同（⛔ 别混）**：`_bulk` 是**部分成功** ——
    `errors=true` 时前几条可能已写入。处置 = fail-loud 抛出（带上前几条失败原因）；已写的不回滚，
    失败的那些因 `src_hash` 未对上会在**下个 tick** 被重刷（自愈），⛔ 不假装原子。
    """
    lines: list[str] = []
    for op, doc_id, doc in ops:
        if op == 'delete':
            lines.append(json.dumps({'delete': {'_index': index, '_id': doc_id}}))
        else:
            lines.append(json.dumps({'index': {'_index': index, '_id': doc_id}}, ensure_ascii=False))
            lines.append(json.dumps(doc, ensure_ascii=False))
    payload = ('\n'.join(lines) + '\n').encode('utf-8')
    resp = await client.request('POST', f'{es}/_bulk', content=payload,
                                headers={'Content-Type': 'application/x-ndjson'}, timeout=180.0)
    try:
        body = resp.json()
    except Exception as e:  # noqa: BLE001
        raise RuntimeError(f'_bulk 响应不是 JSON（HTTP {resp.status_code}）：{resp.text[:200]}') from e
    if resp.status_code >= 400:
        raise RuntimeError(f'_bulk 失败 HTTP {resp.status_code}：{str(body)[:200]}')
    if body.get('errors'):
        bad = [item for item in (body.get('items') or []) if list(item.values())[0].get('error')][:3]
        raise RuntimeError(f'_bulk 有失败条目：{json.dumps(bad, ensure_ascii=False)[:300]}')
    return len(body.get('items') or [])


async def _search_all(client: httpx.AsyncClient, es: str, index: str, body: dict,
                      page_size: int | None = None) -> tuple[int, list[dict[str, Any]]]:
    """分页拉全量（**`search_after` 游标**循环）。返回 `(第一页 HTTP 码, 全部 hits)`；非 200 时 hits 是半成品。

    🔴 为什么必须分页（批116 修）：单页写法在语料超过一页时被**静默截断** —— 对商品面这不是
    "少读几条"，而是把下一页才存在的有效行当成"已下架"，把它们的向量**真删**（`gone` 那支）。
    🔴 为什么从 `from/size` 换成 `search_after`（批272 / B5）：`from/size` 顶在
    `index.max_result_window`（默认 1 万条）上 —— 超了只能抛（批116 的 fail-loud 保住了"不截断"，
    但天花板本身还在，§7.2 结构约束 2）。`search_after` 没有窗口概念 ⇒ 十万条也只是多翻几页。

    🔴 search_after 的三条不变量（失效全是**静默**的：少拉几条 ⇒ `gone` 支把还活着的向量真删）：
      1. **sort 必传**（本函数当场拒收）：游标按 sort 值定位，没有 sort 就没有游标；
      2. 各调用点的 sort 必须是该面的**唯一业务键**（`pms.id` / `product_id` / `[faq_id, chunk_no]` /
         `[comment_id, chunk_no]`）—— sort 键有并列值时 search_after 会跳条/重条；
      3. **游标不许停滞**（新页末条 sort == 上一页末条 ⇒ 报错）：并列键或后端没按 sort 排的症状，
         不拦就是死循环。
    """
    page_size = page_size or _SEARCH_PAGE
    if not body.get('sort'):
        raise RuntimeError(f'{index} 的 _search_all 必须带显式 sort（search_after 的游标按它取值）')
    hits: list[dict[str, Any]] = []
    cursor: list[Any] | None = None
    while True:
        page_body = {**body, 'size': page_size}
        if cursor is not None:
            page_body['search_after'] = cursor
        code, got = await _es_get(client, es, f'/{index}/_search', page_body, method='POST')
        if code != 200:
            return code, hits
        page = ((got.get('hits') or {}).get('hits')) or []
        hits.extend(page)
        if len(page) < page_size:
            return code, hits
        last_sort = page[-1].get('sort')
        if not last_sort:
            raise RuntimeError(f'{index} 满页但末条没有 sort 值 ⇒ 游标拿不到（sort 是否真发进请求体了）')
        if last_sort == cursor:
            raise RuntimeError(f'{index} 游标停滞（{last_sort}）⇒ sort 键有并列或后端没排序，继续翻会死循环')
        cursor = last_sort


async def fetch_pms(client: httpx.AsyncClient, es: str, size: int | None = None) -> dict[int, dict[str, str]]:
    """商品面源 = `pms` 索引。🔴 分页拉全量：单页的旧写法在语料超过一页时，会把**下一页才有的商品**
    当成"下架"删掉它们的有效向量（真删，批116 修）。
    sort = `id`（该面唯一业务键：批272 只读现证 cardinality(id) == `_count`；并列键会让 search_after 跳条）。"""
    code, hits = await _search_all(client, es, 'pms',
                                   {'_source': ['id', 'name', 'subTitle', 'keywords', 'price', 'pic',
                                                # 🔴 RAG5：类目名**必须一起取**（`pms` 里是 camelCase `productCategoryName`，
                                   #    向量索引那边叫 `category_name`）。漏了它 ⇒ 生产向量索引该字段恒空、
                                   #    商品面那条 BM25 字段永不参与匹配（2026-10-12 真索引复评现证的缺陷）
                                                'productCategoryName'],
                                    'query': {'match_all': {}}, 'sort': [{'id': 'asc'}]},
                                   page_size=size)
    if code != 200:
        raise RuntimeError(f'读 pms 失败 HTTP {code}（已读 {len(hits)} 条）')
    out: dict[int, dict[str, Any]] = {}
    for h in hits:
        s = h.get('_source') or {}
        if s.get('id') is None:
            continue
        out[int(s['id'])] = {'name': s.get('name') or '', 'sub_title': s.get('subTitle') or '',
                             'keywords': s.get('keywords') or '',
                             'category_name': s.get('productCategoryName') or '',
                             # 🔴 卡片渲染字段：随文档一起落，A4 就不用回源 `/product/detail` 了
                             'price': s.get('price'), 'pic': s.get('pic') or ''}
    return out


async def fetch_vector_state(client: httpx.AsyncClient, es: str, index: str) -> dict[int, str]:
    code, hits = await _search_all(client, es, index,
                                   {'seq_no_primary_term': False, '_source': ['product_id', 'src_hash'],
                                    'query': {'match_all': {}}, 'sort': [{'product_id': 'asc'}]})
    if code == 404:                       # 索引还没建过 ⇒ 空态，下一段会建
        return {}
    if code != 200:
        raise RuntimeError(f'读 {index} 失败 HTTP {code}（已读 {len(hits)} 条）')
    out: dict[int, str] = {}
    for h in hits:
        s = h.get('_source') or {}
        if s.get('product_id') is not None:
            out[int(s['product_id'])] = s.get('src_hash') or ''
    return out


async def fetch_vector_payload(client: httpx.AsyncClient, es: str, index: str) -> dict[int, dict]:
    """向量索引里**已有的卡片渲染字段**（`price`/`pic`）。用来做「就地补 payload」：
    这两个字段不进 `src_hash` ⇒ 存量文档不会被 `need` 挑中重新 embed，得单独 `_update` 一次（⛔ 不重算向量）。"""
    code, hits = await _search_all(client, es, index,
                                   {'seq_no_primary_term': False, '_source': ['product_id', 'price', 'pic'],
                                    'query': {'match_all': {}}, 'sort': [{'product_id': 'asc'}]})
    if code == 404:
        return {}
    if code != 200:
        raise RuntimeError(f'读 {index} payload 失败 HTTP {code}（已读 {len(hits)} 条）')
    out: dict[int, dict] = {}
    for h in hits:
        s = h.get('_source') or {}
        if s.get('product_id') is not None:
            out[int(s['product_id'])] = {'price': s.get('price'), 'pic': s.get('pic')}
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
            return src_hash(row['name'], row['sub_title'], row['keywords'], row['category_name'])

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

        # 卡片渲染字段的就地补齐（只 `_update` 这两个字段，⛔ 不动向量 —— 所以不花 embed 的钱）
        have_payload = await fetch_vector_payload(client, base_es, index)
        for pid in sorted(pms):
            if pid not in vec:
                continue
            cur, want = have_payload.get(pid) or {}, pms[pid]
            if cur.get('price') == want.get('price') and (cur.get('pic') or '') == (want.get('pic') or ''):
                continue
            code, body = await _es_get(client, base_es, f'/{index}/_update/{pid}?refresh=true',
                                       {'doc': {'price': want.get('price'), 'pic': want.get('pic') or ''}},
                                       method='POST')
            if code not in (200, 201):
                raise RuntimeError(f'补 payload 商品 {pid} 失败 HTTP {code}：{json.dumps(body, ensure_ascii=False)[:120]}')
            res.payload_filled += 1

        embedder = Embedder(client, base_ollama)
        # 🔴 批268 嵌入改批量（一次 /api/embed 一片，`embed_many` 保证返回与入参逐位对应）；
        # 🔴 批274 / B3b 写入段也从逐条 `PUT ?refresh=true` 换成 `_bulk`（写后显式 refresh 一次）：
        #    真 ES 三档实测（1000 条）51.9 → 2193/2270 doc/s，写后 refresh 的可见性延迟 16 ms
        #    （与逐条档 10 ms 同量级）⇒ 判据⑤-4「≤60 秒可见」不受影响。
        need_texts = [f"{pms[pid]['name']} {pms[pid]['sub_title']} {pms[pid]['keywords']}".strip()
                      for pid in need]
        vectors = await embedder.embed_many(need_texts)
        ops: list[tuple[str, str, dict | None]] = []
        for pid, vector in zip(need, vectors):
            f = pms[pid]
            doc = {'product_id': pid, 'name': f['name'], 'sub_title': f['sub_title'],
                   'keywords': f['keywords'], 'category_name': f['category_name'], 'publish_status': 1,
                   'delete_status': 0, 'vec': vector,
                   'price': f.get('price'), 'pic': f.get('pic') or '',
                   'src_hash': src_hash(f['name'], f['sub_title'], f['keywords'], f['category_name'])}
            ops.append(('put', str(pid), doc))
        ops.extend(('delete', str(pid), None) for pid in gone)
        for start in range(0, len(ops), _BULK_CHUNK):
            await _bulk_write(client, base_es, index, ops[start:start + _BULK_CHUNK])
        if ops:
            await _es_get(client, base_es, f'/{index}/_refresh', None, method='POST')
        res.embedded += len(need)
    res.seconds = round(time.monotonic() - t0, 2)
    log.info('tick 完成 pms=%d vector=%d embedded=%d deleted=%d unchanged=%d payload=%d 用时=%ss',
             res.pms_docs, res.vector_docs, res.embedded, res.deleted, res.unchanged,
             res.payload_filled, res.seconds)
    return res


async def fetch_chunk_state(client: httpx.AsyncClient, es: str, index: str,
                            *, sort: list[dict[str, str]]) -> dict[str, str]:
    """**块级**面的向量现状：键 = 文档 id（`{行 id}-{块号}`），值 = 块指纹。
    faq / comment 两面共用（它们只差索引名与源）。⚠️ 索引不存在回 404 ⇒ 空态（下一段会建索引）。
    🔴 分页拉全量（批116 修）：comment 面一条评价一块，语料过千时单页会漏读 ⇒ `gone` 误判。
    `sort` 由调用方给（两面键名不同：`FAQ_SORT` / `COMMENT_SORT`）—— search_after 的游标按它取值。"""
    code, hits = await _search_all(client, es, index,
                                   {'seq_no_primary_term': False, '_source': ['src_hash'],
                                    'query': {'match_all': {}}, 'sort': sort})
    if code == 404:
        return {}
    if code != 200:
        raise RuntimeError(f'读 {index} 失败 HTTP {code}（已读 {len(hits)} 条）')
    return {str(h['_id']): ((h.get('_source') or {}).get('src_hash') or '') for h in hits}


async def align_chunks(client: httpx.AsyncClient, es: str, ollama: str, index: str, mapping: dict,
                       chunks: list[dict], *, sort: list[dict[str, str]]) -> tuple[int, int, int, int]:
    """把 `chunks`（每条带 `doc_id` / `src_hash` / `doc` / `embed_text`）对齐到 `index`。

    返回 `(vector_docs_before, embedded, deleted, unchanged)`。
    🔴 只 embed **变过的**：`have.get(doc_id) != src_hash` 才算要刷；多出来的删掉。
    faq 与 comment 两面共用这一份 —— 三张面里已经有两张是"块级 + HTTP 源"，再抄一遍就是给漂开留位置。
    `sort` = 该面拉全量的游标键（`FAQ_SORT` / `COMMENT_SORT`），原样透传给 `fetch_chunk_state`。
    """
    have = await fetch_chunk_state(client, es, index, sort=sort)
    want = {c['doc_id']: c['src_hash'] for c in chunks}
    need = [c for c in chunks if have.get(c['doc_id']) != want[c['doc_id']]]
    gone = [d for d in sorted(have) if d not in want]
    if not have and want:
        code, body = await _es_get(client, es, f'/{index}', mapping, method='PUT')
        log.info('建索引 %s -> HTTP %d %s', index, code, str(body)[:80])
    embedder = Embedder(client, ollama)
    # 批268：与商品面同一条批量档；批274 / B3b 写入段与商品面同改 `_bulk`（`align_chunks` 是 faq / comment 两面共用的对齐核心）。
    vectors = await embedder.embed_many([c['embed_text'] for c in need])
    ops: list[tuple[str, str, dict | None]] = []
    for c, vector in zip(need, vectors):
        doc = dict(c['doc'])
        doc['vec'] = vector
        doc['src_hash'] = c['src_hash']
        ops.append(('put', c['doc_id'], doc))
    ops.extend(('delete', d, None) for d in gone)
    for start in range(0, len(ops), _BULK_CHUNK):
        await _bulk_write(client, es, index, ops[start:start + _BULK_CHUNK])
    if ops:
        await _es_get(client, es, f'/{index}/_refresh', None, method='POST')
    return len(have), len(need), len(gone), len(want) - len(need)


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
        chunks = _faq_chunks(rows)
        if dry_run:
            have = await fetch_chunk_state(client, base_es, index, sort=FAQ_SORT)
            faq_chunk_ids = {c['doc_id'] for c in chunks}  # 批346：集合提到循环外 —— 内联会让"待删"成了 have×chunks 的 O(n²)
            res.faq_rows, res.faq_docs = len(rows), len(have)
            res.faq_embedded = sum(1 for c in chunks if have.get(c['doc_id']) != c['src_hash'])
            res.faq_deleted = sum(1 for d in have if d not in faq_chunk_ids)
            res.faq_unchanged = len(chunks) - res.faq_embedded
            log.info('DRY-RUN faq rows=%d chunks=%d vector=%d 待embed=%d 待删=%d 未变=%d',
                     res.faq_rows, len(chunks), res.faq_docs, res.faq_embedded, res.faq_deleted, res.faq_unchanged)
            res.seconds = round(time.monotonic() - t0, 2)
            return res
        before, embedded, deleted, unchanged = await align_chunks(client, base_es, base_ollama, index,
                                                                  FAQ_MAPPING, chunks, sort=FAQ_SORT)
        res.faq_rows, res.faq_docs = len(rows), before
    res.faq_embedded, res.faq_deleted, res.faq_unchanged = embedded, deleted, unchanged
    res.seconds = round(time.monotonic() - t0, 2)
    log.info('faq tick 完成 rows=%d chunks=%d vector=%d embedded=%d deleted=%d unchanged=%d 用时=%ss',
             res.faq_rows, res.faq_unchanged + res.faq_embedded, res.faq_docs, res.faq_embedded,
             res.faq_deleted, res.faq_unchanged, res.seconds)
    return res


def _faq_chunks(rows: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """把 faq 的源行折成对齐核心要的形状（`doc` 是要写进 ES 的字段，`embed_text` 是喂模型的文本）。"""
    return [{'doc_id': c['doc_id'], 'src_hash': faq_src_hash(c['title'], c['chunk_text']),
             'embed_text': c['embed_text'],
             'doc': {'faq_id': c['faq_id'], 'chunk_no': c['chunk_no'], 'category': c['category'],
                     'title': c['title'], 'chunk_text': c['chunk_text']}}
            for c in faq_chunk_all(rows)]


def _comment_chunks(rows: list[dict[str, Any]]) -> list[dict[str, Any]]:
    return [{'doc_id': c['doc_id'], 'src_hash': c['src_hash'], 'embed_text': c['embed_text'],
             'doc': {'comment_id': c['comment_id'], 'chunk_no': c['chunk_no'],
                     'product_id': c['product_id'], 'product_name': c['product_name'],
                     'content': c['content'], 'star': c['star']}}
            for c in comment_chunk_all(rows)]


async def run_comment_tick(settings: Settings, *, dry_run: bool = False, es: str | None = None,
                           ollama: str | None = None, portal_base: str | None = None,
                           index: str = COMMENT_INDEX) -> TickResult:
    """comment 面一趟对齐：portal 内部口取全量可见评价 → 一条一块 → 与 `ai_comment_vector` 比差集。

    与 faq 面同形（源是服务间 HTTP 口、块级增量共用 `align_chunks`），差别只在**切块口径**：
    一条评价一块（正文短，拆段反而把一句话切碎）。
    """
    t0 = time.monotonic()
    res = TickResult(dry_run=dry_run)
    base_es = es or settings.es_base_url
    base_ollama = ollama or settings.ollama_base_url
    base_portal = portal_base or settings.portal_base_url
    if not base_es or not base_ollama:
        raise RuntimeError('缺 mall.ai.es.base-url 或 mall.ai.es.ollama-base-url ⇒ 对齐作业跑不了')
    async with httpx.AsyncClient(trust_env=False) as client:
        rows = await fetch_comment_rows(client, base_portal, settings.internal_token)
        chunks = _comment_chunks(rows)
        if dry_run:
            have = await fetch_chunk_state(client, base_es, index, sort=COMMENT_SORT)
            comment_chunk_ids = {c['doc_id'] for c in chunks}  # 批346：同上，hoist 出 O(n²)
            res.comment_rows, res.comment_docs = len(rows), len(have)
            res.comment_embedded = sum(1 for c in chunks if have.get(c['doc_id']) != c['src_hash'])
            res.comment_deleted = sum(1 for d in have if d not in comment_chunk_ids)
            res.comment_unchanged = len(chunks) - res.comment_embedded
            log.info('DRY-RUN comment rows=%d chunks=%d vector=%d 待embed=%d 待删=%d 未变=%d',
                     res.comment_rows, len(chunks), res.comment_docs, res.comment_embedded,
                     res.comment_deleted, res.comment_unchanged)
            res.seconds = round(time.monotonic() - t0, 2)
            return res
        before, embedded, deleted, unchanged = await align_chunks(client, base_es, base_ollama, index,
                                                                  COMMENT_MAPPING, chunks, sort=COMMENT_SORT)
    res.comment_rows, res.comment_docs = len(rows), before
    res.comment_embedded, res.comment_deleted, res.comment_unchanged = embedded, deleted, unchanged
    res.seconds = round(time.monotonic() - t0, 2)
    log.info('comment tick 完成 rows=%d chunks=%d vector=%d embedded=%d deleted=%d unchanged=%d 用时=%ss',
             res.comment_rows, res.comment_unchanged + res.comment_embedded, res.comment_docs,
             res.comment_embedded, res.comment_deleted, res.comment_unchanged, res.seconds)
    return res


async def run_faces(face: str, settings: Settings, *, dry_run: bool = False,
                     tolerate_failures: bool = False) -> list[TickResult]:
    """按 `--face` 跑对应的面。

    🔴 **一面失败不许饿死后面的面**（2026-09-29 现场抓到）：原先三面串行且不各自兜错，
    于是 `faq` 面配错/连不上（例如 admin 没起）时它会每趟都抛，而排在它**后面**的 `comment` 面
    **永远轮不到** —— 一张面坏掉把另一张面静默拖停，这种故障从日志上看只是另一条"某面失败"，很难归因。

    `tolerate_failures`：常驻循环传 True（坏一面照常跑其余面，与本文件"单趟失败不许拖死循环"同口径）；
    一次性的测量/干跑传 False ⇒ **失败要看得见**（CLI 非零退出），别把"没跑成"当成"跑过了"。
    """
    out: list[TickResult] = []
    for name, fn in (('product', run_tick), ('faq', run_faq_tick), ('comment', run_comment_tick)):
        if face not in ('all', name):
            continue
        try:
            out.append(await fn(settings, dry_run=dry_run))
        except Exception as e:  # noqa: BLE001 —— 见上：一面坏不拖其余面
            if not tolerate_failures:
                raise
            log.error('%s 面这一趟失败：%s: %s', name, type(e).__name__, str(e)[:200])
    return out


async def loop(interval: float, once: bool = False, face: str = 'all') -> None:
    settings = load_settings()
    while True:
        try:
            await run_faces(face, settings, tolerate_failures=True)
        except Exception as e:  # noqa: BLE001 单趟失败不许拖死常驻循环
            log.error('tick 失败：%s: %s', type(e).__name__, str(e)[:200])
        if once:
            return
        await asyncio.sleep(interval)


def main() -> int:
    ap = argparse.ArgumentParser(
        description='向量索引增量对齐（product: pms→ai_product_vector；faq: cms_help→ai_faq_vector；'
                    'comment: pms_comment→ai_comment_vector）')
    ap.add_argument('--interval', type=float, default=30.0, help='秒。判据⑤-4 要求 ≤60')
    ap.add_argument('--once', action='store_true', help='只跑一趟（测量用）')
    ap.add_argument('--dry-run', action='store_true')
    ap.add_argument('--face', choices=['all', 'product', 'faq', 'comment'], default='all',
                    help='跑哪张面（默认三张都跑）')
    args = ap.parse_args()
    logging.basicConfig(level=logging.INFO, format='%(asctime)s %(levelname)s %(name)s %(message)s')
    if args.dry_run:
        asyncio.run(run_faces(args.face, load_settings(), dry_run=True))
        return 0
    asyncio.run(loop(args.interval, once=args.once, face=args.face))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
