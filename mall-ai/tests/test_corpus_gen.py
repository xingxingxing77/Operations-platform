"""阶段0-1 判据：合成语料生成器。

🔴 这里的断言全部按 §6.2「变异证明」的口径写 —— 每条都对应生成器里一处**可以被摘掉**的守卫，
摘掉之后必须红。恒真的断言（"生成了东西"）一条不写。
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


# 🔴 批262 那两条用的是**大语料**：封顶取消之后「标注 == 同词面全池」要在池子真的比旧封顶
#    （8 + 弱相关 4 = 12 条）大的时候才有牙 —— 400 条语料每类只摊 12 条，截断位装回来也测不出差别。
@pytest.fixture(scope="module")
def big_corpus() -> list[cg.Doc]:
    return cg.gen_products(1200, seed=20261009)


@pytest.fixture(scope="module")
def big_queries(big_corpus) -> list[dict]:
    return cg.gen_queries(big_corpus, 90, seed=20261009)


def test_same_seed_is_byte_identical(corpus, queries):
    """确定性（判据①）：同 seed 两次生成逐字相同 ⇒ 语料产物不进 git、只进 seed + 计数。"""
    again = cg.gen_products(400, seed=20261009)
    assert json.dumps(cg.es_docs(again), ensure_ascii=False, sort_keys=True) == \
        json.dumps(cg.es_docs(corpus), ensure_ascii=False, sort_keys=True)
    assert json.dumps(cg.gen_queries(again, 90, seed=20261009), ensure_ascii=False, sort_keys=True) == \
        json.dumps(queries, ensure_ascii=False, sort_keys=True)


def test_other_seed_differs(corpus):
    """确定性的**阳性对照**：换 seed 必须变 —— 否则上一条只证明了"生成器恒返回同一份"。"""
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
    """语料的类目词表必须**逐字来自真种子** —— 否则 `normalize` 的类目拆词量的是假词表。"""
    if not SQL_SEED.exists():
        pytest.skip(f"种子 SQL 不在 {SQL_SEED}")
    text = SQL_SEED.read_text(encoding="utf-8", errors="replace")
    real = set(re.findall(r"INSERT INTO `pms_product_category` VALUES \(\d+, \d+, '([^']*)'", text))
    assert real, "没从种子里读到类目名 ⇒ 这条判据本身失效（不许静默通过）"
    used = {d.category_name for d in corpus}
    assert used <= real, f"生成器用了库里不存在的类目：{sorted(used - real)}"


def test_off_shelf_and_deleted_docs_exist(corpus):
    """🔴 下架/已删除文档必须真存在（判据④的变异证明位）。

    语料里没有它们 ⇒ `es_hybrid.knn()` 不带 filter 那个缺口（`app/retrieval/es_hybrid.py:114-118`）
    **永远测不出来**，"kNN 会召回下架品"这条断言就成了恒真。
    """
    assert any(d.publish_status == 0 for d in corpus), "没有下架文档 ⇒ kNN 缺 filter 不可测"
    assert any(d.delete_status == 1 for d in corpus), "没有已删除文档 ⇒ 同上"
    live = cg._live(corpus)
    assert all(d.publish_status == 1 and d.delete_status == 0 for d in live)
    assert len(live) < len(corpus), "_live 没筛掉任何东西 ⇒ 它与全量等价，口径失效"


def test_every_relevant_id_exists(corpus, queries):
    """标注有效性：所有 ground truth id 都必须在语料里（悬空标注会让 recall 假 0，批211 同一族坑）。"""
    ids = {str(d.id) for d in corpus}
    for q in queries:
        assert set(q["relevant"]) <= ids, f"{q['id']} 有悬空标注"
        assert q["expectZero"] == (not q["relevant"])


def test_noanswer_cases_have_empty_relevant(queries):
    na = [q for q in queries if q["type"] == "noanswer"]
    assert na, "没有 noanswer 类 ⇒ '该说没有'那一格没被测"
    assert all(q["relevant"] == {} and q["expectZero"] for q in na)


def test_every_id_in_the_query_set_is_a_string(queries):
    """🔴 钉住批211 那族坑：标注里任何 id 都**不许是 int** ——
    消费方拿真 ES 的 int 与标注的 str 相交会得空集，读出"recall 假 0"并被误读成检索质量差。"""
    for q in queries:
        assert all(isinstance(k, str) for k in q["relevant"]), f"{q['id']} 的 relevant 键不是 str"
        for key in ("sourceDocs", "overBudgetDocs"):
            assert all(isinstance(i, str) for i in q.get(key, [])), f"{q['id']} 的 {key} 混进了非 str id"


def test_price_queries_carry_positive_control(queries, corpus):
    """🔴 `price` 类必须**同时**带"超预算的同品类文档"（判据④）。

    摘掉生成器里那句 `if len(within) < 3 or not over: continue` 的对照分支，这条就红。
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
    """🔴 这一类专测 `has_evidence` 的已知边界：`cjk_bigrams` 对纯 ASCII 回空集
    （`app/tools/faq_tools.py:30`）⇒ 词面闸会把英文/型号查询判成"无据"。没有这类查询就量不到它。
    """
    cross = [q for q in queries if q["type"] == "crosslingual"]
    assert cross
    assert all(re.search(r"[A-Za-z]", q["text"]) for q in cross)


def test_relevant_sets_cover_the_whole_face_pool(big_corpus, big_queries):
    """🔴 批262：集合型标注必须**覆盖同词面全池**（把批251 的 `MAX_RELEVANT_PER_QUERY = 8` 封顶取消）。

    这条判据按每一档自己的成员规则把「池」**独立重算一遍**再逐条比，所以两处守卫都有牙：
      · 把截断位装回来（`_by_sale(...)` 改回 `[:8]`）⇒ 池内文档漏标 ⇒ 红；
      · 把 paraphrase 的成员判定改回「head 必须在 `attrs[0]`」⇒ 属性在第 2、3 位的对题文档漏标 ⇒ 红。
    为什么它是量具而不是舒适性：漏标的那几条检索器**召回了也要按 gain 0 扣分**，
    于是"排序改好了"读出来是"变差了"（1 万条基准索引上 `attr` 的 recall 0.0413 就是这么来的）。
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
            # 预算内全标 3；⛔ 超预算的一条都不许标（它们是阳性对照，标成弱相关就等于奖励"没筛预算"）
            expect = {d.id: (3 if d.price <= q["budget"] else 0) for d in group}
        else:
            continue
        expect = {str(k): v for k, v in expect.items() if v}
        assert q["relevant"] == expect, f"{q['id']} 的标注与同词面全池不等（漏标 = 检索对了也扣分）"
        checked += 1
    assert checked >= 40, f"只核到 {checked} 条集合型标注 ⇒ 这条判据没覆盖到五档"


def test_pool_is_bigger_than_the_removed_cap(big_corpus, big_queries):
    """🔴 上一条件的**阳性对照**：语料只有几十条时「补齐全池」与「封顶 8」可能读出同一个数，
    那条判据就成了恒真。这里现证池子确实超过旧封顶（8 + 弱相关 4 = 12）⇒ 封顶真被摘掉了。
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
    """`count` 是上限：语料不够时宁可少产，⛔ 不许为凑数产出空标注的非 noanswer 查询。"""
    qs = cg.gen_queries(corpus, 45, seed=3)
    assert 0 < len(qs) <= 45
    assert all(q["relevant"] or q["type"] == "noanswer" for q in qs)


def test_tiny_corpus_does_not_crash():
    """小语料（每个类目不足 4 条）不许 IndexError —— 判据要能在门禁档（零服务、快）里跑。"""
    tiny = cg.gen_products(9, seed=5)
    qs = cg.gen_queries(tiny, 18, seed=5)
    assert isinstance(qs, list)
    assert cg.gen_queries([], 10, seed=1) == []


def test_emit_sql_is_guarded_and_reversible(corpus, tmp_path):
    ins, rb = cg.emit_sql(corpus[:20], tmp_path)
    ins_text = ins.read_text(encoding="utf-8")
    rb_text = rb.read_text(encoding="utf-8")
    assert ins_text.count("INSERT INTO `pms_product`") == 20
    # 🔴 回滚必须双守卫（id 段位 AND 货号前缀）：裸 DELETE 或单守卫都可能删到真数据
    assert "BETWEEN" in rb_text and "LIKE" in rb_text
    assert rb_text.count("DELETE FROM") == 1, "回滚里只许有一条 DELETE（多了就是有人在裸删）"
    assert f"'{cg.SN_PREFIX}-" in ins_text, "货号前缀没落进 INSERT ⇒ 回滚的 LIKE 守卫抓不到行"
    assert "NULL" in ins_text.split("VALUES")[1], "brand_id/product_category_id 指向了不存在的 id"


def test_single_quote_in_name_is_escaped():
    """SQL 注入面：合成名里出现单引号时必须转义，⛔ 不许拼出语法错（或更坏的可执行片段）。"""
    doc = cg.Doc(id=cg.ID_FLOOR, name="Lee's 外套", sub_title="", keywords="", category_name="外套",
                 parent_name="服装", brand_cn="X", brand_en="X", price=1.0, pic="", publish_status=1,
                 delete_status=0, sale=0, stock=0, unit="件")
    out = cg._q(doc.name)
    assert out == "'Lee''s 外套'"
