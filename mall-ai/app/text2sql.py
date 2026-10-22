"""Text-to-SQL 查询规划器：把自然语言问题转换成结构化查询对象。

核心约定：模型只产出结构化查询对象，永远不产出 SQL 文本。
对象先在本地通过 pydantic 形状校验，不合格就不发往 Java 侧。

视图/列/运算符的白名单由 Java 侧 `AiQueryGate` 裁决。这里的 `VIEWS` 只是提示词副本，
用于告诉模型能查什么；副本写错最坏的结果是被 Java 侧拒绝，不会放出不受控的查询。
"""

from __future__ import annotations

import asyncio
import json
import logging
from typing import Literal

import openai
from httpx import TransportError
from pydantic import BaseModel, ConfigDict, Field, ValidationError, model_validator

from app.cost import BudgetExceeded, record_usage
from app.json_extract import iter_candidates
from app.security.prompt_boundary import wrap_user_data

#: 可查视图与其暴露列；这是 Java 侧 `AiQueryGate.VIEW_COLUMNS` 的提示词副本。
VIEWS: dict[str, tuple[str, ...]] = {
    'v_ai_product_overview': ('product_id', 'product_name', 'sub_title', 'price',
                              'promotion_price', 'stock', 'sale', 'publish_status'),
    'v_ai_comment_aspect': ('product_id', 'aspect', 'positive_count', 'negative_count',
                            'sample_count', 'update_time'),
}

#: 运算符封闭枚举（与 Java 侧 `AiQueryGate.OPS` 同集）。
OPS: tuple[str, ...] = ('eq', 'ne', 'lt', 'le', 'gt', 'ge', 'like', 'in')

MAX_QUESTION_CHARS = 200
#: 单次调用的输出 token 上限，取 4000：实测 1200 有约 9% 的概率把输出截断，
#: 4000/8000/12000 档都不截断，按"够用且最小"取 4000 控制最坏情况成本。
#: 不取 200k：那等于取消防跑飞的限额，单次最坏成本过高；
#: "空正文"另属一类问题（推理耗尽预算时 `finish_reason` 为 `length`），已由重试覆盖。
#: 服务端已验证接受 4000。这是上限不是账单，实际花费由模型产出的 token 数决定。
DEFAULT_MAX_TOKENS = 4_000
DEFAULT_TIMEOUT_SECONDS = 30.0

#: 形状不合格时，最多把校验错误回灌给模型再生成几轮。取 1：
#: 这条链上模型要产的只是一个 JSON 对象，失败大多是缺键或值类型不对，
#: 把校验器那句指明改哪儿的话告诉它就够；多轮只是花钱赌随机性。
MAX_SHAPE_REPAIRS = 1
#: —— 失败分流的三个常量 ——
#: 长度截断（`finish_reason == "length"`）：加大 token 预算重发；不回灌半截 JSON，模型看了也只能瞎猜。
#:    预算翻倍的上限是 16000，再高就放弃（已超过全部实测过的档位）。
_RETRY_BUDGET_CEILING = 16_000
#: API 故障（超时 / 网络 / 429 / 5xx）做有上限的指数退避：最多补发 2 次（最坏共 3 次）。
#:    超时也在这一族，最坏墙钟 ≈ 3×`timeout_seconds` + 1.5s 退避。
_API_RETRY_DELAYS = (0.5, 1.0)
#: 可重试的错误：超时 / 连接失败 / 限流(429) / 服务端错误(5xx)。
#:    401/403/400/404/422 不在其中——重发只会拿到同一个拒绝；429 稍后再试可以通过，与 401 不同。
_RETRYABLE_API_FAULTS = (asyncio.TimeoutError, openai.APITimeoutError, openai.APIConnectionError,
                         openai.RateLimitError, openai.InternalServerError, TransportError)


def _is_retryable_api_fault(e: BaseException) -> bool:
    return isinstance(e, _RETRYABLE_API_FAULTS)
#: 回灌修复时带模型上一次输出的长度上限：思考型模型的推理可能几千字，
#: 不截断会让上下文每修一轮翻一倍。
_MAX_ECHO_CHARS = 2000
#: 修复指令：只告诉哪个字段没过校验、允许什么（即校验器输出），
#: 不给堆栈、不说"请重试"这类没有信息量的空话。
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
        # op=in 的 value 必须是非空数组，其余运算符必须是标量；
        # 与 Java 侧校验一致（那边是 `f.getValue() instanceof List`）。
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
    # 只保底 1；上限 200 由 Java 侧校验，两边各放一份必然漂移。
    limit: int = Field(ge=1)


class QueryShapeInvalid(RuntimeError):
    """模型产出不合形状（解析不出或字段非法）；在本模块拦下，不发往 Java。"""


class PlannerUnavailable(RuntimeError):
    """模型侧不可用（429/超时/网络/空产出等）。

    `retry_reason` 是失败类别，随异常带出，日志与调用方可读：
    `A-length` 输出被截断（预算被推理耗尽或 JSON 截在中途）；`B-empty` 非截断导致的空正文；
    `C-api` 可重试的 API 故障（退避补发后仍失败）；`C-fatal` 不可重试的 API 故障（401/403 等）。
    """

    def __init__(self, message: str, *, retry_reason: str | None = None) -> None:
        super().__init__(message)
        self.retry_reason: str | None = retry_reason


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
    """从模型输出里提取 JSON 候选：代码围栏内的内容排最前，其后是正文里逐个配对的 `{...}`。

    统一由 `app.json_extract` 实现：扫描认字符串字面量，字符串里落单的 `{`/`}` 不会带偏计数；
    贪心扫描会把推理文本里的花括号和真对象连成一段，正是要避免的做法。
    """
    return list(iter_candidates(raw))


def _shape_message(e: ValidationError) -> str:
    """把 pydantic 的校验失败压成一行、逐字段的修复指令（上限 200 字）。

    不用 `str(e).splitlines()[0]`：那行只有错误条数（如 `2 validation errors for QueryObject`），
    看不出该改哪个字段，而这句话会原样回灌给模型——没说改哪儿就等于盲重发。
    逐字段信息在 `e.errors()` 里，取前 4 条，字段名用点号连接。
    """
    parts: list[str] = []
    for err in e.errors()[:4]:
        loc = ".".join(str(x) for x in err.get("loc") or ()) or "(root)"
        parts.append(f"{loc}: {err.get('msg', '')}")
    return ("; ".join(parts) or str(e))[:200]


def parse_query_object(raw: str) -> QueryObject:
    """把模型输出严格解析成 `QueryObject`；任何不合规都抛 `QueryShapeInvalid`。

    逐个候选试形状校验，取第一个通过的（思考型模型常在真答复前先复述格式或夹散文）。
    不放宽 `QueryObject` 的任何校验，也不在候选里挑"半对的"。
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
    """把自然语言规划成查询对象：一次生成，至多一轮形状修复，失败一律收敛成"规划不出"。

    修复轮的意义：`parse_query_object` 抛出的校验文案（如 "columns 至少 1 项"、
    "op=in 的 value 必须是非空数组"）本身就是可执行的修复指令，回灌给模型比盲重发有效。

    修复轮只修形状，不管视图/列是否在白名单（那是 Java 侧 `AiQueryGate` 的职责）；
    两轮都不合格的对象照样直接抛出，不会发给 Java。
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
        budget = self._max_tokens
        for round_index in range(self._max_shape_repairs + 1):
            try:
                raw = await self._generate(messages, max_tokens=budget)
            except PlannerUnavailable as e:
                reason = self._retry_reason(e)
                if round_index >= self._max_shape_repairs:
                    # 重发额度用尽：带着失败类别抛出（写入日志和异常属性），异常消息保持不变
                    e.retry_reason = reason
                    LOGGER.warning("text2sql 规划失败（retry_reason=%s，第 %d 发后停）：%s",
                                   reason, round_index + 1, str(e)[:120])
                    raise
                if reason == 'B-empty':
                    # 空正文可以重试：思考型模型有时只输出推理、不输出可见正文。
                    # `finish_reason` 为 `length` 说明预算被推理耗尽（A 类），为 `stop` 说明模型自己没产出（B 类）。
                    # 空正文不是形状问题：不回灌、不改 messages，同一个问题原样重发。
                    LOGGER.warning("text2sql 空正文（第 %d 发，fr=%s）⇒ 同问再发一发",
                                   round_index + 1, getattr(self._llm, "last_finish_reason", None))
                    continue
                if reason == 'A-length' and budget < _RETRY_BUDGET_CEILING:
                    new_budget = min(budget * 2, _RETRY_BUDGET_CEILING)
                    LOGGER.warning("text2sql 长度截断（finish_reason=length、正文空）⇒ 预算 %d → %d 再发（第 %d 发）",
                                   budget, new_budget, round_index + 1)
                    budget = new_budget
                    continue
                e.retry_reason = reason
                LOGGER.warning("text2sql 规划失败（retry_reason=%s）：%s", reason, str(e)[:120])
                raise
            if (getattr(self._llm, "last_finish_reason", None) == "length"
                    and round_index < self._max_shape_repairs and budget < _RETRY_BUDGET_CEILING):
                # `finish_reason=length` 且正文非空：输出被截断在 JSON 中途。
                # 回灌半截 JSON 没有意义（模型看不到全貌），直接加大预算重发，让模型把话说完。
                new_budget = min(budget * 2, _RETRY_BUDGET_CEILING)
                LOGGER.warning("text2sql 输出被截断（fr=length、正文非空）⇒ 预算 %d → %d 重发（⛔ 不回灌半截 JSON）",
                               budget, new_budget)
                budget = new_budget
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

    def _retry_reason(self, e: PlannerUnavailable) -> str:
        """把一次失败归入三类之一：
        空正文按 `finish_reason` 区分 A/B；C 类在 `_generate` 抛出时已标注；其余按可重试的 C 处理。"""
        if str(e) == 'empty-generation':
            return 'A-length' if getattr(self._llm, "last_finish_reason", None) == "length" else 'B-empty'
        return getattr(e, 'retry_reason', None) or 'C-api'

    async def _generate(self, messages: list[dict], *, max_tokens: int | None = None) -> str:
        """发起一次生成：429/超时/网络/5xx 在本层做有上限的指数退避，其余失败收敛成 `PlannerUnavailable`。

        `max_tokens` 缺省用构造规划器时设的上限；因截断重发时由 `plan()` 传入加大后的预算。
        """
        budget = self._max_tokens if max_tokens is None else max_tokens
        delays = _API_RETRY_DELAYS
        for attempt in range(len(delays) + 1):
            try:
                raw = await asyncio.wait_for(self._collect(messages, max_tokens=budget),
                                             timeout=self._timeout)
            except BudgetExceeded:                  # 预算超限是策略性停止（本次运行到此为止），不能被折叠成「模型不可用」
                raise
            except Exception as e:  # noqa: BLE001 —— 429/网络/鉴权都收敛成"规划器不可用"
                retryable = _is_retryable_api_fault(e)
                if attempt < len(delays) and retryable:
                    LOGGER.warning("text2sql API 故障（%s）⇒ %.1fs 退避后重发（第 %d 次）",
                                   type(e).__name__, delays[attempt], attempt + 1)
                    await asyncio.sleep(delays[attempt])
                    continue
                msg = 'timeout' if isinstance(e, asyncio.TimeoutError) else type(e).__name__
                raise PlannerUnavailable(msg, retry_reason='C-api' if retryable else 'C-fatal') from e
            if not raw.strip():
                raise PlannerUnavailable('empty-generation')   # 空正文的 A/B 类别由 plan() 读 finish_reason 区分
            return raw

    async def _collect(self, messages: list[dict], *, max_tokens: int | None = None) -> str:
        pieces: list[str] = []
        async for piece in self._llm.stream_text(
                messages, max_tokens=self._max_tokens if max_tokens is None else max_tokens):
            pieces.append(piece)
        record_usage("text2sql", self._llm)   # 按能力记账，供成本统计
        return ''.join(pieces)
