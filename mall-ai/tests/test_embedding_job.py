"""`jobs/embedding_job.py` 的离线判据：🔴 **只重刷变化集**（这是 ⑤-4 能不能进 1 分钟的关键形状）。

假 ES 是有状态的（PUT/DELETE 真的改内存里的索引），所以第二趟必须量到 0 次 embed；
若把 `src_hash` 比对摘掉，第二趟就会全量重 embed ⇒ 判据当场红。
"""

from __future__ import annotations

import json

import httpx
import pytest

from app.config import Settings
from jobs import embedding_job as job

PMS = {1: {'name': '小米8 全面屏游戏智能手机', 'subTitle': '6GB+64GB 黑色', 'keywords': '小米 手机'},
       2: {'name': 'HLA海澜之家短袖T恤', 'subTitle': '基础款', 'keywords': 'T恤 男装'}}


def _settings(tmp_url: str) -> Settings:
    return Settings(llm_base_url='http://x/v1', llm_model='m', llm_api_key='k', internal_token='t',
                    portal_base_url='http://p', es_base_url=tmp_url, ollama_base_url=tmp_url)


class FakeEs:
    """一个传输层同时扮 ES 与 Ollama，向量索引是有状态的 dict。"""

    def __init__(self, pms: dict[int, dict[str, str]]):
        self.pms = pms
        self.index: dict[int, dict] = {}
        self.embed_calls = 0
        self.put_calls = 0
        self.delete_calls = 0
        self.created = 0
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

    @staticmethod
    def _page(req: httpx.Request, hits: list[dict]) -> httpx.Response:
        """照真 ES 的口径按 `from/size` 切片 —— ⛔ 不做切片的话分页路径测不出来（会无限翻页）。"""
        body = json.loads(req.content.decode() or '{}')
        start, size = int(body.get('from') or 0), int(body.get('size') or 10)
        return httpx.Response(200, json={'hits': {'hits': hits[start:start + size]}})

    def transport(self) -> httpx.MockTransport:
        def handle(req: httpx.Request) -> httpx.Response:
            path, method = req.url.path, req.method
            if path.endswith('/api/embeddings'):
                self.embed_calls += 1
                return httpx.Response(200, json={'embedding': [0.5] * 1024})
            if path == '/pms/_search':
                return self._page(req, [
                    {'_source': {'id': pid, 'name': f['name'], 'subTitle': f['subTitle'], 'keywords': f['keywords']}}
                    for pid, f in sorted(self.pms.items())])
            if path.startswith('/ai_product_vector/_search'):
                if not self.index and not self.created:
                    return httpx.Response(404, json={'error': 'index_not_found'})
                return self._page(req, [
                    {'_source': {'product_id': pid, 'src_hash': d['src_hash']}} for pid, d in sorted(self.index.items())])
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
                return self._page(req, [
                    {'_id': doc_id, '_source': {'src_hash': d['src_hash']}}
                    for doc_id, d in sorted(self.faq_index.items())])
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
                return self._page(req, [
                    {'_id': doc_id, '_source': {'src_hash': d['src_hash']}}
                    for doc_id, d in sorted(self.comment_index.items())])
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
    fake = FakeEs(dict(PMS))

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
    assert env.created == 1 and env.put_calls == 2 and env.embed_calls == 2


async def test_second_tick_embeds_nothing(env):
    """🔴 全篇最要紧的一条：没变化就一次 embed 都不许发（否则每次全量重刷，⑤-4 必然超时）。"""
    await _tick(env)
    env.embed_calls = env.put_calls = 0
    res = await _tick(env)
    assert (res.to_embed, res.embedded, res.unchanged) == (0, 0, 2)
    assert env.embed_calls == 0 and env.put_calls == 0


async def test_only_the_changed_product_is_reembedded(env):
    await _tick(env)
    env.embed_calls = env.put_calls = 0
    env.pms[2]['name'] = 'HLA海澜之家短袖T恤 男基础款'      # 只改 2 号
    res = await _tick(env)
    assert res.to_embed == 1 and res.unchanged == 1
    assert env.embed_calls == 1 and env.put_calls == 1
    assert env.index[2]['src_hash'] != env.index[1]['src_hash']


async def test_unpublished_product_gets_deleted_from_vector_index(env):
    """下架的商品在 `pms` 里已经没了（importAll 有 publish 闸门）⇒ 向量索引必须跟着删，⛔ 不许留脏向量。"""
    await _tick(env)
    env.pms.pop(1)
    res = await _tick(env)
    assert res.deleted == 1 and env.delete_calls == 1
    assert set(env.index) == {2}


async def test_dry_run_touches_nothing(env):
    res = await _tick(env, dry=True)
    assert res.pms_docs == 2 and res.to_embed == 2
    assert env.put_calls == 0 and env.embed_calls == 0 and env.created == 0


async def test_missing_endpoints_fail_loud(monkeypatch):
    s = _settings('http://fake')
    s = Settings(**{**s.__dict__, 'es_base_url': None})
    with pytest.raises(RuntimeError):
        await job.run_tick(s)


# ===== 批116：分页拉全量（⛔ 单页截断会把有效行当"下架"真删） =====


async def test_search_readers_page_through_when_page_size_is_smaller_than_corpus(env, monkeypatch):
    """把页大小压到 2（假 ES 照 `from/size` 切片）逼出**循环本身**：
    商品面、向量状态面两条读路径都要翻页拉到 5 条，第二趟 0 重刷 0 误删。"""
    monkeypatch.setattr(job, '_SEARCH_PAGE', 2)
    env.pms = {i: {'name': f'商品{i}', 'subTitle': f'副{i}', 'keywords': f'k{i}'} for i in range(1, 6)}

    first = await _tick(env)
    assert (first.pms_docs, first.embedded, first.deleted) == (5, 5, 0)
    assert sorted(env.index) == [1, 2, 3, 4, 5]

    env.embed_calls = env.put_calls = env.delete_calls = 0
    second = await _tick(env)
    assert (second.to_embed, second.deleted) == (0, 0), f'向量状态面没读全：{second}'
    assert env.delete_calls == 0 and env.embed_calls == 0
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
    env.pms = {i: {'name': f'商品{i}', 'subTitle': '', 'keywords': f'k{i}'} for i in range(1, 200)}
    second = await _tick(env)
    assert second.deleted == 0 and env.delete_calls == 0, f'有效向量被当"下架"删了：{second}'
    assert second.embedded == 99, '新入列的 99 条该被补上（正确行为）'
    assert sorted(env.index) == list(range(1, 200))


async def test_comment_chunk_state_reads_past_one_thousand(env):
    """块级面同族：comment 一条评价一块，**超过旧单页 1000** 时单页读法漏读 ⇒ 那些块被当"待重刷"。
    语料 1001 条：第一趟全量 embed；第二趟守卫 = 0 重刷（旧码会重刷最后那 1 块，变异现证）。"""
    env.comment_rows = [{'id': i, 'productId': 26, 'productName': 'P', 'content': f'评价{i}', 'star': 5}
                        for i in range(1, 1002)]
    first = await job.run_comment_tick(_faq_settings(None))
    assert first.comment_embedded == 1001 and len(env.comment_index) == 1001

    before = env.embed_calls
    second = await job.run_comment_tick(_faq_settings(None))
    assert (second.comment_embedded, second.comment_deleted) == (0, 0), f'块状态没读全：{second}'
    assert env.embed_calls == before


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
    assert env.embed_calls == 3, "三块 ⇒ 三次 embed（切块口径变了这条会红）"


async def test_faq_second_tick_embeds_nothing(env):
    """🔴 增量不重刷：第二趟一次 embed 都不发（真读数，靠有状态假 ES）。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    await job.run_faq_tick(_faq_settings())
    before = env.embed_calls
    res = await job.run_faq_tick(_faq_settings())

    assert (res.faq_embedded, res.faq_unchanged) == (0, 3)
    assert env.embed_calls == before, "第二趟不该再 embed"


async def test_faq_changed_paragraph_only_reembeds_that_chunk(env):
    """改一条 FAQ 的两段里的一段 ⇒ 只有那一块重刷（块级指纹的意义）。"""
    env.faq_rows = [dict(r) for r in FAQ_ROWS]
    await job.run_faq_tick(_faq_settings())
    before = env.embed_calls
    env.faq_rows[0]['content'] = '七天无理由退货。\n超过七天请**联系在线客服**。'
    res = await job.run_faq_tick(_faq_settings())

    assert (res.faq_embedded, res.faq_unchanged) == (1, 2), f"应只重刷一块：{res}"
    assert env.embed_calls == before + 1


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
    assert env.embed_calls == 0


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
    assert env.embed_calls == 2
    doc = env.comment_index['5-0']
    assert doc['content'].startswith('续航很顶') and doc['product_name'] == 'Redmi K50' and doc['star'] == 5


async def test_comment_second_tick_embeds_nothing(env):
    env.comment_rows = [dict(r) for r in COMMENT_ROWS]
    await job.run_comment_tick(_faq_settings(None))
    before = env.embed_calls
    res = await job.run_comment_tick(_faq_settings(None))

    assert (res.comment_embedded, res.comment_unchanged) == (0, 2)
    assert env.embed_calls == before


async def test_comment_edit_reembeds_only_that_doc(env):
    env.comment_rows = [dict(r) for r in COMMENT_ROWS]
    await job.run_comment_tick(_faq_settings(None))
    before = env.embed_calls
    env.comment_rows[0]['content'] = '续航很顶，重度用一天还剩 10%（改过）。'
    res = await job.run_comment_tick(_faq_settings(None))

    assert (res.comment_embedded, res.comment_unchanged) == (1, 1)
    assert env.embed_calls == before + 1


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
