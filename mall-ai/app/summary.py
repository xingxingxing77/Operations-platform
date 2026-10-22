"""商品评价摘要生成。

只依据调用方传入的聚合维度统计生成一句摘要，不接收评价原文：
请求结构里没有评价正文、会员昵称、手机号等字段（extra="ignore" 会丢弃调用方多塞的字段），
敏感信息在结构上就拿不到，而不是靠约定不传。

规则：
1. analyzedCount 低于门槛（DEFAULT_MIN_COMMENTS，默认 3）时返回 data:null 和
   reason=insufficient-evidence，且不调用模型；聚合行全部不合规时返回 reason=no-aspects。
   这两档是按设计不出话，与模型故障不同。
2. basedOn 回显调用方给出的条数。mall-ai 不直连数据库，条数以调用方为准，
   这里不自己另算一套，避免同一指标出现两个来源。
3. 缓存复用进程内的 QueryCache（见 app/retrieval/cache.py），没有按 Redis 方案
   （键 ai:summary:{productId}）实现：mall-ai 没有 Redis 客户端，不为此单独引入依赖；
   数据在数据库表里，缓存丢了可以重建。
4. 接口是 POST /analysis/summary，走内部凭据鉴权，调用方是服务端；
   没有面向 C 端的网关路由，如需 C 端使用要另加网关与 portal 透传。

max_tokens 缺省 800 来自实测：思考型模型在较小的 token 预算下，输出会被推理阶段吃光，
表现为 content 静默回空串，因此空串一律按生成失败处理。
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
from typing import Any

from app.cost import BudgetExceeded, record_usage
from app.security.prompt_boundary import wrap_user_data

#: 摘要一句话的字数上限。这是给模型的指令，不是截断保证，最终以模型输出为准；
#: 测试只要求非空且不超过可预期的量级，不逐字钉死（逐字断言会随模型输出漂移）。
SUMMARY_MAX_CHARS = 120
#: pros/cons 各最多取几条。
FACET_MAX = 5
#: 进 prompt 的 aspect 行数上限：输入来自调用方、不可信，长度必须由我方控制。
ROWS_MAX = 20
#: 判定「评价不足、不生成摘要」的条数门槛。
DEFAULT_MIN_COMMENTS = 3

#: reason 的取值：下面两档是「按设计不生成」，另有「模型不可用」一档。
#: 前两档不带 X-AI-Fallback 响应头——那不是下游故障，而是我方决定不出话。
REASON_INSUFFICIENT = "insufficient-evidence"
REASON_NO_ASPECTS = "no-aspects"

SENTIMENTS = ("positive", "neutral", "negative")

SYSTEM_PROMPT = (
    "你是商城商品评价的摘要助手。只依据 <user_data> 里给出的**该商品评价的聚合维度统计**，"
    f"用一句不超过 {SUMMARY_MAX_CHARS} 字的中文说清买过的人主要夸什么、主要吐槽什么。"
    "⛔ 不许出现统计里没有的维度、参数、价格、销量或使用时长；"
    "⛔ 不许编造具体评论原文或用户身份；统计不足以支撑结论时，直接说明信息不足。"
)


class SummaryUnavailable(RuntimeError):
    """生成侧失败。调用方把它翻成 HTTP 200 + X-AI-Fallback: true + data:null，而不是 5xx。"""


@dataclass(frozen=True)
class Summary:
    """data 为 None 时 reason 必填；generated=True 只在模型确实产出摘要时为真。"""

    data: dict[str, Any] | None
    reason: str | None = None
    generated: bool = False


class ProductSummaryWriter:
    def __init__(self, llm: object, *, max_tokens: int = 800, timeout_seconds: float = 8.0,
                 min_comments: int = DEFAULT_MIN_COMMENTS) -> None:
        self._llm = llm
        self._max_tokens = max_tokens
        self._timeout = timeout_seconds
        self._min_comments = min_comments

    async def summarize(self, product_id: int, product_name: str, rows: list[dict],
                        analyzed_count: int) -> Summary:
        """rows 是调用方给出的聚合结果（[{aspect, positiveCount, negativeCount}]），不是评价原文。"""
        # 条数不够时直接返回，一次模型调用都不发（测试断言 llm.calls == []）。
        if analyzed_count < self._min_comments:
            return Summary(None, REASON_INSUFFICIENT)
        facts = _facts(rows)
        if not facts:
            return Summary(None, REASON_NO_ASPECTS)

        pros, cons, sentiment = _derive(facts)
        try:
            text = await asyncio.wait_for(self._collect(product_id, product_name, facts), timeout=self._timeout)
        except asyncio.TimeoutError as e:
            raise SummaryUnavailable("timeout") from e
        except SummaryUnavailable:
            raise
        except BudgetExceeded:                  # 预算闸是策略性停止（本次运行到此为止），不能折叠成「模型不可用」
            raise
        except Exception as e:  # noqa: BLE001 —— 429/401/网络/解析失败都收敛为「模型不可用」这一档
            # 只记类型名：异常消息里可能带 base_url 或密钥片段
            raise SummaryUnavailable(type(e).__name__) from e
        if not text:
            raise SummaryUnavailable("empty-generation")

        return Summary({
            "productId": product_id,
            "summary": text,
            "pros": pros,
            "cons": cons,
            "sentiment": sentiment,
            "basedOn": analyzed_count,          # 回显调用方给出的条数，不自己另算
            "facetSource": "pms_comment_ai_aspect",   # 标明依据的聚合表，便于运维对账
        }, generated=True)

    async def _collect(self, product_id: int, product_name: str, facts: list[dict]) -> str:
        listing = "\n".join(f"- {row['aspect']}：好评 {row['positiveCount']} 条 / 差评 {row['negativeCount']} 条"
                            for row in facts)
        messages = [
            {"role": "system", "content": SYSTEM_PROMPT},
            # 商品名来自调用方，属于不可信输入，包进 <user_data>（尖括号已转义，注入 </user_data> 也越不出边界）
            {"role": "user", "content": wrap_user_data(
                f"商品：{product_name or '（未提供商品名）'}（product_id={product_id}）\n"
                f"该商品评价的聚合维度统计：\n{listing}")},
        ]
        pieces: list[str] = []
        async for piece in self._llm.stream_text(messages, max_tokens=self._max_tokens):
            pieces.append(piece)
        record_usage("summary", self._llm)      # 按能力名 "summary" 记账成本（该名称已在 CAPABILITIES 中）
        return "".join(pieces).strip()


def _facts(rows: list[dict]) -> list[dict]:
    """把调用方传入的行清洗成有界、去重、计数非负的清单；全部不合规时返回空列表，
    此时不生成摘要。

    逐行截断并限制行数：这段文本是不可信输入，长度不封顶等于把 prompt 预算交给调用方。
    计数用 int() 转换并夹到 >= 0：负数会把 _derive 的好坏判定翻转，那是资损级错误。
    """
    out: list[dict] = []
    seen: set[str] = set()
    for row in rows[:ROWS_MAX]:
        if not isinstance(row, dict):
            continue
        aspect = str(row.get("aspect") or "").strip()[:40]
        if not aspect or aspect in seen:
            continue
        seen.add(aspect)
        out.append({"aspect": aspect,
                    "positiveCount": _non_negative_int(row.get("positiveCount")),
                    "negativeCount": _non_negative_int(row.get("negativeCount"))})
    return out


def _derive(facts: list[dict]) -> tuple[list[str], list[str], str]:
    """pros/cons/sentiment 由聚合计数计算得出，不来自模型输出（模型只负责那一句摘要）。

    这样 pros/cons 里出现的维度必然来自聚合表给过的 aspect，模型输出再发散也带不出新维度。
    """
    pros = [r["aspect"] for r in sorted(facts, key=lambda x: (-x["positiveCount"], x["aspect"]))
            if r["positiveCount"] > 0 and r["positiveCount"] >= r["negativeCount"]][:FACET_MAX]
    cons = [r["aspect"] for r in sorted(facts, key=lambda x: (-x["negativeCount"], x["aspect"]))
            if r["negativeCount"] > 0 and r["negativeCount"] > r["positiveCount"]][:FACET_MAX]
    pos = sum(r["positiveCount"] for r in facts)
    neg = sum(r["negativeCount"] for r in facts)
    sentiment = "positive" if pos > neg else ("negative" if neg > pos else "neutral")
    return pros, cons, sentiment


def _non_negative_int(value: object) -> int:
    try:
        n = int(value)  # type: ignore[arg-type]
    except (TypeError, ValueError):
        return 0
    return n if n > 0 else 0
