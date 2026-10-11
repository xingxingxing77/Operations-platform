"""对话图：**顶层图入口 = 意图分类 → 条件路由 → 子节点 → 最终回复**（A3 智能客服 + A4 导购）。

三条定稿（A3 卡原文，这里是承载体）：
  1. **不再二次分类**：全仓只有 :func:`classify` 这一处意图判定（判据⑥ 用源码扫描自证）。
  2. **政策类问题必须走 `corpus=faq` 检索拿 `cms_help` 原文**（`:func:`policy_node``），🚫 不许让 LLM 凭常识答售后；
     零命中 ⇒ 固定话术 + **零 LLM 调用**。
  3. **图的产物是"回复计划"不是"答案"**：真正把字吐给用户的是 `main.chat_stream` 那条**已有的真流式**通道
     ⇒ 批66/FA2 那几条「真流式」判据的形状一点没动。

A4（批74）在这张图上加的是 `shop` 子节点：抽槽位 → 判完备 → 追问 / 复用 A2 检索推荐。

🔴 **画像不进 State/checkpoint**（§3.4 红线第 4 条）—— 这条决定了本文件里一处看起来绕的设计：
   `shop` 节点算出来的**槽位值与卡片载荷**要送到 SSE 渲染层，但它们**不能**经 state 走（state 会被
   `AsyncSqliteSaver` 落盘）。所以它们走 `config['configurable']['sink']`（**运行期配置，不进快照**），
   state 里只留非个人数据（追问次数、上一轮价格、降级位）。
   ⇒ 判据⑦ 就是拿一个"只有接口知道的哨兵串"在 SQLite 里查 **0 命中**。

🔴 **分类器用规则表**（零花费、可离线判、可解释）：每次分类把 `intent + 命中规则名` 落日志（判据⑦）。
   换 LLM 分类器只动 :func:`classify` 一个函数。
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

# 批258：改道封顶。`hop_count` 从批70 起就declare 在 State 里但**从没被生产代码读过**
# （§8 第 3 行点的就是这一格：契约先行的死重）。现在它真干活：用户在追问途中反复改问别的意图，
# 累计到这一档就**先把挂着的话题收掉**，不再跟着新意图来回跳 —— 两个 Agent 互踢皮球这件事
# 到此有数可停了。上限取 2（= 最多允许一次改道还继续追，第三次先收尾），⚠️ 代定待追认。
MAX_HOP = 2

# 🔴 政策类问题里"库里查不到"时的固定话术。它必须**明确说查不到**，
#    而不是给一句模棱两可的通用答复 —— 后者正是"编"的开始。
NOT_FOUND_PHRASE = "这个问题我在帮助中心里没有找到对应说明，建议联系人工客服确认，我不凭猜测回答售后政策。"
# 🔴 批80-5：**通道故障**与"库里确实没有"必须分开说。起因是批80-4 —— 检索腿的 embedding 依赖（ollama）没起，
#    整条 faq 通道抛 `search-unavailable`，而用户看到的话术与"确实没收录"**一模一样** ⇒ 我当场误判成"语料没进索引"。
#    ⇒ 通道问题走这一句 + **标降级**（对外 200 + `X-AI-Fallback: true`），⛔ 不许与 `NOT_FOUND_PHRASE` 共用。
POLICY_UNAVAILABLE_PHRASE = "帮助中心的检索通道暂时不可用，我没能查到这条说明 —— 请稍后再试，或直接联系人工客服。我不凭猜测回答售后政策。"
# A4：**店里没有对得上的商品**时的固定话术（2026-10-01 活体现证：库里 0 耳机，kNN 仍给 5 条，
#     A4 把耐克运动鞋 + T 恤当推荐端了出去；那条 query 与它们词面零重叠）。⛔ 不编、不出空卡。
SHOP_NOT_FOUND_PHRASE = "店里没有找到符合这个条件的商品（我没有改动你的条件）—— 换个说法或放宽一点，我再找一次。"

# A6.2：营销建议被权限门挡下时的话术。🔴 必须**说清是"没有权限"**而不是"我不太会"——
#    运营看到的是前者（去找管理员开权限），会员看到的是"这不归你"。
MARKETING_DENIED = "营销建议需要运营权限（本通道未获得 ai:operations 授权），我没有执行这一步。"
# 模型侧不可用时的固定话术（同族：明说没出建议，⛔ 不拿常识凑一段）
MARKETING_UNAVAILABLE = "这次没能生成营销建议（模型侧不可用），我没有给出任何建议，请稍后重试。"

# 🔴 运营票走**会员域**意图时的固定话术（批77-2）。为什么要在路由层显式拒、而不是让它"自然查不到"：
#    运营的身份是保留负段（见 `app/security/auth.py` 的 `OPERATOR_ID_MAX`），会员域的每个节点都会拿它去查会员——
#    查到空会让运营把「这不是给你看的」读成「确实没有订单」。所以要**零数据访问**地断在这里。
OPERATOR_MEMBER_ONLY = "这个通道只用于发起营销建议；查询会员自己的订单、政策与推荐请回到会员侧的 AI 助手。"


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
    Rule(INTENT_ORDER, "order-refer", ("上次那个订单", "上次的订单", "上一个订单", "之前的订单",
                                       "刚才的订单", "上一单", "那单呢")),
    # 🔴 「退款**状态**」这一族单列（批80-3，golden set 照出来的）：用户问的是**自己那笔退款到哪了**，
    #    属订单域；而「退款」本身是个**政策**词（怎么退、要多久）。两条规则挨着放、**状态这条在前**，
    #    ⛔ 否则政策侧一加「退款」就会把"查我自己的退款"抢去念政策条文。
    Rule(INTENT_ORDER, "order-refund", ("退款进度", "退款到哪", "退款到账", "我的退款", "订单退款")),
    # A4：**发起**导购的说法。追问的**延续**（"500 以内"）不靠关键词，靠 `pending_topic`（见 classify_node）。
    Rule(INTENT_PRODUCT, "product-buy", ("买", "想买", "买个", "购买", "预算", "换一个", "再看看")),
    # 🔴「太贵了」这一族要单列：它出现在**推荐之后**（此时 `pending_topic` 已被清掉），
    #    靠 `pending_topic` 接不住 —— 本批第一版就栽在这里（实测落到 CHITCHAT，budget 没被改）。
    #    词表与 `shopping_guide.CHEAPER_WORDS` **同一份来源**，⛔ 不抄第二遍。
    Rule(INTENT_PRODUCT, "product-cheaper", shopping_guide.CHEAPER_WORDS),
    Rule(INTENT_POLICY, "policy-shipping", ("发货时效", "几天发货", "多久发货", "多长时间发货",
                                            "什么时候发货", "何时发货")),
    Rule(INTENT_POLICY, "policy-after-sale", ("退换", "退货", "退款", "七天无理由", "保修", "质保",
                                              "能退吗", "支持退", "换货")),
    Rule(INTENT_POLICY, "policy-invoice-freight", ("发票", "运费", "包邮", "免运费", "开票")),
    # 🔴 兜一档"说得出是政策、但细则不在帮助中心"的问法：只要用户明说"政策/规则/条款"，
    #    就该走 faq 检索（命中就给原文、查不到就明说查不到），⛔ 不许落到闲聊去让模型凭常识答。
    Rule(INTENT_POLICY, "policy-explicit", ("政策", "规则", "条款")),
    # 🔴 「怎么用 / 如何使用」这一族（批80-3 加）：帮助中心语料里**有**这类条目 ⇒ 该走 faq 拿原文。
    #    ⚠️ 已知边界：商品用法问题（如「耳机怎么用」）也会落这里；零命中时给的是**「帮助中心没找到」**
    #    而不是让模型凭常识编 —— 这是按 A3 卡的口径选的（宁可说没查到，⛔ 不编）。
    Rule(INTENT_POLICY, "policy-usage", ("怎么用", "如何使用", "怎么使用", "咋用")),
    # A6.2：营销建议。🔴 词表刻意只收**运营口吻**的说法 ——
    #    会员说「有没有优惠券」是查自己的券（不该走营销），⛔ 不把「优惠券」这种通用词收进来；
    #    真误入了也有权限门兜住（回固定话术，不是"给你讲讲营销常识"）。
    Rule(INTENT_MARKETING, "marketing-plan", ("发券", "券策略", "营销活动", "营销方案", "促销方案",
                                              "促销活动", "做个活动", "打折活动")),
    Rule(INTENT_PRODUCT, "product-lookup", ("有没有", "多少钱", "什么价格", "推荐", "哪个好", "哪款",
                                            "怎么样", "对比", "买什么")),
)


# 🔴 第二层的两道闸（决策留在这份文件，判据⑥ ⇒ `intent_nn` 里一个阈值都没有）。
#   选点规则写死成一条可复述的话：**在"误伤闲聊 = 0"的格子里，取精度也为 1.0 且兜住条数最多的那一档**。
#   `jobs/intent_coverage.py --scan` 的网格读数（喂进去的是 `free` + `holdout` = 1928 条盲区问法）：
#     score 0.20 / margin 0.00 → 兜住 469，精度 0.9957（错 2 条，都是两个意图打平的歧义句）
#     score 0.20 / margin 0.10 → 兜住 463，精度 1.0000，误伤 0      ← 取这一档（free 460 + holdout 3）
#     score 0.20 / margin 0.15 → 456 ｜ score 0.25 → 257（覆盖腰斩）｜ score 0.15 → 开始误伤闲聊
#   ⚠️ 本批在这里翻过一次车：先在 `score=0.30` 那档量到"margin 摘掉一条不差"就把它当装饰删了，
#      换到最终取值 0.20 再量才发现它有牙（摘掉多放进 6 条、其中 2 条是错的）。
#      ⇒ **闸门有没有牙要按最终取值量**，而且分母要写清是 `free` 还是 `free`+`holdout`（这里第一次就差在这）。
#   ⛔ 不许拿余弦当"相似度"读：那是词面重合的加权比例，同义不同字（"寄" vs "发"）它不认。
#   原本还有第三道「词面重合数 ≥2」：现测 = 兜住的 463 条里最小重合数本来就是 2（摘掉那道闸还是 463 条），
#   只有把 score 压到 0.10 才会放进重合数 1 的句子 ⇒ 在当前取值下它不咬人 ⇒ 不留不起作用的守卫；
#   「耳机」「500 以内的」这种光秃秃的名词/槽位值改由判据 `test_bare_nouns_and_slot_values_stay_default`
#   与 golden set 那三条同族条目守着（它们本来就归 `pending_topic` 管，不归分类器）。
NN_MIN_SCORE = 0.20
NN_MIN_MARGIN = 0.10
RULE_NEAREST = "word-nearest"      # 进日志的命中名（判据⑦ 的读数面），⛔ 不与任何规则名重名


def classify(text: str, *, layered: bool = True) -> tuple[str, str]:
    """**全仓唯一的意图判定**（判据⑥）。返回 `(intent, 命中的规则名)`；没命中 ⇒ `(CHITCHAT, 'default')`。

    两层（批263，`plan/04` §7.3 Wave A / A1）：**第一层 = 规则表**，命中即回 ⇒ 零花费、可解释、
    与加这档之前逐字相同；**第二层 = 词面近邻**（`intent_nn`），只在规则表整表落空时才跑，
    过不了两道闸就照旧回 `default`（⛔ 不新增第三种出口）。
    决策（阈值 / 回落）**只在这一个函数里**，`intent_nn` 只出候选排序 —— 否则判据⑥ 就破了。
    `layered=False` 是量具用的开关（改前档），生产调用点从不传。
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
                return intent, RULE_NEAREST        # 打平就不猜：整段放弃，⛔ 不退而求其次取第二名
    return INTENT_CHITCHAT, "default"


def _append(state: MallState, node: str) -> list[str]:
    return [*state.get("agent_path", []), node]


def classify_node(state: MallState) -> dict[str, Any]:
    """顶层入口。除了规则表，还管两件事：**追问的延续** 与 **改道计数**（批258）。

    上一轮导购在追问（`pending_topic == 'shopping'`）时，用户答的是「500 以内」这种**光秃秃的槽位值** ——
    它在规则表里什么也不命中。若不接住，追问就断在第二轮。⛔ 注意顺序：**只在这句没命中别的意图时**才续，
    所以"追问途中用户改问订单/政策"仍然会正确转场。

    🔴 改道计数就在这一格累加（`hop_count` 第一次被生产代码读到）：挂着话题 + 这句确实转到别的意图 ⇒ +1。
    它不是审计装饰 —— `route_after_classify` 拿它封顶，⛔ 所以这里必须写回 state，否则那顶帽子永远空的。
    """
    intent, rule = classify(state.get("user_text", ""))
    pending = state.get("pending_topic")
    hop = int(state.get("hop_count") or 0)
    if pending == PENDING_SHOPPING and intent not in (INTENT_CHITCHAT, INTENT_PRODUCT):
        hop = min(hop + 1, MAX_HOP)          # 改道一次记一次，封顶到 MAX_HOP（不再无限涨）
    if intent == INTENT_CHITCHAT and pending == PENDING_SHOPPING:
        intent, rule = INTENT_PRODUCT, "shop-continuation"
    # `agent_path` **每轮重置**（不是往恢复出来的那份后面追加）：它是"这一轮走了哪条路"的审计读数。
    return {"intent": intent, "intent_rule": rule, "hop_count": hop, "agent_path": ["classify"]}


def route_after_classify(state: MallState) -> str:
    """条件路由：按顶层意图选一个子节点。**这里不看任何其它东西**（D43：路由状态只有一个来源）。

    ⚠️ 「要不要 `ai:operations`」**不在这里判** —— 权限门在 `marketing_node` 里，理由见那个函数的注释。

    🔴 例外一：**运营票**（`member_id` 落在保留负段）。它带着 `chat` 进来（否则连 `chat_stream` 都进不了），
    但会员域那几个节点全都按 `member_id` 取数 ⇒ 运营票**只能**走营销，其余意图一律送到 `operator` 节点显式拒。

    🔴 例外二（批258 新增，仍守 D43）：**改道封顶**。读的是 State 里那把交接三字段之一的 `hop_count`
    —— 路由状态的来源仍然只有一个（不是新引外部计数），只是给"两个 Agent 互踢皮球"这一格加了刹车：
    挂着导购话题且改道已累计到 `MAX_HOP` ⇒ 这一轮先把导购收掉，不再跟着新意图跳。
    """
    if is_operator_id(state.get("member_id")) and state.get("intent") != INTENT_MARKETING:
        return "member-only"
    if int(state.get("hop_count") or 0) >= MAX_HOP and state.get("pending_topic") == PENDING_SHOPPING:
        return "shop"
    return {INTENT_ORDER: "order", INTENT_POLICY: "policy",
            INTENT_PRODUCT: "shop", INTENT_MARKETING: "marketing"}.get(
                state.get("intent", INTENT_CHITCHAT), "chitchat")


def generate_final_reply(state: MallState) -> dict[str, Any]:
    """把子节点的"依据"翻成**回复计划**（不是回复本身）。

    计划里每一项是 `[kind, payload]`，`kind` 取 `verbatim` / `fixed` / `llm` / `ask` / `card` / `sink`：
    - `verbatim`：政策命中 ⇒ 回**库里那行原文**（零生成）；
    - `fixed`：政策零命中 ⇒ 固定话术，且**零 LLM 调用**；
    - `llm`：把依据塞进 prompt 让模型组织语言（`payload = {"text": 依据}`）；
    - `sink`：A4 的帧已经在**运行期 sink** 里（见模块注释：画像不进快照），渲染层直接取。
    """
    grounding = state.get("grounding") or {}
    source, hit = grounding.get("source"), bool(grounding.get("hit"))
    if source == "shop":
        if not hit:
            # 没找到（零候选 / 词面零重叠）⇒ 固定话术、**零 LLM**（同政策"查不到"、A6.2"没权限"那族）
            return {"replies": [["fixed", {"text": SHOP_NOT_FOUND_PHRASE}]],
                    "finish_reason": f"shop-{grounding.get('finish') or 'not-found'}",
                    "agent_path": _append(state, "reply")}
        # 帧（ask/card 的载荷含槽位值）在 sink 里，⛔ 不经 state
        return {"replies": [["sink", {}]], "finish_reason": grounding.get("finish", "shop"),
                "agent_path": _append(state, "reply")}
    if source == "faq":
        if hit:
            return {"replies": [["verbatim", {"text": grounding.get("text", "")}]],
                    "finish_reason": "policy-verbatim", "agent_path": _append(state, "reply")}
        reason = str(grounding.get("reason") or "")
        if reason == REASON_NO_SEARCH or reason.startswith(REASON_UNAVAILABLE):
            # 🔴 通道类（没接上 / 不可用）⇒ 单独话术 + **标降级**。判据两条：话术不许与 NOT_FOUND 相同、
            #    degraded 必须为 True（对外翻成 200 + `X-AI-Fallback: true`，B-F6）。
            return {"replies": [["fixed", {"text": POLICY_UNAVAILABLE_PHRASE}]],
                    "degraded": True, "finish_reason": "policy-channel-unavailable",
                    "agent_path": _append(state, "reply")}
        # `no-hit` / `no-evidence` = **确实没有**（策略结果，⛔ 不算降级）：保持原话术
        return {"replies": [["fixed", {"text": NOT_FOUND_PHRASE}]],
                "finish_reason": "policy-not-found", "agent_path": _append(state, "reply")}
    if source == "marketing":
        if hit:
            # 帧（建议载荷）在 sink 里，同 A4 的理由
            return {"replies": [["sink", {}]], "finish_reason": "marketing-suggest",
                    "agent_path": _append(state, "reply")}
        # 拒了就给**固定话术**：⛔ 不调模型、⛔ 不拿常识凑一段"营销建议"
        denied = grounding.get("note") == "need-operations-scope"
        return {"replies": [["fixed", {"text": MARKETING_DENIED if denied else MARKETING_UNAVAILABLE}]],
                "finish_reason": f"marketing-{grounding.get('finish')}",
                "agent_path": _append(state, "reply")}
    if source == "operator-only":
        # 运营票 + 会员域意图：固定话术、**零数据访问**（`operator` 节点就没碰过任何通道）
        return {"replies": [["fixed", {"text": OPERATOR_MEMBER_ONLY}]],
                "finish_reason": "operator-member-only", "agent_path": _append(state, "reply")}
    if source == "order" and hit:
        return {"replies": [["llm", {"text": grounding.get("text", "")}]],
                "finish_reason": "order-grounded", "agent_path": _append(state, "reply")}
    return {"replies": [["llm", {"text": grounding.get("text", "")}]],
            "finish_reason": "plain-llm", "agent_path": _append(state, "reply")}


def build_graph(java, search, memory=None, checkpointer=None, l2=None, marketing=None):
    """装配图。`java` / `search` / `memory` / `l2` 走闭包绑定；`checkpointer` 传了才跨轮持久化。

    `l2` = A2.2 的云端 listwise 精排器（`app.retrieval.rerank_l2`）；默认 None = 不接（A4 的最终
    推荐就停在 L1/RRF 顺序）。它是**唯一**消费 L2 的地方（判据⑥）。
    """
    from app.agents import shopping_guide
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
        # 🔴 先把 FAQ **整行**取回来（admin `/internal/help/faq`，语料 16 行、带短缓存）：
        #    索引里存的是**片段**，而契约要的是 `cms_help` **原文**。
        #    ⚠️ 取不到就退回片段（并把 `textSource` 带出去）—— ⛔ 不是"那就别答了"。
        rows = None
        loader = getattr(java, "faq_rows", None)      # 夹具里的替身可能没有这条口
        if loader is not None:
            got = await loader()
            if getattr(got, "ok", False):
                rows = {int(r["id"]): str(r.get("content") or "")
                        for r in (getattr(got, "data", None) or [])
                        if isinstance(r, dict) and r.get("id") is not None} or None
            else:
                # 🔴 **不许静默**：取不到整行时这一问会退回片段（textSource=chunk）—— 那是
                #    "只答了三分之一"，必须在日志里看得见（批80-6 就是靠这条才发现端点是 8011 的死配置）。
                LOGGER.warning("FAQ 整行取不到（%s）⇒ 政策答案退回**片段**",
                               getattr(got, "detail", "unknown"))
        result = await search_policy(search, state.get("user_text", ""), rows=rows)
        return {"agent_path": _append(state, "policy"), "grounding": {"source": "faq", **result}}

    async def shop_node(state: MallState, config) -> dict[str, Any]:
        """A4 导购：读表 → 抽槽位 → 判完备 → 追问 / 推荐。

        🔴 身份只从 `state['member_id']`（= 票里的 memberId）来；⛔ 从不从用户输入取。
        """
        conf = (config or {}).get("configurable", {}) or {}
        sink = conf.get("sink")
        # 批258 续答通道：这一枚是**结构化答案**（客户端把上一轮 ask 的答复直接交回来），
        # ⛔ 不靠规则表猜它。🔴 载体刻意搭在 `sink` 里而不是 `configurable` 顶层 ——
        #   探针④ 现证这版 LangGraph 会把 **configurable 里的标量值**（str/int/bool）连同
        #   `source/step/parents` 一起写进 checkpoint 的 metadata（blob 里就是
        #   `{"source":"loop","step":1,"parents":{},"slot_answer":"…"}`），
        #   而 dict/list/tuple 那几枚（`sink` 本体、`scopes`）不在里面 ——
        #   ⇒ "configurable 不落盘"这个沿用前提**只对复合值成立**，标量不安全。
        #   画像/答案值不入快照那条红线（§3.4 第 4 条 + 判据⑦）靠这个区分才守得住。
        slot_answer = str((sink or {}).get("slot_answer") or "")
        text = state.get("user_text", "")
        member_id = state.get("member_id")
        stored, degraded = await memory.load(member_id) if memory is not None else ({}, True)
        # 🔴 欠账批③（⑤#2）：降级要**带上原因**（账本里"精排坏了 vs 没装"此前分不开 —— 两者都是 `degraded=True`）。
        #    这个串一路上行到 `main.py` 的 `turn-degraded` 记账点，落成账本字段 `degradedReason`。
        degraded_reason = "member-profile-unavailable" if degraded else None
        prefs = shopping_guide.extract(text, stored)
        if slot_answer:
            prefs = {**prefs, **shopping_guide.extract(slot_answer, prefs)}
        last_prices = list(state.get("last_prices") or [])
        if shopping_guide.wants_cheaper(text):
            prefs = shopping_guide.cheaper(prefs, last_prices)
        # 抽到就写回（表是真相）；⛔ 写失败不挡用户
        # 🔴 **但读降级时不许写**：`degraded=True` ⇒ `stored` 是空的（画像压根没读到）⇒ 这一写会把库里那份
        #    **截断**成"这句话里抽到的键"。批85 真链路现证：把偏好表锁住跑一轮追问 ⇒ 画像里的 `budget` 被抹掉，
        #    之后再问就不带预算直接追问了。读不到就别碰它 —— 少写一次无害，写坏一次是**不可逆**的丢数据。
        if memory is not None and prefs and not degraded and prefs != stored:
            await memory.save(member_id, prefs)

        ask_retry = int(state.get("ask_retry") or 0)
        missing = shopping_guide.missing(prefs)
        frames: list[dict] = []
        prices: list[float] = list(last_prices)
        stopped_at_ask = False          # 追问就是这一轮的终点
        if missing and ask_retry < shopping_guide.MAX_ASK_RETRY:
            slot = missing[0]
            ask_retry += 1
            frames.append({"frame": "ask", "question": shopping_guide.question_for(slot),
                           "collected": dict(prefs), "options": shopping_guide.options_for(slot),
                           "retryCount": ask_retry})
            finish, pending, note = "clarify", PENDING_SHOPPING, None
            stopped_at_ask = True
        if not stopped_at_ask:
            # 🔴 批288 · B6（案 A 主 + 案 C 降级，纸面方案 docs/operations/query-rewrite-plan.md §2）：
            #   检索式允许被**改写式**替掉 —— 来源只有两处：上一轮回答搭车产的 `<rewrite>`（同话题才认），
            #   或本轮零 LLM 的指代补全（画像里有 category/scene 才补）。两处都没有 ⇒ 逐字回退今天的行为。
            #   话题指纹只由 `category/scene` 组（budget 变不算换题），并**存进 sink 交回 main**：
            #   这一轮回答产的改写要在下一轮按同一个指纹才配取用。⛔ 不落 checkpoint（sink 是复合值）。
            topic_fp = query_rewrite.topic_fingerprint(prefs)
            if isinstance(sink, dict):
                sink["topic_fp"] = topic_fp
            # 🔴 换题守卫的输入：**只从这句话本身**抽类目（不带画像），抽出来与画像类目不一致 ⇒
            #    判轮换题，C 兜底必须回空（批289 多轮集现证：没这道守卫时 6 条换题负类有 3 条被旧话题污染）。
            said_category = str((shopping_guide.extract(text) or {}).get("category") or "")
            # 🔴 顺序按批291 的检索读数定：**先案 C（零成本且逐值等于锚点），C 补不出来才用案 A 的缓存改写**。
            #    四档实测（同一张 bench 索引、k=10、不开精排）：raw nDCG@10 = 0.0000（59/59 全零），
            #    案 C = 案 gold = 0.0950 / precision 0.1085，案 A = 0.0582 / 0.0729（总体 -38.7%）；
            #    案 A 只在 ellipsis 档微超（+0.0064）⇒ 它当"画像里没有可补的东西"时的兜底，不作首选。
            rewrite = (query_rewrite.fallback_query(text, stored, conflict=said_category)
                       or query_rewrite.cache.take(str(state.get("thread_id") or ""), topic_fp))
            got = await shopping_guide.recommend(search, prefs, fallback_text=text, l2=l2,
                                                 query_override=rewrite or None)
            # 🔴 卡片载荷（含价与图）在这里成形：渲染字段随命中的 `meta` 从向量索引带回来，常规路径零回源
            items = await shopping_guide.card_items(java, got.get("items", []), prefs)
            prices = shopping_guide.prices_of(items) or list(last_prices)
            note = None if items else got.get("reason")
            # A2.2 L2：云端精排没生效（429/超时/闸拦住）⇒ 这一轮标降级（B-F6 语义：AI 那一跳降级了），
            # 对外由 `chat_stream` 翻成 200 + `X-AI-Fallback: true`。⛔ 不是错误，卡片照常出。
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
                # 🔴 零候选 / 词面零重叠（`recommend` 回 `no-evidence`）⇒ ⛔ **不出空卡、⛔ 不进 LLM**：
                #    交给 reply 层用固定话术说"没找到"（零生成）。判据：这一格以前会端出一张
                #    装着不相干商品（鞋 / T 恤）的卡 —— 那是"编"的另一种长相。
                finish, pending = "not-found", None
        if stopped_at_ask:
            # 🔴 这一档必须把三个变量都赋全：`note` 在原来那版里是跟着 clarify 分支一起写的，
            #    结构改开之后漏掉它就是 NameError（判据里有一发专门踩这个：挂起→不答→走这一路）
            finish, pending, note = "clarify", PENDING_SHOPPING, None
        if sink is not None:
            # 🔴 帧的载荷（含槽位值）走**运行期 sink**，不进 state/checkpoint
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
        return {"agent_path": _append(state, "chitchat"),
                "grounding": {"source": "none", "hit": False, "text": ""}}

    async def operator_node(state: MallState) -> dict[str, Any]:
        """运营票走会员域意图的**显式**拒（批77-2）。理由见 `OPERATOR_MEMBER_ONLY` 的注释。

        ⛔ 这个节点**不碰任何通道**（不查 java、不查检索、不调模型）—— "零数据访问"是它的全部价值。
        """
        return {"agent_path": _append(state, "operator"),
                "grounding": {"source": "operator-only", "hit": False, "text": ""}}

    async def marketing_node(state: MallState, config) -> dict[str, Any]:
        """A6.2 营销建议。🔴 **只出建议，一个字节都不落库** —— 落库在 Java 侧、且要运营点确认。

        🔴 权限门放在**这里**而不是 `chat_stream`：顶层入口分不出意图，得等 `classify` 之后才知道
        这一轮要不要 `ai:operations`。scope 走**运行期 configurable**（同 `sink` 的理由：不进快照/checkpoint）。

        ⛔ 被拒时**零 LLM 调用、零数据访问**，回一句固定话术 —— 与 policy 的"查不到"同族：
        明说没出建议，不许悄悄退化成"给你讲讲营销常识"（那会让运营以为建议已经出了）。
        """
        conf = (config or {}).get("configurable", {})
        if SCOPE_OPERATIONS not in tuple(conf.get("scopes") or ()):
            return {"agent_path": _append(state, "marketing"),
                    "grounding": {"source": "marketing", "hit": False, "text": "",
                                  "finish": "denied", "note": "need-operations-scope"}}
        # ⚠️ 「模型/装配不可用」要标 degraded（对外翻成 200 + `X-AI-Fallback: true`，B-F6），
        #    ⛔ 但「没权限」**不标** —— 那是策略结果不是降级（同 policy 的"查不到"）。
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
            sink["frames"] = [{"frame": "card", **marketing_chain.card_payload(proposal)},
                              {"frame": "llm", "text": marketing_chain.MARKETING_HINT}]
        return {"agent_path": _append(state, "marketing"),
                "grounding": {"source": "marketing", "hit": True, "text": "",
                              "finish": "suggest", "note": None}}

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
    graph.add_conditional_edges("classify", route_after_classify,
                                {"order": "order", "policy": "policy",
                                 "shop": "shop", "marketing": "marketing", "chitchat": "chitchat",
                                 "member-only": "operator"})
    for node in ("order", "policy", "shop", "marketing", "chitchat", "operator"):
        graph.add_edge(node, "reply")
    graph.add_edge("reply", END)
    return graph.compile(checkpointer=checkpointer)


def _hint(prefs: dict) -> str | None:
    """FA5 的「按你确认过的偏好」说明条文案（由**服务端**给，⛔ 不让前端拼）。"""
    parts = []
    if prefs.get("budget"):
        parts.append(f"预算 {prefs['budget']} 元以内")
    if prefs.get("scene"):
        parts.append(f"用途 {prefs['scene']}")
    if prefs.get("category"):
        parts.append(f"品类 {prefs['category']}")
    return "、".join(parts) if parts else None


def _llm_grounding(prefs: dict, items: list[dict]) -> str:
    if not items:
        return ""
    lines = [f"- {it['name']}（¥{it['price']}）" if it.get("price") is not None else f"- {it['name']}"
             for it in items]
    head = "候选商品：" if not prefs else f"按你的条件（{_hint(prefs)}）挑出的候选："
    return head + "\n" + "\n".join(lines)
