"""字段权重扫描量具（`jobs/field_weight_scan.py`）及其生产接缝的测试。

量具度量的是商品面 BM25 的字段权重（`FACES['product'].fields`）。它有三个失效模式，
本文件逐一对应：
  1. 覆盖参数没落到请求体 —— 各档读数会逐字相同，看起来像"权重没用"。
     所以 `field_overrides -> bm25 请求体` 这条链路有一发直接检查请求体的测试（第三组），
     `seam_verdict` 是它在真语料上的对偶检查；
  2. 候选档其实与基准档同形（`FACES` 改形状后推导式可能悄悄退化）—— 同形必须被拒绝；
  3. 档之间混进了第二个变量（kNN 那一路跟着变了）—— `knnMismatches` 非零即量具坏了。

以下实现位置若被改坏，对应测试必须变红（防止断言恒真）：
  - `service.HybridSearch.bm25_fields` 忽略覆盖、恒返回 `face.fields` => 第三组红
  - `bm25_fields` 返回 `FACES` 里的原 list 而非副本 => "发副本"那发红
  - `field_overrides` 未按面隔离（所有面共用一份覆盖）=> "只动商品面"那发红
  - `jobs/bench_eval.py:build_search` 丢掉 `field_overrides` 形参 => 透传那发红
  - `build_tiers` 不读 `production` 改成硬编码四档 => "跟着 FACES 走"那两条红
  - 同形检查被禁用 => "拒绝与基准相同的档"那发红
  - `leg_compare` 的 `knnMismatches` 恒 0 => kNN 不变量那发红
  - `seam_verdict` 的 suspect 恒 false => 接缝判定那发红
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

import httpx
import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.retrieval.es_hybrid import EsError, EsHybrid  # noqa: E402
from app.retrieval.fusion import DEFAULT_RRF_K  # noqa: E402
from app.retrieval.service import FACES, HybridSearch  # noqa: E402
from jobs import rrf_k_scan  # noqa: E402  量具实现与 rrf_k_scan 共用一份，不另写一把尺
from jobs.bench_eval import build_search  # noqa: E402
from jobs.field_weight_scan import (  # noqa: E402
    PRE_BATCH270_FIELDS, PROD_FACE, build_tiers, leg_compare, run_tier, seam_verdict,
)

PRODUCTION = list(FACES[PROD_FACE].fields)          # 当前生产值 ['name','sub_title','keywords','category_name']
FAQ_FIELDS = list(FACES['faq'].fields)
EMBED = [0.0] * 1024


# ——— 一、生产值与档位推导：base 必须"不覆盖"，候选档必须只动一个变量 ——————————

def test_landed_production_weights_are_pinned_by_value():
    """当前生产字段权重按字面值断言（不允许只写"取自 FACES"这种自证循环）。

    依据是 999 条同一份标注集的评测：改成这份权重后 `longtail` nDCG 0.297333 → 0.339281（+14.11%）、
    `crosslingual` +9.07%，最差切片 `paraphrase` -0.21%；反向档（把 boost 加回 `name` 到 ^6）
    `crosslingual` -31.31%。
    """
    assert FACES[PROD_FACE].fields == ['name', 'sub_title', 'keywords', 'category_name']


def test_base_tier_passes_no_override_so_it_is_literally_the_production_path():
    tiers = build_tiers(PRODUCTION)
    assert tiers['base'] is None                      # None 表示不覆盖、直接走 FACES 那份，而不是复制一份权重当基准
    assert all(tiers[n] is not None for n in ('pre_batch270', 'name_6', 'no_category'))


def test_each_candidate_moves_exactly_one_axis_against_production():
    tiers = build_tiers(PRODUCTION)
    # pre_batch270：字段集合与顺序不变，只把 boost 加回此前用过的历史值
    assert [f.split('^')[0] for f in tiers['pre_batch270']] == [f.split('^')[0] for f in PRODUCTION]
    assert tiers['pre_batch270'] == PRE_BATCH270_FIELDS
    # name_6：与基准只差 `name` 那一格，其余三段逐字不动
    diff = [(a, b) for a, b in zip(PRODUCTION, tiers['name_6']) if a != b]
    assert diff == [('name', 'name^6')]
    # no_category：只少了 keyword 型那一段，其余逐字不动
    assert tiers['no_category'] == [f for f in PRODUCTION if f != 'category_name']


def test_candidate_tiers_are_derived_from_whatever_faces_says_not_hardcoded():
    """把"生产形状"换成另一份（^2/^7/裸 keywords），推导式必须跟着走。

    反例是全硬编码：`FACES` 一改，候选档与基准档就会差出两个变量，A/B 读数当场失去归属。
    唯一不许跟着走的是 `pre_batch270` —— 它是历史值，跟着 `FACES` 走就变成"基准和自己比"。
    """
    other = ['name^2', 'sub_title^7', 'keywords', 'category_name']
    tiers = build_tiers(other)
    assert tiers['name_6'] == ['name^6', 'sub_title^7', 'keywords', 'category_name']
    assert tiers['no_category'] == ['name^2', 'sub_title^7', 'keywords']
    assert tiers['pre_batch270'] == PRE_BATCH270_FIELDS


def test_a_candidate_that_would_come_out_identical_to_production_is_refused():
    """把基准换成 `PRE_BATCH270_FIELDS` 那份历史值 ⇒ `pre_batch270` 档与基准逐字相同，
    这一档的"没差别"是零信息，必须拒绝出报告（SystemExit），
    不能让它躺在读数里被当成"这个变量无效"的证据。
    """
    with pytest.raises(SystemExit) as exc:
        build_tiers(PRE_BATCH270_FIELDS)
    assert 'pre_batch270' in str(exc.value)


# ——— 二、两路腿的对读：接缝证据 + kNN 不变量 ————————————————————————————

def _rec(cid: str, bm25: list[int], knn: list[int]) -> dict:
    return {'id': cid, 'type': 'longtail', 'gains': {}, 'expectZero': False,
            'bm25': bm25, 'knn': knn}


def test_leg_compare_counts_bm25_changes_and_flags_a_moved_knn_leg():
    base = [_rec('a', [1, 2, 3], [7, 8]), _rec('b', [4, 5], [9, 10])]
    cand = [_rec('a', [2, 1, 3], [7, 8]),          # BM25 换序 ⇒ 记；kNN 未动
            _rec('b', [4, 5], [10, 9])]            # kNN 换序 ⇒ 不变量必须抓到
    out = leg_compare(base, cand)
    assert out == {'comparedCases': 2, 'bm25DiffCases': 1, 'knnMismatches': 1,
                   'skippedDifferential': 0}


def test_leg_compare_is_all_zero_for_identical_legs_positive_control():
    base = [_rec('a', [1, 2], [7, 8]), _rec('b', [3], [9])]
    out = leg_compare(base, [dict(r, bm25=list(r['bm25']), knn=list(r['knn'])) for r in base])
    assert out == {'comparedCases': 2, 'bm25DiffCases': 0, 'knnMismatches': 0,
                   'skippedDifferential': 0}


def test_leg_compare_reports_differentially_skipped_cases_instead_of_quietly_intersecting():
    """某条用例在基准档跑成、在候选档因环境跳过 ⇒ 实际比较的是交集，
    少掉的条数必须写进 `skippedDifferential`，不允许静默少比。"""
    base = [_rec('a', [1], [7]), _rec('b', [2], [8]), _rec('c', [3], [9])]
    cand = [_rec('a', [1], [7])]
    out = leg_compare(base, cand)
    assert out == {'comparedCases': 1, 'bm25DiffCases': 0, 'knnMismatches': 0,
                   'skippedDifferential': 2}


def test_seam_is_suspect_only_when_every_candidate_leg_is_unchanged():
    """所有候选档的 BM25 腿都没变化 = 覆盖没落地，接缝可疑；只有一档没变化是正常读数
    （那个变量确实无效），不该报警。"""
    dead = {'pre_batch270': {'bm25DiffCases': 0}, 'name_6': {'bm25DiffCases': 0}}
    assert seam_verdict(dead)['suspect'] is True
    assert seam_verdict(dead)['tiersWithNoBm25Change'] == ['pre_batch270', 'name_6']
    alive = {'pre_batch270': {'bm25DiffCases': 392}, 'name_6': {'bm25DiffCases': 110},
             'no_category': {'bm25DiffCases': 0}}
    out = seam_verdict(alive)
    assert out['suspect'] is False and out['tiersWithNoBm25Change'] == ['no_category']


def test_seam_is_not_declared_on_an_empty_candidate_set():
    """只跑 base（没有候选档）时，既不许把"零候选"读成"接缝坏了"，也不许读成"接缝没问题"。"""
    assert seam_verdict({})['suspect'] is False
    assert seam_verdict({})['candidateTiers'] == 0


# ——— 三、生产接缝：覆盖必须进 BM25 请求体，且只进它点名的那一面 ————————

class FakeEs:
    """假传输：记下发出去的 body，ES 两路与 Ollama 都回固定形状。"""

    def __init__(self, ids: list[int] | None = None) -> None:
        self.bodies: list[tuple[str, dict]] = []
        self.ids = ids or [11, 12, 13]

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


def _bm25_fields_sent(fake: FakeEs, index_hint: str) -> list[str]:
    """从记录下来的请求体里取指定索引 BM25 查询实际发出的 `fields`，只看发出去的字节，不看内存变量。"""
    for path, body in fake.bodies:
        if path.endswith('/_search') and index_hint in path and 'knn' not in body:
            return body['query']['bool']['should'][0]['multi_match']['fields']
    raise AssertionError(f'没找到 {index_hint} 面的 BM25 请求：{[p for p, _ in fake.bodies]}')


async def _run(search: HybridSearch, corpus: str = 'product') -> None:
    await search.search('空调 1.5匹', corpus, top_k=3)


async def test_field_override_reaches_the_bm25_request_body():
    fake = FakeEs()
    search = HybridSearch(httpx.AsyncClient(transport=fake.transport()), 'http://es.test',
                          'http://ollama.test', top_k=3,
                          field_overrides={PROD_FACE: ['name^9', 'sub_title']})
    await _run(search)
    assert _bm25_fields_sent(fake, 'ai_product_vector') == ['name^9', 'sub_title']


async def test_without_override_the_body_carries_the_production_weights():
    """上一条的对照用例：不给覆盖时请求体就是 `FACES` 那份，线上行为与加这个参数之前逐字相同。"""
    fake = FakeEs()
    search = HybridSearch(httpx.AsyncClient(transport=fake.transport()), 'http://es.test',
                          'http://ollama.test', top_k=3)
    await _run(search)
    assert _bm25_fields_sent(fake, 'ai_product_vector') == PRODUCTION
    assert search.field_overrides == {}


async def test_override_is_confined_to_the_face_it_names():
    """覆盖只作用于它点名的面：给 product 覆盖之后，faq 面的请求体必须仍是 `FACES['faq'].fields`。"""
    fake = FakeEs()
    search = HybridSearch(httpx.AsyncClient(transport=fake.transport()), 'http://es.test',
                          'http://ollama.test', top_k=3,
                          field_overrides={PROD_FACE: ['name^9']})
    await _run(search, corpus='faq')
    assert _bm25_fields_sent(fake, 'ai_faq_vector') == FACES['faq'].fields


async def test_bm25_fields_hands_out_a_copy_so_a_tier_cannot_write_faces_dirty():
    """`FACES` 是线上唯一一份权重；扫描里任何一档若拿到同一个 list，一次 `.append()` 就会把它写脏。

    带覆盖与不带覆盖两种情形都要断言：不带覆盖时拿到的就是 `FACES` 里那个对象本身，
    只断言前者的话"返回原 list"这种改动不会被发现。
    """
    search = HybridSearch(httpx.AsyncClient(transport=FakeEs().transport()), 'http://es.test',
                          'http://ollama.test', top_k=3, field_overrides={PROD_FACE: ['name']})
    search.bm25_fields(FACES[PROD_FACE]).append('POISON')
    assert search.field_overrides[PROD_FACE] == ['name']
    assert FACES[PROD_FACE].fields == PRODUCTION
    # 没有覆盖的那一面：拿到的必须是 `FACES[...].fields` 的副本，写它不能落到生产表上
    search.bm25_fields(FACES['faq']).append('POISON')
    assert FACES['faq'].fields == FAQ_FIELDS


def test_production_assembly_never_passes_field_overrides():
    """`field_overrides` 是评测器专用的接缝；生产装配点（`app/main.py`）里若出现它，
    线上跑的可能不再是 `FACES` 那份形状。"""
    source = (Path(__file__).resolve().parents[1] / 'app' / 'main.py').read_text(encoding='utf-8')
    assert 'field_overrides' not in source


async def test_bm25_refuses_a_missing_fields_so_the_weights_have_exactly_one_source():
    """`es_hybrid.bm25()` 里那份 `['name^3', ...]` 兜底值已被删除，缺 `fields` 现在当场报错。

    这条测试必须存在的原因：权重若在仓库里有第二份副本，调一处漏一处，
    扫描量的是新形状、兜底路径跑的是旧形状，两份读数会互相印证而实际已经分叉。
    """
    fake = FakeEs()
    es = EsHybrid(httpx.AsyncClient(transport=fake.transport()), 'http://es.test')
    with pytest.raises(EsError):
        await es.bm25('空调 1.5匹', size=5)
    assert fake.bodies == []          # 一条请求都不许发出去


# ——— 四、透传与逐档装配 ————————————————————————————————————————————

def test_build_search_passes_field_overrides_into_the_layer():
    search, client = build_search('http://es.test', 'http://ollama.test', 'ai_bench_x',
                                  top_k=10, field_overrides={PROD_FACE: ['name^6']})
    try:
        assert search.field_overrides == {PROD_FACE: ['name^6']}
        assert search.rrf_k == DEFAULT_RRF_K          # 这里不改融合常数
        assert search.index_overrides == {'product': 'ai_bench_x'}
    finally:
        import asyncio
        asyncio.run(client.aclose())


def _case(cid: str) -> dict:
    return {'id': cid, 'type': 'longtail', 'text': f'查询{cid}', 'corpus': 'product',
            'relevant': {'11': 3}, 'expectZero': False}


class FakeLink:
    """假检索链路：`hits` 与 BM25 腿故意不同序，这样"顺序取自链路交出去的 hits"这条才有鉴别力。

    反例是让 hits 与 bm25Ids 逐字相同：那样即使把 `orders` 改成直接取 BM25 腿也读不出差别，
    而真实链路里 hits 是融合再截断之后的顺序，与任何单条腿都可能不同序。
    """

    def __init__(self, ids: list[str], *, fail_all: bool = False) -> None:
        self.rrf_k = DEFAULT_RRF_K
        self.calls: list[str] = []
        self._ids = ids
        self._fail_all = fail_all

    async def search(self, text: str, corpus: str = 'product', *, top_k: int | None = None) -> dict:
        self.calls.append(text)
        if self._fail_all:
            raise RuntimeError('ollama down')
        return {'hits': [{'id': 12}, {'id': 11}], 'bm25Ids': [11, 12], 'knnIds': [13],
                'topK': top_k or 0}


async def test_run_tier_keeps_the_links_own_orders_and_both_leg_columns():
    cases = [_case('a'), _case('b')]
    out = await run_tier(FakeLink(['a', 'b']), cases, k=10, limit=None)
    assert out['evaluated'] == 2 and out['skippedEnv'] == 0
    assert out['orders'] == {'a': [12, 11], 'b': [12, 11]}          # 顺序来自链路自己的 hits，不是 BM25 腿
    assert [r['bm25'] for r in out['records']] == [[11, 12], [11, 12]]
    assert out['byType']['longtail']['cases'] == 2
    for row in out['perCase']:                                     # 两路归因栏必须跟着进来
        assert {'ndcg', 'precision', 'bm25Precision', 'knnPrecision'} <= set(row)


async def test_run_tier_refuses_when_the_environment_ran_down_instead_of_scoring_zero():
    """全部用例都是环境类失败 ⇒ 整档 SystemExit；不许把"0 条跑成"写成"这一档得分为 0"进对比表。"""
    with pytest.raises(SystemExit):
        await run_tier(FakeLink([], fail_all=True), [_case('a'), _case('b')], k=10, limit=None)


async def test_run_tier_limit_only_takes_the_head_of_the_case_list():
    cases = [_case('a'), _case('b'), _case('c')]
    out = await run_tier(FakeLink(['a']), cases, k=10, limit=1)
    assert out['evaluated'] == 1 and set(out['orders']) == {'a'}


# ——— 五、量具复用（与 rrf_k_scan 同一份实现）————————————————————————

def test_blast_and_gate_rulers_are_the_same_objects_as_the_rrf_k_scan():
    """影响面、切片增减、门槛三把尺与 `rrf_k_scan` 是同一份实现，两次扫描的"过没过"才可比。

    反例是在这里重写一份 `gate_verdict`（阈值抄一遍）：两次扫描各拿一把尺，
    "同一门槛"就变成无法核对的口号。
    """
    import jobs.field_weight_scan as fws
    assert fws.blast_radius is rrf_k_scan.blast_radius
    assert fws.gate_verdict is rrf_k_scan.gate_verdict
    assert fws.slice_deltas is rrf_k_scan.slice_deltas
    assert fws.collect_legs is rrf_k_scan.collect_legs
    assert fws.leg_union_stats is rrf_k_scan.leg_union_stats
