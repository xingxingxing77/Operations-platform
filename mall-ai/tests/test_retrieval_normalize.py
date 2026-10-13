"""批71 A2.3 归一层 + A2.1 客户端 RRF 的离线判据。

对应 `plan/04` §6.5 ④ 与 ⑤ 的两条归一判据（同义不同措辞命中**同一**缓存项、热路径零 generation span 的代码级那一半）。
🔴 每条反证类断言都配阳性对照；`"零 LLM"` 那条只证到**源码级**，运行时那半（Langfuse span 计数）归批69，别在这里当已实测。
"""

from __future__ import annotations

import ast
import hashlib
import os
import subprocess
import sys
from pathlib import Path

import pytest

from app.retrieval.cache import QueryCache
from app.retrieval.fusion import DEFAULT_RRF_K, rrf_merge
from app.retrieval.normalize import cjk_to_int, normalize_query

LEXICON = {'蓝牙耳机': '耳机', '耳麦': '耳机', '耳机': '耳机', '移动电话': '手机', '手机': '手机'}


# ---------- 价格表达式 → 结构化 filter（逐值比，不比字符串） ----------

@pytest.mark.parametrize('phrase', ['500以内的耳机', '耳机 500 以下', '≤500的耳机',
                                    '不超过五百的耳机', '预算500元 耳机', '五百之内的耳机'])
def test_price_max_expressions_all_resolve_to_500(phrase):
    assert normalize_query(phrase).price_max == 500.0, phrase


@pytest.mark.parametrize('phrase,expected', [
    ('300到500的耳机', (300.0, 500.0)),
    ('500以上的手机', (500.0, None)),
    ('≥二百的耳机', (200.0, None)),
    ('一千二百以内的耳机', (None, 1200.0)),
    ('1万以上的手机', (10000.0, None)),
    ('5百以内的耳机', (None, 500.0)),
])
def test_price_filters_values(phrase, expected):
    q = normalize_query(phrase)
    assert (q.price_min, q.price_max) == expected, phrase


def test_cjk_number_positive_control_and_negatives():
    assert cjk_to_int('三百') == 300
    assert cjk_to_int('三千五百') == 3500
    assert cjk_to_int('2万') == 20000
    assert cjk_to_int('跑步') is None          # 解不了要回 None，不许瞎猜一个数


def test_price_span_is_consumed_not_left_in_text():
    assert normalize_query('500以内的耳机').text == '耳机'
    assert normalize_query('三百到五百的蓝牙耳机', LEXICON).text == ''


# ---------- 全半角 / 停用词 / 边界 ----------

def test_fullwidth_and_case_fold_into_same_key():
    assert normalize_query('５００以内的耳机').cache_key() == normalize_query('500以内的耳机').cache_key()
    assert normalize_query('IPHONE 手机').text == normalize_query('iphone 手机').text


def test_edge_particles_stripped_but_protected_words_survive():
    assert normalize_query('耳机了的').text == '耳机'
    # 🔴 这条是「剥语气词」的阴性对照：两字词块不剥，所以 目的（确实以 的 收尾）不能变成 目
    assert normalize_query('目的').text == '目的'
    assert normalize_query('便宜的耳机').text == '便宜的耳机'


# ---------- 类目词表 ----------

def test_category_lexicon_longest_alias_wins():
    q = normalize_query('降噪蓝牙耳机推荐', LEXICON)
    assert q.categories == ('耳机',)
    assert q.text == '降噪'


def test_alias_and_canonical_map_to_the_same_category():
    assert (normalize_query('耳麦', LEXICON).categories
            == normalize_query('耳机', LEXICON).categories == ('耳机',))


def test_overlapping_same_length_terms_do_not_drift_across_processes():
    """批265：同长度的重叠词面（别名 `智能手机` 与类目 `手机配件`）谁先吃重合段必须是**确定**的。

    旧写法 `sorted(folded, key=len, reverse=True)` 是稳定排序 ⇒ 平局保持 `set` 的插入序，
    而字符串集合的迭代序随 `PYTHONHASHSEED` 变 ⇒ 缓存键与 BM25 检索式一起随重启翻转。
    这条判据只能跨进程量，所以起子进程逐个 seed 跑（本仓 `python -c` 的转义坑只发生在 shell 里，
    这里传的是 argv 列表，不吃 shell）。
    """
    root = Path(__file__).resolve().parents[1]
    code = ("from app.retrieval.normalize import normalize_query as n; "
            "print(n('智能手机配件 无线', {'智能手机': '手机通讯'}, ['手机配件', '手机通讯']).canonical())")
    seen = set()
    for seed in ('0', '1', '3', '7', '11', '42'):
        proc = subprocess.run([sys.executable, '-c', code], cwd=root, capture_output=True,
                              text=True, encoding='utf-8',
                              env=dict(os.environ, PYTHONIOENCODING='utf-8', PYTHONHASHSEED=seed))
        assert proc.returncode == 0, proc.stderr
        seen.add(proc.stdout.strip())
    assert seen == {'无线 智能|手机配件||'}, seen        # 只有一个值：类目名先吃，残余留修饰词


# ---------- 🔴 判据：同义不同措辞命中同一缓存项 ----------

def test_four_phrasings_of_one_intent_share_one_cache_key():
    keys = {normalize_query(p, LEXICON).cache_key() for p in (
        '500 以内的耳机',
        '耳机500以下',
        '≤五百的耳麦',
        '我想要一副不超过五百元的耳机',
    )}
    assert len(keys) == 1, keys


def test_different_intents_never_share_a_key():
    keys = {normalize_query(p, LEXICON).cache_key() for p in (
        '500 以内的耳机',
        '500 以上的耳机',
        '耳机',
        '跑步耳机',
        '300到500的耳机',
    )}
    assert len(keys) == 5, keys


def test_cache_key_is_sha1_of_normalized_not_raw():
    q = normalize_query('500 以内的耳机', LEXICON)
    assert q.cache_key() == hashlib.sha1(q.canonical().encode('utf-8')).hexdigest()
    assert q.cache_key() != hashlib.sha1('500 以内的耳机'.encode('utf-8')).hexdigest()


# ---------- 缓存本体 ----------

def test_cache_reuses_one_entry_for_synonyms_and_counts():
    cache = QueryCache()
    calls = []

    def fill():
        calls.append(1)
        return ['sku-1']

    a = cache.get_or_fill(normalize_query('耳机 500 以内', LEXICON).cache_key(), fill)
    b = cache.get_or_fill(normalize_query('≤五百的耳麦', LEXICON).cache_key(), fill)
    assert a == b == ['sku-1']
    assert len(calls) == 1 and len(cache) == 1
    assert (cache.hits, cache.misses) == (1, 1)


def test_cache_expires_after_ttl_with_injected_clock():
    now = {'t': 1000.0}
    cache = QueryCache(ttl_seconds=600.0, clock=lambda: now['t'])
    assert cache.get_or_fill('k', lambda: 'v1') == 'v1'
    now['t'] += 599
    assert cache.get_or_fill('k', lambda: 'v2') == 'v1'      # 仍在 TTL 内
    now['t'] += 2                                            # 越过 600s
    assert cache.get_or_fill('k', lambda: 'v2') == 'v2'


def test_failed_fill_is_not_cached():
    cache = QueryCache()

    def boom():
        raise RuntimeError('es down')

    with pytest.raises(RuntimeError):
        cache.get_or_fill('k', boom)
    assert len(cache) == 0
    assert cache.get_or_fill('k', lambda: 'ok') == 'ok'


# ---------- 缓存容量（批342 · 台账 B 段 22 行：无上限 + 过期不清 ⇒ 驻留进程只涨不减） ----------

def test_cache_never_exceeds_cap_and_evicts_oldest():
    now = {'t': 1000.0}
    cache = QueryCache(ttl_seconds=600.0, max_items=3, clock=lambda: now['t'])
    for i in range(5):
        cache.get_or_fill(f'k{i}', lambda i=i: f'v{i}')

    assert len(cache) == 3, "超容必须被收住（变异 M7 去掉收容量 ⇒ 5）"
    assert cache.get_or_fill('k4', lambda: 'NEW') == 'v4'      # 最新那条还活着
    assert cache.get_or_fill('k2', lambda: 'NEW') == 'v2'      # 窗口内的还活着
    assert cache.get_or_fill('k0', lambda: 'NEW') == 'NEW'     # 最老的被淘汰 ⇒ 重算（这一发会再顶掉 k2）


def test_cache_purges_expired_before_evicting_live_ones():
    now = {'t': 1000.0}
    cache = QueryCache(ttl_seconds=10.0, max_items=2, clock=lambda: now['t'])
    cache.get_or_fill('a', lambda: 1)
    cache.get_or_fill('b', lambda: 2)
    now['t'] += 11                                            # 两条都过期
    assert cache.get_or_fill('a', lambda: 11) == 11            # 访问过期键 ⇒ 重算
    cache.get_or_fill('c', lambda: 3)                          # 顶爆容量：先清过期（b），不是丢活条目

    assert len(cache) == 2
    assert cache.get_or_fill('a', lambda: 99) == 11            # a 是活的，没被误伤
    assert cache.get_or_fill('c', lambda: 99) == 3
    assert cache.get_or_fill('b', lambda: 99) == 99            # b 确实是"被清出去的"，不是"碰巧还在"


async def test_async_cache_never_exceeds_cap():
    cache = QueryCache(ttl_seconds=600.0, max_items=2)

    async def afill(v):
        return v

    for i in range(4):
        await cache.aget_or_fill(f'k{i}', lambda i=i: afill(f'v{i}'))
    assert len(cache) == 2


def test_cache_rejects_a_degenerate_cap():
    with pytest.raises(ValueError):
        QueryCache(max_items=0)


# ---------- 客户端 RRF ----------

def test_rrf_matches_the_formula():
    merged = dict(rrf_merge([['a', 'b']], k=DEFAULT_RRF_K))
    assert merged['a'] == pytest.approx(1 / 61)
    assert merged['b'] == pytest.approx(1 / 62)
    both = dict(rrf_merge([['a', 'b'], ['b', 'a']], k=60))
    assert both['a'] == both['b'] == pytest.approx(1 / 61 + 1 / 62)


def test_rrf_is_position_stable_across_repeated_calls():
    lists = [['d1', 'd2', 'd3'], ['d3', 'd1', 'd2']]
    first = rrf_merge(lists, top_n=20)
    for _ in range(50):
        assert rrf_merge(lists, top_n=20) == first      # 判据 §6.5 ⑤-2 的离线那半
    scores = [s for _, s in first]
    assert scores == sorted(scores, reverse=True)


def test_rrf_ties_break_by_doc_id_ascending():
    merged = rrf_merge([['d9', 'z'], ['d1', 'z']], k=60)   # d9 与 d1 各自在自己那路排 1 ⇒ 真同分
    assert [doc for doc, _ in merged] == ['z', 'd1', 'd9']
    # ↑ z 两路都第 2（2/62）压过单路第 1（1/61），这是 RRF 该有的形状；d1/d9 同分才轮到按 id 升序裁


def test_rrf_keeps_documents_that_only_one_path_recalled():
    """召回侧「宁多不漏」的结构不变量：只出现在一路的文档不能被融合吃掉。"""
    merged = {doc for doc, _ in rrf_merge([['a', 'b'], ['z']])}
    assert merged == {'a', 'b', 'z'}


# ---------- 🔴 热路径零 LLM / 零网络（源码级 + 阳性对照） ----------
# 两条守卫分管两件事，别混成一条：
#   A) **规则层**（归一/融合/缓存）不许碰网络与模型 —— 它是每条 query 都走的热路径；
#   B) **整个包**不许出现 generation 客户端（openai/langchain/`app.llm`）—— §6.5 ④ 的原话是「零 LLM 调用」，
#      而 bge-m3 的 embedding 与 ES 的检索请求**都不是 generation**（本地、零花费），把它们一起挡掉就是守卫过宽。
RETRIEVAL_DIR = Path(__file__).resolve().parent.parent / 'app' / 'retrieval'
HOT_PATH_FILES = ('normalize.py', 'fusion.py', 'cache.py')
NETWORK_TOKENS = ('httpx', 'openai', 'AsyncClient', 'from app.llm', 'import app.llm')
GENERATION_TOKENS = ('openai', 'ChatOpenAI', 'langchain_openai', 'from app.llm', 'import app.llm')


def _tokens_in(paths, tokens) -> list[str]:
    found = []
    for path in sorted(paths):
        tree = ast.parse(path.read_text(encoding='utf-8'))
        imported = {alias.name.split('.')[0]
                    for node in ast.walk(tree) if isinstance(node, (ast.Import, ast.ImportFrom))
                    for alias in node.names}
        text = path.read_text(encoding='utf-8')
        found += [f'{path.name}:{token}' for token in tokens
                  if token in imported or token in text]
    return found


def _all_py(under: Path) -> list[Path]:
    return list(under.rglob('*.py'))


def test_positive_control_scanners_can_see_both_kinds():
    """两条扫描器都必须能在一枚已知有罪的文件上抓到东西，否则"0 命中"是假绿。"""
    app_dir = RETRIEVAL_DIR.parent
    assert _tokens_in(_all_py(app_dir), NETWORK_TOKENS), '网络扫描器谓词恒假'
    assert _tokens_in(_all_py(app_dir), GENERATION_TOKENS), 'generation 扫描器谓词恒假'


def test_hot_path_rule_layer_touches_no_network_or_model():
    files = [RETRIEVAL_DIR / name for name in HOT_PATH_FILES]
    assert _tokens_in(files, NETWORK_TOKENS) == []


def test_retrieval_package_has_no_generation_client():
    """embedding/ES 传输允许，**生成模型**不许进热路径（§6.5 ④ 的 LLM 改写已移到 A4）。"""
    assert _tokens_in(_all_py(RETRIEVAL_DIR), GENERATION_TOKENS) == []


async def test_async_cache_variant_awaits_and_reuses():
    """`aget_or_fill` 必须**真的 await**（同步版会把协程当值存进去 = 静默假绿）。"""
    cache = QueryCache()
    calls = []

    async def fill():
        calls.append(1)
        return ['sku-9']

    assert await cache.aget_or_fill('k', fill) == ['sku-9']
    assert await cache.aget_or_fill('k', fill) == ['sku-9']
    assert len(calls) == 1 and (cache.hits, cache.misses) == (1, 1)
