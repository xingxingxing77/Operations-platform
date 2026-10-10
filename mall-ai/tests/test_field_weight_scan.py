"""B4-2 量具（`jobs/field_weight_scan.py`）+ 它那条生产接缝的判据。

这件量具量的是**商品面 BM25 的字段权重**（`service.py:46` 的 `FACES['product'].fields`）。
它只属于自己的失效模式有三条，判据照着摆：
  1. **覆盖没落到请求体** ⇒ 四档读出来逐字相同，看着像"权重没用"（等价变异体假绿）
     ⇒ `field_overrides → bm25 请求体` 这一条链路要有一发直接钉请求体的判据（第九组），
       `seam_verdict` 那一栏是它在真语料上的对偶；
  2. **候选档其实与基准档同形**（`FACES` 改了形状之后推导式悄悄退化）⇒ 第四发红；
  3. **档之间混进第二个变量**（kNN 那一路跟着动了）⇒ `knnMismatches` 那一栏非零就是量具坏了。

变异位（收口时逐发跑，见 `logs/2026-10-10-批270-*.md`）：
  M1 `service.HybridSearch.bm25_fields` 改成恒返回 `face.fields`（忽略覆盖） ⇒ 第九组红
  M2 `bm25_fields` 直接返回 `FACES` 里那个 list（不发副本） ⇒ 改副本那条红
  M3 `field_overrides` 未按面隔离（所有面都用同一份覆盖） ⇒ "只动商品面"那条红
  M4 `jobs/bench_eval.py:build_search` 丢掉 `field_overrides` 形参 ⇒ 透传那条红
  M5 `build_tiers` 的推导式改成硬编码四档（不读 `production`） ⇒ "轴只有一个"与"跟着 FACES 走"两条红
  M6 `degenerate` 判定恒不触发 ⇒ 同形拒绝那条红
  M7 `leg_compare` 的 `knnMismatches` 恒 0 ⇒ 不变量那条红
  M8 `seam_verdict` 的 suspect 写成恒 false ⇒ 接缝判定那条红

真语料上的读数与门槛见 `logs/2026-10-10-批270-*.md` 与 `docs/testing.md` 本批那节。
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
from jobs import rrf_k_scan  # noqa: E402  🔴 共用量具那一侧（本批⛔不重推第二把尺）
from jobs.bench_eval import build_search  # noqa: E402
from jobs.field_weight_scan import (  # noqa: E402
    PRE_BATCH270_FIELDS, PROD_FACE, build_tiers, leg_compare, run_tier, seam_verdict,
)

PRODUCTION = list(FACES[PROD_FACE].fields)          # 批270 落码后 = ['name','sub_title','keywords','category_name']
FAQ_FIELDS = list(FACES['faq'].fields)
EMBED = [0.0] * 1024


# ——— 一、落码值与档位推导：base 必须"不覆盖"，候选档必须只动一个轴 ——————————

def test_landed_production_weights_are_pinned_by_value():
    """批270 / B4-2 的落码值按**字面值**钉死（⛔ 不许只写"取自 FACES"那种自证循环）。

    依据 = 999 条同一份标注集：`longtail` nDCG 0.297333 → 0.339281（+14.11%）、`crosslingual` +9.07%，
    最差护栏片 `paraphrase` -0.21%；反向档（把 boost 加回 `name` 到 ^6）`crosslingual` -31.31%。
    见 `docs/testing.md` §89 与 `.qoder-tmp/b270-full.json`。
    """
    assert FACES[PROD_FACE].fields == ['name', 'sub_title', 'keywords', 'category_name']


def test_base_tier_passes_no_override_so_it_is_literally_the_production_path():
    tiers = build_tiers(PRODUCTION)
    assert tiers['base'] is None                      # None ⇒ 走 FACES 那份，⛔ 不是抄了一份权重当基准
    assert all(tiers[n] is not None for n in ('pre_batch270', 'name_6', 'no_category'))


def test_each_candidate_moves_exactly_one_axis_against_production():
    tiers = build_tiers(PRODUCTION)
    # pre_batch270：字段集合与顺序不变，只把 boost 加回去（本批摘掉的那组历史值）
    assert [f.split('^')[0] for f in tiers['pre_batch270']] == [f.split('^')[0] for f in PRODUCTION]
    assert tiers['pre_batch270'] == PRE_BATCH270_FIELDS
    # name_6：与基准只差 `name` 那一格，其余三段逐字不动
    diff = [(a, b) for a, b in zip(PRODUCTION, tiers['name_6']) if a != b]
    assert diff == [('name', 'name^6')]
    # no_category：只少了 keyword 型那一段，其余逐字不动
    assert tiers['no_category'] == [f for f in PRODUCTION if f != 'category_name']


def test_candidate_tiers_are_derived_from_whatever_faces_says_not_hardcoded():
    """把"生产形状"换成另一份（^2/^7/裸 keywords），推导式必须跟着走。

    反例 = 全硬编码：`FACES` 一改，候选档与基准档差出两个轴，A/B 读数当场失去归属。
    🔴 唯一不许跟着走的是 `pre_batch270` —— 它是历史值，跟着 `FACES` 走就变成"基准和自己比"。
    """
    other = ['name^2', 'sub_title^7', 'keywords', 'category_name']
    tiers = build_tiers(other)
    assert tiers['name_6'] == ['name^6', 'sub_title^7', 'keywords', 'category_name']
    assert tiers['no_category'] == ['name^2', 'sub_title^7', 'keywords']
    assert tiers['pre_batch270'] == PRE_BATCH270_FIELDS


def test_a_candidate_that_would_come_out_identical_to_production_is_refused():
    """把基准换回批270 之前那份 ⇒ `pre_batch270` 档与基准逐字相同，那一档的"没差别"是零信息。

    🔴 必须**拒绝出报告**（SystemExit），⛔ 不许让它躺在读数里当"这轴没用"的证据。
    这条守卫在本批就吃过一次现证：落码 `flat` 之后原 `flat` 档与基准同形，量具当场拒绝，
    于是把候选轴重指成 `pre_batch270`（见 `logs/2026-10-10-批270-*.md`）。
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
    """某条在基准档跑成、在候选档因环境跳过 ⇒ 比的是交集，那一格要**写出来**（⛔ 静默少比）。"""
    base = [_rec('a', [1], [7]), _rec('b', [2], [8]), _rec('c', [3], [9])]
    cand = [_rec('a', [1], [7])]
    out = leg_compare(base, cand)
    assert out == {'comparedCases': 1, 'bm25DiffCases': 0, 'knnMismatches': 0,
                   'skippedDifferential': 2}


def test_seam_is_suspect_only_when_every_candidate_leg_is_unchanged():
    """全档 BM25 腿都没动 = 覆盖没落地；只有一档没动是**读数**（那一轴确实无效）。"""
    dead = {'pre_batch270': {'bm25DiffCases': 0}, 'name_6': {'bm25DiffCases': 0}}
    assert seam_verdict(dead)['suspect'] is True
    assert seam_verdict(dead)['tiersWithNoBm25Change'] == ['pre_batch270', 'name_6']
    alive = {'pre_batch270': {'bm25DiffCases': 392}, 'name_6': {'bm25DiffCases': 110},
             'no_category': {'bm25DiffCases': 0}}
    out = seam_verdict(alive)
    assert out['suspect'] is False and out['tiersWithNoBm25Change'] == ['no_category']


def test_seam_is_not_declared_on_an_empty_candidate_set():
    """只跑 base（没有候选档）⇒ 不许把"零候选"读成"接缝坏了"，也不许读成"接缝没问题"。"""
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
    """从记下来的 body 里取那一面 BM25 请求实际发出的 `fields`（⛔ 不看任何内存里的变量）。"""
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
    """上一发的阳性对照：不给覆盖 ⇒ 请求体就是 `FACES` 那份（线上行为与"加这个参数之前"逐字相同）。"""
    fake = FakeEs()
    search = HybridSearch(httpx.AsyncClient(transport=fake.transport()), 'http://es.test',
                          'http://ollama.test', top_k=3)
    await _run(search)
    assert _bm25_fields_sent(fake, 'ai_product_vector') == PRODUCTION
    assert search.field_overrides == {}


async def test_override_is_confined_to_the_face_it_names():
    """本批**只动商品面**：给 product 覆盖之后，faq 面的请求体必须仍是它自己那份。"""
    fake = FakeEs()
    search = HybridSearch(httpx.AsyncClient(transport=fake.transport()), 'http://es.test',
                          'http://ollama.test', top_k=3,
                          field_overrides={PROD_FACE: ['name^9']})
    await _run(search, corpus='faq')
    assert _bm25_fields_sent(fake, 'ai_faq_vector') == FACES['faq'].fields


async def test_bm25_fields_hands_out_a_copy_so_a_tier_cannot_write_faces_dirty():
    """`FACES` 是线上唯一一份权重；扫描里任何一档若拿到同一个 list，一次 `.append()` 就把它写脏了。

    🔴 两发都要：带覆盖那一面（写脏 `field_overrides`）与**不带覆盖**那一面（拿到的就是 `FACES` 里那个对象，
    只断言前者的话变异体"发原 list"照样绿——本批现证过这一发假绿）。
    """
    search = HybridSearch(httpx.AsyncClient(transport=FakeEs().transport()), 'http://es.test',
                          'http://ollama.test', top_k=3, field_overrides={PROD_FACE: ['name']})
    search.bm25_fields(FACES[PROD_FACE]).append('POISON')
    assert search.field_overrides[PROD_FACE] == ['name']
    assert FACES[PROD_FACE].fields == PRODUCTION
    # 没有覆盖的那一面：拿到的必须是 `FACES[...].fields` 的**副本**，写它不能落到生产表上
    search.bm25_fields(FACES['faq']).append('POISON')
    assert FACES['faq'].fields == FAQ_FIELDS


def test_production_assembly_never_passes_field_overrides():
    """接缝是评测器专用的 ⇒ 生产装配点（`app/main.py`）里出现它，本批发出去的就不是线上那份形状。"""
    source = (Path(__file__).resolve().parents[1] / 'app' / 'main.py').read_text(encoding='utf-8')
    assert 'field_overrides' not in source


async def test_bm25_refuses_a_missing_fields_so_the_weights_have_exactly_one_source():
    """批270 删掉了 `es_hybrid.bm25()` 里那份 `['name^3', ...]` 兜底值。

    🔴 为什么这条判据必须存在：调权重的时候如果仓库里还有第二份副本，改一处漏一处 ⇒
    扫描量的是新形状、探针/兜底路径跑的是旧形状，两份读数会互相"印证"而实际分叉
    （与批267 那条"两路各存一份闸门"同族）。缺 `fields` 现在**当场报错**而不是静默用兜底值。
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
        assert search.rrf_k == DEFAULT_RRF_K          # 本批不动融合常数
        assert search.index_overrides == {'product': 'ai_bench_x'}
    finally:
        import asyncio
        asyncio.run(client.aclose())


def _case(cid: str) -> dict:
    return {'id': cid, 'type': 'longtail', 'text': f'查询{cid}', 'corpus': 'product',
            'relevant': {'11': 3}, 'expectZero': False}


class FakeLink:
    """假真链路：`hits` 与 BM25 腿**故意不同序** ⇒ "顺序取自链路交出去的 hits"这条才有力气。

    反例（本批现证的假绿）：让 hits 与 bm25Ids 逐字相同，那么把 `orders` 改成"直接拿 BM25 腿"
    这种变异体读出来一样绿，而真链路里 hits 是**融合再截断**之后的顺序，与任何单条腿都可能不同序。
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
    assert out['orders'] == {'a': [12, 11], 'b': [12, 11]}          # 🔴 链路自己的序，⛔ 不是 BM25 腿
    assert [r['bm25'] for r in out['records']] == [[11, 12], [11, 12]]
    assert out['byType']['longtail']['cases'] == 2
    for row in out['perCase']:                                     # 两路归因栏必须跟着进来
        assert {'ndcg', 'precision', 'bm25Precision', 'knnPrecision'} <= set(row)


async def test_run_tier_refuses_when_the_environment_ran_down_instead_of_scoring_zero():
    """全条环境类失败 ⇒ 整档 SystemExit（⛔ 不许把 0 条当"这一档得分是 0"写进对比表）。"""
    with pytest.raises(SystemExit):
        await run_tier(FakeLink([], fail_all=True), [_case('a'), _case('b')], k=10, limit=None)


async def test_run_tier_limit_only_takes_the_head_of_the_case_list():
    cases = [_case('a'), _case('b'), _case('c')]
    out = await run_tier(FakeLink(['a']), cases, k=10, limit=1)
    assert out['evaluated'] == 1 and set(out['orders']) == {'a'}


# ——— 五、量具复用（⛔ 第二把尺）————————————————————————————————————

def test_blast_and_gate_rulers_are_the_same_objects_as_the_rrf_k_scan():
    """影响面 / 切片增减 / 门槛三把尺与批269 同一份实现 ⇒ 两格的"过没过"才可比。

    反例 = 在这里重写一份 `gate_verdict`（阈值抄一遍）：B4-1 与 B4-2 就各自拿一把尺，
    "同一门槛"这句台账话变成不可查的口号。
    """
    import jobs.field_weight_scan as fws
    assert fws.blast_radius is rrf_k_scan.blast_radius
    assert fws.gate_verdict is rrf_k_scan.gate_verdict
    assert fws.slice_deltas is rrf_k_scan.slice_deltas
    assert fws.collect_legs is rrf_k_scan.collect_legs
    assert fws.leg_union_stats is rrf_k_scan.leg_union_stats
