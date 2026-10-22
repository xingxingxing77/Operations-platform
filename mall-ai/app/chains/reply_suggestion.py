"""给一条商品评价起草商家回复建议。

只返回文本，不写任何数据库字段：草稿要落 `pms_comment` 就得加列，而这一功能的真实需求
是"运营看着别扭、想有句话可改"，起草完当场复制就够了。与营销建议链（`chains/marketing.py`）
同样的形状：只出建议，是否落库由 Java 侧人工确认决定。

三条守卫都有机器可验的实现（测试见 `tests/test_reply_suggestion.py`）：
1. 不编造的具体形式：草稿里出现的每一串数字都必须能在输入（评价正文 + 商品名）里逐字找到。
   订单号、金额、日期、电话全靠数字承载，一条规则同时挡住这四类编造，而不是只提示模型别编。
2. 不许替商家承诺：禁词表（退款 / 补偿 / 赔偿 / 保证 / 一定 / 马上发…）命中即整条判不可用。
   理由是草稿会被复制进真实客服对话，一句"我们给您退款"是我们替商家说出去的。
3. 失败一律收敛成"没起草成"（`ok=False` + reason），不许回一句通用客气话顶上去——
   那是把"没做成"包装成"做成了但平庸"，与评价分析里"解析不出不等于中性"是同一条纪律。
"""

from __future__ import annotations

import asyncio
import json
import re
from dataclasses import dataclass

from app.cost import BudgetExceeded, record_usage
from app.json_extract import iter_candidates
from app.security.prompt_boundary import wrap_user_data

MAX_CONTENT_CHARS = 500          # 输入截断上限，与评价分析一致（prompt 预算由我们控制）
MAX_REPLY_CHARS = 200            # 客服回复是一句话，不是文章：超长本身就是模型在自由发挥
MIN_REPLY_CHARS = 8
#: 承诺类禁词。"能说什么"的白名单在这里给不出来，所以用黑名单守"不能说什么"，
#: 并把命中写进 reason——运营能看出是守卫拦的，而不是模型坏了。
FORBIDDEN = ("退款", "退钱", "补偿", "赔偿", "包退", "包换", "保证", "一定", "马上发", "立即发",
             "免费重发", "补发", "全额退", "打分", "好评返")
_DIGITS = re.compile(r"\d+(?:\.\d+)?")


class SuggestionUnavailable(RuntimeError):
    """模型侧不可用或产物不合规；调用方据此不返回任何草稿文本。"""


@dataclass(frozen=True)
class Suggestion:
    ok: bool
    text: str = ""
    reason: str | None = None


SYSTEM_PROMPT = (
    "你是电商商家的客服回复起草器。依据 <user_data> 里的评价正文与商品名，写一句**商家可以直接改成自己口吻**的回复草稿，"
    '输出一个 JSON 对象：{"reply":"草稿文本"}。\n'
    f"⛔ 草稿里不许出现评价正文与商品名里没有的**任何数字**（订单号、金额、日期、电话都不许自己造）。\n"
    f"⛔ 不许替商家做任何承诺，这些词一个都不能出现：{'、'.join(FORBIDDEN)}。"
    "运费问题可以说「已反馈给店铺核实」，⛔ 不许说「给您退运费」。\n"
    f"草稿不超过 {MAX_REPLY_CHARS} 字，中文，只回一句：先谢评价、再回应里头的具体问题（如果有）。"
    "评价里骂人或与商品无关时，回一句礼貌但不认错的短句。\n"
    "只输出 JSON，不要解释、不要 markdown 代码块。"
)


class ReplySuggester:
    # token 与超时上限（4000 / 45s）沿用评价分析（app/analysis/comment_analysis.py）验证过的取值：
    # 同一类 prompt 会让思考型模型先推理 3600 字以上（约 2000 tokens），上限给 2000 时
    # 可见正文为空、completion_tokens 恰好撞满上限（推理吃光预算，静默回空）。不另拍新数字。
    def __init__(self, llm: object, *, max_tokens: int = 4000, timeout_seconds: float = 45.0) -> None:
        self._llm = llm
        self._max_tokens = max_tokens
        self._timeout = timeout_seconds

    async def draft(self, content: str, product_name: str = "") -> Suggestion:
        text = content.strip()[:MAX_CONTENT_CHARS]
        if not text:
            return Suggestion(ok=False, reason="empty-content")
        source = f"{product_name}\n{text}" if product_name else text
        messages = [
            {"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": wrap_user_data(
                f"商品：{product_name}\n评价正文：{text}" if product_name else f"评价正文：{text}")},
        ]
        try:
            raw = await asyncio.wait_for(self._collect(messages), timeout=self._timeout)
        except asyncio.TimeoutError as e:
            raise SuggestionUnavailable("timeout") from e
        except BudgetExceeded:                  # 预算超限是策略性停止（本次运行到此为止），不能被折叠成「起草不可用」
            raise
        except Exception as e:  # noqa: BLE001 429/网络/鉴权一律收敛成「起草不可用」
            raise SuggestionUnavailable(type(e).__name__) from e
        if not raw.strip():
            raise SuggestionUnavailable("empty-generation")
        return parse_suggestion(raw, source)

    async def _collect(self, messages: list[dict]) -> str:
        pieces: list[str] = []
        async for piece in self._llm.stream_text(messages, max_tokens=self._max_tokens):
            pieces.append(piece)
        record_usage("reply_suggestion", self._llm)     # 按能力记账；能力名不在 cost.CAPABILITIES 里就永远不会上账
        return "".join(pieces)


def parse_suggestion(raw: str, source_text: str) -> Suggestion:
    """严格解析模型输出，并过两条守卫（数字可核、无承诺词）；任何不合格都抛 `SuggestionUnavailable`。"""
    payload = _extract_json(raw)
    reply = str(payload.get("reply") or "").strip()
    if not reply:
        raise SuggestionUnavailable("no-reply-field")
    if len(reply) < MIN_REPLY_CHARS:
        raise SuggestionUnavailable("too-short")
    if len(reply) > MAX_REPLY_CHARS:
        raise SuggestionUnavailable("too-long")
    for word in FORBIDDEN:
        if word in reply:
            raise SuggestionUnavailable(f"forbidden-promise:{word}")
    # 不编造：草稿里每一串数字都必须在输入里出现；找不到的那串写进 reason，方便排查
    for digits in _DIGITS.findall(reply):
        if digits not in source_text:
            raise SuggestionUnavailable(f"invented-number:{digits[:16]}")
    return Suggestion(ok=True, text=reply)


def _extract_json(raw: str) -> dict[str, object]:
    candidate = next(iter_candidates(raw), None)
    if candidate is None:
        raise SuggestionUnavailable("no-json" if "{" not in raw else "unbalanced-json")
    try:
        payload = json.loads(candidate)
    except json.JSONDecodeError as e:
        raise SuggestionUnavailable(f"bad-json:{e.msg[:24]}") from e
    if not isinstance(payload, dict):
        raise SuggestionUnavailable("json-not-object")
    return payload
