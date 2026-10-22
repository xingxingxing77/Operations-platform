"""搜索结果的 AI 洞察：对用户已看到的商品清单生成一句话总结。

三条约束：

1. 独立端点，不并入 `/retrieval/search`：检索链路本身必须零生成调用。
   洞察是一次单独的生成，有自己的 span、超时和降级；洞察失败不影响搜索结果列表。
2. 证据不足不编造：调用方给的商品清单为空时直接返回固定话术，一次 LLM 调用都不发
   （测试据此断言调用数为 0）。
3. 模型任何不可用（429 / 超时 / 5xx / 空内容）都抛 `InsightUnavailable`，
   由调用方翻译成 `200 + X-AI-Fallback: true + 固定话术`，不返回 500。

不要在这里按分数阈值判"证据不足"：RRF 融合分是名次导出的量（`Σ 1/(k+rank)`），不是相似度，
拿它当阈值没有语义；真要做需要检索层先带回 kNN/BM25 原始分，还得有可标定的语料。

实际采用的证据规则与 FAQ 政策面同源（复用 `app/tools/faq_tools.py` 的 `has_evidence` / `cjk_bigrams`，
不抄第二份）：查询的任一 CJK 2-gram 出现在任一候选商品名里才算有据。
命中不为 0 但查询与候选名毫无字面重叠时，模型只能凭常识编造，同样判证据不足。
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass

from app.cost import BudgetExceeded, record_usage
from app.security.prompt_boundary import wrap_user_data
from app.tools.faq_tools import cjk_bigrams, has_evidence

#: 命中 0 条时的固定话术（此时不生成推荐理由）。
NO_EVIDENCE_TEXT = "没有找到匹配的商品，换个说法或放宽条件再试试。"
#: 模型不可用时的固定话术（前端按 `generated=false + reason` 决定要不要显示降级标识）。
FALLBACK_TEXT = "AI 洞察现在不可用，先看下面的搜索结果。"

MAX_HITS = 10
MAX_NAME_CHARS = 100
#: price 同样是调用方传入的不可信字段，与 name 一样封顶长度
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
    # max_tokens 默认 800 有实测依据：200 那一档在真实商品清单上会被 `step-3.5-flash` 的
    # 推理 token 吃光，静默返回空 content，被判成生成失败（日志里的 `洞察生成不可用：empty-generation`
    # 就是这种）。它是上限不是花销：只对实际生成的 token 计费，调大只是把"静默回空"换成"说得长一点"。
    def __init__(self, llm: object, *, max_tokens: int = 800, timeout_seconds: float = 8.0) -> None:
        self._llm = llm
        self._max_tokens = max_tokens
        self._timeout = timeout_seconds

    async def write(self, query: str, hits: list[dict]) -> Insight:
        """`hits` 是调用方已经拿到并展示给用户的那批结果（`[{name, price?}]`），这里不再检索一次：
        一是省一次 embedding + ES 查询，二是洞察描述的就是用户屏幕上那份清单。"""
        listing = _listing(hits)
        if not listing:
            # 这一支必须一次 LLM 调用都不发（测试用"调用计数 = 0"来断言）。
            return Insight(NO_EVIDENCE_TEXT, False, "no-evidence")
        if not _has_word_overlap(query, hits):
            # 命中条数不为 0 也可能证据不足：查询与候选商品名之间没有词面重叠。
            # 与上面同一支处理（同一个 reason、同一句固定话术），对用户而言是同一件事：说不出有据的话。
            return Insight(NO_EVIDENCE_TEXT, False, "no-evidence")

        messages = [
            {"role": "system", "content": SYSTEM_PROMPT},
            # 商品名与查询都来自调用方，一律包进 <user_data>（尖括号已转义，塞 </user_data> 也出不去边界）
            {"role": "user", "content": wrap_user_data(f"用户查询：{query}\n候选商品：\n{listing}")},
        ]
        try:
            text = await asyncio.wait_for(self._collect(messages), timeout=self._timeout)
        except asyncio.TimeoutError as e:
            raise InsightUnavailable("timeout") from e
        except InsightUnavailable:
            raise
        except BudgetExceeded:                  # 预算越线是策略性停止（本次运行到此为止），不能被折叠成"模型不可用"
            raise
        except Exception as e:  # noqa: BLE001 —— 429/401/网络/解析等异常都收敛成"模型不可用"这一档
            # 只记类型名：异常消息里可能带 base_url 或密钥片段
            raise InsightUnavailable(type(e).__name__) from e

        text = text.strip()
        if not text:
            # 思考型模型在 max_tokens 太小时会静默返回空 content，空串按生成失败处理；
            # 拿空字符串冒充"AI 说了话"会让前端显示一个空气泡。
            raise InsightUnavailable("empty-generation")
        return Insight(text, True)

    async def _collect(self, messages: list[dict]) -> str:
        pieces: list[str] = []
        async for piece in self._llm.stream_text(messages, max_tokens=self._max_tokens):
            pieces.append(piece)
        record_usage("insight", self._llm)   # 按能力记成本
        return "".join(pieces)


def _has_word_overlap(query: str, hits: list[dict]) -> bool:
    """查询与任一候选商品名之间有 CJK 2-gram 重叠即视为有据；规则与 FAQ 政策面同源。

    查询里没有中文（bigram 集为空）时这条规则判不了重叠，此时不据此拦截，照旧按命中条数走：
    否则一句纯英文或纯数字的查询会被静默判成"证据不足"——那是把一条语言相关的规则错用成通用拦截。
    """
    if not cjk_bigrams(query):
        return True
    return any(has_evidence(query, str(hit.get("name") or "")) for hit in hits if isinstance(hit, dict))


def _listing(hits: list[dict]) -> str:
    """把调用方给的清单折成给模型看的几行；空清单返回空串（空串即"证据不足"的信号）。
    逐条截断（name 与 price 各自封顶）并限制条数：这段文本来自不可信输入，
    长度不封顶等于把 prompt 预算交给调用方决定。"""
    lines: list[str] = []
    for hit in hits[:MAX_HITS]:
        if not isinstance(hit, dict):
            continue
        name = str(hit.get("name") or "").strip()[:MAX_NAME_CHARS]
        if not name:
            continue
        price = hit.get("price")
        # price 可能是非字符串（dict/list 的 repr）或超长字符串，都能把这一段撑爆。
        # 与 name 同样处理：先转字符串再截断，空值不画括号。
        price_text = "" if price in (None, "") else str(price).strip()[:MAX_PRICE_CHARS]
        lines.append(f"- {name}" + (f"（{price_text}）" if price_text else ""))
    return "\n".join(lines)
