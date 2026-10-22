"""智能客服图的离线测试（Java 和检索服务均用替身，不打任何外部服务）。

覆盖四条线：
  1. 顶层意图分类（全仓唯一一处 `classify` 调用）；
  2. 政策类必须走 FAQ 取原文，查不到时返回固定话术且不生成内容；
  3. 订单类走只读接口，`member_id` 只从票（state）来，第二轮能靠 `thread_id` 关联上一单；
  4. 图的路由路径（`agent_path`）可审计。
"""

from __future__ import annotations

import re
from pathlib import Path

import pytest
from langgraph.checkpoint.memory import MemorySaver

from app.agents.cs import (INTENT_CHITCHAT, INTENT_ORDER, INTENT_POLICY, NOT_FOUND_PHRASE,
                            POLICY_UNAVAILABLE_PHRASE, build_graph,
                           classify)
from app.java_client import FallbackLevel, ReadResult
from app.retrieval.service import SearchUnavailable
from app.state import new_state
from app.tools.faq_tools import REASON_NO_EVIDENCE, has_evidence, search_policy
from app.tools.order_tools import recent_orders
from app.retrieval.rerank import RerankOutcome

APP = Path(__file__).resolve().parents[1] / "app"

ORDER_NEW = {"orderSn": "SN-NEW", "status": 2, "statusText": "已发货", "payAmount": 99.0,
             "createTime": "2026-09-29 10:00:00", "deliveryTime": "2026-09-29 18:00:00",
             "receiveTime": None, "items": ["蓝牙耳机 x1"]}
ORDER_OLD = {"orderSn": "SN-OLD", "status": 3, "statusText": "已完成", "payAmount": 19.9,
             "createTime": "2026-09-01 09:00:00", "deliveryTime": "2026-09-02 09:00:00",
             "receiveTime": "2026-09-05 09:00:00", "items": ["手机壳 x2"]}


class StubJava:
    def __init__(self, orders=None, fallback=FallbackLevel.NONE, faq=None):
        self.orders = orders or []
        self.fallback = fallback
        self.faq = faq                 # `[{"id","content"}]`；None = 没有这条口（退片段）
        self.calls: list[tuple] = []
        self.faq_calls = 0

    async def faq_rows(self):
        self.faq_calls += 1
        if self.faq is None:
            return ReadResult("faq_rows", ok=False, fallback=FallbackLevel.PARTIAL, detail="stub-none")
        return ReadResult("faq_rows", ok=True, data=self.faq)

    async def order_query(self, member_id, *, status=-1, page_num=1, page_size=5):
        self.calls.append((member_id, status, page_num, page_size))
        if self.fallback is not FallbackLevel.NONE:
            return ReadResult("order_query", ok=False, fallback=self.fallback, detail="stub")
        return ReadResult("order_query", ok=True, data={"list": self.orders, "total": len(self.orders)})


class StubSearch:
    def __init__(self, hits=None, raise_unavailable=False):
        self.hits = hits or []
        self.raise_unavailable = raise_unavailable

    async def search_texts(self, query, corpus="faq", *, top_k=None):
        if self.raise_unavailable:
            raise SearchUnavailable("stub ES down")
        return self.hits


# ---------- 顶层分类：全仓唯一一处 ----------

@pytest.mark.parametrize("text,intent,rule", [
    ("我的订单怎么还没到？", INTENT_ORDER, "order-self"),
    ("上次那个订单呢", INTENT_ORDER, "order-refer"),
    ("下单后多久发货", INTENT_POLICY, "policy-shipping"),
    ("你们有以旧换新的政策吗", INTENT_POLICY, "policy-explicit"),
    ("这个多少钱", "PRODUCT", "product-lookup"),
    ("你好呀", INTENT_CHITCHAT, "default"),
])
def test_classify_rule_table(text, intent, rule):
    assert classify(text) == (intent, rule)


def test_only_one_classify_call_site_in_app_source():
    """客服图内部不做二次分类：全仓 `classify(` 的调用点只允许存在一处（在 `classify_node` 里）。

    只识别赋值/返回形状的调用点（`= classify(` / `return classify(`），
    不计函数名引用或注释里的文本——那会产生假阳性。
    """
    call_sites, definitions = [], []
    for path in APP.rglob("*.py"):
        for lineno, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            rel = path.relative_to(APP).as_posix()
            if re.search(r"^\s*def classify\(", line):
                definitions.append(f"{rel}:{lineno}")
            elif re.search(r"(?:return|=)\s*classify\(", line):
                call_sites.append(f"{rel}:{lineno}")
    # 定义和调用点各只有一处，且都必须在客服图模块内
    assert len(definitions) == 1 and definitions[0].startswith("agents/cs.py"), f"分类器出现第二份定义：{definitions}"
    assert len(call_sites) == 1 and call_sites[0].startswith("agents/cs.py"), \
        f"意图分类出现了第二个调用点（这会变成两套分类器）：{call_sites}"


# ---------- 政策类：命中原文 / 查不到 ----------

async def test_policy_hit_returns_corpus_text_verbatim():
    text = "下单后多久发货：付款后 48 小时内发出，节假日顺延。"
    out = await search_policy(StubSearch([{"id": 7, "score": 0.03, "text": text}]), "下单后多久发货")
    assert out["hit"] is True and out["text"] == text and out["faqId"] == 7


async def test_policy_negative_control_no_evidence_is_not_a_hit():
    """命中了一条 FAQ，但内容里没有一个字与用户所问重合时不算有据。

    这是必要的一道：faq 面 BM25 以 `minimum_should_match: 1` 运行，只要命中一个词就返回结果，
    "查不到"在 ES 层面几乎不会以零命中的形式出现。
    """
    hits = [{"id": 9, "score": 0.01, "text": "优惠券怎么用，能不能叠加：下单时自动抵扣。"}]
    out = await search_policy(StubSearch(hits), "你们有以旧换新的政策吗")
    assert out["hit"] is False and out["text"] == "" and out["reason"] == REASON_NO_EVIDENCE


def test_evidence_gate_is_term_overlap_not_score():
    assert has_evidence("下单后多久发货", "下单后多久发货：付款后 48 小时内发出") is True
    assert has_evidence("你们有以旧换新的政策吗", "优惠券怎么用，能不能叠加：下单时自动抵扣") is False


async def test_policy_search_unavailable_degrades():
    out = await search_policy(StubSearch(raise_unavailable=True), "下单后多久发货")
    assert out["hit"] is False and out["text"] == "" and "search-unavailable" in out["reason"]


async def test_policy_miss_plans_fixed_phrase_and_never_calls_llm():
    """库内没有对应政策时：返回固定话术、不调用语言模型（端到端层）。"""
    graph = build_graph(StubJava(), StubSearch([{"id": 9, "score": 0.01, "text": "优惠券怎么用。"}]))
    out = await graph.ainvoke({"user_text": "你们有以旧换新的政策吗", "member_id": 12, "agent_path": []})
    assert out["replies"] == [["fixed", {"text": NOT_FOUND_PHRASE}]]
    assert out["finish_reason"] == "policy-not-found"
    assert out["agent_path"] == ["classify", "policy", "reply"]


# ---------- 政策答案取整行，而非检索命中的片段 ----------

async def test_policy_answer_uses_the_whole_row_not_the_chunk():
    """FAQ 答案必须返回 `cms_help` 整行原文，而非向量索引按 chunk 存储的那一片（实测 161 字被切成 3 片）。
    提供 `rows` 参数时回整行并标注来源。"""
    chunk = "具体发货时间由商家按库存与订单情况安排"
    whole = chunk + "，付款成功后进入待发货状态，商家发货后订单状态会更新为已发货。节假日顺延。"
    rows = {9: whole}

    out = await search_policy(StubSearch([{"id": 9, "score": 0.9, "text": chunk}]), "发货时间", rows=rows)

    assert out["hit"] is True
    assert out["text"] == whole, "要回**整行**，⛔ 不是命中的那个片段"
    assert out["textSource"] == "row"
    # 对照组：同一发不提供 rows 时回片段，证明上一条断言不是因为"片段恰好等于整行"
    out2 = await search_policy(StubSearch([{"id": 9, "score": 0.9, "text": chunk}]), "发货时间")
    assert out2["text"] == chunk and out2["textSource"] == "chunk"


async def test_policy_falls_back_to_the_chunk_when_the_row_is_missing():
    """索引里有、源里查不到（索引比库新或该面未配置）时退回片段，并标注 `textSource=chunk`（可观测，不静默）。"""
    out = await search_policy(StubSearch([{"id": 404, "score": 0.9, "text": "发货时效说明"}]),
                              "发货时效", rows={9: "别的整行"})
    assert out["hit"] is True and out["text"] == "发货时效说明"
    assert out["textSource"] == "chunk"


async def test_policy_node_threads_the_whole_row_through_the_graph():
    """图层面验证：`java.faq_rows()` 拿到的整行内容写入 grounding.text。"""
    whole = "发货时效：付款后 48 小时内发出，节假日顺延，偏远地区另加 2 天。"
    graph = build_graph(StubJava(faq=[{"id": 9, "content": whole}]),
                        StubSearch([{"id": 9, "score": 0.9, "text": "发货时效说明：付款后 48 小时内发出"}]))
    out = await graph.ainvoke({"user_text": "发货时效", "member_id": 12, "agent_path": []})

    assert out["finish_reason"] == "policy-verbatim"
    assert out["replies"] == [["verbatim", {"text": whole}]]
    assert out["grounding"]["textSource"] == "row"


# ---------- 政策面：通道故障与确实没有必须分开 ----------

async def test_policy_channel_unavailable_gets_its_own_line_and_is_marked_degraded():
    """通道故障与库内无此内容必须分开：话术不同，且通道故障时标注降级。

    背景：检索链路的 embedding 依赖未启动时，faq 通道会抛 `search-unavailable`，
    此前与"确实没收录"共用同一句话术，难以区分。
    """
    graph = build_graph(StubJava(), StubSearch(raise_unavailable=True))
    out = await graph.ainvoke({"user_text": "下单后多久发货", "member_id": 12, "agent_path": []})

    assert out["finish_reason"] == "policy-channel-unavailable"
    assert out["replies"] == [["fixed", {"text": POLICY_UNAVAILABLE_PHRASE}]]
    assert out["replies"][0][1]["text"] != NOT_FOUND_PHRASE, "⛔ 不许与「确实没有」共用同一句"
    assert out["degraded"] is True, "通道故障要标降级（对外翻成 200 + X-AI-Fallback，B-F6）"


async def test_policy_face_not_wired_is_also_a_channel_problem():
    """政策面未接通（`search is None`）也属于通道故障，与"库内没有"不同。"""
    graph = build_graph(StubJava(), None)
    out = await graph.ainvoke({"user_text": "下单后多久发货", "member_id": 12, "agent_path": []})

    assert out["finish_reason"] == "policy-channel-unavailable"
    assert out["degraded"] is True


async def test_policy_true_miss_stays_not_found_and_is_not_degraded():
    """真零命中（候选有、词面重叠不足）仍返回同一句话术，且不标降级——这是策略结果，不是故障。"""
    graph = build_graph(StubJava(), StubSearch([{"id": 9, "score": 0.01, "text": "优惠券怎么用。"}]))
    out = await graph.ainvoke({"user_text": "下单后多久发货", "member_id": 12, "agent_path": []})

    assert out["finish_reason"] == "policy-not-found"
    assert out["replies"] == [["fixed", {"text": NOT_FOUND_PHRASE}]]
    assert not out.get("degraded"), "真零命中不算降级"


# ---------- 订单类 ----------

async def test_order_node_reads_member_from_state_and_renders_facts():
    java = StubJava([ORDER_NEW, ORDER_OLD])
    out = await recent_orders(java, 12, text="我的订单怎么还没到？")
    assert java.calls == [(12, -1, 1, 5)]                 # member_id 来自参数（上层只从票取）
    assert out["hit"] is True and out["orderSn"] == "SN-NEW"
    assert "SN-NEW" in out["text"] and "已发货" in out["text"] and "蓝牙耳机 x1" in out["text"]


async def test_second_turn_resolves_previous_order_sn():
    """第二轮没主动查单（如"上次那个订单呢"）时，使用上一轮真正查到的那一单，而非最新那单。"""
    java = StubJava([ORDER_NEW, ORDER_OLD])
    out = await recent_orders(java, 12, last_order_sn="SN-OLD", text="上次那个订单呢")
    assert out["orderSn"] == "SN-OLD" and "SN-OLD" in out["text"]
    assert "已完成" in out["text"]
    assert out["reused"] is True and "上一轮提到的那一单" in out["text"]   # 复用逻辑须在依据文本里说清楚


async def test_order_tool_degrades_when_channel_unavailable():
    out = await recent_orders(StubJava([], fallback=FallbackLevel.FULL), 12, text="我的订单")
    assert out["hit"] is False and out["text"] == "" and "order_query" in out["reason"]
    no_member = await recent_orders(StubJava([ORDER_NEW]), None, text="我的订单")
    assert no_member["reason"] == "no-channel"


async def test_order_node_keeps_last_order_sn_in_state():
    graph = build_graph(StubJava([ORDER_NEW, ORDER_OLD]), StubSearch())
    out = await graph.ainvoke({"user_text": "我的订单怎么还没到？", "member_id": 12, "agent_path": []})
    assert out["last_order_sn"] == "SN-NEW"
    assert out["finish_reason"] == "order-grounded"
    assert out["grounding"]["source"] == "order" and out["grounding"]["hit"] is True


async def test_checkpointer_carries_previous_order_across_turns():
    """同一 `thread_id` 的下一轮能从检查点读回上一轮的 `last_order_sn`。"""
    graph = build_graph(StubJava([ORDER_NEW, ORDER_OLD]), StubSearch(), checkpointer=MemorySaver())
    cfg = {"configurable": {"thread_id": "12:sess-1"}}
    await graph.ainvoke({"user_text": "我的订单怎么还没到？", "member_id": 12, "agent_path": []}, config=cfg)
    second = await graph.ainvoke({"user_text": "上次那个订单呢", "member_id": 12, "agent_path": []}, config=cfg)
    assert second["last_order_sn"] == "SN-NEW"
    assert "SN-OLD" not in (second["grounding"].get("text") or "")   # 两单都在，但选的是上一轮那一单
    # `agent_path` 每轮独立记录（不累加到恢复出来的那份后面）
    assert second["agent_path"] == ["classify", "order", "reply"]


# ---------- 路由路径可审计 ----------

async def test_chitchat_path_carries_no_grounding_and_uses_llm():
    graph = build_graph(StubJava(), StubSearch())
    out = await graph.ainvoke({"user_text": "你好呀", "member_id": 12, "agent_path": []})
    assert out["agent_path"] == ["classify", "chitchat", "reply"]
    assert out["replies"][0][0] == "llm" and out["grounding"]["hit"] is False


# ---------- 精排回落的降级原因须随响应上行 ----------

class _ShopJava:
    async def product_detail(self, product_id):
        return ReadResult("product_detail", ok=True,
                          data={"product": {"productId": product_id, "name": f"耳机{product_id}",
                                            "subTitle": "副标题", "price": 199.0, "pic": "p.png"}})


class _ShopSearch:
    async def search_texts(self, query, corpus="product", *, top_k=None, meta_fields=None):
        # 文本须与 query 有字面重叠，否则被词面证据门槛判为 no-evidence
        return [{"id": 1, "text": f"{query} 耳机一", "score": 0.5, "meta": {}},
                {"id": 2, "text": f"{query} 耳机二", "score": 0.4, "meta": {}}]


class _ShopMem:
    async def load(self, member_id):
        return {}, False

    async def save(self, member_id, prefs):
        return None


class _L2Down:
    """精排器替身：这一发没生效（返回 http-429），图须标降级并附上原因。"""
    async def listwise_rerank(self, query, pairs, top_k):
        return RerankOutcome(ids=[], applied=False, reason="http-429")


async def test_shop_rerank_fallback_marks_degraded_and_carries_the_reason():
    """精排未生效时，本轮标记降级并携带原因字符串。

    改前只有 `degraded=True`，运维无法区分"精排出错（http-429）"与"精排未安装"两种情形。
    原因串一路上行到 `main.py` 的降级记账点（写入问题账本字段 `degradedReason`）。
    """
    graph = build_graph(_ShopJava(), _ShopSearch(), _ShopMem(), l2=_L2Down())
    # 原因走 sink（`config['configurable']['sink']`）而非 state —— LangGraph state 只认 schema 里声明过的键，
    # 多余字段会被丢弃，所以不能用 out["degraded_reason"] 读回。
    sink: dict = {}
    out = await graph.ainvoke({"user_text": "想买个通勤用的耳机，预算 500 以内",
                               "member_id": 12, "agent_path": []},
                              {"configurable": {"sink": sink}})

    assert out["degraded"] is True, "精排没生效必须标降级（B-F6：对外翻成 200 + X-AI-Fallback）"
    assert sink.get("degraded_reason") == "rerank-http-429", "⑤#2 的靶子：降级原因必须跟着走上行"


def test_new_state_has_no_collaborator_fields():
    """State 会被序列化到 SQLite 检查点，因此不能含不可序列化的对象（如 httpx 客户端）。"""
    state = new_state(thread_id="12:s", member_id=12, session_id="s")
    assert not any(isinstance(v, object) and type(v).__module__.startswith("httpx") for v in state.values())
