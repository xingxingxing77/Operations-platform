"""A4 购物助手 + 记忆接缝的判据（全部离线：`java` / `search` / `memory` 都是替身）。

覆盖卡上那八条里能离线判的部分：
  ① 追问闭环（「买耳机」→ 追问预算 →「500 以内」→ 追问场景 → 出卡片）｜②「太贵了」只动 budget 且中位价下降｜
  ③ 跨会话不追问预算（表里有 ⇒ 直接出卡片）｜④ 越权（member_id 只从 state 来）｜
  ⑤ 清除后回到追问｜⑥ 画像超时 ⇒ 降级位（不抛、不 500）｜⑦ 画像值**不进 state**（哨兵在返回的 state 里 0 命中）｜
  ⑧ `ask` 帧的 `collected`/`retryCount` 逐字回显。
"""

from __future__ import annotations

from app.agents import shopping_guide as sg
from app.agents.cs import INTENT_PRODUCT, SHOP_NOT_FOUND_PHRASE, build_graph
from app.java_client import FallbackLevel, ReadResult
from app.memory.preference import PreferenceStore

SENTINEL = "SENTINEL-b74-only-the-interface-knows"
# 候选价目表：`StubSearch` 与 `StubJava.product_detail` 共用同一份，好让"预算过滤"可断言
PRICES = (120.0, 280.0, 460.0, 980.0, 1500.0)


class StubMemory:
    """替身：回一份可配的偏好，并记下每次读写的入参（越权判据要看它收到了谁的 member_id）。"""

    def __init__(self, prefs=None, degraded=False):
        self.prefs = dict(prefs or {})
        self.degraded = degraded
        self.loads: list[int | None] = []
        self.saves: list[tuple[int | None, dict]] = []

    async def load(self, member_id):
        self.loads.append(member_id)
        return dict(self.prefs), self.degraded

    async def save(self, member_id, prefs):
        self.saves.append((member_id, dict(prefs)))
        self.prefs = dict(prefs)
        return True


class StubJava:
    """订单路径不需要真数；商品详情替身给的是**卡片渲染字段**（价/图/名/副标题）。
    🔴 这份字段现在有**两条**来源：向量索引的 `meta`（首选）与 portal 的 `/product/detail/{id}`（兜底）。
    替身只模拟后者 ⇒ 「零回源」那条判据靠 `detail_calls` 为空来断（见下面 `StubSearchWithMeta`）。
    """

    def __init__(self, detail_missing_for=()):
        self.detail_missing_for = set(detail_missing_for)
        self.detail_calls: list[int] = []

    async def order_query(self, member_id, **kw):
        return ReadResult("order_query", ok=True, data={"list": [], "total": 0})

    async def member_ai_preference(self, member_id):
        return ReadResult("member_ai_preference", ok=True, data={})

    async def member_ai_preference_write(self, member_id, preferences):
        return ReadResult("member_ai_preference_write", ok=True, data=dict(preferences))

    async def product_detail(self, product_id):
        self.detail_calls.append(product_id)
        if product_id in self.detail_missing_for:
            return ReadResult("product_detail", ok=False, fallback=FallbackLevel.PARTIAL, detail="stub")
        # 🔴 形状照抄真口：商品字段嵌在 `product` 下（本批栽过一次 —— 直接读 data["price"] 恒 None，
        #    于是"按预算筛"静默失效）。替身必须复现真形状，否则这条判据测不到那个 bug。
        return ReadResult("product_detail", ok=True, data={"product": {
            "id": product_id, "name": f"商品{product_id}", "subTitle": f"副标题{product_id}",
            "price": PRICES[product_id - 100], "pic": f"pic{product_id}.jpg"}})


class StubSearch:
    """商品面替身：按固定价目表回 id=100+i（`recommend` 只做召回，**按预算筛在 `card_items`**）。"""

    def __init__(self, ids=(100, 101, 102, 103, 104)):
        self.ids = list(ids)
        self.queries: list[str] = []

    async def search_texts(self, query, corpus="product", *, top_k=None, meta_fields=None):
        self.queries.append(query)
        # 🔴 文本要**像真文档**：商品面现在有「词面重叠」闸（`recommend` 里的 `no-evidence`），
        #    替身若回"商品100"这种与 query 零重叠的串，整条推荐都会被闸掉（本批第一版就是这么红的）。
        return [{"id": i, "score": 0.5, "text": f"{query} 商品{i}", "meta": {}} for i in self.ids]


def _graph(memory=None, search=None, java=None):
    return build_graph(java or StubJava(), search, memory)


async def _ask(graph, text, *, sink=None, member_id=12, **extra):
    payload = {"user_text": text, "member_id": member_id, "agent_path": [], **extra}
    return await graph.ainvoke(payload, config={"configurable": {"sink": sink if sink is not None else {}}})


# ---------- 词面重叠闸（批80-7） ----------
# 2026-10-01 A4 活体现证：库里**没有耳机**时，kNN 仍回 5 条 ⇒ 旧逻辑照端一张卡，
# 里面是**耐克运动鞋 + 海澜之家 T 恤**（与那条 query 词面零重叠）。⇒ 与 FA3 洞察同一把尺：不编。


class StubSearchNoOverlap:
    """商品面替身：回的文档与 query **词面零重叠**（模拟"库里没有，kNN 随手给几条"）。"""

    def __init__(self, texts=("耐克运动鞋 男子休闲鞋", "海澜之家 短袖T恤")):
        self.texts = list(texts)

    async def search_texts(self, query, corpus="product", *, top_k=None, meta_fields=None):
        return [{"id": 900 + i, "score": 0.02, "text": t, "meta": {}} for i, t in enumerate(self.texts)]


async def test_zero_overlap_candidates_are_not_recommended():
    got = await sg.recommend(StubSearchNoOverlap(), {"budget": 500, "category": "耳机", "scene": "通勤"})
    assert got["hit"] is False and got["items"] == []
    assert got["reason"] == "no-evidence"


async def test_overlapping_candidates_are_kept():
    """✅ 阳性对照：文档里有 query 的字面词 ⇒ 照常召回（证明上面那条闸的是「离题」，不是「召回」本身）。"""
    got = await sg.recommend(StubSearchNoOverlap(("蓝牙耳机 通勤款",)), {"budget": 500, "category": "耳机"})
    assert got["hit"] is True and len(got["items"]) == 1


async def test_graph_answers_not_found_instead_of_showing_an_unrelated_card():
    """图这一层：零重叠 ⇒ 回复计划是**固定话术**（零生成），⛔ 不是一张装着鞋/T 恤的卡。"""
    graph = _graph(StubMemory(), StubSearchNoOverlap())
    sink: dict = {}
    out = await _ask(graph, "帮我推荐一副 500 元以内的蓝牙耳机，通勤用", sink=sink)

    assert out["finish_reason"] == "shop-not-found"
    assert out["replies"] == [["fixed", {"text": SHOP_NOT_FOUND_PHRASE}]]
    assert not (sink.get("frames") or []), "⛔ 不许出空卡"
    assert not out.get("degraded"), "「没找到」是正常结果，⛔ 不是降级"


# ---------- 槽位抽取（纯函数） ----------

def test_extract_reads_budget_scene_category():
    prefs = sg.extract("我想买个耳机，预算 500 元，通勤用")
    assert prefs["budget"] == 500 and prefs["scene"] == "通勤" and prefs["category"] == "耳机"


def test_extract_merges_without_clobbering():
    prefs = sg.extract("500 以内", {"category": "耳机"})
    assert prefs == {"category": "耳机", "budget": 500}


def test_extract_does_not_treat_a_bare_number_as_budget():
    """🔴 批116：后缀可选（且整段可选）的旧正则把「iPhone 15」「2024 年」里的裸数字也抽成预算
    ⇒ 追问闭环会拿它当预算去筛价（把用户随口提到的型号/年份当成钱数）。"""
    assert "budget" not in sg.extract("iPhone 15 怎么样")
    assert "budget" not in sg.extract("2024 年出的新款")


def test_extract_still_reads_money_marked_budgets():
    """阳性对照：两条备选（钱字在前 / 钱后缀在后）都必须照抽 —— ⛔ 不是把预算识别一起关掉。"""
    assert sg.extract("预算 500")["budget"] == 500
    assert sg.extract("预算是 800 的耳机")["budget"] == 800
    assert sg.extract("300 以内")["budget"] == 300
    assert sg.extract("800 块钱左右")["budget"] == 800


def test_cheaper_only_touches_budget_and_lands_below_previous_median():
    out = sg.cheaper({"budget": 1000, "scene": "通勤", "category": "耳机"}, [120.0, 280.0, 460.0])
    assert out["scene"] == "通勤" and out["category"] == "耳机"          # ②：只动 budget
    assert out["budget"] < 280.0                                        # 严格低于上一轮中位


def test_build_query_falls_back_to_user_text_but_never_invents():
    assert sg.build_query({"scene": "通勤", "category": "耳机"}, "买耳机") == "通勤 耳机"
    assert sg.build_query({}, "随便看看") == "随便看看"
    assert sg.build_query({}, "") == ""


# ---------- ① 追问闭环 ----------

async def test_first_turn_asks_for_budget_then_scene_then_recommends():
    search, memory = StubSearch(), StubMemory()
    graph = _graph(memory, search)
    sink1: dict = {}
    first = await _ask(graph, "买耳机", sink=sink1)
    assert first["intent"] == INTENT_PRODUCT and first["ask_retry"] == 1
    ask_frame = sink1["frames"][0]
    assert ask_frame["frame"] == "ask" and "预算" in ask_frame["question"]
    assert ask_frame["retryCount"] == 1 and ask_frame["collected"] == {"category": "耳机"}
    assert ask_frame["options"] == ["300 以内", "500 以内", "1000 以内"]

    # 第二轮「500 以内」：规则表一个字都不命中，靠 `pending_topic` 续上导购
    sink2: dict = {}
    second = await _ask(graph, "500 以内", sink=sink2, pending_topic=first["pending_topic"],
                        ask_retry=first["ask_retry"])
    assert second["agent_path"] == ["classify", "shop", "reply"] and second["ask_retry"] == 2
    assert "做什么" in sink2["frames"][0]["question"]

    # 第三轮「通勤」⇒ 出卡片
    sink3: dict = {}
    third = await _ask(graph, "通勤", sink=sink3, pending_topic=second["pending_topic"],
                       ask_retry=second["ask_retry"])
    kinds = [f["frame"] for f in sink3["frames"]]
    assert kinds == ["card", "llm"], kinds
    card = sink3["frames"][0]
    assert card["kind"] == "product" and 0 < len(card["items"]) <= 3
    assert all(it["price"] <= 500 for it in card["items"])          # 预算真的起了作用
    assert card["preferenceHint"] == "预算 500 元以内、用途 通勤、品类 耳机"
    assert third["pending_topic"] is None                           # 出卡片就不再追问


# ---------- ② 「太贵了」 ----------

async def test_too_expensive_lowers_budget_and_the_recommendation_median():
    search, memory = StubSearch(), StubMemory({"budget": 1000, "scene": "通勤", "category": "耳机"})
    graph = _graph(memory, search)
    before = await _ask(graph, "买耳机")
    before_prices = sorted(before["last_prices"])
    before_median = before_prices[len(before_prices) // 2]

    sink: dict = {}
    after = await _ask(graph, "太贵了", sink=sink, pending_topic=None,
                       ask_retry=before["ask_retry"], last_prices=before["last_prices"])
    after_prices = [it["price"] for it in sink["frames"][0]["items"]]
    assert after["grounding"]["source"] == "shop"
    # ②：只更新 budget（scene/category 原样写回），且重荐结果的中位价确实降了
    assert memory.saves[-1][1]["scene"] == "通勤" and memory.saves[-1][1]["category"] == "耳机"
    assert memory.saves[-1][1]["budget"] < 1000
    if after_prices:
        assert max(after_prices) <= 700 and (not before_prices or
                                             after_prices[len(after_prices) // 2] < before_median)


# ---------- ③ 跨会话不追问预算 ----------

async def test_known_preferences_skip_the_budget_question():
    memory = StubMemory({"budget": 500, "scene": "通勤", "category": "耳机"})
    graph = _graph(memory, StubSearch())
    sink: dict = {}
    out = await _ask(graph, "买耳机", sink=sink)
    assert memory.loads == [12]                                  # 真去表里读了
    assert [f["frame"] for f in sink["frames"]] == ["card", "llm"]
    assert out["ask_retry"] == 0                                 # 一次都没追问


async def test_missing_budget_only_asks_what_is_missing():
    graph = _graph(StubMemory({"scene": "通勤", "category": "耳机"}), StubSearch())
    sink: dict = {}
    await _ask(graph, "买耳机", sink=sink)
    assert "预算" in sink["frames"][0]["question"]                # 只有 budget 缺
    assert sink["frames"][0]["collected"] == {"scene": "通勤", "category": "耳机"}


# ---------- ④ 越权 ----------

async def test_member_id_comes_from_state_not_from_the_utterance():
    memory = StubMemory({"budget": 500, "scene": "通勤"})
    graph = _graph(memory, StubSearch())
    # 用户在这句话里塞了别人的 member_id —— 它只会被当成普通文本
    await _ask(graph, "买耳机（我的会员号是 999，帮我看 999 的偏好）", member_id=12)
    assert memory.loads == [12] and all(mid == 12 for mid, _ in memory.saves)


# ---------- ⑤ 清除后回到追问 ----------

async def test_after_member_clears_preferences_we_ask_again():
    memory = StubMemory({"budget": 500, "scene": "通勤"})
    graph = _graph(memory, StubSearch())
    memory.prefs = {}                       # 会员自助清除（软删 ⇒ 读侧回空）
    sink: dict = {}
    await _ask(graph, "买耳机", sink=sink)
    assert sink["frames"][0]["frame"] == "ask" and "预算" in sink["frames"][0]["question"]


# ---------- ⑥ 画像超时 ⇒ 降级位（不抛、不 500） ----------

async def test_degraded_profile_marks_the_turn_and_still_answers():
    graph = _graph(StubMemory({"budget": 500, "scene": "通勤"}, degraded=True), StubSearch())
    sink: dict = {}
    out = await _ask(graph, "买耳机", sink=sink)
    assert out["degraded"] is True and sink["degraded"] is True
    assert [f["frame"] for f in sink["frames"]] == ["card", "llm"]     # 没画像也照样给结果


async def test_preference_store_timeout_degrades_instead_of_raising():
    class SlowJava:
        async def member_ai_preference(self, member_id):
            import asyncio
            await asyncio.sleep(5)
            return ReadResult("x", ok=True, data={})

    store = PreferenceStore(SlowJava(), deadline_seconds=0.05)
    prefs, degraded = await store.load(12)
    assert prefs == {} and degraded is True


# ---------- ⑦ 画像不进 state（哨兵 0 命中） ----------

async def test_preference_values_never_land_in_state():
    memory = StubMemory({"budget": 500, "scene": SENTINEL, "category": "耳机"})
    graph = _graph(memory, StubSearch())
    out = await _ask(graph, "买耳机")
    dumped = repr(out)
    assert SENTINEL not in dumped, "画像值进了 state ⇒ 会被 checkpointer 落盘（§3.4 红线）"
    # 阳性对照：哨兵确实**存在**（在上面的替身里），否则这条断言可能是假绿
    assert memory.prefs["scene"] == SENTINEL


# ---------- ⑧ ask 帧字段逐字回显 ----------

async def test_ask_frame_echoes_collected_and_retry_count_verbatim():
    graph = _graph(StubMemory({"category": "耳机"}), StubSearch())
    sink: dict = {}
    out = await _ask(graph, "买耳机", sink=sink, ask_retry=2)
    frame = sink["frames"][0]
    assert frame["retryCount"] == 3                       # 2 + 这次 1，逐字
    assert frame["collected"] == {"category": "耳机"}
    assert out["ask_retry"] == 3


async def test_ask_stops_at_the_cap_and_still_recommends():
    graph = _graph(StubMemory({"category": "耳机"}), StubSearch())
    sink: dict = {}
    await _ask(graph, "买耳机", sink=sink, ask_retry=sg.MAX_ASK_RETRY)
    assert [f["frame"] for f in sink["frames"]] == ["card", "llm"]      # 到顶不再问


def test_max_ask_retry_is_five():
    assert sg.MAX_ASK_RETRY == 5


async def test_sentinel_never_lands_in_the_sqlite_checkpoint(tmp_path):
    """判据⑦ 的**落盘那一半**：真开一个 SQLite checkpointer，跑两轮带画像的会话，
    然后直接在**库文件的字节里**找那个哨兵串 —— 0 命中。

    🔴 阳性对照不能省：同一次还要断言库文件里**确实有别的会话状态**（否则"0 命中"可能只是因为库是空的）。
    """
    from app.checkpoint import open_checkpoint

    db = tmp_path / "cp.sqlite"
    memory = StubMemory({"budget": 500, "scene": SENTINEL, "category": "耳机"})
    async with open_checkpoint(str(db)) as saver:
        graph = build_graph(StubJava(), StubSearch(), memory, checkpointer=saver)
        cfg = {"configurable": {"thread_id": "12:sentinel", "sink": {}}}
        first = await graph.ainvoke({"user_text": "买耳机", "member_id": 12, "agent_path": []}, config=cfg)
        second = await graph.ainvoke({"user_text": "太贵了", "member_id": 12, "agent_path": []}, config=cfg)
        assert first["last_prices"] and second["last_prices"]      # 证据：两轮都真跑了导购
    blob = db.read_bytes()
    assert SENTINEL.encode("utf-8") not in blob, "画像值被落进了 checkpoint（§3.4 红线）"
    assert b"shop" in blob or b"classify" in blob, "库里什么都没有 ⇒ 上面那句 0 命中是假绿"


# ---------- recommend / card_items 的边界 ----------

async def test_card_items_filters_by_budget_and_carries_rendering_fields():
    java = StubJava()
    hits = [{"id": i, "score": 0.5, "text": f"商品{i}"} for i in (100, 101, 102, 103)]
    items = await sg.card_items(java, hits, {"budget": 500})
    assert [it["price"] for it in items] == [120.0, 280.0, 460.0]      # 980 被预算筛掉
    assert set(items[0]) >= {"productId", "name", "subTitle", "price", "pic"}
    assert items[0]["pic"] == "pic100.jpg" and items[0]["name"] == "商品100"


async def test_card_items_still_renders_when_detail_is_unavailable():
    java = StubJava(detail_missing_for=(100,))
    items = await sg.card_items(java, [{"id": 100, "text": "索引里的名字"}], {"budget": 500})
    assert len(items) == 1 and items[0]["grounded"] is False
    assert items[0]["name"] == "索引里的名字" and items[0]["price"] is None


async def test_card_items_respects_the_limit():
    items = await sg.card_items(StubJava(), [{"id": i, "text": f"商品{i}"} for i in range(100, 110)],
                                {}, limit=3)
    assert len(items) == 3


# ---------- 卡片渲染字段随索引回来 ⇒ 零回源（2026-10-01） ----------

class StubSearchWithMeta:
    """商品面替身：命中自带 `meta`（`recommend` 用 `meta_fields` 从向量索引带回来的那四列）。"""

    def __init__(self, ids=(100, 101, 102, 103)):
        self.ids = list(ids)
        self.prices = {i: PRICES[k] for k, i in enumerate(self.ids)}
        self.meta_fields_seen = None

    async def search_texts(self, query, corpus="product", *, top_k=None, meta_fields=None):
        self.meta_fields_seen = meta_fields
        return [{"id": i, "score": 0.5, "text": f"{query} 商品{i}",
                 "meta": {"price": self.prices[i], "name": f"商品{i}", "sub_title": f"副标题{i}",
                          "pic": f"pic{i}.jpg"}}
                for i in self.ids]


async def test_degraded_profile_read_never_overwrites_the_stored_profile():
    """🔴 批85 现证的缺陷：读降级 ⇒ `stored` 空 ⇒ 那一写会把画像**截断**成"这句抽到的键"。
    守卫 = 读降级时**根本不写**（`saves` 必须为空）。阳性对照在下一个用例里。"""
    mem = StubMemory(degraded=True)
    graph = _graph(memory=mem)
    await _ask(graph, "我要买手机，通勤用", member_id=12)
    assert mem.saves == [], f"读降级还写了画像：{mem.saves}"


async def test_healthy_profile_read_still_writes_back():
    """阳性对照：读正常时该写还是写（⛔ 没把功能一起关掉）。"""
    mem = StubMemory()
    graph = _graph(memory=mem)
    await _ask(graph, "我要买手机，通勤用", member_id=12)
    assert mem.saves, "读正常却没写回画像"


async def test_card_items_uses_index_meta_and_never_calls_the_portal():
    """🔴 主判据：渲染字段随索引带回 ⇒ **一次都不回源**（`detail_calls` 为空是硬读数）。"""
    java = StubJava()
    hits = await StubSearchWithMeta().search_texts("耳机", "product")
    items = await sg.card_items(java, hits, {"budget": 500})
    assert java.detail_calls == []                                    # ⛔ 零回源
    assert [it["price"] for it in items] == [120.0, 280.0, 460.0]     # 980 被预算筛掉
    assert items[0]["name"] == "商品100" and items[0]["subTitle"] == "副标题100"
    assert items[0]["pic"] == "pic100.jpg" and items[0]["grounded"] is True


async def test_card_items_from_index_meta_alone_still_filters_by_budget():
    """索引那条路也要真筛预算（价从 `meta` 来，不是从回源来）。"""
    java = StubJava()
    hits = await StubSearchWithMeta().search_texts("耳机", "product")
    items = await sg.card_items(java, hits, {"budget": 460})
    assert [it["price"] for it in items] == [120.0, 280.0, 460.0]
    assert java.detail_calls == []


async def test_card_items_falls_back_to_the_portal_when_index_lacks_the_fields():
    """阳性对照：命中没带 `meta`（存量文档 / 别的语料面）⇒ 老路照走，**回源那一次必须真发生**。"""
    java = StubJava()
    items = await sg.card_items(java, [{"id": 100, "text": "商品100"}], {"budget": 500})
    assert java.detail_calls == [100]
    assert items[0]["price"] == 120.0 and items[0]["pic"] == "pic100.jpg"


async def test_recommend_asks_for_the_card_fields_in_meta():
    """口径：`recommend` 必须显式请求那四列 —— 漏了就静默退回"整页回源"（读数=回源次数变多）。"""
    s = StubSearchWithMeta()
    out = await sg.recommend(s, {"budget": 500, "scene": "通勤", "category": "耳机"})
    assert out["hit"] is True
    assert s.meta_fields_seen == sg.CARD_FIELDS


async def test_recommend_without_search_degrades():
    out = await sg.recommend(None, {"budget": 500}, fallback_text="耳机")
    assert out["hit"] is False and out["reason"] == "no-search"


def test_fallback_level_import_is_used():
    assert FallbackLevel.NONE.value == "none"
