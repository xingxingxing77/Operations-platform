"""①-1（批321）评测器**候选池限制到标注 id 空间** —— `filter_overrides` 接缝的判据。

动机（D100 / 批318 四臂）：标注集引用的合成 id 全在 900001~910000；往 bench 池里只加那 20 条
**无标注**真商品（id 26-45）⇒ colloquial nDCG -9.02%（0.6707 → 0.6102）。池闸把候选池限制回
标注 id 空间（`product_id >= 900000`），就只剩 20 条真商品之外那一个变量可被观测。

这件接缝的失效模式只有三条，判据照着摆：
  1. **池闸没落到请求体**（BM25 或 kNN 任一路）⇒ 四臂读出来和"没加闸"逐字相同，看着像"闸没用"
     ⇒ 甲组直接钉两路的请求体（`bool.filter` / `knn.filter`）；
  2. **缺省路径悄悄变了** ⇒ "不带闸 = 生产逐字同形"的承诺破了（批270 defaults 纪律的同一条）
     ⇒ 乙组是阳性对照：缺省时两路都是那两把在售闸、且 `filter_overrides` 为空表；
  3. **池闸漏到别的面**（面隔离破了）⇒ faq/comment 的请求体跟着被改 ⇒ 丙组钉死。

变异位（收口时逐发跑，读数见 `logs/2026-10-12-批321-*.md`）：
  M1 `service.py` 的 `gates` 不接 `filter_overrides`（回到 `[*face.filters, *price_filters]`） ⇒ 甲组红
  M2 `jobs/bench_eval.py:pool_filter_overrides` 恒返回 `None` ⇒ 丁组红（档位推导两条）
  M3 闸不按面取、所有面共用同一份覆盖 ⇒ 丙组红
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

import httpx

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.retrieval.service import FACES, HybridSearch  # noqa: E402
from jobs.bench_eval import build_search, pool_filter_overrides  # noqa: E402

PROD_FACE = 'product'
PROD_GATES = list(FACES[PROD_FACE].filters)      # 批266 起的线上两把闸（publish/delete）
POOL_GATE = {'range': {'product_id': {'gte': 900000}}}
EMBED = [0.0] * 1024


class FakeEs:
    """假传输：记下发出去的 body，ES 两路与 Ollama 都回固定形状。"""

    def __init__(self, ids: list[int] | None = None) -> None:
        self.bodies: list[tuple[str, dict]] = []
        self.ids = ids or [900011, 900012, 900013]

    def transport(self) -> httpx.MockTransport:
        def handle(request: httpx.Request) -> httpx.Response:
            path = request.url.path
            body = json.loads(request.content.decode()) if request.content else {}
            self.bodies.append((path, body))
            if path.endswith('/api/embeddings'):
                return httpx.Response(200, json={'embedding': EMBED})
            field = 'faq_id' if 'faq' in path else ('comment_id' if 'comment' in path else 'product_id')
            return httpx.Response(200, json={'hits': {'hits': [{'_source': {field: i}}
                                                                for i in self.ids]}})
        return httpx.MockTransport(handle)


def _bm25_filter_sent(fake: FakeEs, index_hint: str) -> list[dict]:
    """从记下来的 body 里取那一面 BM25 请求实际发出的 `bool.filter`（⛔ 不看任何内存里的变量）。"""
    for path, body in fake.bodies:
        if path.endswith('/_search') and index_hint in path and 'knn' not in body:
            return body['query']['bool']['filter']
    raise AssertionError(f'没找到 {index_hint} 面的 BM25 请求：{[p for p, _ in fake.bodies]}')


def _knn_filter_sent(fake: FakeEs, index_hint: str) -> list[dict] | None:
    """kNN 那一路的 `knn.filter`（缺省不带闸时这个键**不存在**，与批266 之前逐字同形）。"""
    for path, body in fake.bodies:
        if path.endswith('/_search') and index_hint in path and 'knn' in body:
            return (body['knn'] or {}).get('filter')
    raise AssertionError(f'没找到 {index_hint} 面的 kNN 请求：{[p for p, _ in fake.bodies]}')


async def _run(search: HybridSearch, corpus: str = PROD_FACE) -> None:
    await search.search('空调 1.5匹', corpus, top_k=3)


# ——— 甲、池闸必须落到**两路**请求体 ————————————————————————————————

async def test_pool_filter_reaches_both_legs_of_the_product_face():
    fake = FakeEs()
    search = HybridSearch(httpx.AsyncClient(transport=fake.transport()), 'http://es.test',
                          'http://ollama.test', top_k=3,
                          filter_overrides={PROD_FACE: [POOL_GATE]})
    await _run(search)
    expected = [*PROD_GATES, POOL_GATE]
    assert _bm25_filter_sent(fake, 'ai_product_vector') == expected
    assert _knn_filter_sent(fake, 'ai_product_vector') == expected


# ——— 乙、阳性对照：缺省必须与"加这个参数之前"逐字同形 ————————————————

async def test_without_override_both_legs_carry_exactly_the_production_gates():
    """不传覆盖 ⇒ 请求体就是 `FACES` 那两把在售闸（线上行为与批321 之前逐字相同）。"""
    fake = FakeEs()
    search = HybridSearch(httpx.AsyncClient(transport=fake.transport()), 'http://es.test',
                          'http://ollama.test', top_k=3)
    await _run(search)
    assert _bm25_filter_sent(fake, 'ai_product_vector') == PROD_GATES
    assert _knn_filter_sent(fake, 'ai_product_vector') == PROD_GATES
    assert search.filter_overrides == {}


# ——— 丙、面隔离：只许动它点名的那一面 ————————————————————————————————

async def test_override_is_confined_to_the_face_it_names():
    """给 product 加池闸之后，faq 面的两路请求体必须仍是它自己那份（faq 无闸 ⇒ 空表/无键）。"""
    fake = FakeEs()
    search = HybridSearch(httpx.AsyncClient(transport=fake.transport()), 'http://es.test',
                          'http://ollama.test', top_k=3,
                          filter_overrides={PROD_FACE: [POOL_GATE]})
    await _run(search, corpus='faq')
    assert _bm25_filter_sent(fake, 'ai_faq_vector') == list(FACES['faq'].filters) == []
    assert _knn_filter_sent(fake, 'ai_faq_vector') is None      # 空闸 ⇒ 不写 `knn.filter` 键


# ——— 丁、档位推导与透传 ————————————————————————————————————————

def test_pool_min_id_zero_means_no_override_and_positive_pins_the_literal_shape():
    """0 = 关（`None`，⛔ 不是空 dict——空 dict 与 None 在装配层同效，但 `None` 是"产线形状"的显式声明）。"""
    assert pool_filter_overrides(0) is None
    assert pool_filter_overrides(900000) == {PROD_FACE: [POOL_GATE]}


def test_build_search_passes_pool_filter_into_the_layer():
    import asyncio
    search, client = build_search('http://es.test', 'http://ollama.test', 'ai_bench_x',
                                  top_k=10, filter_overrides=pool_filter_overrides(900000))
    try:
        assert search.filter_overrides == {PROD_FACE: [POOL_GATE]}
        assert search.index_overrides == {PROD_FACE: 'ai_bench_x'}
    finally:
        asyncio.run(client.aclose())
    search2, client2 = build_search('http://es.test', 'http://ollama.test', None,
                                    top_k=10, filter_overrides=pool_filter_overrides(0))
    try:
        assert search2.filter_overrides == {}                 # 缺省档：一层空表，逐字走生产
    finally:
        asyncio.run(client2.aclose())


def test_production_assembly_never_passes_filter_overrides():
    """接缝是评测器专用的 ⇒ 生产装配点（`app/main.py`）里出现它，线上就可能按池闸筛文档。"""
    source = (Path(__file__).resolve().parents[1] / 'app' / 'main.py').read_text(encoding='utf-8')
    assert 'filter_overrides' not in source
