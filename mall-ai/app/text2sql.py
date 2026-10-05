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
import re
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, ValidationError, model_validator

from app.cost import record_usage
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
DEFAULT_MAX_TOKENS = 1200
DEFAULT_TIMEOUT_SECONDS = 30.0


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
    """模型输出里所有**括号各自配对**的 `{...}` 候选（围栏里的排第一，其后是正文里逐个配对的）。

    🔴 2026-10-05 批185：原实现取 `text.find('{')` 到 `text.rfind('}')` 那一段 —— **贪婪**，
    会把「推理/散文里出现的 `{...}`」与真正的对象**连成一段** ⇒ `json.loads` 必失败
    （与 `jobs/nightly_eval.py` 批184 修掉的那类缺陷同族；本模块提示词要求"只输出 JSON"，
    所以走的就是这条**无围栏**的主要路径）。逐字符配对扫描让每个对象各自成候选。
    """
    text = (raw or '').strip()
    cands: list[str] = []
    fenced = re.search(r'```(?:json)?\s*(\{.*?\})\s*```', text, re.S)
    if fenced:
        cands.append(fenced.group(1))
    depth, start = 0, -1
    for i, ch in enumerate(text):
        if ch == '{':
            if depth == 0:
                start = i
            depth += 1
        elif ch == '}' and depth > 0:
            depth -= 1
            if depth == 0:
                cands.append(text[start:i + 1])
    return cands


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
            last = QueryShapeInvalid(str(e).splitlines()[0])
    if not seen:
        raise QueryShapeInvalid('no-json-object')
    raise last if last is not None else QueryShapeInvalid('no-json-object')


class Text2SqlPlanner:
    """把自然语言规划成查询对象。等一次生成，失败一律收敛成"规划不出"。"""

    def __init__(self, llm: object, *, max_tokens: int = DEFAULT_MAX_TOKENS,
                 timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS) -> None:
        self._llm = llm
        self._max_tokens = max_tokens
        self._timeout = timeout_seconds

    async def plan(self, question: str) -> QueryObject:
        text = (question or '').strip()[:MAX_QUESTION_CHARS]
        if not text:
            raise QueryShapeInvalid('empty-question')
        messages = [
            {"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": wrap_user_data(text)},
        ]
        try:
            raw = await asyncio.wait_for(self._collect(messages), timeout=self._timeout)
        except asyncio.TimeoutError as e:
            raise PlannerUnavailable('timeout') from e
        except Exception as e:  # noqa: BLE001 —— 429/网络/鉴权都收敛成"规划器不可用"
            raise PlannerUnavailable(type(e).__name__) from e
        if not raw.strip():
            raise PlannerUnavailable('empty-generation')
        return parse_query_object(raw)

    async def _collect(self, messages: list[dict]) -> str:
        pieces: list[str] = []
        async for piece in self._llm.stream_text(messages, max_tokens=self._max_tokens):
            pieces.append(piece)
        record_usage("text2sql", self._llm)   # M7 成本分账
        return ''.join(pieces)
