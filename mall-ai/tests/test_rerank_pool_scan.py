"""B4-3 量具（`jobs/rerank_pool_scan.py`）+ 它两条接缝（`build_search` 接精排）的判据。

这一件量的是 **L1 精排候选池**（`HybridSearch(reranker=…, rerank_pool=…)` 构造处的两个旋钮）。
它只属于自己的失效模式有两条，判据照着摆：
  1. **sidecar 没接上**（全档 `rerankApplied=false`）⇒ 各档读出来逐字相同，看着像"候选池没用"
     ⇒ `seam_verdict` 那一栏是它在真语料上的对偶，单测侧由"接缝真的装上了"与"请求真的发出去了"两发钉住；
  2. **池宽档与基准档的腿前缀漂移**（bm25 是确定性打分 ⇒ pool>k 只该让腿变长，前 k 位应逐字相同）
     ⇒ `leg_prefix_compare` 的 `bm25PrefixDiff`；knn 走 HNSW approx，同样收读数但⛔ 不设硬 gate。

变异位（收口时逐发跑，见 `logs/2026-10-10-批271-*.md`）：
  M1 `jobs/bench_eval.py:build_search` 忽略 `rerank_base`（永不装精排） ⇒ 第二/三组红
  M2 `build_search` 装精排但不透传 `rerank_pool`（恒用默认 10） ⇒ 池宽那发红
  M3 `service` 侧精排结果不 applied 也照样替换 hits ⇒ 回落那发红（回落必须与无精排逐字相同）
  M4 `rerank_stats` 的 appliedCases 恒 0 ⇒ 接缝判定那发红
  M5 `seam_verdict` 的 suspect 恒 False ⇒ 全 0 档判定那发红
  M6 `leg_prefix_compare` 的 bm25PrefixDiff 恒 0 ⇒ 前缀漂移那发红
  M7 `bench_eval.main` 的 token 读取改成恒空串也放行 ⇒ fail-loud 那发红

真语料上的读数与门槛见 `logs/2026-10-10-批271-*.md` 与 `docs/testing.md` 本批那节。
"""

from __future__ import annotations

import asyncio
import inspect
import json
import re
import sys
from pathlib import Path
from types import SimpleNamespace

import httpx
import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.retrieval.rerank import CrossEncoderReranker  # noqa: E402
from app.retrieval.service import HybridSearch  # noqa: E402
from jobs import rrf_k_scan  # noqa: E402  🔴 共用量具那一侧（本批⛔不重推第二把尺）
from jobs.bench_eval import build_search  # noqa: E402
from jobs.rerank_pool_scan import (  # noqa: E402
    collect_legs_rr, leg_prefix_compare, rerank_stats, run, seam_verdict, tier_names,
)

EMBED = [0.0] * 1024
TOKEN = 'test-token'

# 两路召回源：bm25 与 knn 各 15 条、只在前 5 条重叠 —— RRF（k=60、tie 按 id 升）的融合序是
# [11, 14, 12, 15, 13, 16, 36, ...]（11/14 各腿 rank1 同分、12/15 同分……）。测试全靠这个序。
BM25_ALL = [11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25]
KNN_ALL = [14, 15, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48]
# 精排打分表（按文本里的 id 派分）：15 与 13 是"RRF 中后段"的文档，打分最高 ⇒ 换成员靠它们现证
SCORES = {15: 0.9, 13: 0.8, 12: 0.5, 11: 0.2, 14: 0.1}


def _id_of(text: str) -> int:
    return int(re.search(r'name-(\d+)', text).group(1))


class FakeHttp:
    """一套 transport 管三个域：fake ES（两路检索 + 按 id 取文本）、fake ollama、fake sidecar。"""

    def __init__(self, *, sidecar_status: int = 200, sidecar_scores: dict | None = None) -> None:
        self.searches: list[dict] = []          # 记下每次 ES `_search` 的 body（断 size/k 用）
        self.documents: list[str] | None = None  # 记下 sidecar 收到的 documents
        self._sidecar_status = sidecar_status
        self._scores = SCORES if sidecar_scores is None else sidecar_scores

    def transport(self) -> httpx.MockTransport:
        def handle(request: httpx.Request) -> httpx.Response:
            path = request.url.path
            body = json.loads(request.content.decode()) if request.content else {}
            if request.url.host == 'sidecar.test':
                self.documents = [str(d) for d in body.get('documents') or []]
                if self._sidecar_status != 200:
                    return httpx.Response(self._sidecar_status, json={'detail': 'down'})
                return httpx.Response(200, json={'scores': [self._scores.get(_id_of(d), 0.05)
                                                           for d in self.documents]})
            if path.endswith('/api/embeddings'):
                return httpx.Response(200, json={'embedding': EMBED})
            if 'knn' in body:                    # kNN 那一路：按请求里的 k 截
                return httpx.Response(200, json=self._hits(
                    KNN_ALL[:int(body['knn']['k'])]))
            if 'terms' in (body.get('query') or {}):   # fetch_fields（精排取文本）
                ids = body['query']['terms']['product_id']
                return httpx.Response(200, json=self._sources(ids))
            self.searches.append(body)           # BM25 那一路：按请求里的 size 截
            return httpx.Response(200, json=self._hits(BM25_ALL[:int(body.get('size') or 10)]))
        return httpx.MockTransport(handle)

    @staticmethod
    def _hits(ids: list[int]) -> dict:
        return {'hits': {'hits': [{'_source': {'product_id': i}} for i in ids]}}

    @staticmethod
    def _sources(ids: list[int]) -> dict:
        return {'hits': {'hits': [{'_source': {'product_id': i, 'name': f'name-{i}',
                                               'sub_title': f'sub-{i}', 'keywords': f'kw-{i}'}}
                                  for i in ids]}}


def _wired(fake: FakeHttp, *, pool: int, top_k: int = 3, reranker: bool = True) -> HybridSearch:
    client = httpx.AsyncClient(transport=fake.transport())
    rk = CrossEncoderReranker(client, 'http://sidecar.test', TOKEN) if reranker else None
    return HybridSearch(client, 'http://es.test', 'http://ollama.test', top_k=top_k,
                        reranker=rk, rerank_pool=pool)


# ——— 〇、落码值（批271 / B4-3：候选池缺省 10 → 20，与批72-补4 的 20 → 10 互为反向）———————

def test_landed_default_pool_is_twenty_by_value():
    """批271 的落码值按**字面值**钉死（⛔ 不许只写"取自 Settings"那种自证循环）。

    依据 = 999 条同一份标注集：pool 10 → 20 后 `longtail` nDCG 0.482118 → 0.562460
    （相对 +42.10% → **+65.78%**）、`precision@10` 0.6134 → 0.6274（+2.28%；10 档那一栏逐字不动）、
    护栏最差 crosslingual -0.21%；pool ≥30 在并发 4 下 ReadTimeout 高发 ⇒ 停在 20（容量档）。
    见 `docs/testing.md` §90 与 `.qoder-tmp/b271-full.json`。
    """
    from dataclasses import fields

    from app.config import Settings
    from app.retrieval.service import HybridSearch
    defaults = {f.name: f.default for f in fields(Settings)}
    assert defaults['rerank_candidates'] == 20
    assert inspect.signature(HybridSearch.__init__).parameters['rerank_pool'].default == 20


# ——— 一、接缝：build_search 只有给了 base 才装精排，pool 透传且不许比 k 小 ————————————

def test_build_search_without_rerank_base_leaves_the_layer_unwired():
    """缺省不装（结构性：与批261 起的基线逐字同形）⇒ 评测器不会悄悄把本机 sidecar 拉进对比。

    ⛔ 也别断言 `_rerank` 这个私有名之外的东西 —— 能用的是公开行为：装了精排才会有精排栏。
    """
    search, client = build_search('http://es.test', 'http://ollama.test', 'ai_bench_x', top_k=10)
    try:
        assert search._rerank is None
        assert search.rerank_pool == 10
        assert search.index_overrides == {'product': 'ai_bench_x'}
    finally:
        asyncio.run(client.aclose())


def test_build_search_wires_the_sidecar_reranker_and_passes_the_pool():
    from app.retrieval.rerank import CrossEncoderReranker as R
    search, client = build_search('http://es.test', 'http://ollama.test', None, top_k=10,
                                  rerank_base='http://sidecar.test', rerank_pool=20,
                                  rerank_token=TOKEN)
    try:
        assert isinstance(search._rerank, R)
        assert search.rerank_pool == 20
    finally:
        asyncio.run(client.aclose())


def test_build_search_floors_the_pool_at_top_k():
    """候选池比 k 小 ⇒ `service.py:84` 的 `max(rerank_pool, top_k)` 兜底（接缝不许绕过它）。"""
    search, client = build_search('http://es.test', 'http://ollama.test', None, top_k=10,
                                  rerank_base='http://sidecar.test', rerank_pool=3,
                                  rerank_token=TOKEN)
    try:
        assert search.rerank_pool == 10
    finally:
        asyncio.run(client.aclose())


# ——— 二、行为：同池只换序 / 跨池换成员 / 腿宽只在精排开时放宽 / 挂了回落 ——————————

async def test_pool_equal_k_only_reorders_within_the_same_candidate_set():
    """pool == k ⇒ 输入池就是融合 top-k（成员集合与不装精排相同），精排**只改顺序**。

    B4-1（`rrf_k`）的同族格：这类改动 `precision@10` 按构造动不了，能动的是顺序量。
    """
    fake = FakeHttp()
    out = await _wired(fake, pool=3).search('x', 'product', top_k=3)
    assert out['rerankApplied'] is True and out['scoreKind'] == 'rerank'
    assert out['rerankCandidates'] == 3                       # 池 = 融合 top-3
    assert {h['id'] for h in out['hits']} == {11, 14, 12}     # 成员不变（对照：无精排 base 也是这集合）
    assert [h['id'] for h in out['hits']] == [12, 11, 14]     # SCORES: 12(0.5) > 11(0.2) > 14(0.1)


async def test_pool_wider_than_k_lifts_a_late_rrf_document_into_top_k():
    """pool > k ⇒ 精排**可以换成员**（rrf 11..pool 名的文档被提进 top-k）——「接了才读得出差别」的核心观测。

    15/13 在 RRF 序里排第 4/5（本不在 top-3），打分 0.9/0.8 ⇒ 必须顶掉 11/14。
    对照组 = 同一条查询不装精排（下面那发）⇒ 集合逐字不同才算真发生。
    """
    fake = FakeHttp()
    out = await _wired(fake, pool=10).search('x', 'product', top_k=3)
    assert out['rerankApplied'] is True
    assert out['rerankCandidates'] == 10
    assert [h['id'] for h in out['hits']] == [15, 13, 12]
    # 阳性对照：同一条链不装精排 ⇒ [11, 14, 12]（两个集合的差 = 精排真换了成员）
    off = await _wired(fake, pool=10, reranker=False).search('x', 'product', top_k=3)
    assert [h['id'] for h in off['hits']] == [11, 14, 12]
    assert {h['id'] for h in off['hits']} != {h['id'] for h in out['hits']}


async def test_pool_widens_both_legs_recall_only_when_the_reranker_is_on():
    """池宽 = `service.py:166` 的 `recall = max(k, pool) if reranker else k` —— 直接读**请求体**上的 size/k。

    对照组（同样构 pool=20 但不装精排）两路仍是 k=3 ⇒「扩池只在精排开时存在」是结构事实，
    ⛔ 不是某个档位凑巧的量。这也正是不装精排时融合 `top_n` 放宽**没有意义**的原因（hits 只交 k 条）。
    """
    fake_on = FakeHttp()
    await _wired(fake_on, pool=20).search('x', 'product', top_k=3)
    assert [s['size'] for s in fake_on.searches] == [20]       # BM25 路
    fake_off = FakeHttp()
    await _wired(fake_off, pool=20, reranker=False).search('x', 'product', top_k=3)
    assert [s['size'] for s in fake_off.searches] == [3]


async def test_sidecar_down_degrades_to_rrf_order_and_flags_a_reason():
    """sidecar 5xx ⇒ `applied=False` + `reason` 非空 + hits == **该宽度下**的 RRF 融合序（回落不翻 500）。

    🔴 回落的语义边界（本发把它钉死）：`recall = max(k, pool)` 在发请求**之前**就算好了 ⇒
    精排挂了也**不减宽** —— 挂掉的形状是「宽召回 + RRF 排序」，⛔ 不是"与不装精排逐字相同"
    （那个对照的腿宽只有 k=3，按构造就不是同一件事）。
    """
    from app.retrieval.fusion import DEFAULT_RRF_K, rrf_merge
    fake = FakeHttp(sidecar_status=500)
    out = await _wired(fake, pool=10).search('x', 'product', top_k=3)
    assert out['rerankApplied'] is False and out['scoreKind'] == 'rrf'
    assert out['rerankReason'] == 'http-500' and out['rerankCandidates'] == 0
    merged = [doc for doc, _ in rrf_merge([out['bm25Ids'], out['knnIds']], k=DEFAULT_RRF_K, top_n=10)]
    assert [h['id'] for h in out['hits']] == merged[:3] == [14, 15, 11]
    assert fake.documents is not None and len(fake.documents) == 10   # 请求真发出去了（⛔ 不是没发就说挂）


async def test_pool_equal_k_tier_keeps_both_legs_byte_identical_to_the_unwired_run():
    """量具 `bm25PrefixDiff` 不变量的单条级现证：pool==k 时开关精排，两路请求体逐字相同。"""
    fake_on, fake_off = FakeHttp(), FakeHttp()
    on = await _wired(fake_on, pool=3).search('x', 'product', top_k=3)
    off = await _wired(fake_off, pool=3, reranker=False).search('x', 'product', top_k=3)
    assert on['bm25Ids'] == off['bm25Ids'] and on['knnIds'] == off['knnIds']
    assert [s['size'] for s in fake_on.searches] == [s['size'] for s in fake_off.searches] == [3]


# ——— 三、量具纯函数 ————————————————————————————————————————————————

def _rerank_row(cid: str, applied: bool, cand, reason, kind: str) -> dict:
    return {'id': cid, 'applied': applied, 'candidates': cand, 'reason': reason, 'scoreKind': kind}


def test_rerank_stats_counts_applied_candidates_kinds_and_reasons():
    rows = [_rerank_row('a', True, 10, None, 'rerank'),
            _rerank_row('b', False, None, 'circuit-open', 'rrf'),
            _rerank_row('c', True, 30, None, 'rerank')]
    out = rerank_stats(rows)
    assert out == {'cases': 3, 'appliedCases': 2, 'notAppliedCases': 1,
                   'candidates': {'min': 10, 'max': 30, 'mean': 20.0},
                   'scoreKinds': ['rerank', 'rrf'], 'reasons': ['circuit-open']}


def test_seam_is_suspect_only_when_every_candidate_tier_failed_to_apply():
    """全档没生效 = sidecar 没接上；只有一档没生效是**读数**（那种池宽真没被精排动过）。"""
    dead = {'pool_10': {'appliedCases': 0}, 'pool_20': {'appliedCases': 0}}
    assert seam_verdict(dead)['suspect'] is True
    assert seam_verdict(dead)['tiersWithNoRerank'] == ['pool_10', 'pool_20']
    alive = {'pool_10': {'appliedCases': 108}, 'pool_20': {'appliedCases': 0}}
    assert seam_verdict(alive)['suspect'] is False
    assert seam_verdict({})['suspect'] is False and seam_verdict({})['candidateTiers'] == 0


def _rec(cid: str, bm25: list[int], knn: list[int]) -> dict:
    return {'id': cid, 'type': 'longtail', 'gains': {}, 'expectZero': False,
            'bm25': bm25, 'knn': knn}


def test_leg_prefix_compare_flags_bm25_prefix_and_counts_knn_drift():
    base = [_rec('a', [1, 2, 3], [7, 8, 9]), _rec('b', [4, 5, 6], [9, 10, 20])]
    # a：两腿都是尾部加长（前 3 位未动）⇒ 0；b：kNN 前 3 位换序 ⇒ 1
    cand = [_rec('a', [1, 2, 3, 99], [7, 8, 9, 11]), _rec('b', [4, 5, 6], [10, 9, 20])]
    assert leg_prefix_compare(base, cand, k=3) == {
        'comparedCases': 2, 'bm25PrefixDiff': 0, 'knnPrefixDiff': 1, 'skippedDifferential': 0}
    # BM25 前缀换序 ⇒ 记；cand 少一条 ⇒ 差额进 skippedDifferential（⛔ 不静默按交集）
    cand2 = [_rec('a', [2, 1, 3], [7, 8, 9])]
    assert leg_prefix_compare(base, cand2, k=3) == {
        'comparedCases': 1, 'bm25PrefixDiff': 1, 'knnPrefixDiff': 0, 'skippedDifferential': 1}


def test_tier_names_puts_base_first_and_names_pools():
    assert tier_names([10, 30]) == ['base', 'pool_10', 'pool_30']


class FakeLinkRR:
    """假真链路：`hits` 与两路腿**故意不同序**（批270 的教训），且带精排栏。"""

    def __init__(self, *, fail_all: bool = False) -> None:
        self._fail_all = fail_all

    async def search(self, text: str, corpus: str = 'product', *, top_k: int | None = None) -> dict:
        if self._fail_all:
            raise RuntimeError('es down')
        return {'hits': [{'id': 15}, {'id': 13}], 'bm25Ids': [11, 12], 'knnIds': [14],
                'rerankApplied': True, 'rerankCandidates': 10, 'rerankReason': None,
                'scoreKind': 'rerank', 'topK': top_k or 0}


def _case(cid: str) -> dict:
    return {'id': cid, 'type': 'longtail', 'text': f'查询{cid}', 'corpus': 'product',
            'relevant': {'15': 3}, 'expectZero': False}


async def test_collect_legs_rr_keeps_the_links_own_orders_and_carries_rerank_columns():
    out = await collect_legs_rr(FakeLinkRR(), [_case('a'), _case('b')], top_k=10, limit=None)
    assert out['realOrders'] == {'a': [15, 13], 'b': [15, 13]}      # 🔴 链路自己的序（⛔ 不是 BM25 腿）
    assert [r['bm25'] for r in out['records']] == [[11, 12], [11, 12]]
    assert all(r['applied'] is True and r['candidates'] == 10 for r in out['rerank'])
    assert rerank_stats(out['rerank'])['appliedCases'] == 2


async def test_collect_legs_rr_env_down_marks_the_case_skipped_instead_of_scoring_zero():
    out = await collect_legs_rr(FakeLinkRR(fail_all=True), [_case('a')], top_k=10, limit=None)
    assert out['realRows'] == [] and out['skipped'] == 1 and out['errors']


class SlowFake:
    """记同时活跃数（证并发界）；`hits` 用 text 本身当 id（证按输入序组装）。"""

    def __init__(self) -> None:
        self.active = 0
        self.max_active = 0

    async def search(self, text: str, corpus: str = 'product', *, top_k: int | None = None) -> dict:
        self.active += 1
        self.max_active = max(self.max_active, self.active)
        await asyncio.sleep(0.02)
        self.active -= 1
        return {'hits': [{'id': text}], 'bm25Ids': [], 'knnIds': [],
                'rerankApplied': False, 'rerankCandidates': None, 'rerankReason': None,
                'scoreKind': 'rrf', 'topK': top_k or 0}


async def test_collect_legs_rr_concurrency_is_bounded_and_output_stays_in_input_order():
    """并发只压墙钟、⛔ 不改记录形状：同时活跃数不越界，且组装顺序 = 输入序（gather 保序）。"""
    cases = [dict(_case(x), text=x) for x in 'abcdef']
    link = SlowFake()
    out = await collect_legs_rr(link, cases, top_k=10, limit=None, concurrency=3)
    assert link.max_active >= 2 and link.max_active <= 3
    assert [r['id'] for r in out['records']] == list('abcdef')
    assert [c['id'] for c in out['realRows']] == list('abcdef')
    assert [r['id'] for r in out['rerank']] == list('abcdef')


def _args(tmp_path, **over) -> SimpleNamespace:
    q = tmp_path / 'q.json'
    q.write_text(json.dumps({'cases': [_case('a'), _case('b')]}), encoding='utf-8')
    base = dict(queries=str(q), es='http://es.test', ollama='http://ollama.test',
                bench_index='ai_bench_x', k=10, pools=[10, 20], rerank_base='http://sidecar.test',
                targets='longtail', limit=0, out=str(tmp_path / 'out.json'))
    base.update(over)
    return SimpleNamespace(**base)


async def test_run_refuses_without_a_sidecar_base_instead_of_running_a_meaningless_scan(tmp_path):
    """🔴 断消息不断类型：`run()` 里"零条跑成"也抛 SystemExit ⇒ 只断类型的话摘掉这个守卫照样绿
    （等价假绿，批270 同族教训）。"""
    with pytest.raises(SystemExit) as exc:
        await run(_args(tmp_path, rerank_base=''))
    assert '--rerank-base' in str(exc.value)


async def test_run_refuses_without_the_internal_token_before_touching_anything(tmp_path, monkeypatch):
    """sidecar 是 fail-closed ⇒ 没 token 全档 applied=0，"零差别"会被误读成"候选池没用" ⇒ 当场拒跑。

    🔴 同样断消息：摘掉守卫之后会以"「base」档零条跑成"（连不上 es.test）收场 —— 不是同一件事。
    """
    monkeypatch.delenv('MALL_INTERNAL_TOKEN', raising=False)
    with pytest.raises(SystemExit) as exc:
        await run(_args(tmp_path))
    assert 'MALL_INTERNAL_TOKEN' in str(exc.value)


# ——— 四、量具复用（⛔ 第二把尺）—————————————————————————————————————

def test_rulers_are_the_same_objects_as_the_rrf_k_scan():
    """影响面 / 切片增减 / 门槛 / 并集四把尺与批269 同一份实现 ⇒ 四格的"过没过"才可比。"""
    import jobs.rerank_pool_scan as rps
    assert rps.blast_radius is rrf_k_scan.blast_radius
    assert rps.gate_verdict is rrf_k_scan.gate_verdict
    assert rps.slice_deltas is rrf_k_scan.slice_deltas
    assert rps.leg_union_stats is rrf_k_scan.leg_union_stats
