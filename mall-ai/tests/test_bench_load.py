"""基准语料灌载器 + 评测器索引名替换参数的单元测试。

全部走模拟传输（不请求真实 ES / ollama）—— 这里测的是我方发出的请求形状、防护栏与对账逻辑；
对真实索引的写入读数产生于运行 `jobs/bench_load.py` 之时，不在本文件覆盖范围。
"""

from __future__ import annotations

import json

import httpx
import pytest

from app.retrieval.es_hybrid import INDEX as PROD_PRODUCT_INDEX
from app.retrieval.es_hybrid import MAPPING
from app.retrieval.faq_face import FAQ_INDEX
from app.retrieval.comment_face import COMMENT_INDEX
from app.retrieval.service import FACES, HybridSearch
from jobs import bench_load as bl
from jobs import corpus_gen as cg

PROPS = set(MAPPING["mappings"]["properties"])


class FakeEs:
    """模拟 ES 与模拟 ollama，把每次请求记下来供断言。"""

    def __init__(self, *, index_exists=False, count=None, vectors="ok", bulk_errors=False,
                 embed_status=200):
        self.requests: list[tuple[str, str]] = []
        self.bulks: list[list[dict]] = []
        self.index_exists = index_exists
        self.count = count
        self.vectors = vectors
        self.bulk_errors = bulk_errors
        self.embed_status = embed_status

    def transport(self) -> httpx.MockTransport:
        def handle(request: httpx.Request) -> httpx.Response:
            path, method = request.url.path, request.method
            self.requests.append((method, path))
            if path.endswith("/api/embed"):
                if self.embed_status != 200:      # 模拟这版 ollama 不支持 /api/embed
                    return httpx.Response(self.embed_status, text="404 page not found")
                body = json.loads(request.content.decode())
                n = len(body["input"])
                if self.vectors == "short":
                    n = max(0, n - 1)
                elif self.vectors == "baddims":
                    return httpx.Response(200, json={"embeddings": [[0.0] * 512] * n})
                return httpx.Response(200, json={"embeddings": [[0.0] * 1024] * n})
            if path == "/_bulk":
                lines = request.content.decode().strip().split("\n")
                docs = [json.loads(lines[i + 1]) for i in range(0, len(lines), 2)]
                self.bulks.append(docs)
                if self.bulk_errors:
                    return httpx.Response(200, json={"errors": True, "items": [
                        {"index": {"status": 400, "error": {"reason": "mapper_parsing_exception"}}}
                        for _ in docs]})
                return httpx.Response(200, json={"errors": False,
                                                 "items": [{"index": {"status": 201}} for _ in docs]})
            if path.endswith("/_count"):
                total = self.count if self.count is not None else sum(len(b) for b in self.bulks)
                return httpx.Response(200, json={"count": total})
            if path.endswith("/_refresh"):
                return httpx.Response(200, json={"ok": True})
            if path.startswith("/ai_bench") or path.startswith("/pms"):
                if method == "GET":
                    if self.index_exists:
                        return httpx.Response(200, json={"settings": {}})
                    return httpx.Response(404, json={"error": "index_not_found_exception"})
                if method == "DELETE":
                    self.index_exists = False
                    return httpx.Response(200, json={"acknowledged": True})
                if method == "PUT":
                    self.index_exists = True
                    self.put_body = json.loads(request.content.decode())
                    return httpx.Response(200, json={"acknowledged": True})
            return httpx.Response(200, json={})
        return httpx.MockTransport(handle)

    def client(self) -> httpx.AsyncClient:
        return httpx.AsyncClient(transport=self.transport(), trust_env=False)


@pytest.mark.parametrize("bad", [PROD_PRODUCT_INDEX, FAQ_INDEX, COMMENT_INDEX, "pms"])
def test_guard_refuses_every_production_index(bad):
    """四条生产索引逐一点名拒写；去掉这层护栏，`--recreate` 就会去删线上的 RAG 索引。"""
    with pytest.raises(bl.LoadError, match="拒写生产索引"):
        bl.guard_index(bad)


def test_guard_accepts_the_bench_index():
    assert bl.guard_index(bl.BENCH_INDEX_DEFAULT) == bl.BENCH_INDEX_DEFAULT


def test_vector_doc_writes_only_mapped_fields():
    """写入字段必须都在 MAPPING 内：多写一个键 ⇒ ES 动态映射出新字段，基准索引结构比生产"更好"，对比实验失去意义。"""
    doc = cg.gen_products(1, seed=7)[0]
    assert set(bl.vector_doc(doc)) - {"vec"} <= PROPS


def test_vector_doc_keeps_real_publish_and_delete_flags():
    """反向验证位：如果这里像 `embedding_job.py` 那样把上下架标记硬编码为 1/0，下架文档的标记就丢了，
    "kNN 不带 filter 会召回下架商品"那条测试将因无数据可召而恒真。"""
    off = [d for d in cg.gen_products(200, seed=7) if d.publish_status == 0][0]
    got = bl.vector_doc(off)
    assert got["publish_status"] == 0 and got["product_id"] == off.id


def test_bulk_lines_shape():
    docs = [{"product_id": 900001, "name": "A"}, {"product_id": 900002, "name": "B's"}]
    raw = bl.bulk_lines("ai_bench_product_vector", docs)
    assert raw.endswith("\n"), "NDJSON 结尾不带换行 ES 会 400"
    lines = raw.strip().split("\n")
    assert len(lines) == 4
    assert json.loads(lines[0]) == {"index": {"_index": "ai_bench_product_vector", "_id": "900001"}}
    assert json.loads(lines[3])["name"] == "B's", "中文/引号必须原样（ensure_ascii=False）"


@pytest.mark.asyncio
async def test_embed_batch_count_mismatch_raises():
    fake = FakeEs(vectors="short")
    async with fake.client() as client:
        with pytest.raises(bl.LoadError, match="错位"):
            await bl.embed_batch(client, "http://o", "bge-m3:latest", ["a", "b", "c"])


@pytest.mark.asyncio
async def test_embed_batch_dims_mismatch_raises():
    fake = FakeEs(vectors="baddims")
    async with fake.client() as client:
        with pytest.raises(bl.LoadError, match="维度"):
            await bl.embed_batch(client, "http://o", "bge-m3:latest", ["a"])


@pytest.mark.asyncio
async def test_embed_batch_404_is_reported_not_faked():
    fake = FakeEs(embed_status=404)
    async with fake.client() as client:
        with pytest.raises(bl.LoadError, match="/api/embed"):
            await bl.embed_batch(client, "http://o", "bge-m3:latest", ["a"])


@pytest.mark.asyncio
async def test_flush_bulk_surfaces_item_errors():
    """`errors=true` 时必须把失败原因抛出来，不能因为 HTTP 200 就当作写入成功。"""
    fake = FakeEs(bulk_errors=True)
    async with fake.client() as client:
        with pytest.raises(bl.LoadError, match="mapper_parsing"):
            await bl.flush_bulk(client, "http://e", "ai_bench_product_vector",
                                [{"product_id": 1, "vec": [0.0] * 1024}])


@pytest.mark.asyncio
async def test_ensure_index_does_not_rebuild_existing():
    fake = FakeEs(index_exists=True)
    async with fake.client() as client:
        out = await bl.ensure_index(client, "http://e", "ai_bench_product_vector", recreate=False)
    assert out["created"] is False
    assert ("PUT", "/ai_bench_product_vector") not in fake.requests, "没给 --recreate 却重建了"


@pytest.mark.asyncio
async def test_ensure_index_recreate_uses_the_production_mapping():
    fake = FakeEs(index_exists=True)
    async with fake.client() as client:
        await bl.ensure_index(client, "http://e", "ai_bench_product_vector", recreate=True)
    assert ("DELETE", "/ai_bench_product_vector") in fake.requests
    assert fake.put_body == MAPPING, "基准索引用了另一套 mapping ⇒ A/B 读的是两套结构，不是数据量"


@pytest.mark.asyncio
async def test_run_end_to_end_chunks_and_reconciles():
    fake = FakeEs()
    async with fake.client() as client:
        report = await bl.run(8, 7, "ai_bench_product_vector", "http://e", "http://o", "bge-m3:latest",
                              embed_batch_size=4, bulk_chunk=5, recreate=True, client=client)
    assert report["products"] == 8 and report["written"] == 8
    assert [len(b) for b in fake.bulks] == [5, 3], "批量切块不对（500/尾数那一档）"
    assert report["countMatches"] and report["countExpectation"] == "exact"
    assert report["indexCreated"]["created"] is True


@pytest.mark.asyncio
async def test_run_fails_loud_when_count_is_short():
    """对账不通过时测试必须失败 —— 「写了多少」不信任本地请求计数，要以索引自身的 count 为准。"""
    fake = FakeEs(count=5)
    async with fake.client() as client:
        report = await bl.run(8, 7, "ai_bench_product_vector", "http://e", "http://o", "bge-m3:latest",
                              embed_batch_size=4, bulk_chunk=5, recreate=True, client=client)
    assert report["countMatches"] is False and report["countAfter"] == 5


@pytest.mark.asyncio
async def test_run_refuses_protected_index_before_any_request():
    fake = FakeEs()
    async with fake.client() as client:
        with pytest.raises(bl.LoadError):
            await bl.run(2, 7, PROD_PRODUCT_INDEX, "http://e", "http://o", "bge-m3:latest",
                         embed_batch_size=4, bulk_chunk=5, recreate=True, client=client)
    assert fake.requests == [], "拒收之前就已经发过请求了"


# —— 评测器的索引名替换参数（`HybridSearch`）——

def _service(recorder_client: httpx.AsyncClient, **kw) -> HybridSearch:
    return HybridSearch(recorder_client, "http://es", "http://ollama", **kw)


def test_index_overrides_apply_per_face_and_leave_the_others_alone():
    """只覆盖商品面的索引名 ⇒ faq / comment 仍走生产索引名，不允许一次替换全部三面。"""
    client = httpx.AsyncClient(transport=httpx.MockTransport(lambda r: httpx.Response(200, json={})),
                               trust_env=False)
    svc = _service(client, index_overrides={"product": "ai_bench_product_vector"})
    assert svc._es["product"].index == "ai_bench_product_vector"
    assert svc._es["faq"].index == FAQ_INDEX and svc._es["comment"].index == COMMENT_INDEX


def test_default_construction_is_byte_identical_to_production_indices():
    """对照用例：不传 overrides ⇒ 三面索引名逐字等于 `FACES` 里配置的三份 ⇒ 线上行为一字没变。"""
    client = httpx.AsyncClient(transport=httpx.MockTransport(lambda r: httpx.Response(200, json={})),
                               trust_env=False)
    svc = _service(client)
    assert {k: es.index for k, es in svc._es.items()} == {k: f.index for k, f in FACES.items()}
