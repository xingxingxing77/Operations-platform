"""客服与导购对话图：意图分类 → 条件路由 → 子节点 → 生成回复计划。

三条基本约束：
  1. 全项目只有 :func:`classify` 一处意图判定，其它地方不再做第二次分类。
  2. 政策类问题必须走 `corpus=faq` 检索拿到 `cms_help` 原文（见 :func:`policy_node`），
     不允许让模型凭常识回答售后；检索零命中时回固定话术，且完全不调用模型。
  3. 图的产物是"回复计划"而不是最终答案：真正把内容流式吐给用户的是 `main.chat_stream`
     那条已有的流式通道，本文件不改变它的行为。

导购子节点 `shop` 的流程是：抽槽位 → 判断是否完备 → 追问或复用检索给出推荐。

用户画像不写入 state 和 checkpoint。`shop` 节点算出的槽位值与卡片载荷要送到 SSE 渲染层，
但 state 会被 `AsyncSqliteSaver` 持久化，个人数据不能进快照；因此这些载荷走
`config['configurable']['sink']`（运行期配置，不进快照），state 里只留非个人数据
（追问次数、上一轮价格、降级标记）。

意图分类用规则表：不调用模型、可离线判定、结果可解释；每次分类把 `intent` 与命中的规则名
写进日志。若要换成模型分类器，只需改 :func:`classify` 这一个函数。
"""

from __future__ import annotations

import logging
from dataclasses import dataclass
from typing import Any

from langgraph.graph import END, StateGraph

from app.agents import intent_nn, query_rewrite, shopping_guide
from app.chains import marketing as marketing_chain
from app.security.auth import SCOPE_OPERATIONS, is_operator_id
from app.tools.faq_tools import REASON_NO_SEARCH, REASON_UNAVAILABLE
from app.state import MallState

LOGGER = logging.getLogger("mall-ai.cs")

INTENT_ORDER = "ORDER_INQUIRY"
INTENT_POLICY = "POLICY"
INTENT_PRODUCT = "PRODUCT"
INTENT_MARKETING = "MARKETING"
INTENT_CHITCHAT = "CHITCHAT"

PENDING_SHOPPING = "shopping"

# 改道次数上限。用户在导购追问途中反复改问别的意图时，累计到这一档就先收尾挂着的导购话题，
# 不再跟着新意图来回跳，避免订单/导购两边互相甩锅。取 2 表示最多允许一次改道后继续追问，
# 第三次先收尾。
MAX_HOP = 2

# 政策类问题"帮助中心里查不到"时的固定话术。必须明确说查不到，
# 而不是给一句模棱两可的通用答复 —— 后者等于让模型编答案。
NOT_FOUND_PHRASE = "这个问题我在帮助中心里没有找到对应说明，建议联系人工客服确认，我不凭猜测回答售后政策。"
# 检索通道故障时的固定话术，与"库里确实没有"必须分开：通道不可用会让整条 faq 检索抛
# `search-unavailable`，若复用上面那句，用户和排查者都会误判成语料没收录。
# 通道问题走这一句并标降级（对外 200 + `X-AI-Fallback: true`）。
POLICY_UNAVAILABLE_PHRASE = "帮助中心的检索通道暂时不可用，我没能查到这条说明 —— 请稍后再试，或直接联系人工客服。我不凭猜测回答售后政策。"
# 导购：店里没有对得上的商品时的固定话术。向量检索在零相关结果时仍会返回相似度很低的候选，
# 因此必须靠词面匹配判定，不给不相关商品也不出空卡。
SHOP_NOT_FOUND_PHRASE = "店里没有找到符合这个条件的商品（我没有改动你的条件）—— 换个说法或放宽一点，我再找一次。"

# 营销建议被权限门挡下时的话术。要说清是"没有权限"而不是"我不太会"：
# 运营看到前者会去找管理员开权限，会员看到的则是"这不归你"。
MARKETING_DENIED = "营销建议需要运营权限（本通道未获得 ai:operations 授权），我没有执行这一步。"
# 模型侧不可用时的固定话术：同样明说没出建议，不拿常识凑一段。
MARKETING_UNAVAILABLE = "这次没能生成营销建议（模型侧不可用），我没有给出任何建议，请稍后重试。"

# 运营票走会员域意图时的固定话术。要在路由层显式拒绝而不是让它"自然查不到"：
# 运营身份用保留的负数段表示（见 `app/security/auth.py` 的 `OPERATOR_ID_MAX`），
# 会员域节点会拿它去查会员，查到空会让运营把"这不是给你看的"误读成"确实没有订单"。
# 因此这条路径必须做到零数据访问。
OPERATOR_MEMBER_ONLY = "这个通道只用于发起营销建议；查询会员自己的订单、政策与推荐请回到会员侧的 AI 助手。"


@dataclass(frozen=True)
class Rule:
    """一条意图规则：`keywords` 里任一关键词出现在用户输入里就归到 `intent`。"""
    intent: str
    name: str
    keywords: tuple[str, ...]


# 有序规则表：先匹配先返回。`name` 会写进分类日志。
RULES: tuple[Rule, ...] = (
    Rule(INTENT_ORDER, "order-self", ("我的订单", "订单号", "我的快递", "我的包裹", "查订单",
                                      "还没到", "怎么还没", "发货了没", "发货了吗", "物流到哪", "到哪了")),
    # 「上一单」这一族单列一条：常见问法「上次那个订单呢？」不含上面任何一个词，
    # 只靠上一条会被漏到 CHITCHAT，模型于是答"无法获取历史订单信息"。
    Rule(INTENT_ORDER, "order-refer", ("上次那个订单", "上次的订单", "上一个订单", "之前的订单",
                                       "刚才的订单", "上一单", "那单呢")),
    # 「退款进度」这一族单列：用户问的是自己那笔退款到哪了，属订单域；而「退款」本身是政策词
    # （怎么退、要多久）。两条规则挨着放且状态这条在前，否则政策侧的「退款」会把
    # "查我自己的退款"抢去念政策条文。
    Rule(INTENT_ORDER, "order-refund", ("退款进度", "退款到哪", "退款到账", "我的退款", "订单退款")),
    # 发起导购的说法。追问的延续（例如"500 以内"）不靠关键词，靠 `pending_topic`（见 classify_node）。
    Rule(INTENT_PRODUCT, "product-buy", ("买", "想买", "买个", "购买", "预算", "换一个", "再看看")),
    # 「太贵了」这一族要单列：它出现在推荐之后，此时 `pending_topic` 已被清掉，
    # 靠它接不住。词表与 `shopping_guide.CHEAPER_WORDS` 同一份来源，不在此重复维护。
    Rule(INTENT_PRODUCT, "product-cheaper", shopping_guide.CHEAPER_WORDS),
    Rule(INTENT_POLICY, "policy-shipping", ("发货时效", "几天发货", "多久发货", "多长时间发货",
                                            "什么时候发货", "何时发货")),
    Rule(INTENT_POLICY, "policy-after-sale", ("退换", "退货", "退款", "七天无理由", "保修", "质保",
                                              "能退吗", "支持退", "换货")),
    Rule(INTENT_POLICY, "policy-invoice-freight", ("发票", "运费", "包邮", "免运费", "开票")),
    # 兜一档"说得出是政策、但细则不一定在帮助中心"的问法：用户明说"政策/规则/条款"就应走
    # faq 检索 —— 命中给原文、查不到就明说查不到，不能落到闲聊让模型凭常识答。
    Rule(INTENT_POLICY, "policy-explicit", ("政策", "规则", "条款")),
    # 「怎么用 / 如何使用」这一族：帮助中心语料里有这类条目，应走 faq 拿原文。
    # 已知边界：商品用法问题（如「耳机怎么用」）也会落这里，零命中时同样只回"帮助中心没找到"，
    # 而不是让模型凭常识编 —— 宁可说没查到，也不编。
    Rule(INTENT_POLICY, "policy-usage", ("怎么用", "如何使用", "怎么使用", "咋用")),
    # 营销建议。词表刻意只收运营口吻的说法：会员说「有没有优惠券」是查自己的券，不该走营销，
    # 所以不收「优惠券」这类通用词；真误入了也有权限门兜住，回固定话术而不是讲营销常识。
    Rule(INTENT_MARKETING, "marketing-plan", ("发券", "券策略", "营销活动", "营销方案", "促销方案",
                                              "促销活动", "做个活动", "打折活动")),
    Rule(INTENT_PRODUCT, "product-lookup", ("有没有", "多少钱", "什么价格", "推荐", "哪个好", "哪款",
                                            "怎么样", "对比", "买什么")),
)


# 规则表落空后的第二层（词面近邻）的两道闸。阈值决策只写在这里，`intent_nn` 不做任何判断。
# 取值依据：在一批规则表覆盖不到的真实问法上扫过阈值网格，最终选的这一档既兜住最多问法，
# 又不把闲聊误判成业务意图（把 score 压到 0.15 以下就开始误伤闲聊；去掉 margin 会多放进
# 若干条打平的歧义句，其中部分是错的）。
# 曾经还有第三道「词面重合数 ≥2」：在当前 score 取值下最小重合数本来就是 2，这道闸不产生任何
# 约束，因此不留用不上的守卫；光秃秃的名词和槽位值（「耳机」「500 以内的」）由 `pending_topic`
# 负责接住，不归分类器管。
# 注意：这里的余弦值只反映词面重合的加权比例，同义不同字（"寄" 与 "发"）它认不出来，
# 不能当语义相似度读。
NN_MIN_SCORE = 0.20
NN_MIN_MARGIN = 0.10
RULE_NEAREST = "word-nearest"      # 写进日志的命中名，不与任何规则名重名


def classify(text: str, *, layered: bool = True) -> tuple[str, str]:
    """全项目唯一的意图判定入口。返回 `(intent, 命中的规则名)`；都没命中时返回 `(CHITCHAT, 'default')`。

    两层：第一层是规则表，命中即返回，不调用模型、可解释，且与引入第二层之前的结果逐字相同；
    第二层是词面近邻（`intent_nn`），只在规则表整表落空时才跑，过不了两道闸就照旧返回
    `default`，不新增第三种出口。
    阈值与回落策略只在这一个函数里决定，`intent_nn` 只输出候选排序。
    `layered=False` 仅供测试对比"只有规则表"时的行为，生产调用点从不传。
    """
    body = (text or "").strip()
    for rule in RULES:
        for keyword in rule.keywords:
            if keyword in body:
                return rule.intent, rule.name
    if layered:
        cands = intent_nn.score(body)
        if cands:
            intent, cos, _overlap = cands[0]
            runner = cands[1][1] if len(cands) > 1 else 0.0
            if cos >= NN_MIN_SCORE and cos - runner >= NN_MIN_MARGIN:
                return intent, RULE_NEAREST        # 前两名打平就不猜，整段放弃，不退而求其次取第二名
    return INTENT_CHITCHAT, "default"


def _append(state: MallState, node: str) -> list[str]:
    return [*state.get("agent_path", []), node]


def classify_node(state: MallState) -> dict[str, Any]:
    """图的入口节点。除调用规则表外，还负责追问的延续与改道计数。

    上一轮导购在追问时（`pending_topic == 'shopping'`），用户答的是「500 以内」这类只填槽位的
    说法，在规则表里什么都不命中；不接住的话追问就在第二轮断掉。注意判断顺序：只在这句话
    没有命中别的意图时才延续，所以"追问途中改问订单/政策"仍能正确转场。

    改道计数在这一节点累加：挂着导购话题且这句话确实转到了别的意图就 +1。
    它必须写回 state，因为 `route_after_classify` 用它做封顶，不写回那层封顶永远不生效。
    """
    intent, rule = classify(state.get("user_text", ""))
    pending = state.get("pending_topic")
    hop = int(state.get("hop_count") or 0)
    if pending == PENDING_SHOPPING and intent not in (INTENT_CHITCHAT, INTENT_PRODUCT):
        hop = min(hop + 1, MAX_HOP)          # 改道一次记一次，封顶到 MAX_HOP，不再无限增长
    if intent == INTENT_CHITCHAT and pending == PENDING_SHOPPING:
        intent, rule = INTENT_PRODUCT, "shop-continuation"
    # `agent_path` 每轮重置，而不是往恢复出来的那份后面追加：它记录的是"本轮走了哪条路"。
    return {"intent": intent, "intent_rule": rule, "hop_count": hop, "agent_path": ["classify"]}


def route_after_classify(state: MallState) -> str:
    """条件路由：只按顶层意图选一个子节点，不参考其它任何来源，保证路由状态单一。

    「是否需要 `ai:operations`」不在这里判 —— 权限门在 `marketing_node` 里，理由见那个函数的说明。

    例外一：运营票。它的 `member_id` 落在保留负数段，虽然带着 `chat` 作用域进来（否则连
    `chat_stream` 都进不去），但会员域节点都按 `member_id` 取数，所以运营票只能走营销，
    其余意图一律送到 `operator` 节点显式拒绝。

    例外二：改道封顶。读的仍是 state 里的 `hop_count`，没有引入外部计数，因此路由状态来源仍然
    只有一个：挂着导购话题且改道已累计到 `MAX_HOP` 时，本轮先把导购收尾，不再跟着新意图跳。
    """
    if is_operator_id(state.get("member_id")) and state.get("intent") != INTENT_MARKETING:
        return "member-only"
    if int(state.get("hop_count") or 0) >= MAX_HOP and state.get("pending_topic") == PENDING_SHOPPING:
        return "shop"
    return {INTENT_ORDER: "order", INTENT_POLICY: "policy",
            INTENT_PRODUCT: "shop", INTENT_MARKETING: "marketing"}.get(
                state.get("intent", INTENT_CHITCHAT), "chitchat")


def generate_final_reply(state: MallState) -> dict[str, Any]:
    """把子节点给出的依据翻译成回复计划，而不是回复本身。

    计划里每一项形如 `[kind, payload]`，`kind` 取 `verbatim` / `fixed` / `llm` / `ask` / `card` / `sink`：
    - `verbatim`：政策命中，直接返回库里那一行原文，不生成；
    - `fixed`：固定话术，同样不调用模型；
    - `llm`：把依据塞进 prompt 让模型组织语言（`payload = {"text": 依据}`）；
    - `sink`：导购与营销的帧已经在运行期 sink 里（见模块说明：画像不进快照），渲染层直接取。
    """
    grounding = state.get("grounding") or {}
    source, hit = grounding.get("source"), bool(grounding.get("hit"))
    if source == "shop":
        if not hit:
            # 没找到（零候选或词面零重叠）：固定话术且不调模型，与政策"查不到"、营销"没权限"同一族
            return {"replies": [["fixed", {"text": SHOP_NOT_FOUND_PHRASE}]],
                    "finish_reason": f"shop-{grounding.get('finish') or 'not-found'}",
                    "agent_path": _append(state, "reply")}
        # 追问与卡片帧的载荷含槽位值，放在 sink 里，不经 state
        return {"replies": [["sink", {}]], "finish_reason": grounding.get("finish", "shop"),
                "agent_path": _append(state, "reply")}
    if source == "faq":
        if hit:
            return {"replies": [["verbatim", {"text": grounding.get("text", "")}]],
                    "finish_reason": "policy-verbatim", "agent_path": _append(state, "reply")}
        reason = str(grounding.get("reason") or "")
        if reason == REASON_NO_SEARCH or reason.startswith(REASON_UNAVAILABLE):
            # 检索通道没接上或不可用：用单独的话术并标降级。降级对外翻成
            # 200 + `X-AI-Fallback: true`，与"确实没有"这条策略结果区分开。
            return {"replies": [["fixed", {"text": POLICY_UNAVAILABLE_PHRASE}]],
                    "degraded": True, "finish_reason": "policy-channel-unavailable",
                    "agent_path": _append(state, "reply")}
        # `no-hit` / `no-evidence` 表示确实没收录，属正常策略结果，不算降级：保持原话术
        return {"replies": [["fixed", {"text": NOT_FOUND_PHRASE}]],
                "finish_reason": "policy-not-found", "agent_path": _append(state, "reply")}
    if source == "marketing":
        if hit:
            # 建议载荷在 sink 里，理由同导购
            return {"replies": [["sink", {}]], "finish_reason": "marketing-suggest",
                    "agent_path": _append(state, "reply")}
        # 被拒时只给固定话术：不调模型，也不拿常识凑一段"营销建议"
        denied = grounding.get("note") == "need-operations-scope"
        return {"replies": [["fixed", {"text": MARKETING_DENIED if denied else MARKETING_UNAVAILABLE}]],
                "finish_reason": f"marketing-{grounding.get('finish')}",
                "agent_path": _append(state, "reply")}
    if source == "operator-only":
        # 运营票走会员域意图：固定话术，且 `operator` 节点没访问任何数据通道
        return {"replies": [["fixed", {"text": OPERATOR_MEMBER_ONLY}]],
                "finish_reason": "operator-member-only", "agent_path": _append(state, "reply")}
    if source == "order" and hit:
        return {"replies": [["llm", {"text": grounding.get("text", "")}]],
                "finish_reason": "order-grounded", "agent_path": _append(state, "reply")}
    return {"replies": [["llm", {"text": grounding.get("text", "")}]],
            "finish_reason": "plain-llm", "agent_path": _append(state, "reply")}


def build_graph(java, search, memory=None, checkpointer=None, l2=None, marketing=None):
    """装配对话图。`java` / `search` / `memory` / `l2` 由闭包绑定；传了 `checkpointer` 才跨轮持久化。

    `l2` 是云端 listwise 精排器（`app.retrieval.rerank_l2`）；默认 None 表示不接，导购的最终推荐
    就停在初排（RRF）顺序。它是全图唯一消费精排器的地方。
    """
    from app.agents import shopping_guide
    from app.tools.faq_tools import search_policy
    from app.tools.order_tools import recent_orders

    async def order_node(state: MallState) -> dict[str, Any]:
        """订单节点：查会员近期订单；本轮拿到订单号时写回 `last_order_sn`，供后续追问复用。"""
        result = await recent_orders(java, state.get("member_id"),
                                     last_order_sn=state.get("last_order_sn") or "",
                                     text=state.get("user_text", ""))
        out: dict[str, Any] = {"agent_path": _append(state, "order"),
                               "grounding": {"source": "order", **result}}
        if result.get("orderSn"):
            out["last_order_sn"] = result["orderSn"]
        return out

    async def policy_node(state: MallState) -> dict[str, Any]:
        """政策节点：检索帮助中心，命中则回原文，未命中或通道故障则由回复层给固定话术。"""
        # 先取回 FAQ 的整行内容（admin 接口 `/internal/help/faq`，语料 16 行、带短缓存）：
        # 向量索引里存的是片段，而对外契约要的是 `cms_help` 原文。
        # 取不到就退回片段（并把 `textSource` 带出去），而不是拒绝回答。
        rows = None
        loader = getattr(java, "faq_rows", None)      # 测试替身可能没有这个方法
        if loader is not None:
            got = await loader()
            if getattr(got, "ok", False):
                rows = {int(r["id"]): str(r.get("content") or "")
                        for r in (getattr(got, "data", None) or [])
                        if isinstance(r, dict) and r.get("id") is not None} or None
            else:
                # 不能静默：此时这一问的答案只覆盖了片段那么长，必须能在日志里看到，
                # 否则这类问题（例如端点配错）只能靠人肉发现。
                LOGGER.warning("FAQ 整行取不到（%s）⇒ 政策答案退回**片段**",
                               getattr(got, "detail", "unknown"))
        result = await search_policy(search, state.get("user_text", ""), rows=rows)
        return {"agent_path": _append(state, "policy"), "grounding": {"source": "faq", **result}}

    async def shop_node(state: MallState, config) -> dict[str, Any]:
        """导购节点：读会员偏好表 → 抽槽位 → 判完备 → 追问或给出推荐。

        会员身份只取自 `state['member_id']`（即票据里的 memberId），绝不从用户输入里取。
        """
        conf = (config or {}).get("configurable", {}) or {}
        sink = conf.get("sink")
        # 追问的结构化续答通道：客户端把上一轮追问的答复直接交回来，不再靠规则表猜这句话。
        # 这个值刻意搭在 `sink`（一个 dict）里，而不是 `configurable` 的顶层：当前这版 LangGraph
        # 会把 `configurable` 里的标量值（str/int/bool）连同 `source/step/parents` 一起写进
        # checkpoint 的 metadata，而 dict/list/tuple 这类复合值不会被写入。
        # 也就是说"`configurable` 不进快照"这个前提只对复合值成立，标量不安全 ——
        # 槽位答案属个人数据，必须走 sink 才守得住"画像不进快照"这条约束。
        slot_answer = str((sink or {}).get("slot_answer") or "")
        text = state.get("user_text", "")
        member_id = state.get("member_id")
        stored, degraded = await memory.load(member_id) if memory is not None else ({}, True)
        # 降级要带上原因：画像读不到与精排没生效此前都只报 `degraded=True`，事后无法区分。
        # 这个字符串会传到 `main.py` 的 `turn-degraded` 记录点，写成字段 `degradedReason`。
        degraded_reason = "member-profile-unavailable" if degraded else None
        prefs = shopping_guide.extract(text, stored)
        if slot_answer:
            prefs = {**prefs, **shopping_guide.extract(slot_answer, prefs)}
        last_prices = list(state.get("last_prices") or [])
        if shopping_guide.wants_cheaper(text):
            prefs = shopping_guide.cheaper(prefs, last_prices)
        # 抽到槽位就写回偏好表（表是事实来源），写失败不阻塞用户。
        # 但读画像降级时不许写：此时 `stored` 是空的，一写会把库里那份截断成"这句话里抽到的键"，
        # 例如预算被抹掉，之后再问就不带预算了。少写一次无害，写坏一次是不可逆的丢数据。
        if memory is not None and prefs and not degraded and prefs != stored:
            await memory.save(member_id, prefs)

        ask_retry = int(state.get("ask_retry") or 0)
        missing = shopping_guide.missing(prefs)
        frames: list[dict] = []
        prices: list[float] = list(last_prices)
        stopped_at_ask = False          # 追问就是这一轮的终点，后面不再检索
        if missing and ask_retry < shopping_guide.MAX_ASK_RETRY:
            slot = missing[0]
            ask_retry += 1
            frames.append({"frame": "ask", "question": shopping_guide.question_for(slot),
                           "collected": dict(prefs), "options": shopping_guide.options_for(slot),
                           "retryCount": ask_retry})
            finish, pending, note = "clarify", PENDING_SHOPPING, None
            stopped_at_ask = True
        if not stopped_at_ask:
            # 检索用的 query 允许被改写版替换，来源只有两处：上一轮回答里 `<rewrite>` 附带的改写
            # （同一话题才认），或本轮在不额外调用模型的前提下做的指代补全（画像里有
            # category/scene 才补）。两处都没有时逐字回退到用原话检索。
            # 话题指纹只由 `category/scene` 组成（预算变化不算换题），并写回 sink 交给 `main`：
            # 本轮回答产出的改写要在下一轮按同一指纹才取用。sink 是复合值，因此不进 checkpoint。
            topic_fp = query_rewrite.topic_fingerprint(prefs)
            if isinstance(sink, dict):
                sink["topic_fp"] = topic_fp
            # 换题守卫的输入：只从这句话本身抽类目（不带画像）。抽出来的类目与画像类目不一致
            # 就判为换题，此时指代补全必须返回空，否则会把上一轮的话题污染到新问题里。
            said_category = str((shopping_guide.extract(text) or {}).get("category") or "")
            # 顺序：先做零成本的指代补全，它补不出来才用上一轮缓存的改写。
            # 离线评测里指代补全的效果明显好于缓存改写（缓存改写只在省略主语的追问上略优），
            # 所以它只作兜底。
            rewrite = (query_rewrite.fallback_query(text, stored, conflict=said_category)
                       or query_rewrite.cache.take(str(state.get("thread_id") or ""), topic_fp))
            got = await shopping_guide.recommend(search, prefs, fallback_text=text, l2=l2,
                                                 query_override=rewrite or None)
            # 卡片载荷（含价格与图片）在这里成形：渲染字段随命中的 `meta` 从向量索引一起返回，
            # 常规路径不需要再回源查商品详情。
            items = await shopping_guide.card_items(java, got.get("items", []), prefs)
            prices = shopping_guide.prices_of(items) or list(last_prices)
            note = None if items else got.get("reason")
            # 云端精排没生效（限流/超时/被闸拦住）时本轮标降级：对外由 `chat_stream` 翻成
            # 200 + `X-AI-Fallback: true`。这不是错误，卡片照常返回。
            if got.get("reranked") is False:
                degraded = True
                degraded_reason = f"rerank-{got.get('rerankReason')}"
                note = note or degraded_reason
            if items:
                frames.append({"frame": "card", "kind": "product", "items": items,
                               "note": note, "preferenceHint": _hint(prefs)})
                frames.append({"frame": "llm", "text": _llm_grounding(prefs, items)})
                finish, pending = "recommend", None
            else:
                # 零候选或词面零重叠（`recommend` 返回 `no-evidence`）：不出空卡、不进模型，
                # 交给回复层用固定话术说明没找到。向量检索在无可信结果时仍会返回低相关候选，
                # 直接把那张卡端出去就是编答案。
                finish, pending = "not-found", None
        if stopped_at_ask:
            # 走追问这条出口时三个变量都要赋全：`note` 原本跟着 clarify 分支一起赋值，
            # 结构拆开后漏掉它，下面构造 grounding 时会直接 NameError（追问分支正是那条路径）。
            finish, pending, note = "clarify", PENDING_SHOPPING, None
        if sink is not None:
            # 帧及其载荷（含槽位值）只放运行期 sink，不进 state 和 checkpoint
            sink["frames"] = frames
            sink["degraded"] = degraded
            sink["degraded_reason"] = degraded_reason
        out = {"agent_path": _append(state, "shop"), "ask_retry": ask_retry,
               "last_prices": prices, "pending_topic": pending, "degraded": degraded,
               "grounding": {"source": "shop", "hit": finish != "not-found", "text": "", "finish": finish,
                             "mode": {"clarify": "ask", "recommend": "recommend"}.get(finish, "not-found"),
                             "note": note}}
        return out

    async def chitchat_node(state: MallState) -> dict[str, Any]:
        """闲聊节点：不带任何依据，回复完全交给模型组织。"""
        return {"agent_path": _append(state, "chitchat"),
                "grounding": {"source": "none", "hit": False, "text": ""}}

    async def operator_node(state: MallState) -> dict[str, Any]:
        """运营票走会员域意图时的显式拒绝节点，原因见 `OPERATOR_MEMBER_ONLY` 的说明。

        这个节点不访问任何通道（不查 java、不查检索、不调模型），零数据访问就是它的全部意义。
        """
        return {"agent_path": _append(state, "operator"),
                "grounding": {"source": "operator-only", "hit": False, "text": ""}}

    async def marketing_node(state: MallState, config) -> dict[str, Any]:
        """营销建议节点：只产出建议，不写任何库；写库在 Java 侧，且要运营人员确认。

        权限门放在这里而不是 `chat_stream`：顶层入口分不出意图，要等 `classify` 之后才知道
        这一轮是否需要 `ai:operations`。作用域从运行期 `configurable` 读取，理由同 `sink`：不进快照。

        被拒时不调用模型、不访问数据，只回一句固定话术：明说没出建议，不能退化成"讲讲营销常识"，
        否则运营会以为建议已经生成了。
        """
        conf = (config or {}).get("configurable", {})
        if SCOPE_OPERATIONS not in tuple(conf.get("scopes") or ()):
            return {"agent_path": _append(state, "marketing"),
                    "grounding": {"source": "marketing", "hit": False, "text": "",
                                  "finish": "denied", "note": "need-operations-scope"}}
        # 模型或装配不可用要标 degraded（对外翻成 200 + `X-AI-Fallback: true`），
        # 但"没权限"不标 —— 那是策略结果，不是降级，与政策检索"查不到"同理。
        if marketing is None:
            return {"agent_path": _append(state, "marketing"), "degraded": True,
                    "grounding": {"source": "marketing", "hit": False, "text": "",
                                  "finish": "unavailable", "note": "planner-not-wired"}}
        try:
            proposal = await marketing.plan(state.get("user_text", ""))
        except marketing_chain.ProposalUnavailable as e:
            LOGGER.warning("A6.2 营销建议不可用：%s", str(e)[:120])
            return {"agent_path": _append(state, "marketing"), "degraded": True,
                    "grounding": {"source": "marketing", "hit": False, "text": "",
                                  "finish": "unavailable", "note": f"model-{e}"}}
        sink = conf.get("sink")
        if sink is not None:
            # 建议的卡片载荷走运行期 sink，不进 state 和 checkpoint
            sink["frames"] = [{"frame": "card", **marketing_chain.card_payload(proposal)},
                              {"frame": "llm", "text": marketing_chain.MARKETING_HINT}]
        return {"agent_path": _append(state, "marketing"),
                "grounding": {"source": "marketing", "hit": True, "text": "",
                              "finish": "suggest", "note": None}}

    # 拓扑：classify → 条件路由到某个业务子节点 → reply → END，所有子节点都汇到 reply 生成回复计划。
    graph = StateGraph(MallState)
    graph.add_node("classify", classify_node)
    graph.add_node("order", order_node)
    graph.add_node("policy", policy_node)
    graph.add_node("shop", shop_node)
    graph.add_node("marketing", marketing_node)
    graph.add_node("chitchat", chitchat_node)
    graph.add_node("operator", operator_node)
    graph.add_node("reply", generate_final_reply)
    graph.set_entry_point("classify")
    # 路由返回值到节点的映射；"member-only" 是运营票走会员域意图时的出口，落到显式拒绝节点。
    graph.add_conditional_edges("classify", route_after_classify,
                                {"order": "order", "policy": "policy",
                                 "shop": "shop", "marketing": "marketing", "chitchat": "chitchat",
                                 "member-only": "operator"})
    for node in ("order", "policy", "shop", "marketing", "chitchat", "operator"):
        graph.add_edge(node, "reply")
    graph.add_edge("reply", END)
    return graph.compile(checkpointer=checkpointer)


def _hint(prefs: dict) -> str | None:
    """商品卡片上「按你确认过的偏好」说明条的文案，由服务端生成，不让前端自己拼。"""
    parts = []
    if prefs.get("budget"):
        parts.append(f"预算 {prefs['budget']} 元以内")
    if prefs.get("scene"):
        parts.append(f"用途 {prefs['scene']}")
    if prefs.get("category"):
        parts.append(f"品类 {prefs['category']}")
    return "、".join(parts) if parts else None


def _llm_grounding(prefs: dict, items: list[dict]) -> str:
    """把候选商品拼成塞进 prompt 的依据文本。"""
    if not items:
        return ""
    lines = [f"- {it['name']}（¥{it['price']}）" if it.get("price") is not None else f"- {it['name']}"
             for it in items]
    head = "候选商品：" if not prefs else f"按你的条件（{_hint(prefs)}）挑出的候选："
    return head + "\n" + "\n".join(lines)
