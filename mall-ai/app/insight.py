"""搜索面的 AI 洞察（FA3 · 判据⑤-6 + D73 那格「云端 429」的落点）。

🔴 三条口径钉在这里，每一条都有对应的机器可验形状：

1. **独立端点，⛔ 不进 `/retrieval/search`** —— 检索链路必须零 generation（判据⑤-1 与 §6.5 ④ 的 D 定稿）。
   洞察是一次**单独的**生成：自己的 span、自己的超时、自己的降级，坏了不影响结果列表。
2. **证据不足不编**（判据⑤-6）：调用方给的商品清单为空 ⇒ 直接回固定话术，**一次 LLM 都不发**。
   这是「不编」唯一能被机器咬住的形状（断言 LLM 调用数 = 0），也是这条判据的牙。
3. **模型任何不可用**（429 / 超时 / 5xx / 空 content）⇒ 调用方翻成
   `200 + X-AI-Fallback: true + 固定话术`（D72 的同形口径），⛔ 不是 500。

⛔ **不许**在这里做「按分数阈值判证据不足」：RRF 融合分是名次导出的量（`Σ 1/(k+rank)`），**不是相似度**，
拿它当阈值没有语义；真要做需要检索层把 kNN/BM25 的原始分带出来，且得先有可标定的语料
（现库已上架商品 20 条，任何阈值都是拍的）。

🔴 **2026-09-30 D75 裁决二把它改判成「证据门槛」**：判据⑤-6 从此定形为
**「命中 0 条，或词面重叠证据不足 ⇒ 不编」**（不做分数阈值）。规则与 A3 政策面**同一份**
（`app/tools/faq_tools.py` 的 `has_evidence` / `cjk_bigrams`，⛔ 不抄第二遍）：
查询的任一 CJK 2-gram 出现在任一候选商品名里才算有据 —— 命中 1 条但跟查询毫无字面关系时，
模型只能凭常识编，那正是这条红线要挡的形状。
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass

from app.cost import BudgetExceeded, record_usage
from app.security.prompt_boundary import wrap_user_data
from app.tools.faq_tools import cjk_bigrams, has_evidence

#: 命中 0 条时的固定话术（判据⑤-6 的「输出固定话术、不生成推荐理由」）。
NO_EVIDENCE_TEXT = "没有找到匹配的商品，换个说法或放宽条件再试试。"
#: 模型不可用时的固定话术（前端按 `generated=false + reason` 决定要不要显示降级标识）。
FALLBACK_TEXT = "AI 洞察现在不可用，先看下面的搜索结果。"

MAX_HITS = 10
MAX_NAME_CHARS = 100
#: 批346：price 也是**不可信输入**的一部分（调用方给的字段），与 name 同口径封顶
MAX_PRICE_CHARS = 24

SYSTEM_PROMPT = (
    "你是商城搜索结果的导购助手。只依据 <user_data> 里给出的商品清单，"
    "用一句不超过 40 字的中文说出这批结果的共同特点或适用场景。"
    "⛔ 不许出现清单里没有的商品、参数、价格或销量，⛔ 不许编造评价与推荐理由；"
    "清单不足以支撑结论时，直接说明信息不足。"
)


class InsightUnavailable(RuntimeError):
    """生成这一侧的失败。调用方翻成 200 + `X-AI-Fallback: true` + 固定话术，不是 5xx。"""


@dataclass(frozen=True)
class Insight:
    """`generated` 是关键位：true = 这段话是模型真生成的；false = 它是固定话术（含证据不足与降级两档）。"""

    text: str
    generated: bool
    reason: str | None = None


class InsightWriter:
    # 🔴 `max_tokens` 默认 800 不是拍的：2026-09-29 端到端现场，200 那一档在**真商品清单**上被
    #    `step-3.5-flash` 的推理吃光 ⇒ 静默回空 `content` ⇒ 判降级（日志里那发 `洞察生成不可用：empty-generation` 就是它）。
    #    同族读数：一次 completion=140 tokens 够、另一次不够 ⇒ 200 是拍小了。
    #    ⚠️ 它是**上限**不是花销：只对真生成的 token 计费，调大只是把「静默回空」换成「说得长一点」。
    def __init__(self, llm: object, *, max_tokens: int = 800, timeout_seconds: float = 8.0) -> None:
        self._llm = llm
        self._max_tokens = max_tokens
        self._timeout = timeout_seconds

    async def write(self, query: str, hits: list[dict]) -> Insight:
        """`hits` 是**调用方已经拿到并渲染的**那批结果（`[{name, price?}]`），这里不再检索一次：
        一是省一次 embedding + ES（本地不花钱但没必要），二是洞察描述的就是用户屏幕上那份清单。"""
        listing = _listing(hits)
        if not listing:
            # 🔴 判据⑤-6 的牙：这一支必须**一次 LLM 都不发**（测试用「调用计数 = 0」咬）。
            return Insight(NO_EVIDENCE_TEXT, False, "no-evidence")
        if not _has_word_overlap(query, hits):
            # 🔴 D75 裁决二：命中条数不为 0 也**可能**证据不足 —— 只要查询与候选名之间没有词面重叠。
            #    与上面同一支（同一个 reason、同一句固定话术），因为对用户而言它们是同一件事：「我编不出有据的话」。
            return Insight(NO_EVIDENCE_TEXT, False, "no-evidence")

        messages = [
            {"role": "system", "content": SYSTEM_PROMPT},
            # 商品名与查询都来自调用方 ⇒ 一律进 <user_data>（尖括号已转义，塞 </user_data> 也出不去边界）
            {"role": "user", "content": wrap_user_data(f"用户查询：{query}\n候选商品：\n{listing}")},
        ]
        try:
            text = await asyncio.wait_for(self._collect(messages), timeout=self._timeout)
        except asyncio.TimeoutError as e:
            raise InsightUnavailable("timeout") from e
        except InsightUnavailable:
            raise
        except BudgetExceeded:                  # 🔴 钱闸是**策略停**（本次运行到此为止），⛔ 不许被折叠成「模型不可用」
            raise
        except Exception as e:  # noqa: BLE001 —— 429/401/网络/解析都收敛成「模型不可用」这一档
            # 只记类型名：消息里可能带 base_url 或 key 片段
            raise InsightUnavailable(type(e).__name__) from e

        text = text.strip()
        if not text:
            # 🔴 思考型模型 max_tokens 太小会**静默回空 content**（本仓 p10 现证）⇒ 空串当生成失败，
            # 不许拿空字符串冒充「AI 说了话」（那会让前端显示一个空气泡）
            raise InsightUnavailable("empty-generation")
        return Insight(text, True)

    async def _collect(self, messages: list[dict]) -> str:
        pieces: list[str] = []
        async for piece in self._llm.stream_text(messages, max_tokens=self._max_tokens):
            pieces.append(piece)
        record_usage("insight", self._llm)   # M7 成本分账
        return "".join(pieces)


def _has_word_overlap(query: str, hits: list[dict]) -> bool:
    """查询与任一候选商品名之间有 CJK 2-gram 重叠 ⇒ 有据（规则与 A3 政策面**同一份**）。

    ⚠️ 查询里没有中文（bigram 集为空）⇒ 这条规则**判不了**重叠，此时**不据此拦**、照旧按命中条数走：
       否则一句纯英文/纯数字的查询会被静默判成"证据不足" —— 那是把一条语言相关的规则错用成通用闸。
    """
    if not cjk_bigrams(query):
        return True
    return any(has_evidence(query, str(hit.get("name") or "")) for hit in hits if isinstance(hit, dict))


def _listing(hits: list[dict]) -> str:
    """把调用方给的清单折成给模型看的几行；**空清单回空串**（那就是「证据不足」的判据位）。
    逐条截断（name 与 price 各自封顶）+ 条数上限：这段文本是**不可信输入**，长度不封顶等于把 prompt 预算交给调用方。"""
    lines: list[str] = []
    for hit in hits[:MAX_HITS]:
        if not isinstance(hit, dict):
            continue
        name = str(hit.get("name") or "").strip()[:MAX_NAME_CHARS]
        if not name:
            continue
        price = hit.get("price")
        # 批346（E 段复核）：改前 price 原样进 prompt —— 非字符串（dict/list 的 repr）或有界外长串
        # 都能把这一段撑爆。与 name 同口径：先 str 再截断，空值仍不画括号。
        price_text = "" if price in (None, "") else str(price).strip()[:MAX_PRICE_CHARS]
        lines.append(f"- {name}" + (f"（{price_text}）" if price_text else ""))
    return "\n".join(lines)
