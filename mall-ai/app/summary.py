"""A5「摘要」第二片：商品维度的**评价摘要**（`plan/04b` 草案的落码，批169）。

🔴 三条口径钉在这里，每条都有机器可验的形状（判据在 `tests/test_summary.py`）：

1. **只吃聚合结果，⛔ 不吃评价原文**（草案 §4「只吃聚合后的 aspect 短语」）。
   请求体里**没有**放评价正文/会员昵称/手机号的字段（`extra="ignore"` ⇒ 调用方多塞的字段一律丢掉），
   所以「脱敏」不是靠纪律，而是**结构上拿不到**（判据⑤ 就是拿一个塞了标记串的调用去咬这个形状）。
2. **条数不够就不编**（草案 §2 的 `N`，本批拍定 **3**）：`analyzedCount < N` ⇒ `data:null` +
   `reason=insufficient-evidence`，且**一次 LLM 都不发** —— 这是这条红线唯一能被机器咬住的形状
   （与 FA3 洞察的 `no-evidence` 同一套路：断调用计数 = 0，⛔ 不是断文案）。
3. **`basedOn` 是回显，⛔ 不是估算**：调用方说参与聚合的是几条，就回几条。
   mall-ai 这边**没有库**（本仓 mall-ai 从不直连 MySQL），条数的真相归调用方；
   这条写死是为了防止以后有人在摘要里"顺手"改成自己数的数（那会让 `basedOn` 变成第二个口径）。

🟠 **两处与草案的偏差（刻意，写在这里而不是假装按草案做了）**：
- 草案 §4 说缓存落 Redis（键 `ai:summary:{productId}`）。🔴 但 `mall-ai` **没有 Redis 客户端**
  （`.venv` 里 `redis` 包 0 命中；既有同类件 `app/retrieval/cache.py` 用的是**进程内 TTL**，
  它的模块注释还明写了「⛔ 不引 Redis 依赖：D43 的口径是表是真相、缓存可丢」）。
  ⇒ 本批照**既有 `QueryCache`** 做（同 `faq_rows(ttl_seconds=300)` 那一族），⛔ 不为这一件新增运行时依赖。
- 草案 §3 建议路径 `GET /ai/summary/{productId}`。本批定 **`POST /analysis/summary`**（内部凭据门），
  理由与 `/analysis/comment` 完全同形：调用方是服务端（A4 导购 / 运营巡检），聚合结果**在请求体里**，
  GET 塞不下；⛔ 不给 C 端直挂（要 C 端得再加网关路由与 portal 透传，那是另一批、且消费点归各前端仓）。

🔴 `max_tokens` 缺省 800 不是拍的：A5 第一片的现证是「思考型模型 200/800 那一档会被推理吃光 ⇒
**静默回空 content**」（`docs/api/ai.md` §10 那条 750 tokens 的读数）⇒ 空串一律当生成失败处理，
⛔ 不许拿空字符串冒充「模型说了话」。
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
from typing import Any

from app.cost import BudgetExceeded, record_usage
from app.security.prompt_boundary import wrap_user_data

#: 摘要一句话的上限（草案 §3）。⚠️ 这是**给模型的指令**，不是截断保证；对外面以模型输出为准，
#: 测试钉的是「不为空、不超一个可预期的量级」，不钉逐字数（逐字钉会随模型漂移）。
SUMMARY_MAX_CHARS = 120
#: pros/cons 各取几条（草案 §3「各 ≤5」）。
FACET_MAX = 5
#: 进 prompt 的 aspect 行数上限：不可信输入，长度必须我方说了算（与洞察的 MAX_HITS 同一分寸）。
ROWS_MAX = 20
#: 「评价不足」门槛（草案 §7③，本批拍定 3）。
DEFAULT_MIN_COMMENTS = 3

#: `reason` 的三个取值：两档「按设计不生成」+ 一档「模型不可用」。前两档**不带** `X-AI-Fallback`
#: （与洞察同形：那不是下游坏了，是我们决定不出话）。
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
    """生成这一侧的失败。调用方翻成 200 + `X-AI-Fallback: true` + `data:null`，不是 5xx。"""


@dataclass(frozen=True)
class Summary:
    """`data is None` 时 `reason` 必填；`generated=True` 只在模型真出了一句话时为真。"""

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
        """`rows` 是调用方给的**聚合结果**（`[{aspect, positiveCount, negativeCount}]`），⛔ 不是评价原文。"""
        # 🔴 判据① 的阳性对照位：条数不够 ⇒ 一次都不发（测试断 llm.calls == []）。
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
        except BudgetExceeded:                  # 🔴 钱闸是**策略停**（本次运行到此为止），⛔ 不许被折叠成「模型不可用」
            raise
        except Exception as e:  # noqa: BLE001 —— 429/401/网络/解析都收敛成「模型不可用」这一档
            # 只记类型名：消息里可能带 base_url 或 key 片段
            raise SummaryUnavailable(type(e).__name__) from e
        if not text:
            raise SummaryUnavailable("empty-generation")

        return Summary({
            "productId": product_id,
            "summary": text,
            "pros": pros,
            "cons": cons,
            "sentiment": sentiment,
            "basedOn": analyzed_count,          # 🔴 回显调用方给的条数，⛔ 不自己另算一套
            "facetSource": "pms_comment_ai_aspect",   # 依据是哪张聚合表，运维对账要用
        }, generated=True)

    async def _collect(self, product_id: int, product_name: str, facts: list[dict]) -> str:
        listing = "\n".join(f"- {row['aspect']}：好评 {row['positiveCount']} 条 / 差评 {row['negativeCount']} 条"
                            for row in facts)
        messages = [
            {"role": "system", "content": SYSTEM_PROMPT},
            # 商品名来自调用方 ⇒ 进 <user_data>（尖括号已转义，塞 </user_data> 也出不去边界）
            {"role": "user", "content": wrap_user_data(
                f"商品：{product_name or '（未提供商品名）'}（product_id={product_id}）\n"
                f"该商品评价的聚合维度统计：\n{listing}")},
        ]
        pieces: list[str] = []
        async for piece in self._llm.stream_text(messages, max_tokens=self._max_tokens):
            pieces.append(piece)
        record_usage("summary", self._llm)      # M7 成本分账（能力名 "summary" 已进 CAPABILITIES）
        return "".join(pieces).strip()


def _facts(rows: list[dict]) -> list[dict]:
    """把调用方给的行折成**有界、去重、计数非负**的清单；一行都不合规 ⇒ 回空（那就是「不出话」的判据位）。

    ⚠️ 逐行截断 + 条数上限：这段文本是不可信输入，长度不封顶等于把 prompt 预算交给调用方。
    计数走 `int()` 且夹到 `>= 0`：负数会把 `_derive` 的好坏判定翻过来（那是资损级别的错，不是显示级别的）。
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
    """pros/cons/sentiment **算出来**的，⛔ 不是模型说的（模型只负责那一句人话）。

    好处：判据① 的「有据」是结构性的 —— pros/cons 里出现的维度必然是聚合表给过的那几个，
    模型再怎么飘也带不出新维度。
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
