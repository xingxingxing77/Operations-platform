"""政策语料工具（A3）：**必须**走 `corpus=faq` 检索拿 `cms_help` 原文。

🔴 为什么要一道"证据门槛"而不是直接看有没有命中：
   faq 面的 BM25 用的是 `minimum_should_match: 1` ⇒ **只要命中一个词就返回结果**，
   于是「查不到」在 ES 那侧几乎不会表现为"零命中"。不加这一道，用户随便编一个政策问题
   （"你们支持以旧换新吗"）都会捞回一条不相关的 FAQ，然后被当成"原文"答出去 ——
   那正是卡上那条红线（🚫 不许让 LLM 凭常识答售后）要防的形状。

🔴 门槛用的是**词面重叠**，⛔ 不是分数阈值：`hits[].score` 是 RRF 融合分（名次导出的量、不是相似度），
   拿它当阈值在 FA3 判据⑤-6 那条已经卡住过一次（`docs/api/ai.md` §9）。词面重叠是可解释、可离线判的。
"""

from __future__ import annotations

from app.retrieval.service import HybridSearch, SearchUnavailable

# 查不到时的出处标记（给日志与判据用；**话术**在 `app/agents/cs.py` 里，只有一份）
REASON_NO_SEARCH = "no-search"
REASON_NO_HIT = "no-hit"
REASON_NO_EVIDENCE = "no-evidence"
REASON_UNAVAILABLE = "search-unavailable"


def cjk_bigrams(text: str) -> set[str]:
    """取连续中文片段的 2-gram。为什么不分词：本模块不该再引一套分词器（ik 在 ES 那侧），
    bigram 是**足够**的证据粒度 —— 它只用来回答"命中文本里到底有没有出现用户问的那几个字"。

    🔴 公开（原 `_cjk_bigrams`，2026-09-30 D75 执行轮改名）：FA3 的洞察证据门槛
    （`app/insight.py`）用的是**同一条**词面重叠规则 ⇒ 两处不许各写一份。
    ⚠️ 只有中文才有 bigram：纯 ASCII 文本回空集 —— 调用方要自己决定"判不了时算不算有据"。
    """
    grams: set[str] = set()
    run: list[str] = []
    for ch in text or "":
        if "\u4e00" <= ch <= "\u9fff":
            run.append(ch)
        else:
            run = []
        if len(run) >= 2:
            grams.add(run[-2] + run[-1])
    return grams


def has_evidence(query: str, text: str) -> bool:
    """查询的任一 2-gram 出现在命中文本里 ⇒ 算有据。"""
    return bool(cjk_bigrams(query) & cjk_bigrams(text))


async def search_policy(search: HybridSearch | None, query: str, *, top_k: int = 3,
                        rows: dict[int, str] | None = None) -> dict:
    """返回 `{hit, text, faqId?, score?, reason?, textSource?}`；`hit=False` 时 **text 为空**（⛔ 不编）。

    🔴 `rows` = `{faq_id: 整行正文}`（来自 admin `/internal/help/faq`）。给了它就**优先回整行** ——
    向量索引是按 **chunk** 存的，命中的是片段；A3 卡的契约是拿 `cms_help` **原文**。
    ⚠️ 证据门槛仍旧拿**片段**判（那是"检索到的东西离不离题"），⛔ 不与"回什么"混为一谈；
    整行取不到（没配这个面 / 索引比库新）⇒ 退回片段并把 `textSource="chunk"` 带出去（可观测，不是静默降质）。
    """
    if search is None:
        return {"hit": False, "text": "", "reason": REASON_NO_SEARCH}
    try:
        hits = await search.search_texts(query, "faq", top_k=top_k)
    except SearchUnavailable as e:
        return {"hit": False, "text": "", "reason": f"{REASON_UNAVAILABLE}:{type(e).__name__}"}
    if not hits:
        return {"hit": False, "text": "", "reason": REASON_NO_HIT}
    for hit in hits:
        if has_evidence(query, hit.get("text", "")):
            full = (rows or {}).get(int(hit.get("id"))) if rows else None
            return {"hit": True, "text": full or hit["text"], "faqId": hit["id"], "score": hit["score"],
                    "reason": "evidence", "textSource": "row" if full else "chunk"}
    return {"hit": False, "text": "", "reason": REASON_NO_EVIDENCE}
