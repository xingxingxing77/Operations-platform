"""A4 购物助手：抽偏好 → 判完备 → 追问 → 复用 A2 检索推荐。

三条口径：
  1. **槽位只有三件**（`budget` / `scene` / `category`），与 Java 侧白名单**逐字同一份**
     —— 抽了别的也存不进去，所以这里就不抽别的（两处不一致会长出"抽了但存不下"的静默丢字段）。
  2. **追问上限 5 次**（卡上原文 `retry_count<5`）：到顶就不再问，用手上的条件给结果 ——
     ⛔ 不能让用户陷入"永远在追问"。
  3. 「太贵了」**只动 budget**，且新上限**严格低于**上一轮推荐价的中位
     —— 否则"重荐结果价格中位数下降"这句判据会退化成运气（同一条候选集原样返回也可能中位不变）。

🔴 画像/偏好**不进 State**：本模块把抽到的槽位交给图节点当"这一轮的依据"，
   checkpoint 里只有会话状态（追问次数这类），⛔ 没有那条哨兵值（判据⑦ 用 SQLite 查 0 命中）。
"""

from __future__ import annotations

import re

from app.tools.faq_tools import has_evidence

SLOTS = ("budget", "scene", "category")
REQUIRED = ("budget", "scene")          # category 可选：从话里能推就推，推不出就用整句去搜
MAX_ASK_RETRY = 5

# 卡片渲染字段：随命中的 `meta` 从向量索引带回来（`ai_product_vector` 里那四列），
# ⇒ 常规路径**零回源** `/product/detail`。源 = `pms` 索引，与 `jobs/embedding_job.py` 落的那几列同名。
CARD_FIELDS = ["price", "pic", "name", "sub_title"]

# 场景词表（与帮助中心/商品语料无关，是"用户想拿它干什么"的枚举）
SCENE_WORDS = ("通勤", "运动", "跑步", "游戏", "办公", "学生", "旅行", "降噪", "听歌", "拍照", "轻度", "入门")
# 品类词表（本仓商品语料里真出现过的写法）
CATEGORY_WORDS = ("耳机", "手机", "笔记本", "平板", "电视", "鞋", "T恤", "短袖", "硬盘", "热水器", "相机")
CHEAPER_WORDS = ("太贵", "贵了", "便宜点", "便宜一点", "超预算", "有点贵", "降点", "再低点")

# 🔴 预算必须带**钱的口径**才认（批116 修）：旧式 `(\d{2,6})\s*(?:元|块|以内|左右|内)?` 的后缀整段可选，
#    于是「iPhone 15」「2024 年」里的裸数字都会被抽成预算（追问闭环会拿它去筛价）。两条备选：
#    ① 钱字在前：「预算/价位/价格/不超过/控制在/¥/￥」后跟数字；② 数字在前，后面**必须**跟钱的后缀。
_BUDGET_RE = re.compile(
    r"(?:预算|价位|价格|不超过|控制在|¥|￥)\s*(?:是|为|大概|大约|约|在)?\s*(\d{2,6})"
    r"|(\d{2,6})\s*(?:元|块钱|块|以内|以下|左右|内)")   # 后缀与旧版对齐（少一个 = 静默少抽一档）


def extract(text: str, current: dict | None = None) -> dict:
    """从这一轮话里抽槽位，**合并**到 `current` 上（不覆盖没提到的项）。"""
    prefs = dict(current or {})
    body = (text or "").strip()
    money = _BUDGET_RE.search(body)
    if money:
        prefs["budget"] = int(money.group(1) or money.group(2))    # 两备选各自的分组，⛔ 别混
    for word in SCENE_WORDS:
        if word in body:
            prefs["scene"] = word
            break
    for word in CATEGORY_WORDS:
        if word in body:
            prefs["category"] = word
            break
    return prefs


def wants_cheaper(text: str) -> bool:
    return any(word in (text or "") for word in CHEAPER_WORDS)


def cheaper(prefs: dict, previous_prices: list[float]) -> dict:
    """「太贵了」：只动 budget，且**严格低于**上一轮推荐价的中位（见模块注释口径③）。"""
    out = dict(prefs or {})
    base = 0.0
    if previous_prices:
        ordered = sorted(previous_prices)
        base = ordered[len(ordered) // 2]
    else:
        base = float(out.get("budget") or 0)
    lowered = int(base * 0.7)
    if lowered < 1:
        lowered = 1
    out["budget"] = lowered
    return out


def missing(prefs: dict) -> list[str]:
    """按 `REQUIRED` 的顺序回缺哪些槽位。"""
    return [slot for slot in REQUIRED if not (prefs or {}).get(slot)]


def question_for(slot: str) -> str:
    return {"budget": "你的预算大概多少？", "scene": "主要用来做什么？", "category": "想买哪一类？"}.get(
        slot, "还想确认一下：" + slot)


def options_for(slot: str) -> list[str]:
    return {
        "budget": ["300 以内", "500 以内", "1000 以内"],
        "scene": ["通勤", "运动", "游戏", "办公"],
        "category": ["耳机", "手机", "笔记本"],
    }.get(slot, [])


def build_query(prefs: dict, fallback_text: str) -> str:
    """拿槽位拼检索式；槽位一个都没有就用用户原话（⛔ 不编一个"最佳"品类出来）。"""
    parts = [str((prefs or {}).get(slot) or "") for slot in ("scene", "category")]
    query = " ".join(p for p in parts if p).strip()
    return query or (fallback_text or "").strip()


async def recommend(search, prefs: dict, *, top_k: int = 3, fallback_text: str = "", l2=None,
                    query_override: str | None = None) -> dict:
    """复用 A2 的商品面检索 → 取候选（**这时还没法按预算筛**，见下）。

    🔴 为什么预算筛选挪到 :func:`card_items`：这一层只做召回，**按预算筛要拿到价**，而价与渲染字段
    随命中的 `meta` 一起回来（`meta_fields=CARD_FIELDS`）—— 所以筛在 :func:`card_items`。
    （改前索引里没有 `price/pic` ⇒ 只能回源 portal；现已随 `pms` 源一起落进索引，见 `jobs/embedding_job.py`。）

    🔴 **A2.2 L2（`l2`）是唯一一处云端精排调用点**（判据⑥ 用源码扫描自证）：
       它只重排**这次召回出来的那几条**（≤ `MAX_CANDIDATES`），⛔ 不引入新文档、⛔ 不改条数。
       不可用（429/超时/闸拦住）⇒ 返回 `reranked=False`，调用方保留 L1 顺序并把这一轮标降级。
    """
    if search is None:
        return {"hit": False, "items": [], "reason": "no-search"}
    # 批288 · B6：`query_override`（改写式）非空时替掉 build_query 的返回值 —— 出口唯一（纸面方案 §3），
    # 下游 `has_evidence` 与归一/缓存键照常过（⛔ 不放宽词面闸、⛔ 不另造键空间）。
    query = (query_override or "").strip() or build_query(prefs, fallback_text)
    if not query:
        return {"hit": False, "items": [], "reason": "empty-query"}
    try:
        # 🔴 `meta_fields`：卡片要的渲染字段随命中一起带回来（**不再回源** `/product/detail`）。
        #    只带 `price/pic/name/sub_title`，它们**不并进** `text` ⇒ 不污染精排与词面闸。
        hits = await search.search_texts(query, "product", top_k=max(top_k * 3, 6),
                                        meta_fields=CARD_FIELDS)
    except Exception as e:  # noqa: BLE001 - 检索断了就回"没找到"，⛔ 不把对话打断
        return {"hit": False, "items": [], "reason": f"search:{type(e).__name__}"}
    # 🔴 D75 丙裁那一族的同一把尺（2026-10-01 A4 活体现证）：**库里没有对应的东西时，kNN 也会随手给几条**
    #    ——问「500 元以内的蓝牙耳机（通勤）」端出的是**耐克运动鞋 + 海澜之家 T 恤**，而那条 query 与它们
    #    **词面零重叠**。⛔ 不许把"检索有 5 条"当成"店里有这个"：命中 0 条**或词面重叠不足** ⇒ 不编。
    if hits:
        kept = [h for h in hits if has_evidence(query, h.get("text", ""))]
        if not kept:
            return {"hit": False, "items": [], "reason": "no-evidence"}
        hits = kept
    base = {"hit": True, "items": hits, "reason": "ok"}
    if l2 is None or len(hits) < 2:
        return base
    outcome = await l2.listwise_rerank(query, [(h["id"], h.get("text", "")) for h in hits], len(hits))
    if not outcome.applied:
        return {**base, "reranked": False, "rerankReason": outcome.reason}
    by_id = {h["id"]: h for h in hits}
    return {**base, "items": [by_id[i] for i in outcome.ids if i in by_id],
            "reranked": True, "rerankReason": None}


async def card_items(java, hits: list[dict], prefs: dict, *, limit: int = 3) -> list[dict]:
    """把候选翻成**卡片载荷**并**在这里按预算筛**（前端要 `productId/标题/图/价/副标题` 自带，⛔ 不发二次请求）。

    🔴 渲染字段的**首选来源是命中自带的 `meta`**（`recommend` 用 `meta_fields` 从向量索引带回来的
    `price/pic/name/sub_title`）⇒ 常规路径**零回源**。索引里没有这几列（存量文档、别的语料面）时
    才回源 portal 的 `/product/detail/{id}`（那才是权威），行为与改前逐字相同。
    取不到详情的那一条**照样出卡**（用索引里的名字、价留空）—— ⛔ 不因为一次取数失败就把候选藏起来。
    """
    budget = prefs.get("budget")
    items: list[dict] = []
    for hit in hits:
        if len(items) >= limit:
            break
        meta = hit.get("meta") or {}
        price = _as_price(meta.get("price"))
        name = meta.get("name") or ""
        sub_title = meta.get("sub_title") or ""
        pic = meta.get("pic") or ""
        grounded = price is not None and bool(name)
        if not grounded:                                 # 索引里没带出来 ⇒ 回源（改前的老路）
            detail = await _detail(java, hit["id"])
            price = _as_price(detail.get("price"))
            name = detail.get("name") or name
            sub_title = detail.get("subTitle") or sub_title
            pic = detail.get("pic") or pic
            grounded = bool(detail)
        if budget is not None and price is not None and price > float(budget):
            continue                                     # 预算真的起作用（这一句就是判据①/② 的承载体）
        items.append({
            "productId": hit["id"],
            "name": name or hit.get("text", ""),
            "subTitle": sub_title,
            "price": price,
            "pic": pic,
            "grounded": grounded,
        })
    return items


async def _detail(java, product_id: int) -> dict:
    """取一件商品的渲染字段。

    🔴 `/product/detail/{id}` 的载荷是 **`{"product": {...}}`**（商品字段嵌在 `product` 下，
    不是摊在 `data` 上）。本批栽过一次：直接读 `data["price"]` 恒为 `None`，于是"按预算筛"那一段
    **静默失效**（价格全空 ⇒ `price > budget` 永远不成立 ⇒ 什么都没筛掉），而卡片看着是好的。
    """
    if java is None:
        return {}
    try:
        res = await java.product_detail(int(product_id))
    except Exception:  # noqa: BLE001
        return {}
    if not res.ok or not isinstance(res.data, dict):
        return {}
    inner = res.data.get("product")
    return inner if isinstance(inner, dict) else res.data


def prices_of(items: list[dict]) -> list[float]:
    return [float(it["price"]) for it in items if it.get("price") is not None]


def _as_price(raw: object) -> float | None:
    try:
        return float(raw)  # type: ignore[arg-type]
    except (TypeError, ValueError):
        return None
