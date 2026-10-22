"""商品等内容到向量索引的增量对齐作业。

为什么不对接 product.change 消息队列：Java 服务侧不存在这个 exchange，
商品到 ES 的同步走的是"异步 HTTP 调用 + 失败记录表"方案。凭空造一套没有生产者的
消息拓扑，只会得到一个永远收不到消息的消费者。因此本作业对齐的是同步链路的下游：
pms 索引（由既有同步任务刷新）→ ai_product_vector 向量索引。

FAQ 是第二张面：数据源是 admin 服务的内部只读接口 GET /internal/help/faq
（返回 cms_help 表中可见的行，带解析好的类目名），按段落切块后写入 ai_faq_vector。
选 HTTP 接口而不是 ES 或数据库：FAQ 没有 pms 那样的 ES 读模型，而本 Python 进程
既不装数据库驱动、也不应持有数据库凭据。增量按块计算：一条 FAQ 改一个字只重做那一块。

每轮（tick）做三件事，且只对内容真正变化的条目做嵌入：
  1. 补齐缺失（源里有、向量索引里没有）；
  2. 刷新变化（内容指纹 src_hash 不同）；
  3. 删除多余（向量索引里有、源里没有，即商品已下架或被删除——
     pms 索引只保留 publish_status=1 且 delete_status=0 的行，这类商品会被挤出源索引）。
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
    """源文档指纹，由 name、sub_title、keywords、category_name 四段拼接后取 SHA-1。

    category_name 必须进指纹：这个指纹是"该条文档要不要重写"的唯一依据，而 category_name
    是写入向量索引的字段之一（商品面 BM25 的检索字段列表里有它，见 service.FACES），
    但它不参与嵌入文本（向量只由 name/sub_title/keywords 决定，见 need_texts）。
    如果指纹里没有它，"只改类目名"这种更新既不影响向量、也不触发重写，
    索引里的 category_name 就永远停留在旧值。
    所有生成指纹的地方必须同步修改（本文件两处 + jobs/bench_load.py）。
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
    # 就地补齐卡片渲染字段（price、pic）的条数，不重算向量
    payload_filled: int = 0
    seconds: float = 0.0
    dry_run: bool = False
    # FAQ 面：数据源是 admin 的内部只读接口，按块增量，逻辑与商品面一致
    faq_rows: int = 0
    faq_docs: int = 0
    faq_embedded: int = 0
    faq_deleted: int = 0
    faq_unchanged: int = 0
    # 评价面（第三张面）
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


#: 单页拉取条数。测试会把这个值改小来覆盖分页路径（模拟 ES 按 search_after 游标切片）。
_SEARCH_PAGE = 500
#: 写入分片：一次 _bulk 请求最多写几条（与 jobs/bench_load.py 的 bulk_chunk 同档）。
_BULK_CHUNK = 1000
#: 按块切分的面（faq / comment）的翻页排序键：doc_id 是 "{行id}-{块号}" 字符串，
#: 字典序不等于数值序，不能拿它当 sort 键。
FAQ_SORT = [{'faq_id': 'asc'}, {'chunk_no': 'asc'}]
COMMENT_SORT = [{'comment_id': 'asc'}, {'chunk_no': 'asc'}]


async def _bulk_write(client: httpx.AsyncClient, es: str, index: str,
                      ops: list[tuple[str, str, dict | None]]) -> int:
    """一次 `_bulk` 请求写完 `ops`（元素形如 ('put', doc_id, doc) 或 ('delete', doc_id, None)），返回写入条数。

    写入用 _bulk 而不是逐条 PUT ?refresh=true：实测 1000 条时逐条约 52 条/秒，
    _bulk 约 2200 条/秒；写完后调用方显式 _refresh 一次，可见性延迟约 16 毫秒，
    与逐条 refresh（约 10 毫秒）同量级，满足"写入后 60 秒内可检索"的要求。

    注意与嵌入批量的语义不同：_bulk 允许部分成功，errors=true 时前面的条目可能已经写入。
    处理方式是带上前几条失败原因直接抛错；已写入的不回滚，失败的那些因为 src_hash
    对不上会在下一轮被重新对齐，自动恢复，不假装原子。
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
    """用 search_after 游标分页拉全量。返回 (第一页 HTTP 状态码, 全部 hits)；状态码非 200 时 hits 是已拉到的部分。

    为什么必须分页：只拉单页的写法在数据超过一页时会被静默截断 —— 对商品面来说这不是
    "少读几条"，而是把下一页才存在的有效行误判成"已下架"，进而真删它们的向量（gone 分支）。
    为什么用 search_after 而不是 from/size：from/size 受 index.max_result_window 限制
    （默认 1 万条），超了只能报错；search_after 没有窗口概念，十万条也只是多翻几页。

    search_after 的三条前提（违反的后果都是静默的：少拉几条就会把还活着的向量真删）：
      1. 必须带 sort（本函数当场拒绝无 sort 的请求）：游标按 sort 值定位，没有 sort 就没有游标；
      2. 各调用点的 sort 键必须是该索引的唯一业务键（pms 用 id、向量索引用 product_id、
         faq 用 [faq_id, chunk_no]、comment 用 [comment_id, chunk_no]）—— sort 值有并列时
         search_after 会跳条或重复；
      3. 游标不能停滞（新一页末条的 sort 值与上一页相同则报错）：那是 sort 键有并列或
         后端没按 sort 排序的表现，不拦就是死循环。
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
    """读商品面源数据（pms 索引），返回 {商品id: 字段字典}。

    必须分页拉全量：只拉单页时，下一页才存在的商品会被误判为"已下架"，
    它们的向量会被真删。sort 键用 id，它是该索引的唯一业务键；sort 值有并列会让翻页跳条。"""
    code, hits = await _search_all(client, es, 'pms',
                                   {'_source': ['id', 'name', 'subTitle', 'keywords', 'price', 'pic',
                                                #    类目名必须一起取：pms 里的字段名是 productCategoryName，
                                   #    向量索引里叫 category_name。漏取会让向量索引的该字段恒为空，
                                   #    商品面 BM25 的这个检索字段永远匹配不上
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
                             # 卡片渲染字段（price、pic）随文档一起写入向量索引，检索结果可直接展示，
                             # 不必再回源调用 /product/detail
                             'price': s.get('price'), 'pic': s.get('pic') or ''}
    return out


async def fetch_vector_state(client: httpx.AsyncClient, es: str, index: str) -> dict[int, str]:
    """读向量索引中已有的 {product_id: src_hash}，用于与源数据比对差集；索引尚不存在（404）时返回空字典。"""
    code, hits = await _search_all(client, es, index,
                                   {'seq_no_primary_term': False, '_source': ['product_id', 'src_hash'],
                                    'query': {'match_all': {}}, 'sort': [{'product_id': 'asc'}]})
    if code == 404:                       # 索引还没建过，返回空状态，调用方会在写入前创建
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
    """读向量索引里已有的卡片渲染字段（price、pic），用于就地补齐这两个字段。
    它们不参与 src_hash，所以存量文档不会被判为"内容变化"而重新嵌入，需要单独 _update 一次，不重算向量。"""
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
    """执行一趟对齐。返回的计数即本轮的差集结果：只对内容变化的文档做嵌入，不是每次全量重刷。"""
    t0 = time.monotonic()
    res = TickResult(dry_run=dry_run)
    base_es = es or settings.es_base_url
    base_ollama = ollama or settings.ollama_base_url
    if not base_es or not base_ollama:
        raise RuntimeError('缺 mall.ai.es.base-url 或 mall.ai.es.ollama-base-url ⇒ 对齐作业跑不了')
    async with httpx.AsyncClient(trust_env=False) as client:     # ES/Ollama 地址是本机端口，禁用系统代理避免被劫持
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

        # 就地补齐卡片渲染字段：只 _update price/pic 两个字段，不动向量，不产生嵌入调用开销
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
        # 嵌入按批量发送（embed_many 一次 /api/embed 一个分片，返回与入参逐位对应）；
        # 写入按 _bulk 分片（写完显式 refresh 一次），吞吐远高于逐条 PUT ?refresh=true，
        # 且写后约 16 毫秒即可检索，配合默认的轮询间隔满足"60 秒内可见"的要求。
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
    """读取按块切分的面（faq / comment）的向量索引现状：键 = 文档 id（格式 "{行id}-{块号}"），值 = 块指纹。
    两面共用（只差索引名与数据源）。索引不存在返回 404，视作空状态，调用方会在写入前创建索引。
    必须分页拉全量：comment 面一条评价一块，数据超过一页时单页写法会漏读，
    导致还存在的块被误判为已删除。sort 由调用方传入（两面键名不同：FAQ_SORT / COMMENT_SORT），
    search_after 游标按它取值。"""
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
    """把 `chunks`（每条带 `doc_id` / `src_hash` / `doc` / `embed_text`）对齐到 `index` 索引。

    返回 `(对齐前向量索引条数, 重新嵌入条数, 删除条数, 未变条数)`。
    只对 src_hash 与索引现状不同的块做嵌入；索引里有、源里没有的块删掉。
    faq 与 comment 两面共用这份逻辑：两张面都是"按块切分 + HTTP 数据源"的形状，
    各抄一遍只会给两处行为漂移留下空间。
    `sort` 是该面翻页拉全量的游标键（FAQ_SORT / COMMENT_SORT），原样传给 fetch_chunk_state。
    """
    have = await fetch_chunk_state(client, es, index, sort=sort)
    want = {c['doc_id']: c['src_hash'] for c in chunks}
    need = [c for c in chunks if have.get(c['doc_id']) != want[c['doc_id']]]
    gone = [d for d in sorted(have) if d not in want]
    if not have and want:
        code, body = await _es_get(client, es, f'/{index}', mapping, method='PUT')
        log.info('建索引 %s -> HTTP %d %s', index, code, str(body)[:80])
    embedder = Embedder(client, ollama)
    # 与商品面相同：嵌入按批量发送，写入按 _bulk 分片（align_chunks 是 faq / comment 两面共用的对齐核心）。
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
    """FAQ 面一趟对齐：从 admin 内部接口取全量可见 FAQ → 切块 → 与 ai_faq_vector 比差集 → 只嵌入变过的块。

    与商品面的三处结构差异，都由这一面本身的性质决定：
      1. 数据源是 HTTP 接口（admin 的 /internal/help/faq）而不是 ES 读模型 —— 商品面有 pms
         这份读模型，FAQ 没有；
      2. 文档粒度是块（一条 FAQ 切成多块），文档 id 必须带 chunk_no，否则同一条的多个块会互相覆盖；
      3. 一条 FAQ 改一个字，只有指纹变化的那一块重做嵌入（块级指纹），不是整条重刷。
    """
    t0 = time.monotonic()
    res = TickResult(dry_run=dry_run)
    base_es = es or settings.es_base_url
    base_ollama = ollama or settings.ollama_base_url
    base_admin = admin_base or settings.admin_base_url
    if not base_es or not base_ollama:
        raise RuntimeError('缺 mall.ai.es.base-url 或 mall.ai.es.ollama-base-url ⇒ 对齐作业跑不了')
    if not base_admin:
        # 没配 admin 地址说明这一面没启用，不算故障：商品面照常执行（与检索接口缺配置时的降级方式一致）
        log.warning('未配 mall.ai.admin.base-url ⇒ faq 面跳过（商品面照常）')
        return res
    async with httpx.AsyncClient(trust_env=False) as client:
        rows = await fetch_faq_rows(client, base_admin, settings.internal_token)
        chunks = _faq_chunks(rows)
        if dry_run:
            have = await fetch_chunk_state(client, base_es, index, sort=FAQ_SORT)
            faq_chunk_ids = {c['doc_id'] for c in chunks}  # 集合提到循环外，避免"待删"计算变成 O(n²)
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
    """把评价源行折成对齐核心要的形状，一条评价对应一个块。"""
    return [{'doc_id': c['doc_id'], 'src_hash': c['src_hash'], 'embed_text': c['embed_text'],
             'doc': {'comment_id': c['comment_id'], 'chunk_no': c['chunk_no'],
                     'product_id': c['product_id'], 'product_name': c['product_name'],
                     'content': c['content'], 'star': c['star']}}
            for c in comment_chunk_all(rows)]


async def run_comment_tick(settings: Settings, *, dry_run: bool = False, es: str | None = None,
                           ollama: str | None = None, portal_base: str | None = None,
                           index: str = COMMENT_INDEX) -> TickResult:
    """评价面一趟对齐：从 portal 内部接口取全量可见评价 → 一条一块 → 与 ai_comment_vector 比差集。

    与 FAQ 面结构相同（数据源是服务间 HTTP 接口、按块增量共用 align_chunks），
    差别只在切块方式：一条评价一个块——评价正文短，再拆段反而把一句话切碎。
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
            comment_chunk_ids = {c['doc_id'] for c in chunks}  # 同 FAQ 面：集合提到循环外，避免 O(n²)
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
    """按 --face 参数跑对应的面（product / faq / comment，all 表示三面都跑）。

    一张面失败不能拖死后面的面：三面串行且不各自捕获异常时，faq 面配置错误或
    admin 服务没起会让它每轮都抛错，而排在它后面的 comment 面永远得不到执行——
    一张面坏掉把另一张静默拖停，从日志看只是"某面失败"一条，很难归因。

    tolerate_failures=True（常驻循环用）：坏一面只记日志，其余面照常执行，
    与本文件"单轮失败不拖死循环"的原则一致；
    tolerate_failures=False（一次性测量/干跑用）：异常原样上抛、CLI 非零退出，
    失败必须看得见，不能把"没跑成"当成"跑过了"。
    """
    out: list[TickResult] = []
    for name, fn in (('product', run_tick), ('faq', run_faq_tick), ('comment', run_comment_tick)):
        if face not in ('all', name):
            continue
        try:
            out.append(await fn(settings, dry_run=dry_run))
        except Exception as e:  # noqa: BLE001 —— 见上文：单面异常就地捕获，不影响其余面
            if not tolerate_failures:
                raise
            log.error('%s 面这一趟失败：%s: %s', name, type(e).__name__, str(e)[:200])
    return out


async def loop(interval: float, once: bool = False, face: str = 'all') -> None:
    """常驻循环：每 interval 秒对齐一次指定的面；单轮失败只记日志，不退出循环。once=True 时只跑一轮。"""
    settings = load_settings()
    while True:
        try:
            await run_faces(face, settings, tolerate_failures=True)
        except Exception as e:  # noqa: BLE001 单轮失败不能终止常驻循环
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
