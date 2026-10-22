"""别名表度量脚本（`jobs/lexicon_probe.py`）自身的单元测试。

这个脚本度量归一层别名表的两件事：同义措辞的归并率（收益），以及「字面词进检索式、规范词不进」
这条不变量（见 `app/retrieval/service.py` 的归一逻辑），另加一栏误并代价。
别名表本身不进代码，只从 Nacos 读取，不允许内置硬编码（见 `app/config.py`）——
所以这里断言的是脚本本身有没有判别力，以及纸面候选表的形状约束（业务往 Nacos 填写前先过这几条）。

验证测试有判别力的反向改动（手工破坏后，对应测试应当失败）：
  · 把 `canonicalLeak` 的判断改回"拿整条检索式做子串判断" ⇒ `test_canonical_substring_of_its_own_surface_is_not_a_leak` 失败（早期版本就产生过这种假阳性）
  · 把 `counterfactual` 里的规范词换成实际召回结果（反例档变成正确档） ⇒ 判别力那条测试失败
  · `measure` 的归并判定改成"任一成员同键" ⇒ 对照用例那条失败
  · `candidate_lexicon` 丢掉某条 Nacos 现有条目 ⇒ 形状检查失败（候选表是补全而不是替换）
"""

from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.retrieval.normalize import normalize_query  # noqa: E402
from jobs.lexicon_probe import (  # noqa: E402
    PROD_CATEGORIES, PROD_LEXICON, build_families, candidate_lexicon, counterfactual,
    measure, search_text_of,
)

CAND = candidate_lexicon()


def _case(cid: str, text: str, gold: dict[str, int], ctype: str = 'paraphrase') -> dict:
    return {'id': cid, 'type': ctype, 'text': text, 'relevant': gold,
            'expectZero': False, 'sourceDocs': list(gold)}


# 一族=同一意图的不同措辞（词面全部来自 `corpus_gen.ALIASES` 的同一组）
EARPHONES = [_case('p-1', '无线耳机 主动降噪', {'1': 3}),
             _case('p-2', '蓝牙耳机 主动降噪', {'1': 3}),
             _case('p-3', '音箱 主动降噪', {'1': 3})]


def test_merge_rate_separates_the_two_tables_on_identical_families():
    """对照用例：同一批变体族，空表时归并率 0、补全表时归并率 1 —— 脚本能读出别名表是否起作用。"""
    assert measure(EARPHONES, {})['mergeRate'] == 0.0
    merged = measure(EARPHONES, CAND)['mergeRate']
    assert merged == 1.0
    assert measure(EARPHONES, CAND)['families'] == 3         # 三条查询各自成族，逐族都归并上了


def test_literal_invariants_hold_for_every_shipped_table():
    """两条不变量：用户写的字面词必须在检索式里，规范词不得作为独立词进检索式。"""
    for table in ({}, PROD_LEXICON, CAND):
        out = measure(EARPHONES + [_case('x-1', '智能手机 快充', {'2': 3})], table)
        assert out['literalRetention'] == 1.0, out
        assert out['canonicalLeak'] == 0.0, out


def test_canonical_substring_of_its_own_surface_is_not_a_leak():
    """防止脚本的假阳性：'短袖T恤' 折叠成规范词 'T恤'，而 'T恤' 本来就是用户字面词的子串。

    正确的判断只看残余检索词那一段；拿整条检索式做子串判断会把它误读成"规范词外泄"
    （早期版本就是这样，`canonicalLeak` 凭空多出 0.1398）。
    """
    case = [_case('t-1', '短袖T恤 纯棉', {'3': 3})]
    out = measure(case, PROD_LEXICON)
    assert out['canonicalChecked'] >= 1                      # 确实量到了折叠过的那些变体
    assert out['canonicalLeak'] == 0.0
    nq = normalize_query('短袖T恤 纯棉', PROD_LEXICON, PROD_CATEGORIES)
    assert nq.categories == ('T恤',)
    assert '短袖t恤' in search_text_of(nq)                   # 字面词留在检索式里
    assert 't恤' not in nq.text.split()                      # 规范词没有作为独立词进残余段


def test_counterfactual_column_has_teeth():
    """反例档（规范词顶替字面词）必须明显丢失字面词，否则这一栏恒真、没有判别力。"""
    cases = EARPHONES + [_case('t-1', '短袖T恤 纯棉', {'3': 3})]
    held = measure(cases, CAND)
    lost = counterfactual(cases, CAND)
    assert lost['literalChecked'] == held['literalChecked']       # 同一批变体、同一分母
    assert held['literalRetention'] == 1.0
    assert lost['literalRetention'] < 1.0                         # 摘掉"字面词进检索式"就读得出来


def test_over_merge_only_counts_same_key_with_disjoint_gold():
    """代价栏：同键但标注集不相交才算误并；标注相交（本就是同一意图）不算。

    词序在 `normalize` 里被 `sorted(blocks)` 抹平 ⇒ 两条不同查询会撞同一把键（999 条标注查询里出现过 1 组）。
    """
    a, b = '耳机 蓝牙', '蓝牙 耳机'
    assert normalize_query(a, {}, PROD_CATEGORIES).cache_key() == \
        normalize_query(b, {}, PROD_CATEGORIES).cache_key()
    assert measure([_case('a-1', a, {'1': 3}), _case('a-2', b, {'2': 3})], {})['overMergeGroups'] == 1
    assert measure([_case('a-1', a, {'1': 3}), _case('a-2', b, {'1': 3})], {})['overMergeGroups'] == 0


def test_candidate_table_is_shape_checked_before_it_can_reach_nacos():
    """纸面候选表的形状约束（业务按同样规则往 Nacos 填写）。"""
    assert all(v in PROD_CATEGORIES for v in CAND.values()), \
        [k for k, v in CAND.items() if v not in PROD_CATEGORIES]      # 规范词必须是真类目名
    assert not [k for k, v in CAND.items() if k == v]                  # 不许自我折叠
    assert not [k for k, v in CAND.items() if v in CAND]               # 不许链式（A→B→C 不传递）
    # 提案是"补全"不是"替换"：Nacos 现有 7 条一条都不能少
    assert all(k in CAND and CAND[k] == v for k, v in PROD_LEXICON.items())
    # 现有条目里 '短袖T恤' 这一条不是 `ALIASES` 派生出来的（其余 6 条都是）⇒ 两表互补，合并才是 35 行
    assert CAND['短袖T恤'] == 'T恤'


def test_families_keep_their_own_wording_as_a_member():
    """构族规则：变体族必须包含查询自己写的词面（否则"同义措辞"是探针发明的，不是构造即标注）。"""
    fams = build_families(EARPHONES + [_case('n-1', '纯棉短袖 男', {'4': 3})], None)
    for fam in fams:
        assert fam['text'] in fam['variants']                # 族里带着查询自己写的那一版
        assert len(fam['variants']) > 1
    assert {f['group'] for f in fams} == {'影音娱乐', 'T恤'}
