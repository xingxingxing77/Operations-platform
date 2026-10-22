"""合成语料生成器（jobs/corpus_gen.py）的单元测试。

每条断言都对应生成器里一处可移除的守卫：去掉守卫后必须有断言失败。
不写那种无论实现如何都会通过的断言（例如只断言"生成了内容"）。
"""

from __future__ import annotations

import json
import re
from pathlib import Path

import pytest

from jobs import corpus_gen as cg

SQL_SEED = Path(__file__).resolve().parents[2] / "document" / "sql" / "mall.sql"


@pytest.fixture(scope="module")
def corpus() -> list[cg.Doc]:
    return cg.gen_products(400, seed=20261009)


@pytest.fixture(scope="module")
def queries(corpus) -> list[dict]:
    return cg.gen_queries(corpus, 90, seed=20261009)


# 下面两条夹具用大语料：取消每查询的相关文档上限后，"标注 == 同词面全池"要在池子明显大于
# 旧上限（8 条强相关 + 4 条弱相关 = 12 条）时才有区分力——400 条语料每个类目只摊到约 12 条，
# 标注被截断和补齐全池会读出相同结果，测不出差别。
@pytest.fixture(scope="module")
def big_corpus() -> list[cg.Doc]:
    return cg.gen_products(1200, seed=20261009)


@pytest.fixture(scope="module")
def big_queries(big_corpus) -> list[dict]:
    return cg.gen_queries(big_corpus, 90, seed=20261009)


def test_same_seed_is_byte_identical(corpus, queries):
    """确定性：同一 seed 两次生成的产物逐字节相同 ⇒ 语料可由 seed 重放生成，不必提交到 git。"""
    again = cg.gen_products(400, seed=20261009)
    assert json.dumps(cg.es_docs(again), ensure_ascii=False, sort_keys=True) == \
        json.dumps(cg.es_docs(corpus), ensure_ascii=False, sort_keys=True)
    assert json.dumps(cg.gen_queries(again, 90, seed=20261009), ensure_ascii=False, sort_keys=True) == \
        json.dumps(queries, ensure_ascii=False, sort_keys=True)


def test_other_seed_differs(corpus):
    """上一条的对照：换一个 seed 结果必须不同——否则上一条只证明了"生成器恒返回同一份"。"""
    assert [d.name for d in cg.gen_products(400, seed=1)] != [d.name for d in corpus]


def test_ids_unique_and_inside_reserved_segment(corpus):
    ids = [d.id for d in corpus]
    assert len(set(ids)) == len(ids)
    assert all(cg.ID_FLOOR <= i <= cg.ID_CEIL for i in ids), "越出专用段位 ⇒ 回滚 DELETE 会伤到真数据"


def test_names_unique(corpus):
    """重名会让"精确标题查询"的 ground truth 变成多条 ⇒ 标注失去唯一解。"""
    names = [d.name for d in corpus]
    assert len(set(names)) == len(names)


def test_category_names_are_real_seed_categories(corpus):
    """语料的类目词表必须逐字来自种子 SQL 里的真实类目名——否则 normalize() 的类目拆词是在对着假词表测试。"""
    if not SQL_SEED.exists():
        pytest.skip(f"种子 SQL 不在 {SQL_SEED}")
    text = SQL_SEED.read_text(encoding="utf-8", errors="replace")
    real = set(re.findall(r"INSERT INTO `pms_product_category` VALUES \(\d+, \d+, '([^']*)'", text))
    assert real, "没从种子里读到类目名 ⇒ 这条判据本身失效（不许静默通过）"
    used = {d.category_name for d in corpus}
    assert used <= real, f"生成器用了库里不存在的类目：{sorted(used - real)}"


def test_off_shelf_and_deleted_docs_exist(corpus):
    """下架/已删除文档必须真实存在于语料中。

    语料里没有这类文档时，`es_hybrid.knn()` 缺少 filter 参数的后果（`app/retrieval/es_hybrid.py:114-118`）
    永远测不出来，"kNN 会召回下架商品"这类断言就会无论实现如何都通过。
    """
    assert any(d.publish_status == 0 for d in corpus), "没有下架文档 ⇒ kNN 缺 filter 不可测"
    assert any(d.delete_status == 1 for d in corpus), "没有已删除文档 ⇒ 同上"
    live = cg._live(corpus)
    assert all(d.publish_status == 1 and d.delete_status == 0 for d in live)
    assert len(live) < len(corpus), "_live 没筛掉任何东西 ⇒ 它与全量等价，口径失效"


def test_every_relevant_id_exists(corpus, queries):
    """标注有效性：所有 ground truth id 都必须在语料里。悬空标注会让 recall 错误地等于 0，被误读成检索质量差。"""
    ids = {str(d.id) for d in corpus}
    for q in queries:
        assert set(q["relevant"]) <= ids, f"{q['id']} 有悬空标注"
        assert q["expectZero"] == (not q["relevant"])


def test_noanswer_cases_have_empty_relevant(queries):
    na = [q for q in queries if q["type"] == "noanswer"]
    assert na, "没有 noanswer 类 ⇒ '该说没有'那一格没被测"
    assert all(q["relevant"] == {} and q["expectZero"] for q in na)


def test_every_id_in_the_query_set_is_a_string(queries):
    """标注里的任何 id 都不应是 int：消费方把真实 ES 返回的 int id 与标注里的 str id 做集合交集会得到空集，
    读出"recall 为 0"并被误判成检索质量差。"""
    for q in queries:
        assert all(isinstance(k, str) for k in q["relevant"]), f"{q['id']} 的 relevant 键不是 str"
        for key in ("sourceDocs", "overBudgetDocs"):
            assert all(isinstance(i, str) for i in q.get(key, [])), f"{q['id']} 的 {key} 混进了非 str id"


def test_price_queries_carry_positive_control(queries, corpus):
    """`price` 类查询必须同时带"超预算的同品类文档"作为对照。

    如果去掉生成器里的对照分支 `if len(within) < 3 or not over: continue`，这条断言就会失败。
    """
    priced = [q for q in queries if q["type"] == "price"]
    assert priced, "没有 price 类查询 ⇒ 预算下推那个缺口不可测"
    by_id = {str(d.id): d for d in corpus}
    for q in priced:
        assert q["overBudgetDocs"], f"{q['id']} 缺阳性对照"
        assert all(by_id[str(i)].price > q["budget"] for i in q["overBudgetDocs"])
        assert all(by_id[i].price <= q["budget"] for i in q["relevant"])


def test_typo_queries_actually_differ_from_source(queries, corpus):
    """typo 类若与原文逐字相同，这一类就等于 exact 的副本（没有牙）。"""
    by_id = {str(d.id): d for d in corpus}
    typos = [q for q in queries if q["type"] == "typo"]
    assert typos
    for q in typos:
        src = by_id[q["sourceDocs"][0]]
        assert q["text"] != src.name, f"{q['id']} 没被改错字"
        assert len(q["text"]) == len(src.name), "改了词长就不是错别字，是另一个词"


def test_crosslingual_queries_are_ascii_bearing(queries):
    """这一类专门覆盖 `has_evidence` 的已知边界：`cjk_bigrams` 对纯 ASCII 文本返回空集
    （`app/tools/faq_tools.py:30`）⇒ 词面匹配过滤可能把英文/型号查询判成"无依据"。没有这类查询就测不到这个边界。
    """
    cross = [q for q in queries if q["type"] == "crosslingual"]
    assert cross
    assert all(re.search(r"[A-Za-z]", q["text"]) for q in cross)


def test_relevant_sets_cover_the_whole_face_pool(big_corpus, big_queries):
    """集合型标注必须覆盖同一词面下的全部候选（取消早期 `MAX_RELEVANT_PER_QUERY = 8` 的每查询上限）。

    本测试按每一档自己的成员规则独立重算"池"再逐条比对，因此两处实现都有区分力：
      · 如果把截断装回来（`_by_sale(...)` 改回 `[:8]`）⇒ 池内文档漏标 ⇒ 断言失败；
      · 如果把 paraphrase 的成员判定改回"head 必须在 `attrs[0]`"⇒ 属性在第 2、3 位的对题文档漏标 ⇒ 断言失败。
    为什么必须补齐全池：漏标的文档即使被检索器召回也按 gain 0 计分，
    "排序改好了"会读成"变差了"（10000 条基准语料上 attr 档 recall 只有 0.0413 就是这个原因）。
    """
    by_id = {d.id: d for d in big_corpus}
    live_by_leaf: dict[str, list[cg.Doc]] = {}
    for d in cg._live(big_corpus):
        live_by_leaf.setdefault(d.category_name, []).append(d)
    checked = 0
    for q in big_queries:
        src = by_id[int(q["sourceDocs"][0])] if q.get("sourceDocs") else None
        leaf = q.get("category") or (src.category_name if src else None)
        if not leaf:
            continue
        group = live_by_leaf[leaf]
        if q["type"] == "attr":
            expect = {d.id: (3 if q["attr"] in d.attrs else 1) for d in group}
        elif q["type"] == "paraphrase":
            head = src.attrs[0]
            expect = {d.id: (3 if d is src else (2 if head in d.attrs else 0)) for d in group}
        elif q["type"] == "crosslingual":
            expect = {d.id: (3 if d is src else (2 if d.brand_en == src.brand_en else 0)) for d in group}
        elif q["type"] == "colloquial":
            expect = {d.id: (3 if d is src else (2 if d.price <= q["budget"] else 0)) for d in group}
        elif q["type"] == "price":
            # 预算内的文档全部标 3；超预算的一条都不许标——它们是对照样本，标成弱相关等于奖励"没筛预算"
            expect = {d.id: (3 if d.price <= q["budget"] else 0) for d in group}
        else:
            continue
        expect = {str(k): v for k, v in expect.items() if v}
        assert q["relevant"] == expect, f"{q['id']} 的标注与同词面全池不等（漏标 = 检索对了也扣分）"
        checked += 1
    assert checked >= 40, f"只核到 {checked} 条集合型标注 ⇒ 这条判据没覆盖到五档"


def test_pool_is_bigger_than_the_removed_cap(big_corpus, big_queries):
    """上一条的对照：语料只有几十条时，"补齐全池"与"封顶 8"可能得出相同结果，
    上一条就会变成与实现无关的恒过断言。这里验证标注池确实超过旧上限（8 + 弱相关 4 = 12 条），证明截断真的被取消。
    """
    sizes = [len(q["relevant"]) for q in big_queries
             if q["type"] in ("attr", "paraphrase", "colloquial", "price", "crosslingual")]
    assert sizes, "没有集合型标注"
    assert max(sizes) > 12, f"最大标注集只有 {max(sizes)} 条 ⇒ 截断位可能还在，上面那条没被测到"


def test_all_nine_types_present(queries):
    got = {q["type"] for q in queries}
    assert got == {"exact", "attr", "paraphrase", "typo", "colloquial",
                   "price", "crosslingual", "noanswer", "longtail"}, f"缺类：{got}"


def test_query_count_respects_cap(corpus):
    """`count` 是上限：语料不够时宁可少产出，也不应为凑数生成空标注的非 noanswer 查询。"""
    qs = cg.gen_queries(corpus, 45, seed=3)
    assert 0 < len(qs) <= 45
    assert all(q["relevant"] or q["type"] == "noanswer" for q in qs)


def test_tiny_corpus_does_not_crash():
    """小语料（每个类目不足 4 条）不应抛 IndexError——生成器不依赖任何外部服务，这条测试要能在最轻量的执行档位下运行。"""
    tiny = cg.gen_products(9, seed=5)
    qs = cg.gen_queries(tiny, 18, seed=5)
    assert isinstance(qs, list)
    assert cg.gen_queries([], 10, seed=1) == []


def test_emit_sql_is_guarded_and_reversible(corpus, tmp_path):
    ins, rb = cg.emit_sql(corpus[:20], tmp_path)
    ins_text = ins.read_text(encoding="utf-8")
    rb_text = rb.read_text(encoding="utf-8")
    assert ins_text.count("INSERT INTO `pms_product`") == 20
    # 回滚条件必须是双重保护（id 段位 AND 货号前缀）：裸 DELETE 或只有单个条件都可能删到真实数据
    assert "BETWEEN" in rb_text and "LIKE" in rb_text
    assert rb_text.count("DELETE FROM") == 1, "回滚里只许有一条 DELETE（多了就是有人在裸删）"
    assert f"'{cg.SN_PREFIX}-" in ins_text, "货号前缀没落进 INSERT ⇒ 回滚的 LIKE 守卫抓不到行"
    assert "NULL" in ins_text.split("VALUES")[1], "brand_id/product_category_id 指向了不存在的 id"


def test_single_quote_in_name_is_escaped():
    """SQL 注入防护：合成商品名里出现单引号时必须转义，不能拼出语法错误、更不能拼出可执行片段。"""
    doc = cg.Doc(id=cg.ID_FLOOR, name="Lee's 外套", sub_title="", keywords="", category_name="外套",
                 parent_name="服装", brand_cn="X", brand_en="X", price=1.0, pic="", publish_status=1,
                 delete_status=0, sale=0, stock=0, unit="件")
    out = cg._q(doc.name)
    assert out == "'Lee''s 外套'"
