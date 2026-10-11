"""`jobs/embedding_job.py` 的离线判据：🔴 **只重刷变化集**（这是 ⑤-4 能不能进 1 分钟的关键形状）。

假 ES 是有状态的（PUT/DELETE 真的改内存里的索引），所以第二趟必须量到 0 次 embed；
若把 `src_hash` 比对摘掉，第二趟就会全量重 embed ⇒ 判据当场红。

🔴 批268 起，对齐作业走**批量**档（`Embedder.embed_many` → `/api/embed`），所以这一篇里
旧的那把尺 `env.embed_calls`（单条 `/api/embeddings`）换成 `env.batch_calls` / `env.batch_docs`；
`embed_calls` 留着当**绊线** —— 作业再退回逐条 embed，"它必须是 0"那几条就红。
"""

from __future__ import annotations

import functools
import hashlib
import json

import httpx
import pytest

from app.config import Settings
from app.retrieval.embedding import Embedder
from jobs import embedding_job as job

PMS = {1: {'name': '小米8 全面屏游戏智能手机', 'subTitle': '6GB+64GB 黑色', 'keywords': '小米 手机',
           'productCategoryName': '手机'},
       2: {'name': 'HLA海澜之家短袖T恤', 'subTitle': '基础款', 'keywords': 'T恤 男装',
           'productCategoryName': 'T恤'}}


def fake_vec(text: str) -> list[float]:
    """按**内容**派一条 1024 维向量（⛔ 不按位置派）。

    批量档的失效方式是"向量张冠李戴"，而 `src_hash` 查重看不出来 ⇒ 只有让每条向量都由它自己的
    文本决定，`zip` 错一位才会被断言读出来。两条文本只差一个字 ⇒ 向量必然不同。
    """
    seed = int(hashlib.sha1(text.encode('utf-8')).hexdigest()[:8], 16)
    return [float((seed + i * 37) % 997) / 997 for i in range(1024)]


def _fake_or_bad(text: str, dims: int | None) -> list[float]:
    """`dims` 给定 ⇒ 扮"模型出的向量维度与索引不匹配"；否则按内容派正解。"""
    return fake_vec(text) if dims is None else [0.5] * dims


def _settings(tmp_url: str) -> Settings:
    return Settings(llm_base_url='http://x/v1', llm_model='m', llm_api_key='k', internal_token='t',
                    portal_base_url='http://p', es_base_url=tmp_url, ollama_base_url=tmp_url)


def _chunk_hits(index: dict[str, dict]) -> list[dict]:
    """块级面的假 hits：`sort` 值 = `doc_id` 的 `(行id, 块号)` **数值**对，列表按它排序（真 ES 的口径）。
    ⛔ 别拿 `sorted(index.items())` 的字符串序充数 —— '10-0' < '2-0' 的字典序会把游标测试带进假绿。"""
    out = []
    for doc_id, d in index.items():
        row, chunk = (int(x) for x in doc_id.split('-'))
        out.append({'_id': doc_id, '_source': {'src_hash': d['src_hash']}, 'sort': [row, chunk]})
    return sorted(out, key=lambda h: tuple(h['sort']))


class FakeEs:
    """一个传输层同时扮 ES 与 Ollama，向量索引是有状态的 dict。"""

    def __init__(self, pms: dict[int, dict[str, str]]):
        self.pms = pms
        self.index: dict[int, dict] = {}
        self.embed_calls = 0
        self.put_calls = 0
        self.delete_calls = 0
        self.created = 0
        # 批量档（批268）：调用次数 / 送出条数 / 每次送进来的文本（分片与顺序的证据）
        self.batch_calls = 0
        self.batch_docs = 0
        self.batch_seen: list[list[str]] = []
        self.batch_status = 200
        self.batch_dims: int | None = None      # 给定 ⇒ 返回这个维度（扮"模型与索引 dims 不匹配"）
        self.batch_short_by = 0                  # >0 ⇒ 少回那么多条（扮"向量与文档错位"）
        # 写入档（批274 / B3b）：主写改 `_bulk` 后的计数与形状；`put_calls`/`delete_calls`（逐条端点）
        # 降级为**绊线**（主写再退回逐条就红，与批268 的 `embed_calls` 同款）。
        self.bulk_calls = 0
        self.bulk_indexed = 0
        self.bulk_deleted = 0
        self.bulk_seen: list[list[dict]] = []
        self.bulk_status = 200
        self.bulk_error_ids: set[str] = set()   # 这些 _id 回 items 级 error（扮 ES 的"部分成功"）
        self.refresh_calls = 0
        # faq 面：源行（admin 内部口回的），索引按块级文档 id
        self.faq_rows: list[dict] = []
        self.faq_index: dict[str, dict] = {}
        self.faq_put_calls = 0
        self.faq_delete_calls = 0
        self.faq_created = 0
        self.faq_unreachable = False
        # comment 面
        self.comment_rows: list[dict] = []
        self.comment_index: dict[str, dict] = {}
        self.comment_put_calls = 0
        self.comment_delete_calls = 0
        self.comment_created = 0
        self.comment_unreachable = False
        # 批272：每次 `_search` 的请求体（翻页游标推进的证据栏）
        self.search_bodies: list[dict] = []

    def _page(self, req: httpx.Request, hits: list[dict]) -> httpx.Response:
        """照真 ES 的 `search_after` 口径翻页：每条 hit 自带 `sort` 值（构造处补），
        `search_after` 过滤出 sort 值在游标**之后**的条目，再按 `size` 切片。
        ⛔ 不做游标过滤的话分页路径测不出来（会无限翻页）；⛔ 不按 sort 键排序的话给的是
        "字符串序也走通"的假信心（真 ES 按 sort 键序回，块级面 `doc_id` 字符串序 ≠ 数值序）。"""
        body = json.loads(req.content.decode() or '{}')
        self.search_bodies.append(body)
        size = int(body.get('size') or 10)
        after = body.get('search_after')
        if after is not None:
            hits = [h for h in hits if tuple(h['sort']) > tuple(after)]
        return httpx.Response(200, json={'hits': {'hits': hits[:size]}})

    def _route(self, index: str) -> tuple[dict, bool]:
        """按 `_index` 路由到对应的假存储；返回 `(存储, 键是否要转 int)`。"""
        if index.startswith('ai_faq_vector'):
            return self.faq_index, False
        if index.startswith('ai_comment_vector'):
            return self.comment_index, False
        return self.index, True

    def _bulk(self, req: httpx.Request) -> httpx.Response:
        """`_bulk` NDJSON（`{"index": {...}}`+doc 行 / `{"delete": {...}}` 行**混批**）。
        记录形状与计数；`bulk_error_ids` 里的 `_id` 回 items 级 error 且**不写入** —— 扮 ES 的"部分成功"。"""
        self.bulk_calls += 1
        lines = [json.loads(ln) for ln in req.content.decode().strip().split('\n')]
        self.bulk_seen.append(lines)
        if self.bulk_status != 200:
            return httpx.Response(self.bulk_status, json={'error': 'bulk refused'})
        items: list[dict] = []
        i = 0
        while i < len(lines):
            head = lines[i]
            if 'delete' in head:
                meta = head['delete']
                store, to_int = self._route(meta['_index'])
                key = int(meta['_id']) if to_int else meta['_id']
                if meta['_id'] in self.bulk_error_ids:
                    items.append({'delete': {'status': 404, 'error': {'type': 'fake'}}})
                else:
                    self.bulk_deleted += 1
                    store.pop(key, None)
                    items.append({'delete': {'status': 200, 'result': 'deleted'}})
                i += 1
            else:
                meta = head['index']
                doc = lines[i + 1]
                store, to_int = self._route(meta['_index'])
                key = int(meta['_id']) if to_int else meta['_id']
                if meta['_id'] in self.bulk_error_ids:
                    items.append({'index': {'status': 429, 'error': {'type': 'fake'}}})
                else:
                    self.bulk_indexed += 1
                    store[key] = doc
                    items.append({'index': {'status': 201, 'result': 'created'}})
                i += 2
        return httpx.Response(200, json={'took': 1, 'errors': bool(self.bulk_error_ids), 'items': items})

    def transport(self) -> httpx.MockTransport:
        def handle(req: httpx.Request) -> httpx.Response:
            path, method = req.url.path, req.method
            if path.endswith('/api/embeddings'):
                self.embed_calls += 1
                return httpx.Response(200, json={'embedding': [0.5] * 1024})
            if path.endswith('/api/embed'):
                self.batch_calls += 1
                inputs = json.loads(req.content.decode())['input']
                self.batch_docs += len(inputs)
                self.batch_seen.append(list(inputs))
                if self.batch_status != 200:
                    return httpx.Response(self.batch_status, json={'error': 'embedding down'})
                vectors = [(_fake_or_bad(t, self.batch_dims)) for t in inputs]
                if self.batch_short_by:
                    vectors = vectors[:len(inputs) - self.batch_short_by]
                return httpx.Response(200, json={'embeddings': vectors})
            if path == '/_bulk':
                return self._bulk(req)
            if path.endswith('/_refresh'):
                self.refresh_calls += 1
                return httpx.Response(200, json={'shards': {'successful': 1}})
            if path == '/pms/_search':
                return self._page(req, [
                    {'_source': {'id': pid, 'name': f['name'], 'subTitle': f['subTitle'], 'keywords': f['keywords'],
                                 'productCategoryName': f.get('productCategoryName', '')},
                     'sort': [pid]}
                    for pid, f in sorted(self.pms.items())])
            if path.startswith('/ai_product_vector/_search'):
                if not self.index and not self.created:
                    return httpx.Response(404, json={'error': 'index_not_found'})
                return self._page(req, [
                    {'_source': {'product_id': pid, 'src_hash': d['src_hash']}, 'sort': [pid]}
                    for pid, d in sorted(self.index.items())])
            if path.startswith('/ai_product_vector/_doc/'):
                pid = int(path.rsplit('/', 1)[1])
                if method == 'PUT':
                    self.put_calls += 1
                    self.index[pid] = json.loads(req.content.decode())
                    return httpx.Response(201, json={'result': 'created'})
                if method == 'DELETE':
                    self.delete_calls += 1
                    self.index.pop(pid, None)
                    return httpx.Response(200, json={'result': 'deleted'})
            if method == 'PUT' and path.rstrip('/') == '/ai_product_vector':
                self.created += 1
                return httpx.Response(200, json={'acknowledged': True})
            # ===== faq 面（A2.1 第二张面）=====
            if path == '/internal/help/faq':
                if self.faq_unreachable:
                    return httpx.Response(503, json={'code': 500, 'message': 'internal guard'})
                return httpx.Response(200, json={'code': 200, 'message': 'success', 'data': list(self.faq_rows)})
            if path.startswith('/ai_faq_vector/_search'):
                if not self.faq_index and not self.faq_created:
                    return httpx.Response(404, json={'error': 'index_not_found'})
                return self._page(req, _chunk_hits(self.faq_index))
            if path.startswith('/ai_faq_vector/_doc/'):
                doc_id = path.rsplit('/', 1)[1]
                if method == 'PUT':
                    self.faq_put_calls += 1
                    self.faq_index[doc_id] = json.loads(req.content.decode())
                    return httpx.Response(201, json={'result': 'created'})
                if method == 'DELETE':
                    self.faq_delete_calls += 1
                    self.faq_index.pop(doc_id, None)
                    return httpx.Response(200, json={'result': 'deleted'})
            if method == 'PUT' and path.rstrip('/') == '/ai_faq_vector':
                self.faq_created += 1
                return httpx.Response(200, json={'acknowledged': True})
            # ===== comment 面（A2.1 第三张面）=====
            if path == '/internal/comment/for-index':
                if self.comment_unreachable:
                    return httpx.Response(500, json={'code': 500, 'message': 'boom'})
                return httpx.Response(200, json={'code': 200, 'message': 'success', 'data': list(self.comment_rows)})
            if path.startswith('/ai_comment_vector/_search'):
                if not self.comment_index and not self.comment_created:
                    return httpx.Response(404, json={'error': 'index_not_found'})
                return self._page(req, _chunk_hits(self.comment_index))
            if path.startswith('/ai_comment_vector/_doc/'):
                doc_id = path.rsplit('/', 1)[1]
                if method == 'PUT':
                    self.comment_put_calls += 1
                    self.comment_index[doc_id] = json.loads(req.content.decode())
                    return httpx.Response(201, json={'result': 'created'})
                if method == 'DELETE':
                    self.comment_delete_calls += 1
                    self.comment_index.pop(doc_id, None)
                    return httpx.Response(200, json={'result': 'deleted'})
            if method == 'PUT' and path.rstrip('/') == '/ai_comment_vector':
                self.comment_created += 1
                return httpx.Response(200, json={'acknowledged': True})
            raise AssertionError(f'未预期的请求 {method} {path}')
        return httpx.MockTransport(handle)


@pytest.fixture()
def env(monkeypatch):
    # 🔴 逐行拷一份（原先是 `dict(PMS)` 浅拷贝）：`test_only_the_changed_product_is_reembedded`
    # 会就地改 `env.pms[2]['name']`，浅拷贝下那改的正是模块级 `PMS` 里的那枚 dict ⇒ 后面的测试
    # 拿到的是"已经被改过"的种子行，"我改了一条所以它该重刷"的对照就不再成立（批268 现证）。
    fake = FakeEs({pid: dict(row) for pid, row in PMS.items()})

    class Client(httpx.AsyncClient):
        pass

    real = httpx.AsyncClient

    def factory(*a, **kw):
        return real(transport=fake.transport())
    monkeypatch.setattr(httpx, 'AsyncClient', factory)
    return fake


async def _tick(env, dry: bool = False):
    return await job.run_tick(_settings('http://fake'), dry_run=dry)


async def test_first_tick_embeds_all_and_creates_index(env):
    res = await _tick(env)
    assert (res.pms_docs, res.embedded, res.to_embed) == (2, 2, 2)
    assert env.created == 1
    # 🔴 批274 / B3b：主写走 `_bulk`（两条一批写完）；逐条 `put_calls` 降级成**绊线**（退回逐条就红）。
    assert (env.bulk_calls, env.bulk_indexed) == (1, 2), '两条应一次 _bulk 写完'
    assert env.put_calls == 0, '绊线：主写不许退回逐条 PUT'
    # 🔴 批268 推翻的旧形状：原先这里是 `env.embed_calls == 2`（两条 = 两次单条请求）。
    assert (env.batch_calls, env.batch_docs) == (1, 2), f'两条 < 一片 ⇒ 只许发一次批量请求'
    assert env.embed_calls == 0, '绊线：对齐作业不许再退回逐条 /api/embeddings'


async def test_second_tick_embeds_nothing(env):
    """🔴 全篇最要紧的一条：没变化就一次 embed 都不许发（否则每次全量重刷，⑤-4 必然超时）。"""
    await _tick(env)
    env.embed_calls = env.put_calls = env.batch_calls = env.batch_docs = 0
    env.bulk_calls = env.bulk_indexed = env.bulk_deleted = 0
    res = await _tick(env)
    assert (res.to_embed, res.embedded, res.unchanged) == (0, 0, 2)
    assert env.embed_calls == 0 and env.put_calls == 0
    assert env.bulk_calls == 0, '变化集为空 ⇒ 一次 _bulk 都不许发（更别说 refresh —— 见下一条判据）'
    assert env.batch_calls == 0, '变化集为空 ⇒ 批量请求一条都不许发（空输入不发请求）'


async def test_only_the_changed_product_is_reembedded(env):
    await _tick(env)
    env.embed_calls = env.put_calls = env.batch_calls = env.batch_docs = 0
    env.bulk_calls = env.bulk_indexed = 0
    env.pms[2]['name'] = 'HLA海澜之家短袖T恤 男基础款'      # 只改 2 号
    res = await _tick(env)
    assert res.to_embed == 1 and res.unchanged == 1
    assert env.embed_calls == 0 and env.put_calls == 0
    assert env.bulk_indexed == 1, '只重刷变过的那一条（写入档同样要守住变化集）'
    assert (env.batch_calls, env.batch_docs) == (1, 1), '只重刷变过的那一条（批量档同样要守住变化集）'
    assert env.index[2]['src_hash'] != env.index[1]['src_hash']


async def test_category_name_lands_in_the_vector_doc(env):
    """🔴 RAG5：`pms` 的 `productCategoryName` 必须**落进**向量索引的 `category_name`。

    原缺陷（2026-10-12 RAG4 真索引复评现证）：构文档那一行把 `'category_name': ''` **写死**，
    且 `fetch_pms` 的 `_source` 里根本没请求这个字段 ⇒ **生产向量索引该字段恒空**、商品面那条 BM25 字段
    在生产上永不参与匹配。⛔ 这条判据钉的是"值真的传过去了"，不是"那行写了"。
    """
    await _tick(env)
    assert env.index[1]['category_name'] == '手机'
    assert env.index[2]['category_name'] == 'T恤'


async def test_category_only_edit_reembeds_that_doc(env):
    """阳性对照的反面：**只改类目**也必须重写那一篇 —— `src_hash` 的四段口径要求如此。

    ⚠️ 类目**不进嵌入文本**（向量只由 name/sub_title/keywords 决定）⇒ 若它也不进指纹，
    "只改类目"这件事就**永远不落库**（文档停在旧值上，且 `unchanged` 会把它算成没变）。
    """
    await _tick(env)
    env.embed_calls = env.put_calls = env.batch_calls = env.batch_docs = 0
    env.bulk_calls = env.bulk_indexed = 0
    env.pms[1]['productCategoryName'] = '数码配件'          # 只改类目，别的字段一个字不动
    res = await _tick(env)
    assert res.to_embed == 1 and res.unchanged == 1
    assert env.bulk_indexed == 1 and (env.batch_calls, env.batch_docs) == (1, 1)
    assert env.index[1]['category_name'] == '数码配件'


async def test_unpublished_product_gets_deleted_from_vector_index(env):
    """下架的商品在 `pms` 里已经没了（importAll 有 publish 闸门）⇒ 向量索引必须跟着删，⛔ 不许留脏向量。"""
    await _tick(env)
    env.pms.pop(1)
    res = await _tick(env)
    assert res.deleted == 1 and env.bulk_deleted == 1
    assert env.delete_calls == 0, '绊线：删除也不许退回逐条 DELETE'
    assert set(env.index) == {2}


async def test_dry_run_touches_nothing(env):
    res = await _tick(env, dry=True)
    assert res.pms_docs == 2 and res.to_embed == 2
    assert env.put_calls == 0 and env.bulk_calls == 0 and env.embed_calls == 0 and env.created == 0


async def test_missing_endpoints_fail_loud(monkeypatch):
    s = _settings('http://fake')
    s = Settings(**{**s.__dict__, 'es_base_url': None})
    with pytest.raises(RuntimeError):
        await job.run_tick(s)


# ===== 批116：分页拉全量（⛔ 单页截断会把有效行当"下架"真删） =====


async def test_search_readers_page_through_when_page_size_is_smaller_than_corpus(env, monkeypatch):
    """把页大小压到 2（假 ES 照 `search_after` 游标切片）逼出**循环本身**：
    商品面、向量状态面两条读路径都要翻页拉到 5 条，第二趟 0 重刷 0 误删。"""
    monkeypatch.setattr(job, '_SEARCH_PAGE', 2)
    env.pms = {i: {'name': f'商品{i}', 'subTitle': f'副{i}', 'keywords': f'k{i}'} for i in range(1, 6)}

    first = await _tick(env)
    assert (first.pms_docs, first.embedded, first.deleted) == (5, 5, 0)
    assert sorted(env.index) == [1, 2, 3, 4, 5]

    env.embed_calls = env.put_calls = env.delete_calls = env.batch_calls = env.batch_docs = 0
    env.bulk_calls = env.bulk_indexed = env.bulk_deleted = 0
    second = await _tick(env)
    assert (second.to_embed, second.deleted) == (0, 0), f'向量状态面没读全：{second}'
    assert env.delete_calls == 0 and env.bulk_deleted == 0 and env.embed_calls == 0 and env.batch_calls == 0
    assert sorted(env.index) == [1, 2, 3, 4, 5]


async def test_more_than_one_page_of_products_never_deletes_valid_vectors(env):
    """🔴 被审出来的那一支（批116）：单页 size=100 的旧写法下，低 id 新品入列会把高 id 商品**挤出首页**
    ⇒ 首页里"没有"它们 ⇒ `gone` 把它们当"下架"**真删**（有效向量被清掉）。

    语料 100 条起步（旧单页刚好装满），第二趟前面插进 99 条新品（共 199）。守卫 = 拉全量后 0 删除；
    旧码在这条上会删掉 101~199 共 99 条有效向量（本仓变异现证）。
    """
    env.pms = {i: {'name': f'商品{i}', 'subTitle': '', 'keywords': f'k{i}'} for i in range(100, 200)}
    await _tick(env)
    assert len(env.index) == 100

    env.delete_calls = env.embed_calls = 0
    env.bulk_deleted = 0
    env.pms = {i: {'name': f'商品{i}', 'subTitle': '', 'keywords': f'k{i}'} for i in range(1, 200)}
    second = await _tick(env)
    assert second.deleted == 0 and env.delete_calls == 0 and env.bulk_deleted == 0, \
        f'有效向量被当"下架"删了：{second}'
    assert second.embedded == 99, '新入列的 99 条该被补上（正确行为）'
    assert sorted(env.index) == list(range(1, 200))


async def test_comment_chunk_state_reads_past_one_thousand(env):
    """块级面同族：comment 一条评价一块，**超过旧单页 1000** 时单页读法漏读 ⇒ 那些块被当"待重刷"。
    语料 1001 条：第一趟全量 embed；第二趟守卫 = 0 重刷（旧码会重刷最后那 1 块，变异现证）。"""
    env.comment_rows = [{'id': i, 'productId': 26, 'productName': 'P', 'content': f'评价{i}', 'star': 5}
                        for i in range(1, 1002)]
    first = await job.run_comment_tick(_faq_settings(None))
    assert first.comment_embedded == 1001 and len(env.comment_index) == 1001
    # 1001 块 / 一片 64 = 16 次批量请求（批252 最优档），⛔ 不是 1001 次单条
    assert env.embed_calls == 0 and env.batch_calls == 16 and env.batch_docs == 1001

    before = (env.batch_calls, env.batch_docs)
    second = await job.run_comment_tick(_faq_settings(None))
    assert (second.comment_embedded, second.comment_deleted) == (0, 0), f'块状态没读全：{second}'
    assert (env.batch_calls, env.batch_docs) == before


# ===== 批272 / B5：`from/size` → `search_after`（解 1 万条窗口顶；三条不变量） =====


async def test_reader_pulls_past_the_old_from_size_window(env, monkeypatch):
    """旧实现在 `offset+page_size > 10000` 时 raise（`_MAX_RESULT_WINDOW`）⇒ 10500 条根本拉不动。
    新实现无窗口概念：页 500 ⇒ 21 页全量拉到、无重复（`set` 逐条对账）。"""
    monkeypatch.setattr(job, '_SEARCH_PAGE', 500)
    env.pms = {i: {'name': f'商品{i}', 'subTitle': '', 'keywords': f'k{i}'} for i in range(1, 10501)}
    async with httpx.AsyncClient() as client:
        pms = await job.fetch_pms(client, 'http://fake')
    assert len(pms) == 10500 and set(pms) == set(range(1, 10501))
    # 21 满页 + 第 22 页空页（页满才续翻，末页不满即停 —— 整除时多翻一次是游标式的正常代价）
    assert len([b for b in env.search_bodies if b.get('size') == 500]) == 22


async def test_reader_sends_the_cursor_from_the_previous_pages_last_hit(env, monkeypatch):
    """游标推进的**请求体**现证：第 1 页不带 `search_after`；第 2 页的 `search_after` ==
    第 1 页末条的 `sort` 值（从回包取的，⛔ 不是本地重算）。"""
    monkeypatch.setattr(job, '_SEARCH_PAGE', 2)
    env.pms = {i: {'name': f'商品{i}', 'subTitle': '', 'keywords': f'k{i}'} for i in range(1, 6)}
    async with httpx.AsyncClient() as client:
        pms = await job.fetch_pms(client, 'http://fake')
    assert set(pms) == {1, 2, 3, 4, 5}
    pms_bodies = [b for b in env.search_bodies if b.get('size') == 2]
    assert 'search_after' not in pms_bodies[0]
    assert pms_bodies[1]['search_after'] == [2]     # 第 1 页末条 id=2
    assert pms_bodies[2]['search_after'] == [4]     # 第 2 页末条 id=4


async def test_search_all_refuses_a_missing_sort_before_sending_anything(monkeypatch):
    """sort 是游标的来源 ⇒ 缺了就是"拉一半停不下来"的隐患，当场拒收（一条请求都不发）。"""
    calls: list = []

    def handle(req: httpx.Request) -> httpx.Response:
        calls.append(req.url.path)
        return httpx.Response(200, json={'hits': {'hits': []}})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
        with pytest.raises(RuntimeError, match='显式 sort'):
            await job._search_all(client, 'http://x', 'idx', {'query': {'match_all': {}}})
    assert calls == []


async def test_search_all_refuses_a_stalled_cursor_instead_of_looping_forever():
    """后端忽略 `search_after`（每页同内容）⇒ 第二页与第一页末条相同 ⇒ 停滞守卫 raise。

    ⛔ 不许放它继续翻 —— 旧写法顶多拉错数据，这一支会死循环（批272 的容量实测里真出现过
    同族的"熔断期每发必超时"形状，死循环对长驻作业比报错危险得多）。
    """
    def handle(req: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={'hits': {'hits': [
            {'_source': {}, 'sort': [1]}, {'_source': {}, 'sort': [2]}]}})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
        with pytest.raises(RuntimeError, match='游标停滞'):
            await job._search_all(client, 'http://x', 'idx', {'sort': [{'id': 'asc'}]}, page_size=2)


async def test_search_all_refuses_a_full_page_whose_last_hit_has_no_sort_value():
    """页满但回包不带 `sort` 值 ⇒ 拿不到游标 ⇒ raise（症状：sort 没真发进请求体 / 后端不回游标）。"""
    def handle(req: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={'hits': {'hits': [{'_source': {}}, {'_source': {}}]}})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
        with pytest.raises(RuntimeError, match='没有 sort 值'):
            await job._search_all(client, 'http://x', 'idx', {'sort': [{'id': 'asc'}]}, page_size=2)


# ===== faq 面（A2.1 第二张面：cms_help → ai_faq_vector）=====

FAQ_ROWS = [
    {'id': 7, 'category': '售后', 'title': '怎么退货', 'content': '七天无理由退货。\n超过七天请联系客服。'},
    {'id': 8, 'category': '物流', 'title': '多久发货', 'content': '48 小时内发货。'},
]


def _faq_settings(admin: str | None = 'http://fake') -> Settings:
    return Settings(llm_base_url='http://x/v1', llm_model='m', llm_api_key='k', internal_token='t',
                    portal_base_url='http://p', es_base_url='http://fake', ollama_base_url='http://fake',
                    admin_base_url=admin)


async def test_faq_first_tick_builds_index_and_embeds_every_chunk(env):
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    res = await job.run_faq_tick(_faq_settings())

    assert (res.faq_rows, res.faq_embedded, res.faq_deleted, res.faq_unchanged) == (2, 3, 0, 0)
    assert env.faq_created == 1, "索引不存在时要建一次"
    assert sorted(env.faq_index) == ['7-0', '7-1', '8-0'], f"块级文档 id 不对：{sorted(env.faq_index)}"
    # 🔴 批268 推翻的旧形状：原先是 `env.embed_calls == 3`（三块 = 三次单条请求）。
    assert (env.batch_calls, env.batch_docs) == (1, 3), '三块一片装得下 ⇒ 一次批量请求'
    assert env.embed_calls == 0, '绊线：faq 面与商品面共用同一条批量档'
    # 逐位对应：每块拿到的向量必须由**它自己的文本**决定（错位 = 张冠李戴，src_hash 看不出来）
    for c in job._faq_chunks(env.faq_rows):
        assert env.faq_index[c['doc_id']]['vec'] == fake_vec(c['embed_text']), c['doc_id']


async def test_faq_second_tick_embeds_nothing(env):
    """🔴 增量不重刷：第二趟一次 embed 都不发（真读数，靠有状态假 ES）。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    await job.run_faq_tick(_faq_settings())
    before = (env.batch_calls, env.batch_docs)
    res = await job.run_faq_tick(_faq_settings())

    assert (res.faq_embedded, res.faq_unchanged) == (0, 3)
    assert (env.batch_calls, env.batch_docs) == before, "第二趟不该再 embed"


async def test_faq_changed_paragraph_only_reembeds_that_chunk(env):
    """改一条 FAQ 的两段里的一段 ⇒ 只有那一块重刷（块级指纹的意义）。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    await job.run_faq_tick(_faq_settings())
    before = env.batch_docs
    env.faq_rows[0]['content'] = '七天无理由退货。\n超过七天请**联系在线客服**。'
    res = await job.run_faq_tick(_faq_settings())

    assert (res.faq_embedded, res.faq_unchanged) == (1, 2), f"应只重刷一块：{res}"
    assert env.batch_docs == before + 1


async def test_faq_removed_row_deletes_its_chunks(env):
    """FAQ 被删/下架（源里没了）⇒ 它的块必须从向量索引删掉，⛔ 不许留脏向量。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    await job.run_faq_tick(_faq_settings())
    env.faq_rows = [dict(FAQ_ROWS[1])]
    res = await job.run_faq_tick(_faq_settings())

    # faq_docs 是**本轮读到的**向量数（与商品面的 vector_docs 同义）⇒ 3 不是 1；删除后看索引状态
    assert (res.faq_deleted, res.faq_docs) == (2, 3)
    assert sorted(env.faq_index) == ['8-0']


async def test_faq_face_skips_when_source_not_configured(env):
    """⚠️ 没配 `mall.ai.admin.base-url` = 这一面没开：faq 面跳过（不抛），商品面照常 —— 与降级同形。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    res = await job.run_faq_tick(_faq_settings(admin=None))

    assert (res.faq_rows, res.faq_embedded, env.faq_created) == (0, 0, 0)
    assert env.embed_calls == 0 and env.batch_calls == 0


async def test_faq_source_error_fails_loud(env):
    """源口 503 ⇒ 抛（让那一趟明确失败），⛔ 不许静默当成"没有 FAQ"（那会把整面悄悄清空）。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    env.faq_unreachable = True
    with pytest.raises(RuntimeError) as e:
        await job.run_faq_tick(_faq_settings())
    assert 'FAQ 源失败' in str(e.value) or 'HTTP 503' in str(e.value), str(e.value)


# ===== comment 面（A2.1 第三张面：pms_comment → ai_comment_vector）=====

COMMENT_ROWS = [
    {'id': 5, 'productId': 41, 'productName': 'Redmi K50', 'content': '续航很顶，重度用一天还剩 30%。', 'star': 5},
    {'id': 6, 'productId': 26, 'productName': 'HUAWEI P20', 'content': '做工与物流都符合描述。', 'star': 5},
]


async def test_comment_first_tick_builds_index_one_doc_per_comment(env):
    env.comment_rows = [dict(r) for r in COMMENT_ROWS]
    res = await job.run_comment_tick(_faq_settings(None))

    assert (res.comment_rows, res.comment_embedded, res.comment_deleted, res.comment_unchanged) == (2, 2, 0, 0)
    assert env.comment_created == 1, "索引不存在时要建一次"
    assert sorted(env.comment_index) == ['5-0', '6-0'], f"一条评论一块：{sorted(env.comment_index)}"
    # 🔴 批268 推翻的旧形状：原先是 `env.embed_calls == 2`。
    assert env.embed_calls == 0 and (env.batch_calls, env.batch_docs) == (1, 2)
    doc = env.comment_index['5-0']
    assert doc['content'].startswith('续航很顶') and doc['product_name'] == 'Redmi K50' and doc['star'] == 5
    for c in job._comment_chunks(env.comment_rows):
        assert env.comment_index[c['doc_id']]['vec'] == fake_vec(c['embed_text']), c['doc_id']


async def test_comment_second_tick_embeds_nothing(env):
    env.comment_rows = [dict(r) for r in COMMENT_ROWS]
    await job.run_comment_tick(_faq_settings(None))
    before = (env.batch_calls, env.batch_docs)
    res = await job.run_comment_tick(_faq_settings(None))

    assert (res.comment_embedded, res.comment_unchanged) == (0, 2)
    assert (env.batch_calls, env.batch_docs) == before


async def test_comment_edit_reembeds_only_that_doc(env):
    env.comment_rows = [dict(r) for r in COMMENT_ROWS]
    await job.run_comment_tick(_faq_settings(None))
    before = env.batch_docs
    env.comment_rows[0]['content'] = '续航很顶，重度用一天还剩 10%（改过）。'
    res = await job.run_comment_tick(_faq_settings(None))

    assert (res.comment_embedded, res.comment_unchanged) == (1, 1)
    assert env.batch_docs == before + 1


async def test_comment_blanked_content_deletes_its_doc(env):
    """正文被清空（或整条被删）⇒ 它在向量索引里必须消失，⛔ 不许留脏向量。"""
    env.comment_rows = [dict(r) for r in COMMENT_ROWS]
    await job.run_comment_tick(_faq_settings(None))
    env.comment_rows = [dict(COMMENT_ROWS[1])]
    res = await job.run_comment_tick(_faq_settings(None))

    assert res.comment_deleted == 1
    assert sorted(env.comment_index) == ['6-0']


async def test_comment_source_error_fails_loud(env):
    """源口 500 ⇒ 抛（那一趟明确失败），⛔ 不许静默当成没有评价（那会把整面清空）。"""
    env.comment_rows = [dict(r) for r in COMMENT_ROWS]
    env.comment_unreachable = True
    with pytest.raises(RuntimeError) as e:
        await job.run_comment_tick(_faq_settings(None))
    assert '评价源失败' in str(e.value) or 'HTTP 500' in str(e.value), str(e.value)


async def test_comment_face_runs_alongside_the_other_two(env):
    """三张面各跑各的：`--face all` 时不互相干扰（商品面/faq 面的计数各自独立）。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    env.comment_rows = [dict(r) for r in COMMENT_ROWS]
    outs = await job.run_faces('all', _faq_settings())

    assert len(outs) == 3, f"应有商品/faq/comment 三趟：{len(outs)}"
    assert outs[1].faq_embedded == 3 and outs[2].comment_embedded == 2


async def test_one_broken_face_does_not_starve_the_others(env):
    """🔴 现场抓到的那条：faq 面连不上源时，排在它后面的 comment 面**仍要跑**。
    原写法三面串行且不兜错 ⇒ faq 每趟抛异常 ⇒ comment 永远轮不到（一张面坏掉静默拖停另一张）。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    env.faq_unreachable = True
    env.comment_rows = [dict(r) for r in COMMENT_ROWS]
    outs = await job.run_faces('all', _faq_settings(), tolerate_failures=True)

    assert [o.comment_embedded for o in outs if o.comment_rows] == [2], 'faq 失败不该饿死 comment 面'
    with pytest.raises(RuntimeError):
        await job.run_faces('all', _faq_settings())      # 一次性测量档：失败要看得见


# ===== 批268 · Wave B / B3：批量嵌入落码（`Embedder.embed_many` → `/api/embed`）=====


def _product_text(row: dict[str, str]) -> str:
    """对齐作业喂给模型的那句文本 = `pms` 源行的 `name + subTitle + keywords`。

    ⚠️ 与主干的表达式重复了一次，是刻意的：判据要能**独立**说出"哪条向量属于哪条文本文本"，
    拿主干的表达式去验主干就永远验不出错位。
    """
    return f"{row['name']} {row['subTitle'] or ''} {row['keywords']}".strip()


async def test_batch_vectors_are_positionally_matched_to_their_own_product(env):
    """🔴 位置就是数据（简报把这条列为 B3 的第一格）：每条文档的向量必须由它自己的文本决定。

    这个失效方式是**静默**的 —— 错位的文档照样拿到 1024 维向量、照样过 `src_hash` 查重，
    ES 也不报错 ⇒ 只有"向量 ↔ 自己的文本"这一条断言抓得住。
    """
    env.pms = {i: {'name': f'无线降噪耳机 型号{i}', 'subTitle': f'批次-{i}', 'keywords': f'耳机 降噪 {i}'}
               for i in (1, 2, 3)}
    await _tick(env)

    assert (env.batch_calls, env.batch_docs) == (1, 3)
    for pid, f in env.pms.items():
        assert env.index[pid]['vec'] == fake_vec(_product_text(f)), f'{pid} 号拿到的是别人的向量'


async def test_batches_are_chunked_and_order_survives_the_chunk_boundary(env, monkeypatch):
    """一片 2 条 × 5 条 = 三片：分片边界上逐位对应不许断（`extend` 写反、每片重置都会红）。"""
    monkeypatch.setattr(job, 'Embedder', functools.partial(Embedder, batch_size=2))
    env.pms = {i: {'name': f'商品 编号{i}', 'subTitle': f'副标题{i}', 'keywords': f'kw{i}'} for i in range(1, 6)}
    await _tick(env)

    assert [len(part) for part in env.batch_seen] == [2, 2, 1], f'分片形状不对：{env.batch_seen}'
    assert env.batch_seen == [[_product_text(env.pms[i]) for i in part] for part in ([1, 2], [3, 4], [5])]
    for pid, f in env.pms.items():
        assert env.index[pid]['vec'] == fake_vec(_product_text(f)), f'跨片错位：{pid} 号'


async def test_failed_batch_writes_nothing_and_deletes_nothing(env):
    """🔴「别让一次批量失败演成一批删除」（简报点名的第三个坑）。

    这一趟同时有"要 embed 的行"和"要删的行"，把批量端点打坏 ⇒ 整趟必须抛，且⛔一条都不写、一条都不删。
    阳性对照 = 端点修好后同一份语料重跑 ⇒ 该删的真删掉、该写的真写进去（否则"0 删除"是恒真的）。
    """
    await _tick(env)
    assert set(env.index) == {1, 2}
    env.pms = {2: {'name': 'HLA海澜之家短袖T恤 男基础款', 'subTitle': '基础款', 'keywords': 'T恤 男装'},
               3: {'name': '新到的 Redmi K50', 'subTitle': '旗舰', 'keywords': '手机'}}   # 1 下架 / 2 改名 / 3 新增
    env.batch_status = 500
    env.put_calls = env.delete_calls = 0
    env.bulk_calls = env.bulk_indexed = env.bulk_deleted = 0

    with pytest.raises(RuntimeError, match='HTTP 500'):
        await _tick(env)
    assert (env.put_calls, env.delete_calls, env.bulk_calls) == (0, 0, 0), \
        f'批量失败却动了索引（bulk 也不许发）：{sorted(env.index)}'
    assert set(env.index) == {1, 2}, '旧向量被删/被覆写 = 一次失败演成一批改动'

    env.batch_status = 200
    res = await _tick(env)
    assert (res.deleted, res.embedded) == (1, 2) and set(env.index) == {2, 3}


async def test_batch_short_response_fails_loud_instead_of_zipping_wrong(env):
    """少回一条 = 错位 ⇒ 停（⛔ 不许"拿到几条算几条"，那正好把 B3 最大的坑放过去）。"""
    env.batch_short_by = 1
    with pytest.raises(RuntimeError, match='≠ 送出'):
        await _tick(env)
    assert env.created == 1 and (env.put_calls, env.bulk_calls) == (0, 0), \
        '建索引在 embed 之前是对的，但一条文档都不许写'


async def test_batch_wrong_dims_fails_loud(env):
    """维度闸与单条档同一条尺（§6.5 定稿 dims=1024）：批量档不许绕过它。"""
    env.batch_dims = 3
    with pytest.raises(RuntimeError, match='维度'):
        await _tick(env)
    assert env.put_calls == 0 and env.bulk_calls == 0, 'embed 失败 ⇒ 一条文档都不许写（bulk 也不许发）'


async def test_missing_batch_endpoint_fails_loud_instead_of_faking_success(env):
    """老版 ollama 没有 `/api/embed` ⇒ 照实抛。⛔ 不许"自动退回逐条"把这一趟蒙成绿：
    战役登记的读数是"批量档落地"，退回单条就等于没落地（批252 那档 7.03~7.23 doc/s 是**前**读数）。"""
    env.batch_status = 404
    with pytest.raises(RuntimeError, match='/api/embed'):
        await _tick(env)
    assert env.put_calls == 0 and env.bulk_calls == 0 and env.embed_calls == 0, '不许悄悄退回单条档'


# ===== 批274 · Wave B / B3b：写入档 `_bulk`（+ 写后一次 refresh） =====


async def test_writes_go_through_one_bulk_with_ndjson_shape(env):
    """批274 的形状现证：主写是**一次 `_bulk`**（`need` 的 upsert 与 `gone` 的 delete 合成一批），
    NDJSON 里动作行带 `{"index"/"delete": {...}}`、index 行后跟文档行。"""
    await _tick(env)                                 # 先建基（PMS 种子 1/2 两条）
    env.pms.pop(1)                                   # 1 下架 ⇒ 同趟既要有写也要有删
    env.pms[3] = {'name': '新到的 Redmi K50', 'subTitle': '旗舰', 'keywords': '手机'}
    env.bulk_seen.clear()
    res = await _tick(env)
    assert res.deleted == 1 and res.embedded == 1
    assert len(env.bulk_seen) == 1, f'need+gone 应合成一次 _bulk：{len(env.bulk_seen)} 批'
    lines = env.bulk_seen[0]
    heads = [next(iter(ln)) for ln in lines if 'index' in ln or 'delete' in ln]
    assert sorted(heads) == ['delete', 'index'], f'混批形状不对：{heads}'
    idx_line = next(ln for ln in lines if 'index' in ln)
    assert idx_line['index']['_index'] == 'ai_product_vector' and idx_line['index']['_id'] == '3'
    del_line = next(ln for ln in lines if 'delete' in ln)
    assert del_line['delete']['_id'] == '1'


async def test_bulk_partial_failure_raises_and_self_heals_next_tick(env):
    """`_bulk` 是**部分成功**（与 embed 档"批量失败 ⇒ 一条不写"语义不同，⛔ 别混）：
    注入 1 条 items 级失败 ⇒ 整趟 fail-loud 抛出（消息含失败条目）；
    已写的**不回滚**（阳性对照），失败的那条 `src_hash` 未对上 ⇒ **下个 tick 被重刷**（自愈）。"""
    env.pms = {1: {'name': 'A', 'subTitle': '', 'keywords': 'k1'},
               2: {'name': 'B', 'subTitle': '', 'keywords': 'k2'}}
    env.bulk_error_ids = {'1'}
    with pytest.raises(RuntimeError, match='失败条目'):
        await _tick(env)
    assert 2 in env.index and 1 not in env.index, '部分成功：已写的在、失败的没写（不回滚）'
    env.bulk_error_ids = set()
    res = await _tick(env)
    assert res.embedded == 1 and set(env.index) == {1, 2}, '失败的那条下个 tick 应被重刷（自愈）'


async def test_refresh_is_sent_once_after_writes_and_never_when_idle(env):
    """写后**显式 refresh 一次**（这就是"可见性 16 ms"档的来源）；幂等第二发**一次都不发**
    （没有新文档要可见 —— refresh 也是开销）。"""
    await _tick(env)
    assert env.refresh_calls == 1, '建索引那一趟写完应 refresh 一次'
    res = await _tick(env)
    assert res.embedded == 0 and env.refresh_calls == 1, '无写入的一趟不许 refresh'


async def test_bulk_chunk_splits_large_tranches(env, monkeypatch):
    """分片：把 `_BULK_CHUNK` 压到 2，5 条 need ⇒ 3 批（"一次全发"的写法在这条上红）。"""
    monkeypatch.setattr(job, '_BULK_CHUNK', 2)
    env.pms = {i: {'name': f'商品{i}', 'subTitle': '', 'keywords': f'k{i}'} for i in range(1, 6)}
    await _tick(env)
    assert env.bulk_calls == 3 and env.bulk_indexed == 5
