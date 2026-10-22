"""政策问答语料工具：回答政策类问题前，必须走 `corpus=faq` 检索拿到 `cms_help` 表原文。

为什么需要一道"证据校验"而不是直接看有没有命中：
   faq 面的 BM25 查询用 `minimum_should_match: 1`，只要命中一个词 ES 就返回结果，
   所以"其实没查到"几乎不会表现为零命中。不加这道校验，用户随口编一个政策问题
   （如"你们支持以旧换新吗"）也会捞回一条不相关的 FAQ，并被当成"原文"答出去——
   这正是本工具要防止的：不允许 LLM 拿不相关的 FAQ 或自身常识回答售后政策。

门槛用的是词面重叠，不是分数阈值：`hits[].score` 是 RRF 融合分（由名次导出的量，不是相似度），
拿它当阈值曾在精排质量判断上导致过误判。词面重叠可解释，也能离线复现判定结果。

词面重叠分两档：中文 2-gram + ASCII/混排词 token（如 `T恤`、`4K屏`、`16G`）。
有意不做同义词折叠：实测把 `ALIASES` 里的同义词双向折叠进证据判断后，大量对题文档反而被误杀；
同义词应该放在归一层处理（见 `app/retrieval/service.py` 缓存键的注释："规范词进键、字面词进检索式"）。
"""

from __future__ import annotations

import re

from app.retrieval.service import HybridSearch, SearchUnavailable

# 词面匹配用的两枚正则：纯 ASCII 词段，以及「ASCII 段 + 紧邻的 1~2 个汉字」（`T恤` / `4K屏` / `16G`）
_WORD_RUN = re.compile(r"[a-z0-9]+")
_MIXED_RUN = re.compile(r"([a-z0-9]+)([一-鿿]{1,2})")
_MIN_WORD_TOKEN_LEN = 2

# 查不到时的原因标记（供日志与测试使用；面向用户的提示语在 `app/agents/cs.py`，只有一份）
REASON_NO_SEARCH = "no-search"
REASON_NO_HIT = "no-hit"
REASON_NO_EVIDENCE = "no-evidence"
REASON_UNAVAILABLE = "search-unavailable"


def cjk_bigrams(text: str) -> set[str]:
    """取连续中文片段的 2-gram。不做分词：本模块不应再引入一套分词器（ik 分词在 ES 那侧），
    bigram 是足够的证据粒度——它只用来回答"命中文本里是否出现了用户问到的字"。

    此函数是公开接口：`app/insight.py` 的洞察证据判断复用同一套词面重叠规则，两处不应各写一份。
    注意只对中文生效：纯 ASCII 文本返回空集合，调用方需自行决定"无法判断时算不算有证据"。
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


def word_tokens(text: str) -> set[str]:
    """提取 ASCII 词/型号词以及「ASCII+汉字」混排词，统一转小写。

    长度下限取 2（单字母不算证据），与中文档同尺度：2-gram 需要两个汉字，单个字母同样撑不起"问到过"。
    混排档是对这个下限的必要补充——`T恤` 的汉字段只有一个字，靠 bigram 无法成形，
    但查询侧和 `keywords` 存储侧都是整词 `T恤`，所以按整词收进 token；
    不是把下限降到 1（降到 1 会退化成拿单个字母当证据）。
    """
    low = (text or "").lower()
    out = {w for w in _WORD_RUN.findall(low) if len(w) >= _MIN_WORD_TOKEN_LEN}
    for ascii_part, cjk_part in _MIXED_RUN.findall(low):
        out.add(ascii_part + cjk_part[0])
        if len(cjk_part) > 1:
            out.add(ascii_part + cjk_part)
    return out


def has_evidence(query: str, text: str) -> bool:
    """两档词面任一相交即算有证据：中文 2-gram + ASCII/混排词 token（兜底档）。

    第二档不是"扩大覆盖面"，而是必需的：`cjk_bigrams` 只从连续汉字生成 gram，
    「UNIQLO T恤」这类查询里 `恤` 前面站着 ASCII 字母 `T`，汉字段只剩单字，
    两档都取不到 gram 时旧规则会恒判无证据，把明明对题的文档全部排除；
    「599元以内的T恤」同理——查询侧唯一有信息量的词就是 `T恤` 本身。
    补上第二档后仍判无证据的，是词确实没出现在文本里的真无证据，
    不应再解读成"规则对英文/型号查询失灵"。
    """
    grams = cjk_bigrams(query)
    if grams and grams & cjk_bigrams(text):
        return True
    return bool(word_tokens(query) & word_tokens(text))


async def search_policy(search: HybridSearch | None, query: str, *, top_k: int = 3,
                        rows: dict[int, str] | None = None) -> dict:
    """返回 `{hit, text, faqId?, score?, reason?, textSource?}`；`hit=False` 时 `text` 为空，调用方不应编造内容。

    `rows` 是 `{faq_id: 整行正文}`，来自 admin 的 `/internal/help/faq` 接口。给了它就优先返回整行：
    向量索引按 chunk 存储，命中的是片段，而本工具的契约是拿 `cms_help` 原文作答。
    证据校验仍然针对命中片段做（判断"检索到的内容是否切题"），与"最终返回什么"是两回事；
    整行取不到（该接口未配置 / 索引比库新）时退回片段，并把 `textSource="chunk"` 带出去，
    让这次降级可观测，而不是静默降低质量。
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
