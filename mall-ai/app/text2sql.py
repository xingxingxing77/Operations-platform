"""A6.1 Text-to-SQL 的 **规划半件**：自然语言 → 结构化查询对象。

🔴 本模块只有一条核心口径，但它决定整条链的安全形状：

    **LLM 只许产出「结构化查询对象」，⛔ 永不产出 SQL 文本。**

对象在本地先过 pydantic **形状**校验，不合格**根本不发往 Java**（`tests/test_text2sql.py` 里
那条「畸形对象 ⇒ Java 侧零新增」的判据测的就是它）。

⛔ **本文件不参与「白名单拒/放」的裁决**：视图/列/运算符的白名单是 Java 侧
`AiQueryGate` 的单一真源。这里的 `VIEWS` 只是**提示词副本** —— 让模型知道能查什么；
真写错的风险方向是安全的（模型提到 Java 白名单外的列 ⇒ 被闸门①拒，不是漏出去）。
"""

from __future__ import annotations

import asyncio
import json
import logging
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, ValidationError, model_validator

from app.cost import BudgetExceeded, record_usage
from app.json_extract import iter_candidates
from app.security.prompt_boundary import wrap_user_data

#: 可查视图与它们的暴露列（🔴 Java 侧 `AiQueryGate.VIEW_COLUMNS` 的提示词副本，见模块注释）。
VIEWS: dict[str, tuple[str, ...]] = {
    'v_ai_product_overview': ('product_id', 'product_name', 'sub_title', 'price',
                              'promotion_price', 'stock', 'sale', 'publish_status'),
    'v_ai_comment_aspect': ('product_id', 'aspect', 'positive_count', 'negative_count',
                            'sample_count', 'update_time'),
}

#: 运算符封闭枚举（与 Java 侧 `AiQueryGate.OPS` 同集）。
OPS: tuple[str, ...] = ('eq', 'ne', 'lt', 'le', 'gt', 'ge', 'like', 'in')

MAX_QUESTION_CHARS = 200
#: 单发上限。**2026-10-12 批314·TB2 定 8000**（沿革：1200 → 200000（收尾轮用户令 B5）→ **8000**）。
#: 为什么收回：200k 等于**撤掉"防跑飞"那道闸**（单发最坏 ≈0.42 元），而它当初要治的「空正文」
#: **不是预算问题** —— TB1 观测位现证：1200 档那两发空正文都是 `finish_reason=length` + `completion_tokens`
#: 恰等于上限（推理吃光预算），而 200k 档 96 发 0 空（04:0x 那枪的 5/32 不复现）；且空正文**已由重试治了**
#: （12~16% → 2.9%，收尾轮）⇒ 上限的职责回到"控制最坏情况成本"（8000 最坏 ≈0.017 元/发）。
#: ⚠️ 已实测服务端**接受** 8000（单发真调用 HTTP 200，`evals/tb1_raw_stream_summary.json` 同族探针）。
#: ⚠️ 这是上限不是账单：花多少仍由模型实际产出的 token 决定；终值由 TB4 四档对照（1200/4000/8000/12000）复核。
DEFAULT_MAX_TOKENS = 8_000
DEFAULT_TIMEOUT_SECONDS = 30.0

#: 形状不合格时最多再发几轮（含**回灌校验消息**的那一轮）。取 1 不是"先给一发试试"：
#: 这条链上模型唯一要产的就是一个 JSON 对象，失败几乎都是"少个键 / 值类型不对"，
#: 把校验器那一句话告诉它一次就够；再多就是拿钱买随机性。
MAX_SHAPE_REPAIRS = 1
#: 回灌时把模型上一次输出原样带回去的长度上限 —— 思考型模型的推理可能几千字，不截断等于
#: 每修一次就把上下文翻一倍。
_MAX_ECHO_CHARS = 2000
#: 修复指令。🔴 只给**校验器那句话**（哪个字段、允许什么），⛔ 不给堆栈、⛔ 不说"请重试"这种空话 ——
#: 模型要的是"改哪儿"。
REPAIR_TEMPLATE = ("你上一次的输出没有通过校验：{error}\n"
                   "请重新输出**一个** JSON 查询对象，只改被指出的地方，仍然只输出 JSON。")

LOGGER = logging.getLogger("mall-ai.text2sql")


class QueryFilter(BaseModel):
    model_config = ConfigDict(extra='forbid')

    col: str = Field(min_length=1, max_length=64)
    op: Literal['eq', 'ne', 'lt', 'le', 'gt', 'ge', 'like', 'in']
    value: str | int | float | bool | list[str] | list[int]

    @model_validator(mode='after')
    def _in_takes_list(self) -> 'QueryFilter':
        # op=in 的 value 必须是**非空数组**；其余运算符必须是标量。
        # 与 Java 侧同一条口径（那里是 `f.getValue() instanceof List`）。
        if self.op == 'in':
            if not isinstance(self.value, list) or not self.value:
                raise ValueError('op=in 的 value 必须是非空数组')
        elif isinstance(self.value, list):
            raise ValueError(f'op={self.op} 的 value 必须是标量')
        return self


class QueryOrderBy(BaseModel):
    model_config = ConfigDict(extra='forbid')

    col: str = Field(min_length=1, max_length=64)
    dir: Literal['asc', 'desc']


class QueryObject(BaseModel):
    """交给 Java 侧执行的查询对象；序列化时用 `model_dump(by_alias=True)` 走 camelCase。"""

    model_config = ConfigDict(extra='forbid', populate_by_name=True)

    view: str = Field(min_length=1, max_length=64)
    columns: list[str] = Field(min_length=1, max_length=20)
    filters: list[QueryFilter] = Field(default_factory=list, max_length=8)
    order_by: list[QueryOrderBy] = Field(default_factory=list, alias='orderBy', max_length=3)
    # 🔴 只保底 1，**上界不在这里**：200 是 Java 侧闸门③的事，放两份必然漂。
    limit: int = Field(ge=1)


class QueryShapeInvalid(RuntimeError):
    """模型产出不合形状（解析不出 / 字段非法）⇒ 本模块就地拦下，⛔ 不发往 Java。"""


class PlannerUnavailable(RuntimeError):
    """模型这一侧不可用（429/超时/网络/空产出）。"""


SYSTEM_PROMPT = (
    "你是电商数据查询规划器。把用户的问题翻译成**一个 JSON 查询对象**，⛔ 绝不输出 SQL。\n"
    "对象形状：\n"
    '{"view":"<下面列表里的一个视图>","columns":["<该视图暴露的列>"],'
    '"filters":[{"col":"<列>","op":"eq|ne|lt|le|gt|ge|like|in","value":<标量；op=in 时为数组>}],'
    '"orderBy":[{"col":"<列>","dir":"asc|desc"}],"limit":<1~200 的整数>}\n'
    "可查视图与它的列：\n"
    + "\n".join(f"- {name}: {', '.join(cols)}" for name, cols in VIEWS.items())
    + "\n⛔ 只能用上面列出的视图与列；⛔ 不许写 SQL、不许写表达式、不许嵌套。"
      "信息不足时给一个最保守的查询（列取 product_id，limit 取 10）。"
      "只输出 JSON，不要解释、不要 markdown 代码块。"
)


def _json_candidates(raw: str) -> list[str]:
    """候选：围栏里的排第一，其后是正文里逐个配对的 `{...}`。

    🔴 批184/185 曾各自手搓这个扫描（贪婪版会把推理里的花括号与真对象连成一段）；
    批186 收进 `app.json_extract` 一处并做对（**认字符串字面量** —— 字符串里落单的 `{`/`}` 不再带偏计数）。
    """
    return list(iter_candidates(raw))


def _shape_message(e: ValidationError) -> str:
    """把 pydantic 的校验失败压成**一行、逐字段**的修复指令（上限 200 字）。

    🔴 为什么不沿用 `str(e).splitlines()[0]`：那一行只有**条数**（`2 validation errors for QueryObject`），
    拿到它只知道"错了"，不知道**改哪个字段** —— 而修复轮回灌的正是这句话，回灌一句没说改哪儿的
    话就等于盲重发。逐字段那句在 `e.errors()` 里，取前 4 条、字段名用点号连起来。
    """
    parts: list[str] = []
    for err in e.errors()[:4]:
        loc = ".".join(str(x) for x in err.get("loc") or ()) or "(root)"
        parts.append(f"{loc}: {err.get('msg', '')}")
    return ("; ".join(parts) or str(e))[:200]


def parse_query_object(raw: str) -> QueryObject:
    """把模型输出严格解析成 `QueryObject`；任何不合规都抛 `QueryShapeInvalid`。

    逐个「配对对象」候选试 shape 校验、**取第一个通过的**（思考型模型常在真答复前先复述格式/加散文）。
    ⛔ 不放宽 `QueryObject` 的任何校验，也⛔ 不在候选里挑"半对的"。
    """
    last: QueryShapeInvalid | None = None
    seen = False
    for cand in _json_candidates(raw):
        seen = True
        try:
            payload = json.loads(cand)
        except json.JSONDecodeError as e:
            last = QueryShapeInvalid(f'bad-json:{e.msg}')
            continue
        if not isinstance(payload, dict):
            last = QueryShapeInvalid('not-an-object')
            continue
        try:
            return QueryObject.model_validate(payload)
        except ValidationError as e:
            last = QueryShapeInvalid(_shape_message(e))
    if not seen:
        raise QueryShapeInvalid('no-json-object')
    raise last if last is not None else QueryShapeInvalid('no-json-object')


class Text2SqlPlanner:
    """把自然语言规划成查询对象。一次生成 + **至多一轮**形状修复，失败一律收敛成"规划不出"。

    🔴 为什么要修复轮（旧形状是**一发定生死**）：`parse_query_object` 抛出的那句话（`QueryObject`
    的 pydantic 校验文案）本身就是**可执行的修复指令** —— "columns 至少 1 项"、"op=in 的 value
    必须是非空数组"。模型看不到它就只能靠重发碰运气；看到了就有据可改。
    ⚠️ 边界：修复轮**只修形状**，⛔ 不碰"视图/列是否在白名单"（那是 Java 侧闸门的事）——
    所以"畸形对象根本不发往 Java"这条不变量在修复轮里同样成立：两轮都不合格 ⇒ 抛出去，一个包都没发。
    """

    def __init__(self, llm: object, *, max_tokens: int = DEFAULT_MAX_TOKENS,
                 timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 max_shape_repairs: int = MAX_SHAPE_REPAIRS) -> None:
        self._llm = llm
        self._max_tokens = max_tokens
        self._timeout = timeout_seconds
        self._max_shape_repairs = max(0, max_shape_repairs)

    async def plan(self, question: str) -> QueryObject:
        text = (question or '').strip()[:MAX_QUESTION_CHARS]
        if not text:
            raise QueryShapeInvalid('empty-question')
        messages = [
            {"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": wrap_user_data(text)},
        ]
        last: QueryShapeInvalid | None = None
        for round_index in range(self._max_shape_repairs + 1):
            try:
                raw = await self._generate(messages)
            except PlannerUnavailable as e:
                # 🔴 **空正文可重试**（2026-10-12）：思考型模型有时**只出推理、不出可见正文**
                # （`app/llm.py:65` 那条现证的坑）。实测（RAG3/RAG6 两枪）**放宽 `max_tokens` 治不了**
                # —— 1200 档 4/33 = 12%、200k 档 5/32 = 16%，错因全是 `empty-generation`。
                # ⇒ 换治法：同一个问题**再发一发**（空正文不是形状问题，所以⛔ 不回灌、⛔ 不改 messages）。
                # ⚠️ 上限仍压在这一个循环里（`max_shape_repairs` = 1）⇒ 最坏 2 发，不新增第三种出口。
                if str(e) != 'empty-generation' or round_index >= self._max_shape_repairs:
                    raise
                LOGGER.warning("text2sql 空正文（第 %d 发，模型只出推理）⇒ 同问再发一发", round_index + 1)
                continue
            try:
                return parse_query_object(raw)
            except QueryShapeInvalid as e:
                last = e
                if round_index >= self._max_shape_repairs:
                    break
                LOGGER.warning("text2sql 形状不合格（第 %d 发）⇒ 回灌校验消息再修一次：%s",
                               round_index + 1, str(e)[:120])
                messages = [*messages,
                            {"role": "assistant", "content": raw[:_MAX_ECHO_CHARS]},
                            {"role": "user", "content": REPAIR_TEMPLATE.format(error=str(e)[:200])}]
        raise last if last is not None else QueryShapeInvalid('no-json-object')

    async def _generate(self, messages: list[dict]) -> str:
        """发一发并把模型侧故障收敛成 `PlannerUnavailable`（时长与异常两档都与旧形状逐字相同）。"""
        try:
            raw = await asyncio.wait_for(self._collect(messages), timeout=self._timeout)
        except asyncio.TimeoutError as e:
            raise PlannerUnavailable('timeout') from e
        except BudgetExceeded:                  # 🔴 钱闸是**策略停**（本次运行到此为止），⛔ 不许被折叠成「模型不可用」
            raise
        except Exception as e:  # noqa: BLE001 —— 429/网络/鉴权都收敛成"规划器不可用"
            raise PlannerUnavailable(type(e).__name__) from e
        if not raw.strip():
            raise PlannerUnavailable('empty-generation')
        return raw

    async def _collect(self, messages: list[dict]) -> str:
        pieces: list[str] = []
        async for piece in self._llm.stream_text(messages, max_tokens=self._max_tokens):
            pieces.append(piece)
        record_usage("text2sql", self._llm)   # M7 成本分账
        return ''.join(pieces)
