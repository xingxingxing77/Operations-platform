"""测试 `jobs/embedding_job.py`：它只应重刷内容有变化的文档，而不是每次全量重算向量。

夹具里的假 ES 是有状态的（PUT/DELETE 真的改内存里的索引 dict），所以内容未变时第二趟一次 embed 都不发；
如果去掉 `src_hash` 比对，第二趟就会全量重新嵌入，相关测试当场失败。

嵌入作业走批量接口（`Embedder.embed_many` → Ollama 的 `/api/embed`），因此计数断言看
`env.batch_calls`（请求次数）和 `env.batch_docs`（送出条数）。`env.embed_calls` 记录单条端点
`/api/embeddings` 的调用次数，只作回归哨兵：作业若退回逐条嵌入，断言它必须为 0 的测试就会失败。

作业按"面"（face）分别同步三类数据，由 `job.run_faces` 的 `--face` 参数选择：
商品（`pms` → `ai_product_vector`）、FAQ（`cms_help` → `ai_faq_vector`）、评价（`pms_comment` → `ai_comment_vector`）。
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
    """按文本内容派一条 1024 维向量，而不是按请求里的位置派。

    批量嵌入最容易出的错是向量与文档张冠李戴，而这种错位靠 `src_hash` 比对看不出来。
    让每条向量只由它自己的文本决定，`zip` 错一位才会被断言读出来；两条文本哪怕只差一个字，
    向量也必然不同。
    """
    seed = int(hashlib.sha1(text.encode('utf-8')).hexdigest()[:8], 16)
    return [float((seed + i * 37) % 997) / 997 for i in range(1024)]


def _fake_or_bad(text: str, dims: int | None) -> list[float]:
    """给了 `dims` 就返回该维度的向量，模拟模型输出维度与索引不匹配；否则按内容派正常向量。"""
    return fake_vec(text) if dims is None else [0.5] * dims


def _settings(tmp_url: str) -> Settings:
    return Settings(llm_base_url='http://x/v1', llm_model='m', llm_api_key='k', internal_token='t',
                    portal_base_url='http://p', es_base_url=tmp_url, ollama_base_url=tmp_url)


def _chunk_hits(index: dict[str, dict]) -> list[dict]:
    """块级索引的假 hits：每条的 `sort` 值是 `doc_id` 拆出的 `(行id, 块号)` 数值对，列表按它排序。

    真实 ES 按 sort 键的顺序返回，所以不能改用 `sorted(index.items())` 的字符串序
    （'10-0' < '2-0'），否则游标翻页的测试会在错误的顺序上通过。"""
    out = []
    for doc_id, d in index.items():
        row, chunk = (int(x) for x in doc_id.split('-'))
        out.append({'_id': doc_id, '_source': {'src_hash': d['src_hash']}, 'sort': [row, chunk]})
    return sorted(out, key=lambda h: tuple(h['sort']))


class FakeEs:
    """一个 httpx 传输层同时模拟 ES 与 Ollama，向量索引是内存里有状态的 dict。"""

    def __init__(self, pms: dict[int, dict[str, str]]):
        self.pms = pms
        self.index: dict[int, dict] = {}
        self.embed_calls = 0
        self.put_calls = 0
        self.delete_calls = 0
        self.created = 0
        # 批量嵌入：请求次数 / 送出条数 / 每次送进来的文本，用于核对分片形状与顺序
        self.batch_calls = 0
        self.batch_docs = 0
        self.batch_seen: list[list[str]] = []
        self.batch_status = 200
        self.batch_dims: int | None = None      # 指定时返回该维度，模拟模型与索引的维度不匹配
        self.batch_short_by = 0                  # >0 时少返回那么多条，模拟向量与文档错位
        # 写入走 `_bulk` 之后的计数与请求形状；`put_calls`/`delete_calls`（逐条端点）只作回归哨兵：
        # 主写若退回逐条 PUT/DELETE，断言它们为 0 的测试就会失败，与上面的 `embed_calls` 同理。
        self.bulk_calls = 0
        self.bulk_indexed = 0
        self.bulk_deleted = 0
        self.bulk_seen: list[list[dict]] = []
        self.bulk_status = 200
        self.bulk_error_ids: set[str] = set()   # 这些 _id 返回条目级错误，模拟 ES 的部分成功
        self.refresh_calls = 0
        # FAQ 同步：源数据行（由 admin 内部接口返回），索引按块级文档 id 组织
        self.faq_rows: list[dict] = []
        self.faq_index: dict[str, dict] = {}
        self.faq_put_calls = 0
        self.faq_delete_calls = 0
        self.faq_created = 0
        self.faq_unreachable = False
        # 评价同步：源数据行（由 portal 的内部只读接口 `/internal/comment/for-index` 返回），索引按块级文档 id 组织
        self.comment_rows: list[dict] = []
        self.comment_index: dict[str, dict] = {}
        self.comment_put_calls = 0
        self.comment_delete_calls = 0
        self.comment_created = 0
        self.comment_unreachable = False
        # 每次 `_search` 的请求体，用于核对翻页游标是否真的推进
        self.search_bodies: list[dict] = []

    def _page(self, req: httpx.Request, hits: list[dict]) -> httpx.Response:
        """按真实 ES 的 `search_after` 语义翻页：每条 hit 在构造处自带 `sort` 值，
        有 `search_after` 时只保留 sort 值大于游标的条目，再按 `size` 切片返回。

        少了游标过滤就测不出翻页逻辑（会无限翻页）；不先按 sort 键排序给出的是假信心
        （真实 ES 按 sort 键顺序返回，块级索引里 `doc_id` 的字符串序不等于数值序）。"""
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
        """处理 `_bulk` 的 NDJSON 请求：`{"index": {...}}` 后跟文档行，`{"delete": {...}}` 只有一行，
        两种动作允许混在同一批里。记录请求形状与计数；`bulk_error_ids` 里的 `_id` 返回条目级错误
        且不写入内存索引，用来模拟 ES 的部分成功。"""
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
            # ===== faq 面：cms_help 内容同步到 ai_faq_vector =====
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
            # ===== comment 面：pms_comment 评价同步到 ai_comment_vector =====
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
    # 逐行拷一份（原先是 `dict(PMS)` 浅拷贝）：`test_only_the_changed_product_is_reembedded`
    # 会就地改 `env.pms[2]['name']`，浅拷贝下改到的正是模块级 `PMS` 里的那个 dict，后续测试拿到的
    # 就是已经改过的种子行，"我改了一条所以它该重刷"的对照不再成立。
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
    # 主写走 `_bulk`：两条数据一次批量写完；逐条 `put_calls` 只作回归哨兵，退回逐条写入就会失败。
    assert (env.bulk_calls, env.bulk_indexed) == (1, 2), '两条应一次 _bulk 写完'
    assert env.put_calls == 0, '绊线：主写不许退回逐条 PUT'
    # 两条数据走批量请求：只发一次 `/api/embed`、送出两条；改成逐条嵌入时这里的 embed_calls 会是 2。
    assert (env.batch_calls, env.batch_docs) == (1, 2), f'两条 < 一片 ⇒ 只许发一次批量请求'
    assert env.embed_calls == 0, '绊线：对齐作业不许再退回逐条 /api/embeddings'


async def test_second_tick_embeds_nothing(env):
    """增量同步的核心约束：内容没变化时一次 embed 都不发，否则每轮全量重刷，作业必然超时。"""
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
    """商品源里的 `productCategoryName` 必须写进向量索引的 `category_name` 字段。

    曾经的缺陷：构造索引文档时把 `'category_name': ''` 写死，且 `fetch_pms` 的 `_source` 里根本没请求
    这个字段，结果是生产索引里该字段恒为空，商品面那条按类目匹配的 BM25 字段永远不参与检索。
    这里断言的是值真的写进了索引文档，而不是代码里那行存在。
    """
    await _tick(env)
    assert env.index[1]['category_name'] == '手机'
    assert env.index[2]['category_name'] == 'T恤'


async def test_category_only_edit_reembeds_that_doc(env):
    """只改类目也必须重写那一篇文档 —— 内容指纹 `src_hash` 由四段拼成，类目是其中一段。

    类目不进嵌入文本（向量只由 name/sub_title/keywords 决定），所以它必须进指纹；否则
    "只改类目"永远写不进索引：文档停在旧值上，还会被统计成未变化。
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
    """商品下架后就不再出现在 `pms` 源查询结果里（源侧按发布状态过滤），向量索引里的对应文档必须跟着删除，不留脏向量。"""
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


# ===== 分页读全量（只读一页会把没出现在该页的有效数据当成"已下架"真删） =====


async def test_search_readers_page_through_when_page_size_is_smaller_than_corpus(env, monkeypatch):
    """把页大小压到 2（假 ES 按 `search_after` 游标切片）来逼出翻页循环本身：
    商品源和已有向量状态这两条读路径都要翻页取满 5 条，第二趟既不重刷也不误删。"""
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
    """只读一页时，按 id 升序的首页会被新上架的低 id 商品占满，id 较大的在售商品被挤出该页，
    于是被判定为"已下架"并真删，清掉的却是仍然有效的向量。

    语料 100 条起步（刚好装满旧的单页），第二趟在前面插进 99 条新品（共 199 条）。
    期望是读完全部数据之后 0 删除；换成只读一页的写法会误删 id 101~199 这 99 条有效向量。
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
    """同一类问题出现在块级索引：一条评价切一块，块数超过旧的单页上限 1000 时状态读不全，
    漏掉的块会被当成需要重刷。语料 1001 块：第一趟全量嵌入，第二趟应当 0 重刷
    （只读一页的写法会重刷最后那 1 块）。"""
    env.comment_rows = [{'id': i, 'productId': 26, 'productName': 'P', 'content': f'评价{i}', 'star': 5}
                        for i in range(1, 1002)]
    first = await job.run_comment_tick(_faq_settings(None))
    assert first.comment_embedded == 1001 and len(env.comment_index) == 1001
    # 1001 块按每批 64 条切分 = 16 次批量请求，而不是 1001 次单条请求
    assert env.embed_calls == 0 and env.batch_calls == 16 and env.batch_docs == 1001

    before = (env.batch_calls, env.batch_docs)
    second = await job.run_comment_tick(_faq_settings(None))
    assert (second.comment_embedded, second.comment_deleted) == (0, 0), f'块状态没读全：{second}'
    assert (env.batch_calls, env.batch_docs) == before


# ===== 翻页从 `from/size` 改为 `search_after`（突破单次 1 万条的结果窗口上限） =====


async def test_reader_pulls_past_the_old_from_size_window(env, monkeypatch):
    """用 `from/size` 翻页时 `offset+page_size > 10000` 会抛错（`_MAX_RESULT_WINDOW`），10500 条根本读不完。
    改成 `search_after` 之后没有窗口上限：页大小 500，21 页读完且不重复（用 `set` 逐条比对）。"""
    monkeypatch.setattr(job, '_SEARCH_PAGE', 500)
    env.pms = {i: {'name': f'商品{i}', 'subTitle': '', 'keywords': f'k{i}'} for i in range(1, 10501)}
    async with httpx.AsyncClient() as client:
        pms = await job.fetch_pms(client, 'http://fake')
    assert len(pms) == 10500 and set(pms) == set(range(1, 10501))
    # 21 满页 + 第 22 页空页（页满才续翻，末页不满即停 —— 整除时多翻一次是游标式的正常代价）
    assert len([b for b in env.search_bodies if b.get('size') == 500]) == 22


async def test_reader_sends_the_cursor_from_the_previous_pages_last_hit(env, monkeypatch):
    """从请求体核对游标推进：第 1 页不带 `search_after`，第 2 页的 `search_after` 等于第 1 页最后一条的
    `sort` 值 —— 这个值取自上一轮的响应，而不是在本地重新算出来的。"""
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
    """每条结果的 sort 值是下一页游标的来源，查询没带显式 sort 就无法推进翻页，
    因此在发出任何请求之前直接拒绝。"""
    calls: list = []

    def handle(req: httpx.Request) -> httpx.Response:
        calls.append(req.url.path)
        return httpx.Response(200, json={'hits': {'hits': []}})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
        with pytest.raises(RuntimeError, match='显式 sort'):
            await job._search_all(client, 'http://x', 'idx', {'query': {'match_all': {}}})
    assert calls == []


async def test_search_all_refuses_a_stalled_cursor_instead_of_looping_forever():
    """后端忽略 `search_after` 时每页返回同样内容，第二页末尾的 sort 值和第一页相同，此时必须判定游标停滞并抛错。

    不能放任它继续翻页：读错数据还能纠正，长驻作业陷入无限循环比当场报错严重得多。
    """
    def handle(req: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={'hits': {'hits': [
            {'_source': {}, 'sort': [1]}, {'_source': {}, 'sort': [2]}]}})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
        with pytest.raises(RuntimeError, match='游标停滞'):
            await job._search_all(client, 'http://x', 'idx', {'sort': [{'id': 'asc'}]}, page_size=2)


async def test_search_all_refuses_a_full_page_whose_last_hit_has_no_sort_value():
    """一页返回满但每条结果都不带 `sort` 值时拿不到下一页游标，必须抛错
    （常见原因是 sort 没真正发进请求体，或后端没把 sort 值回传）。"""
    def handle(req: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={'hits': {'hits': [{'_source': {}}, {'_source': {}}]}})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
        with pytest.raises(RuntimeError, match='没有 sort 值'):
            await job._search_all(client, 'http://x', 'idx', {'sort': [{'id': 'asc'}]}, page_size=2)


# ===== FAQ 面：把 cms_help 内容切块同步到 ai_faq_vector 向量索引 =====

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
    # 旧形状是 embed_calls == 3（三块 = 三次单条请求）；批量请求下三块一次送完。
    assert (env.batch_calls, env.batch_docs) == (1, 3), '三块一片装得下 ⇒ 一次批量请求'
    assert env.embed_calls == 0, '绊线：faq 面与商品面共用同一条批量档'
    # 逐位对应：每块拿到的向量必须由它自己的文本决定，错位时 src_hash 比对看不出来
    for c in job._faq_chunks(env.faq_rows):
        assert env.faq_index[c['doc_id']]['vec'] == fake_vec(c['embed_text']), c['doc_id']


async def test_faq_second_tick_embeds_nothing(env):
    """增量不重刷：内容没变的第二趟一次 embed 都不发，计数来自有状态的假 ES。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    await job.run_faq_tick(_faq_settings())
    before = (env.batch_calls, env.batch_docs)
    res = await job.run_faq_tick(_faq_settings())

    assert (res.faq_embedded, res.faq_unchanged) == (0, 3)
    assert (env.batch_calls, env.batch_docs) == before, "第二趟不该再 embed"


async def test_faq_changed_paragraph_only_reembeds_that_chunk(env):
    """一条 FAQ 切成两块，只改其中一段就只重刷那一块 —— 按块算指纹才有这个效果。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    await job.run_faq_tick(_faq_settings())
    before = env.batch_docs
    env.faq_rows[0]['content'] = '七天无理由退货。\n超过七天请**联系在线客服**。'
    res = await job.run_faq_tick(_faq_settings())

    assert (res.faq_embedded, res.faq_unchanged) == (1, 2), f"应只重刷一块：{res}"
    assert env.batch_docs == before + 1


async def test_faq_removed_row_deletes_its_chunks(env):
    """FAQ 被删除或下架（源接口不再返回它）时，它切出的块必须从向量索引里一并删掉，不留脏向量。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    await job.run_faq_tick(_faq_settings())
    env.faq_rows = [dict(FAQ_ROWS[1])]
    res = await job.run_faq_tick(_faq_settings())

    # faq_docs 统计本轮读到的向量文档数（与商品面的 vector_docs 同义），所以是 3 而不是 1；删除结果看索引状态
    assert (res.faq_deleted, res.faq_docs) == (2, 3)
    assert sorted(env.faq_index) == ['8-0']


async def test_faq_face_skips_when_source_not_configured(env):
    """没配置 `mall.ai.admin.base-url` 时视为 FAQ 同步未启用：跳过且不抛错，其余同步照常运行。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    res = await job.run_faq_tick(_faq_settings(admin=None))

    assert (res.faq_rows, res.faq_embedded, env.faq_created) == (0, 0, 0)
    assert env.embed_calls == 0 and env.batch_calls == 0


async def test_faq_source_error_fails_loud(env):
    """FAQ 源接口返回 503 时这一趟要明确失败并抛出，不能当成"没有 FAQ"，否则会把整个索引悄悄清空。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    env.faq_unreachable = True
    with pytest.raises(RuntimeError) as e:
        await job.run_faq_tick(_faq_settings())
    assert 'FAQ 源失败' in str(e.value) or 'HTTP 503' in str(e.value), str(e.value)


# ===== 评价面：把 pms_comment 的评论同步到 ai_comment_vector 向量索引 =====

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
    # 旧写法是 embed_calls == 2（两条 = 两次单条请求）；批量请求把两条合成一次送出。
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
    """评价正文被清空（或整条被删）时，它在向量索引里的文档必须一并消失，不留脏向量。"""
    env.comment_rows = [dict(r) for r in COMMENT_ROWS]
    await job.run_comment_tick(_faq_settings(None))
    env.comment_rows = [dict(COMMENT_ROWS[1])]
    res = await job.run_comment_tick(_faq_settings(None))

    assert res.comment_deleted == 1
    assert sorted(env.comment_index) == ['6-0']


async def test_comment_source_error_fails_loud(env):
    """评价源接口返回 500 时这一趟要明确失败并抛出，不能当成"没有评价"，否则会把整个索引清空。"""
    env.comment_rows = [dict(r) for r in COMMENT_ROWS]
    env.comment_unreachable = True
    with pytest.raises(RuntimeError) as e:
        await job.run_comment_tick(_faq_settings(None))
    assert '评价源失败' in str(e.value) or 'HTTP 500' in str(e.value), str(e.value)


async def test_comment_face_runs_alongside_the_other_two(env):
    """三面各跑各的：用 `--face all` 一次跑完时互不干扰，商品面、faq 面、评价面的计数各自独立。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    env.comment_rows = [dict(r) for r in COMMENT_ROWS]
    outs = await job.run_faces('all', _faq_settings())

    assert len(outs) == 3, f"应有商品/faq/comment 三趟：{len(outs)}"
    assert outs[1].faq_embedded == 3 and outs[2].comment_embedded == 2


async def test_one_broken_face_does_not_starve_the_others(env):
    """faq 面连不上源时，排在它后面的 comment 面仍要跑完。
    三面串行且不做容错时，faq 面每趟都抛异常，comment 面永远轮不到 —— 一面坏掉会静默拖停另一面。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    env.faq_unreachable = True
    env.comment_rows = [dict(r) for r in COMMENT_ROWS]
    outs = await job.run_faces('all', _faq_settings(), tolerate_failures=True)

    assert [o.comment_embedded for o in outs if o.comment_rows] == [2], 'faq 失败不该饿死 comment 面'
    with pytest.raises(RuntimeError):
        await job.run_faces('all', _faq_settings())      # 不开容错时：某一面失败要向上抛出，不能被吞掉


# ===== 批量嵌入（`Embedder.embed_many` → Ollama 的 `/api/embed`）=====


def _product_text(row: dict[str, str]) -> str:
    """嵌入作业喂给模型的文本 = `pms` 源行的 `name + subTitle + keywords` 拼接。

    这里刻意重复了生产代码里的表达式：测试要能独立说出"哪条向量对应哪段文本"，
    用生产代码自己的表达式去验证它，就永远发现不了错位。
    """
    return f"{row['name']} {row['subTitle'] or ''} {row['keywords']}".strip()


async def test_batch_vectors_are_positionally_matched_to_their_own_product(env):
    """批量响应按位置对应文档，所以每条文档的向量必须由它自己的文本决定。

    错位是静默的 —— 拿错向量的文档照样是 1024 维、照样通过 `src_hash` 比对，ES 也不报错，
    只有"这条向量等于这段文本算出来的向量"这一条断言能发现它。
    """
    env.pms = {i: {'name': f'无线降噪耳机 型号{i}', 'subTitle': f'批次-{i}', 'keywords': f'耳机 降噪 {i}'}
               for i in (1, 2, 3)}
    await _tick(env)

    assert (env.batch_calls, env.batch_docs) == (1, 3)
    for pid, f in env.pms.items():
        assert env.index[pid]['vec'] == fake_vec(_product_text(f)), f'{pid} 号拿到的是别人的向量'


async def test_batches_are_chunked_and_order_survives_the_chunk_boundary(env, monkeypatch):
    """每次请求 2 条、共 5 条 = 三批：批次边界上也要逐位对应，拼接写反或每批重置下标都会让这条断言失败。"""
    monkeypatch.setattr(job, 'Embedder', functools.partial(Embedder, batch_size=2))
    env.pms = {i: {'name': f'商品 编号{i}', 'subTitle': f'副标题{i}', 'keywords': f'kw{i}'} for i in range(1, 6)}
    await _tick(env)

    assert [len(part) for part in env.batch_seen] == [2, 2, 1], f'分片形状不对：{env.batch_seen}'
    assert env.batch_seen == [[_product_text(env.pms[i]) for i in part] for part in ([1, 2], [3, 4], [5])]
    for pid, f in env.pms.items():
        assert env.index[pid]['vec'] == fake_vec(_product_text(f)), f'跨片错位：{pid} 号'


async def test_failed_batch_writes_nothing_and_deletes_nothing(env):
    """一次批量失败不能演变成一批索引改动。

    这一趟同时有"要重新嵌入的行"和"要删的行"，把批量端点打坏时整趟必须抛错，且一条都不写、一条都不删。
    随后把端点恢复正常再跑同一份数据，验证该删的真删掉、该写的真写进去 ——
    否则"0 删除"这个断言会因为压根没走到删除分支而恒成立。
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
    """模型少返回一条向量就意味着文档与向量错位，必须抛错停下；"拿到几条算几条"恰好会放过这种错位。"""
    env.batch_short_by = 1
    with pytest.raises(RuntimeError, match='≠ 送出'):
        await _tick(env)
    assert env.created == 1 and (env.put_calls, env.bulk_calls) == (0, 0), \
        '建索引在 embed 之前是对的，但一条文档都不许写'


async def test_batch_wrong_dims_fails_loud(env):
    """批量嵌入要和单条嵌入一样校验向量维度（索引约定 1024 维），批量路径不许绕过这个校验。"""
    env.batch_dims = 3
    with pytest.raises(RuntimeError, match='维度'):
        await _tick(env)
    assert env.put_calls == 0 and env.bulk_calls == 0, 'embed 失败 ⇒ 一条文档都不许写（bulk 也不许发）'


async def test_missing_batch_endpoint_fails_loud_instead_of_faking_success(env):
    """老版 Ollama 没有 `/api/embed` 时照实抛错，不许自动退回逐条嵌入让这一趟看起来成功：
    环境里根本没有批量接口就说明批量嵌入用不了，退回单条会把问题藏起来，之前按批量算出的吞吐数据也不再适用。"""
    env.batch_status = 404
    with pytest.raises(RuntimeError, match='/api/embed'):
        await _tick(env)
    assert env.put_calls == 0 and env.bulk_calls == 0 and env.embed_calls == 0, '不许悄悄退回单条档'


# ===== 写入走 `_bulk`（写后显式 refresh 一次） =====


async def test_writes_go_through_one_bulk_with_ndjson_shape(env):
    """写入形状：一轮同步里的新增与删除合成一次 `_bulk` 请求，
    NDJSON 里动作头是 `{"index": {...}}` 或 `{"delete": {...}}`，index 动作后面紧跟文档行。"""
    await _tick(env)                                 # 先跑一轮，把种子里的 1、2 两条写进索引
    env.pms.pop(1)                                   # 下架 1 号，让同一轮里既有写入也有删除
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
    """`_bulk` 允许部分成功，语义与嵌入的"批量失败就一条都不写"不同，不要混用：
    注入 1 条条目级失败时整趟抛错，错误信息里带上失败的条目；已经写进去的不回滚。
    失败那条因为 `src_hash` 没对上，下一个 tick 会把它重新写入。"""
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
    """写入之后显式 refresh 一次，让新文档马上可被检索；第二趟没有写入，一次都不发
    （没有新文档需要可见，而 refresh 本身也有开销）。"""
    await _tick(env)
    assert env.refresh_calls == 1, '建索引那一趟写完应 refresh 一次'
    res = await _tick(env)
    assert res.embedded == 0 and env.refresh_calls == 1, '无写入的一趟不许 refresh'


async def test_bulk_chunk_splits_large_tranches(env, monkeypatch):
    """把 `_BULK_CHUNK` 压到 2，5 条待写数据应拆成 3 批发送；一次全发的写法在这条断言上会失败。"""
    monkeypatch.setattr(job, '_BULK_CHUNK', 2)
    env.pms = {i: {'name': f'商品{i}', 'subTitle': '', 'keywords': f'k{i}'} for i in range(1, 6)}
    await _tick(env)
    assert env.bulk_calls == 3 and env.bulk_indexed == 5
