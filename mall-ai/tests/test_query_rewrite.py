"""批288 · B6 查询改写接线（案 A 搭车 + 案 C 兜底）的判据。

对应纸面方案 `docs/operations/query-rewrite-plan.md` §5 那四层：
① 接线真实（假检索记入参）② 降级逐字等于今天 ③ `<rewrite>` 不进用户可见流
④ 案 A 不变量 = main 的 LLM 调用处数**没变**（⛔ 不是"看着像没变"，是源码扫描钉死）。
钱：本文件零真模型调用、零网络、零容器（效果那一层的 999 条批量改写仍冻结等拍）。
"""
import logging
from pathlib import Path

import pytest

from app.agents import query_rewrite as qr
from app.agents import shopping_guide as sg
from app.agents.cs import build_graph
from app.java_client import ReadResult

APP = Path(__file__).resolve().parents[1] / "app"

UTTER = "帮我推荐一副 500 元以内的蓝牙耳机，通勤用"
REWRITE = "500 元以内 跑步用 蓝牙耳机"


class StubJava:
    """形状照抄 `tests/test_shopping_guide.py`（商品字段嵌在 `data['product']` 下 —— 替身走形会静默失效）。"""

    PRICES = (120.0, 280.0, 460.0, 980.0, 1500.0)

    async def order_query(self, member_id, **kw):
        return ReadResult("order_query", ok=True, data={"list": [], "total": 0})

    async def member_ai_preference(self, member_id):
        return ReadResult("member_ai_preference", ok=True, data={})

    async def member_ai_preference_write(self, member_id, preferences):
        return ReadResult("member_ai_preference_write", ok=True, data=dict(preferences))

    async def product_detail(self, product_id):
        return ReadResult("product_detail", ok=True,
                          data={"product": {"id": product_id, "name": f"商品{product_id}",
                                            "subTitle": f"副标题{product_id}",
                                            "price": self.PRICES[product_id - 100],
                                            "pic": f"pic{product_id}.jpg"}})


class StubMemory:
    def __init__(self, prefs=None):
        self.prefs = dict(prefs or {})
        self.saves: list[dict] = []

    async def load(self, member_id):
        return dict(self.prefs), False

    async def save(self, member_id, prefs):
        self.saves.append(dict(prefs))
        self.prefs = dict(prefs)
        return True


class StubSearch:
    """商品面替身：记下发给检索的**那一句**（判据 ① 就钉在这里）。文本带 query 原文 ⇒ 词面闸不会误杀。"""

    def __init__(self):
        self.queries: list[str] = []

    async def search_texts(self, query, corpus="product", *, top_k=None, meta_fields=None):
        self.queries.append(query)
        return [{"id": 100 + i, "score": 0.5, "text": f"{query} 商品{100 + i}", "meta": {}}
                for i in range(5)]


async def _ask(graph, text, *, sink=None, member_id=12, **extra):
    payload = {"user_text": text, "member_id": member_id, "agent_path": [], **extra}
    return await graph.ainvoke(payload, config={"configurable": {"sink": sink if sink is not None else {}}})


@pytest.fixture(autouse=True)
def _clean_cache():
    qr.cache._store.clear()
    yield
    qr.cache._store.clear()


# ---------- ① 接线真实 + ② 降级逐字等于今天（两半放一起，互为阳性对照）----------

async def test_cached_rewrite_replaces_the_slot_query():
    """上一轮产的改写、本轮同话题 ⇒ 检索式**就是改写式**，不是槽位串。"""
    search = StubSearch()
    graph = build_graph(StubJava(), search, StubMemory())
    fp = qr.topic_fingerprint(sg.extract(UTTER))
    qr.cache.put("12:s1", fp, REWRITE)

    await _ask(graph, UTTER, thread_id="12:s1")

    assert search.queries == [REWRITE], search.queries


async def test_without_rewrite_the_query_is_today_behavior_verbatim():
    """⛔ 没缓存没指代 ⇒ 一个字都不许多改：检索式必须逐字等于 `build_query`（'通勤 耳机'）。

    这一发就是上面那条的阳性对照 —— 若两条都回改写式，上面那条等于没测。
    """
    search = StubSearch()
    graph = build_graph(StubJava(), search, StubMemory())

    await _ask(graph, UTTER, thread_id="12:fresh")

    assert sg.build_query(sg.extract(UTTER), UTTER) == "通勤 耳机"        # 今天的行为（先钉住锚点）
    assert search.queries == ["通勤 耳机"], search.queries


# ---------- 案 C：零 LLM 的指代补全 ----------

def test_c_fallback_completes_anaphora_only_from_profile_topic():
    assert qr.fallback_query("那有便宜点的吗", {"category": "耳机", "scene": "跑步"}) \
        == "耳机 跑步 那有便宜点的吗"
    assert qr.fallback_query("推荐个耳机", {"category": "耳机"}) == ""          # 没有指代词 ⇒ 不补
    assert qr.fallback_query("这个多少钱", {}) == ""                            # 画像没话题 ⇒ 不编
    assert qr.fallback_query("", {"category": "耳机"}) == ""


# ---------- ③ 前缀隔离：`<rewrite>` 行不许进用户可见流 ----------

@pytest.mark.parametrize("splits", [
    ["<rewrite>500 元以内 蓝牙耳机</rewrite>\n这款有货。"],                    # 一整块
    ["<rewr", "ite>500 元以内 蓝牙耳机</r", "ewrite>这", "款有货。"],           # 标签被任意切碎
    ["<rewrite>", "500 元以内 蓝牙耳机", "</rewrite>", "\n这款有货。"],         # 按标签边界切
])
def test_strip_removes_the_protocol_line_whatever_the_chunking(splits):
    strip = qr.HeadStripper()
    visible = "".join(strip.feed(p) for p in splits) + strip.flush()
    assert visible == "这款有货。", repr(visible)
    assert strip.rewrite == "500 元以内 蓝牙耳机"


def test_model_ignoring_the_protocol_loses_no_body_text():
    """模型不按协议（今天起就这样回）⇒ 正文一个字不能少，且这一轮没有改写（⛔ 不许吞缓冲里的正文）。"""
    text = "这款耳机 500 元以内可以买到，续航三十小时。"
    strip = qr.HeadStripper()
    visible = "".join(strip.feed(text[i:i + 5]) for i in range(0, len(text), 5)) + strip.flush()
    assert visible == text
    assert strip.rewrite == ""


def test_head_buffer_is_capped_and_releases():
    """假 `<rewrite` 一直不闭合 ⇒ 到上限必须原样放行（否则用户永远等不到正文）。"""
    junk = "<rewrite" + "很" * 400
    strip = qr.HeadStripper()
    out = strip.feed(junk) + strip.flush()
    assert out == junk
    assert strip.rewrite == ""


# ---------- 缓存语义：一轮有效 + 换题即失效 + 指纹只看话题轴 ----------

def test_fingerprint_ignores_budget_but_not_the_topic():
    base = {"category": "耳机", "scene": "跑步", "budget": 500}
    assert qr.topic_fingerprint(base) == qr.topic_fingerprint({**base, "budget": 200})
    assert qr.topic_fingerprint(base) != qr.topic_fingerprint({**base, "category": "手机"})


def test_cache_is_one_turn_and_drops_a_stale_topic():
    store = qr.RewriteCache()
    store.put("t1", "fp-a", REWRITE)
    assert store.take("t1", "fp-a") == REWRITE
    assert store.take("t1", "fp-a") == ""                       # 一轮有效：取走就没第二遍
    store.put("t1", "fp-a", REWRITE)
    assert store.take("t1", "fp-b") == ""                       # 换题 ⇒ 当噪声丢
    assert store.take("t1", "fp-a") == ""                       # …并且已经被丢掉


def test_cache_is_bounded():
    store = qr.RewriteCache(limit=3)
    for i in range(5):
        store.put(f"t{i}", "fp", "q")
    assert len(store) == 3


# ---------- ④ 案 A 不变量：LLM 调用处数没变（源码扫描钉死，⛔ 不是"我记得没加"）----------

def test_case_a_adds_zero_llm_call_sites_and_the_module_is_pure():
    main_src = (APP / "main.py").read_text(encoding="utf-8")
    assert main_src.count("stream_text(") == 1, "案 A 的前提是零新增调用；这里必须还是 1 处"
    rw_src = (APP / "agents" / "query_rewrite.py").read_text(encoding="utf-8")
    for banned in ("httpx", "import llm", "from app.llm", "openai", "requests"):
        assert banned not in rw_src, f"改写件里出现了 {banned!r} —— 它就是那'第二发'"
    # 出口唯一：检索式只能从 recommend 这一个口子进去（cs.py 里就一处调用）
    assert (APP / "agents" / "cs.py").read_text(encoding="utf-8").count(
        "shopping_guide.recommend(") == 1


def test_instruction_is_attached_only_to_the_shopping_turn():
    """改写协议只加在走过 shop 节点的那一发 ⇒ 闲聊/政策轮的 prompt 一字不变。"""
    main_src = (APP / "main.py").read_text(encoding="utf-8")
    gate = 'rewrite_expected = "shop" in (cs.get("agent_path") or [])'
    assert gate in main_src
    assert main_src.index(gate) < main_src.index("REWRITE_INSTRUCTION"), "门必须在拼 prompt 之前"


# ---------- 红线：日志只记长度与 hash，⛔ 不记原话/改写全文 ----------

def test_logs_never_contain_the_rewrite_text(caplog):
    store = qr.RewriteCache()
    store.put("t9", "fp", "秘密画像内容-蓝牙耳机")
    with caplog.at_level(logging.INFO):
        assert store.take("t9", "fp") == "秘密画像内容-蓝牙耳机"
    joined = "\n".join(r.getMessage() for r in caplog.records)
    assert "秘密画像内容" not in joined, "改写全文不许进日志（§3.4 画像不入快照同族）"
    assert "len=" in joined and "sha8=" in joined



# ---------- 批291：优先级由检索读数定 —— 先 C，C 补不出来才轮到 A ----------

async def test_case_c_wins_when_both_are_available():
    """画像齐（C 能补）+ 缓存里另有案 A 的改写 => 用 **C**。
    依据是实测：同一张 bench 索引上 A 总体 nDCG@10 = 0.0582 vs C = 0.0950（-38.7%，见 docs/testing.md 第 97 节）。
    """
    search = StubSearch()
    graph = build_graph(StubJava(), search, StubMemory({"category": "耳机", "scene": "跑步", "budget": 500}))
    fp = qr.topic_fingerprint({"category": "耳机", "scene": "跑步"})
    qr.cache.put("12:prec", fp, "案A的自然语言改写")

    await _ask(graph, "这个多少钱", member_id=12, thread_id="12:prec")

    assert search.queries == ["耳机 跑步 这个多少钱"], search.queries


async def test_case_a_is_the_fallback_when_c_has_nothing():
    """画像空 => C 回空，这时才取缓存里的案 A 改写（A 的定位：画像里没有可补的东西那一档）。"""
    search = StubSearch()
    graph = build_graph(StubJava(), search, StubMemory({}))
    fp = qr.topic_fingerprint({"category": "耳机", "scene": "通勤"})
    qr.cache.put("12:fallback", fp, "500 元以内 通勤用 蓝牙耳机")

    await _ask(graph, "推荐耳机 通勤 300 以内", member_id=12, thread_id="12:fallback")

    assert search.queries == ["500 元以内 通勤用 蓝牙耳机"], search.queries
