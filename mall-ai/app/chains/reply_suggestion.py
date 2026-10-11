"""A5 的第三片（批259）：给一条评价起草**商家回复建议**。

归档 v3.0 计划 `:326/:327` 那格（`POST /comment/reply-suggestion/{id}` + `suggested_reply`）到今天零命中（§8 第 9 行）。
本批按「**只回文本、一个字节都不写库**」的形状交：`suggested_reply` 要落 `pms_comment` 就得加列 = DDL，
而这一格的真实需求是"运营看着别扭、想有句话可改"，起草完当场复制就够了 ⇒ 刻意不落库
（与 A6.2 营销建议同形：`chains/marketing.py:1-4` 那句「只出建议，落库在 Java 侧且要人点确认」是同一个理由）。

三条口径都有机器可验的形状（判据在 `tests/test_reply_suggestion.py`）：
1. 🔴 **不编的具体形式**：草稿里出现的**每一串数字**都必须能在输入（评价正文 + 商品名）里逐字找到。
   订单号、金额、日期、电话全靠数字承载 ⇒ 一条规则同时挡住这四类编造，⛔ 不是"提示模型别编"。
2. 🔴 **不许替商家承诺**：禁词表（退款 / 补偿 / 赔偿 / 保证 / 一定 / 马上发…）命中即整条判不可用。
   理由是这一格的产物会被复制进真实客服对话，一句"我们给您退款"是我们替商家说出去的。
3. **失败一律收敛成"没起草成"**（`ok=False` + reason），⛔ 不许回一句通用客气话顶上去
   —— 那与 `comment_analysis` 的「解析不出 ≠ 中性」同族：把"没做成"包装成"做成了但平庸"。
"""

from __future__ import annotations

import asyncio
import json
import re
from dataclasses import dataclass

from app.cost import BudgetExceeded, record_usage
from app.json_extract import iter_candidates
from app.security.prompt_boundary import wrap_user_data

MAX_CONTENT_CHARS = 500          # 与评价分析同一把尺（prompt 预算是我们出的）
MAX_REPLY_CHARS = 200            # 客服回复是一句话，不是文章：超长本身就是模型在自由发挥
MIN_REPLY_CHARS = 8
#: 承诺类禁词（🔴 白名单式的"能说什么"在这里给不出来，所以用黑名单守"不能说什么"，
#: 并把命中做成可账读数 —— reason 会带出撞了哪个词，运营能看出来是我们的守卫拦的，不是模型坏了）
FORBIDDEN = ("退款", "退钱", "补偿", "赔偿", "包退", "包换", "保证", "一定", "马上发", "立即发",
             "免费重发", "补发", "全额退", "打分", "好评返")
_DIGITS = re.compile(r"\d+(?:\.\d+)?")


class SuggestionUnavailable(RuntimeError):
    """模型侧不可用 / 产物不合规。调用方据此**不回任何草稿文本**。"""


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
    # 🔴 两个上限沿用 `comment_analysis.py:64-73` 那把**一手读数**（4000 tok / 45 s）：
    #    那次现证同一个 prompt 家族会让思考型模型推理 3626~3807 字（≈2000 tokens），
    #    上限给 2000 时 `content=0` 且 completion_tokens 恰好撞满（推理吃光预算 ⇒ 静默回空）。
    #    ⛔ 这里不另拍一个新数 —— 那是把已量过的教训重新赌一遍。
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
        except BudgetExceeded:                  # 🔴 钱闸是**策略停**（本次运行到此为止），⛔ 不许被折叠成「起草不可用」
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
        record_usage("reply_suggestion", self._llm)     # M7 成本分账（⛔ 不注册进 CAPABILITIES 就永远不在账上）
        return "".join(pieces)


def parse_suggestion(raw: str, source_text: str) -> Suggestion:
    """严格解析 + 两条守卫（数字可核、无承诺词）。任何不合格都抛 `SuggestionUnavailable`。"""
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
    # 🔴 不编：草稿里每一串数字都得在输入里找得到（找不到的那一串直接进 reason，便于对账）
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
