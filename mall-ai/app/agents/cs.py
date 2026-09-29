"""A3 智能客服：**顶层图入口 = 意图分类 → 条件路由 → 4 个子节点 → 最终回复**。

三条定稿（卡上原文，这里是承载体）：
  1. **客服内部不再二次分类**：全仓只有 :func:`classify` 这一处意图判定（判据⑥ 用 `grep -c "classify("` 自证）。
     多一个分类器 = 多一套 prompt、多一笔 token、多一处会漂的语义。
  2. **政策类问题必须走 `corpus=faq` 检索拿 `cms_help` 原文**（`:func:`policy_node``），🚫 不许让 LLM 凭常识答售后。
     检索**零命中**时走固定话术（:data:`NOT_FOUND_PHRASE`）且**零 LLM 调用** —— 与 FA3 那条「证据不足不编」同形。
  3. **图的产物是"依据"不是"答案"**：图跑到 :func:`generate_final_reply` 只产出回复**计划**
     （`verbatim` / `fixed` / `llm` 三选一），真正把字吐给用户的是 `main.chat_stream` 那条**已有的真流式**通道。
     ⇒ 既满足"4 子节点 + generate_final_reply"的图形状，又**不动**批66/FA2 那几条「真流式」判据。

🔴 **分类器用规则表**（零花费、可离线判、可解释），不用 LLM：
  - 每次分类把 `intent + 命中的规则名` 落日志（判据⑦ 的读数）；
  - 换 LLM 分类器只动 :func:`classify` 一个函数，图与路由一行都不用改（接缝就这一处）。
  规则表**是有序的**：`ORDER_INQUIRY` 排在 `POLICY` 前面，因为「我的订单什么时候发货」问的是**这一单**，
  而「什么时候发货」问的是**政策**。

🔴 **依赖（java / search）走闭包绑定，⛔ 不放 State**：State 会被 checkpointer 序列化进 SQLite，
   而 httpx 客户端不可序列化 —— 塞进去会在第一次落盘时炸。
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

from langgraph.graph import END, StateGraph

from app.state import MallState

INTENT_ORDER = "ORDER_INQUIRY"
INTENT_POLICY = "POLICY"
INTENT_PRODUCT = "PRODUCT"
INTENT_CHITCHAT = "CHITCHAT"

# 🔴 政策类问题里"库里查不到"时的固定话术。它必须**明确说查不到**，
#    而不是给一句模棱两可的通用答复 —— 后者正是"编"的开始。
NOT_FOUND_PHRASE = "这个问题我在帮助中心里没有找到对应说明，建议联系人工客服确认，我不凭猜测回答售后政策。"


@dataclass(frozen=True)
class Rule:
    intent: str
    name: str
    keywords: tuple[str, ...]


# 有序规则表：先匹配先返回。`name` 会进日志（判据⑦ 的读数）。
RULES: tuple[Rule, ...] = (
    Rule(INTENT_ORDER, "order-self", ("我的订单", "订单号", "我的快递", "我的包裹", "查订单",
                                      "还没到", "怎么还没", "发货了没", "发货了吗", "物流到哪", "到哪了")),
    # 🔴 「上一单」这一族单列一条：判据② 的问法「上次那个订单呢？」**不含**上面任何一个词
    #    （本轮第一版就栽在这里 —— 它落到 CHITCHAT，模型于是答"我没办法直接获取您的历史订单信息"）。
    #    单列还带一个好处：日志里 `rule=order-refer` 一眼能看出"这一轮是在追问上一单"。
    Rule(INTENT_ORDER, "order-refer", ("上次那个订单", "上次的订单", "上一个订单", "之前的订单",
                                       "刚才的订单", "上一单", "那单呢")),
    Rule(INTENT_POLICY, "policy-shipping", ("发货时效", "几天发货", "多久发货", "多长时间发货",
                                            "什么时候发货", "何时发货")),
    Rule(INTENT_POLICY, "policy-after-sale", ("退换", "退货", "退款条件", "七天无理由", "保修", "质保",
                                              "能退吗", "支持退", "换货")),
    Rule(INTENT_POLICY, "policy-invoice-freight", ("发票", "运费", "包邮", "免运费", "开票")),
    # 🔴 兜一档"说得出是政策、但细则不在帮助中心"的问法：只要用户明说"政策/规则/条款"，
    #    就该走 faq 检索（命中就给原文、查不到就明说查不到），⛔ 不许落到闲聊去让模型凭常识答。
    Rule(INTENT_POLICY, "policy-explicit", ("政策", "规则", "条款")),
    Rule(INTENT_PRODUCT, "product-lookup", ("有没有", "多少钱", "什么价格", "推荐", "哪个好", "哪款",
                                            "怎么样", "对比", "买什么")),
)


def classify(text: str) -> tuple[str, str]:
    """**全仓唯一的意图判定**（判据⑥）。返回 `(intent, 命中的规则名)`；没命中 ⇒ `(CHITCHAT, 'default')`。"""
    body = (text or "").strip()
    for rule in RULES:
        for keyword in rule.keywords:
            if keyword in body:
                return rule.intent, rule.name
    return INTENT_CHITCHAT, "default"


def _append(state: MallState, node: str) -> list[str]:
    return [*state.get("agent_path", []), node]


def classify_node(state: MallState) -> dict[str, Any]:
    intent, rule = classify(state.get("user_text", ""))
    # 🔴 `agent_path` **每轮重置**（不是往恢复出来的那份后面追加）：它是"这一轮走了哪条路"的审计读数，
    #    跨轮累加会变成一串越滚越长、每次都要人肉找尾部的日志（本轮第一版就是这么现证的）。
    return {"intent": intent, "intent_rule": rule, "agent_path": ["classify"]}


def route_after_classify(state: MallState) -> str:
    """条件路由：四个子节点按顶层意图选一个。**这里不看任何其它东西**（D43：路由状态只有一个来源）。"""
    return {INTENT_ORDER: "order", INTENT_POLICY: "policy",
            INTENT_PRODUCT: "product"}.get(state.get("intent", INTENT_CHITCHAT), "chitchat")


def generate_final_reply(state: MallState) -> dict[str, Any]:
    """把子节点的"依据"翻成**回复计划**（不是回复本身 —— 真正吐字的是已有的 SSE 流）。

    三选一：
    - `verbatim`：政策类命中 ⇒ 直接回**库里那行原文**（零生成，⛔ 不让模型改写成"自己的话"）；
    - `fixed`：政策类零命中 ⇒ 固定话术，且**零 LLM 调用**；
    - `llm`：其余意图 ⇒ 把依据塞进 prompt 再让模型组织语言。
    """
    grounding = state.get("grounding") or {}
    source, hit = grounding.get("source"), bool(grounding.get("hit"))
    if source == "faq":
        if hit:
            return {"replies": [["verbatim", grounding.get("text", "")]],
                    "finish_reason": "policy-verbatim", "agent_path": _append(state, "reply")}
        return {"replies": [["fixed", NOT_FOUND_PHRASE]],
                "finish_reason": "policy-not-found", "agent_path": _append(state, "reply")}
    if source == "order" and hit:
        return {"replies": [["llm", grounding.get("text", "")]],
                "finish_reason": "order-grounded", "agent_path": _append(state, "reply")}
    return {"replies": [["llm", grounding.get("text", "")]],
            "finish_reason": "plain-llm", "agent_path": _append(state, "reply")}


def build_graph(java, search, checkpointer=None):
    """装配图。`java` / `search` 走闭包绑定；`checkpointer` 传了才跨轮持久化（判据② 靠它按 thread_id 恢复）。"""
    from app.tools.faq_tools import search_policy
    from app.tools.order_tools import recent_orders

    async def order_node(state: MallState) -> dict[str, Any]:
        result = await recent_orders(java, state.get("member_id"),
                                     last_order_sn=state.get("last_order_sn") or "",
                                     text=state.get("user_text", ""))
        out: dict[str, Any] = {"agent_path": _append(state, "order"),
                               "grounding": {"source": "order", **result}}
        if result.get("orderSn"):
            out["last_order_sn"] = result["orderSn"]
        return out

    async def policy_node(state: MallState) -> dict[str, Any]:
        result = await search_policy(search, state.get("user_text", ""))
        return {"agent_path": _append(state, "policy"), "grounding": {"source": "faq", **result}}

    async def product_node(state: MallState) -> dict[str, Any]:
        # 商品检索在本批只做接缝：A2 的 `/aiSearch` 是独立口，⛔ 不在客服图里再写一份检索。
        return {"agent_path": _append(state, "product"),
                "grounding": {"source": "product", "hit": False, "text": "",
                              "note": "商品面走 A2 的 /aiSearch（独立口），客服图不复制检索"}}

    async def chitchat_node(state: MallState) -> dict[str, Any]:
        return {"agent_path": _append(state, "chitchat"),
                "grounding": {"source": "none", "hit": False, "text": ""}}

    graph = StateGraph(MallState)
    graph.add_node("classify", classify_node)
    graph.add_node("order", order_node)
    graph.add_node("policy", policy_node)
    graph.add_node("product", product_node)
    graph.add_node("chitchat", chitchat_node)
    graph.add_node("reply", generate_final_reply)
    graph.set_entry_point("classify")
    graph.add_conditional_edges("classify", route_after_classify,
                                {"order": "order", "policy": "policy",
                                 "product": "product", "chitchat": "chitchat"})
    for node in ("order", "policy", "product", "chitchat"):
        graph.add_edge(node, "reply")
    graph.add_edge("reply", END)
    return graph.compile(checkpointer=checkpointer)
