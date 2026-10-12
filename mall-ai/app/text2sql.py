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

import openai
from httpx import TransportError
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
#: 单发上限。**2026-10-12 批314·TB4 定 4000**（沿革：1200 → 200000（收尾轮用户令 B5）→ 8000（TB2）→ **4000**）。
#: 为什么是 4000（TB4 四档对照 1200/4000/8000/12000，预登记 `evals/text2sql_budget_PREREG.md`，
#: 读数 `evals/tb4_budget_summary.json`）：1200 档截断率 9.09%（3/33）+ 终态失败 6.25% ⇒ 不胜任；
#: 4000/8000/12000 截断率都是 0/33 ⇒ 按预登记规则"胜任且截断率 ≤5% 的**最小**档"取 **4000**
#: （平均成本 ¥0.001336/plan，与 8000/12000 的差在噪声内；上限更小 = 最坏情况更便宜）。
#: 为什么不是 200k：它等于**撤掉"防跑飞"那道闸**（单发最坏 ≈0.42 元），且它当初要治的「空正文」
#: **不是预算问题**（TB1 现证：`fr=length`+`completion_tokens`==上限 = 推理吃光；空正文已由重试治到 2.9%）。
#: ⚠️ 已实测服务端**接受** 4000（TB4 那一档 33 发真调用全 HTTP 200）。
#: ⚠️ 这是上限不是账单：花多少仍由模型实际产出的 token 决定。
DEFAULT_MAX_TOKENS = 4_000
DEFAULT_TIMEOUT_SECONDS = 30.0

#: 形状不合格时最多再发几轮（含**回灌校验消息**的那一轮）。取 1 不是"先给一发试试"：
#: 这条链上模型唯一要产的就是一个 JSON 对象，失败几乎都是"少个键 / 值类型不对"，
#: 把校验器那一句话告诉它一次就够；再多就是拿钱买随机性。
MAX_SHAPE_REPAIRS = 1
#: —— 失败分流（批314·TB3）的三个常量 ——
#: A 长度截断（`finish_reason == "length"`）：**加预算**重发，⛔ 不回灌半截 JSON（回灌它也只能看到半截）。
#:    硬上限 16000 的依据：TB4 四档对照只测到 12000，翻倍到 16000 已超一切实测档；
#:    200k 那次（单发最坏 ≈0.42 元）正是要收掉的东西 ⇒ 预算最多翻到这里。
_RETRY_BUDGET_CEILING = 16_000
#: C API 故障（超时 / 网络 / 429 / 5xx）的**有上限指数退避**：最多补 2 发（最坏 3 发总量）。
#: ⚠️ 超时也在这一族 ⇒ 最坏墙钟 ≈ 3×`timeout_seconds` + 1.5s 退避；429 族只是一次请求的代价。
_API_RETRY_DELAYS = (0.5, 1.0)
#: "再试一次有意义"的族谱：超时 / 连接 / 限流 / 5xx。401/403/400/404/422 **不在**这里 ——
#: 同一秒重发只会再拿同一个拒绝（429 与 401 不同族，卡上原文）。
_RETRYABLE_API_FAULTS = (asyncio.TimeoutError, openai.APITimeoutError, openai.APIConnectionError,
                         openai.RateLimitError, openai.InternalServerError, TransportError)


def _is_retryable_api_fault(e: BaseException) -> bool:
    return isinstance(e, _RETRYABLE_API_FAULTS)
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
    """模型这一侧不可用（429/超时/网络/空产出）。

    `retry_reason`（批314·TB3）＝ 失败分流档，随异常带出去（日志与调用方可读）：
    `A-length` 长度截断（预算被推理吃光 / JSON 截断在中途）｜`B-empty` 非截断的空正文｜
    `C-api` 可重试的 API 故障（退避补发也失败）｜`C-fatal` 不可重试的 API 故障（401/403 等）。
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
        budget = self._max_tokens
        for round_index in range(self._max_shape_repairs + 1):
            try:
                raw = await self._generate(messages, max_tokens=budget)
            except PlannerUnavailable as e:
                reason = self._retry_reason(e)
                if round_index >= self._max_shape_repairs:
                    # 重发额度用完了 ⇒ 带着分流档抛出（日志 + 异常属性；message 逐字保持旧形状）
                    e.retry_reason = reason
                    LOGGER.warning("text2sql 规划失败（retry_reason=%s，第 %d 发后停）：%s",
                                   reason, round_index + 1, str(e)[:120])
                    raise
                if reason == 'B-empty':
                    # 🔴 **空正文可重试**（2026-10-12 收尾轮落码）：思考型模型有时**只出推理、不出可见正文**
                    # （TB1 观测位现证两种形状：`fr=length`=预算吃光=A 类；`fr=stop`=模型自己没出=B 类）。
                    # 空正文不是形状问题 ⇒ ⛔ 不回灌、⛔ 不改 messages，同一个问题**原样再发一发**。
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
                # A 类第二形状（TB1 的 S4#1 现证）：`fr=length` 但正文非空 = 截断在 JSON 中途。
                # ⛔ 不回灌半截 JSON（模型看不到全貌，回灌了也只能瞎猜）⇒ 直接**加预算**把话说完。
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
        """把一发失败归到分流档（卡上三类）：
        空正文看 `finish_reason` 分 A/B；C 类由 `_generate` 抛出时已标注；其余兜底按可重试 C 记。"""
        if str(e) == 'empty-generation':
            return 'A-length' if getattr(self._llm, "last_finish_reason", None) == "length" else 'B-empty'
        return getattr(e, 'retry_reason', None) or 'C-api'

    async def _generate(self, messages: list[dict], *, max_tokens: int | None = None) -> str:
        """发一发；**C 类（429/超时/网络/5xx）在这层做有上限的指数退避**，其余收敛成 `PlannerUnavailable`。

        `max_tokens` 缺省 = 本规划器建时那一发上限；A 类重发时由 `plan()` 传入加过的预算。
        """
        budget = self._max_tokens if max_tokens is None else max_tokens
        delays = _API_RETRY_DELAYS
        for attempt in range(len(delays) + 1):
            try:
                raw = await asyncio.wait_for(self._collect(messages, max_tokens=budget),
                                             timeout=self._timeout)
            except BudgetExceeded:                  # 🔴 钱闸是**策略停**（本次运行到此为止），⛔ 不许被折叠成「模型不可用」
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
                raise PlannerUnavailable('empty-generation')   # A/B 由 plan() 读 finish_reason 分辨
            return raw

    async def _collect(self, messages: list[dict], *, max_tokens: int | None = None) -> str:
        pieces: list[str] = []
        async for piece in self._llm.stream_text(
                messages, max_tokens=self._max_tokens if max_tokens is None else max_tokens):
            pieces.append(piece)
        record_usage("text2sql", self._llm)   # M7 成本分账
        return ''.join(pieces)
