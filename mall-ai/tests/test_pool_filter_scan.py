"""评测器「候选池限制到标注 id 空间」的测试 —— 守护 `filter_overrides` 这个扩展点。

背景：标注集引用的合成 id 全在 900001~910000；往 bench 池里加那 20 条无标注的真实商品
（id 26-45）会让 colloquial 切片的 nDCG 下降 9.02%（0.6707 → 0.6102），因为它们占用 top-k 席位
却没有标注。候选池过滤把池限制回标注 id 空间（`product_id >= 900000`），就只剩一个变量可被观测。

这个扩展点的失效模式只有三种，测试按此组织：
  1. 过滤条件没落到请求体（BM25 或 kNN 任一路）—— 读数会与"没加过滤"完全相同，看似"过滤没用"
     ⇒ 第一组直接断言两路的请求体（`bool.filter` / `knn.filter`）；
  2. 缺省路径被悄悄改变 —— "不传参数 = 与生产请求逐字一致"的承诺失效
     ⇒ 第二组是反向对照：缺省时两路都只带那两把在售过滤条件、且 `filter_overrides` 为空表；
  3. 过滤条件漏到别的检索面（面隔离被破）—— faq/comment 的请求体跟着被改
     ⇒ 第三组断言锁死。

验证这些测试有判别力的反向改动（手工破坏守卫逻辑后，对应组应当失败）：
  · `service.py` 的 `gates` 不接 `filter_overrides`（回到 `[*face.filters, *price_filters]`）⇒ 第一组失败
  · `jobs/bench_eval.py` 的 `pool_filter_overrides` 恒返回 `None` ⇒ 第四组失败（档位推导两条）
  · 过滤条件不按面取、所有面共用同一份覆盖 ⇒ 第三组失败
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
PROD_GATES = list(FACES[PROD_FACE].filters)      # 线上在用的两把在售过滤（publish/delete）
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
    """从记录下来的请求体里取该面 BM25 实际发出的 `bool.filter`（只断言发出去的报文，不看内存变量）。"""
    for path, body in fake.bodies:
        if path.endswith('/_search') and index_hint in path and 'knn' not in body:
            return body['query']['bool']['filter']
    raise AssertionError(f'没找到 {index_hint} 面的 BM25 请求：{[p for p, _ in fake.bodies]}')


def _knn_filter_sent(fake: FakeEs, index_hint: str) -> list[dict] | None:
    """kNN 一路的 `knn.filter`；不传过滤时这个键不存在，保持与加入该参数之前逐字同形。"""
    for path, body in fake.bodies:
        if path.endswith('/_search') and index_hint in path and 'knn' in body:
            return (body['knn'] or {}).get('filter')
    raise AssertionError(f'没找到 {index_hint} 面的 kNN 请求：{[p for p, _ in fake.bodies]}')


async def _run(search: HybridSearch, corpus: str = PROD_FACE) -> None:
    await search.search('空调 1.5匹', corpus, top_k=3)


# ——— 一、候选池过滤必须落到 BM25 与 kNN 两路请求体 ——————————————————

async def test_pool_filter_reaches_both_legs_of_the_product_face():
    fake = FakeEs()
    search = HybridSearch(httpx.AsyncClient(transport=fake.transport()), 'http://es.test',
                          'http://ollama.test', top_k=3,
                          filter_overrides={PROD_FACE: [POOL_GATE]})
    await _run(search)
    expected = [*PROD_GATES, POOL_GATE]
    assert _bm25_filter_sent(fake, 'ai_product_vector') == expected
    assert _knn_filter_sent(fake, 'ai_product_vector') == expected


# ——— 二、反向对照：缺省必须与"加入该参数之前"逐字同形 ————————————————

async def test_without_override_both_legs_carry_exactly_the_production_gates():
    """不传覆盖 ⇒ 请求体就是 `FACES` 里那两把在售过滤，线上行为与加入该参数之前逐字相同。"""
    fake = FakeEs()
    search = HybridSearch(httpx.AsyncClient(transport=fake.transport()), 'http://es.test',
                          'http://ollama.test', top_k=3)
    await _run(search)
    assert _bm25_filter_sent(fake, 'ai_product_vector') == PROD_GATES
    assert _knn_filter_sent(fake, 'ai_product_vector') == PROD_GATES
    assert search.filter_overrides == {}


# ——— 三、面隔离：只修改点名的那个检索面 ——————————————————————————————

async def test_override_is_confined_to_the_face_it_names():
    """给 product 面加候选池过滤后，faq 面的两路请求体必须仍是它自己那份（faq 无过滤 ⇒ 空列表/无该键）。"""
    fake = FakeEs()
    search = HybridSearch(httpx.AsyncClient(transport=fake.transport()), 'http://es.test',
                          'http://ollama.test', top_k=3,
                          filter_overrides={PROD_FACE: [POOL_GATE]})
    await _run(search, corpus='faq')
    assert _bm25_filter_sent(fake, 'ai_faq_vector') == list(FACES['faq'].filters) == []
    assert _knn_filter_sent(fake, 'ai_faq_vector') is None      # 无过滤条件时不写 `knn.filter` 键


# ——— 四、档位推导与参数透传 ————————————————————————————————————————

def test_pool_min_id_zero_means_no_override_and_positive_pins_the_literal_shape():
    """0 = 关闭时返回 `None` 而不是空 dict —— 两者在装配层效果相同，但 `None` 显式声明"保持生产请求形状"。"""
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
        assert search2.filter_overrides == {}                 # 缺省档：空表，逐字使用生产配置
    finally:
        asyncio.run(client2.aclose())


def test_production_assembly_never_passes_filter_overrides():
    """这个扩展点只供评测器使用 ⇒ 生产装配点（`app/main.py`）里若出现它，线上就可能按池过滤筛选文档。"""
    source = (Path(__file__).resolve().parents[1] / 'app' / 'main.py').read_text(encoding='utf-8')
    assert 'filter_overrides' not in source
