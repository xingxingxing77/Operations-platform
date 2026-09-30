"""A2.2 L2：云端 listwise 精排（`step-3.5-flash`），**只服务 A4 最终推荐 / A5 摘要**。

三条口径与 L1（`CrossEncoderReranker`）同形，调用方只认一套：
  1. **只改顺序、不改候选集**：进模型的是 A4 已经召回的那批（≤ `MAX_CANDIDATES`），出的还是同一批；
     ⛔ 不引入新文档 —— "召回由 ES/RRF 定、排序由模型定"这条边界不能破。
  2. **不可用绝不翻 500**：并发闸拦住 / 429 / 超时 / 5xx / 形状不对 ⇒ 回落成 L1（RRF）顺序 +
     `applied=False`，由调用方保留原序并把这一轮标成降级（对外仍是 200 + `X-AI-Fallback: true`）。
  3. **花钱是一道三件闸**：并发闸（在途 ≤ N，**超了不发请求**直接回落）+ 发数上限 + 单发 `max_tokens`，
     且**每发之后再判累计**（发前判拦不住单发 —— 本仓现证过一次 76 字输入烧出离谱的账）。

🔴 **不在检索热路径**：本模块只被 A4/A5 的**最终产出**调用；`/retrieval/search` 与 `/aiSearch`
   那条链上一次云端生成都不发（判据见 `tests/test_rerank_l2.py` 的 `test_not_on_hot_path_source`）。

🔴 **复用同一枚客户端**（`app.llm.LlmStream`，装配处注入）—— ⛔ 本模块不 new 第二枚客户端。
   D75 已裁「insight / 评价分析 / L2 这类旁路生成走 `max_retries=0` 快失败」，但**执行不在本批**：
   改重试策略会同时动到对话链路的容错，属越界。本批只保证"用的是装配处那一枚实例"。
"""

from __future__ import annotations

import asyncio
import json
import time
from collections.abc import Sequence
from dataclasses import dataclass
from datetime import date

from app.cost import record_usage
from app.retrieval.rerank import RerankOutcome
from app.security.prompt_boundary import wrap_user_data

#: 送进模型的候选上限（卡面口径 `top-k ≤ 10`）。它是**成本/延迟的旋钮**，不是判据阈值。
MAX_CANDIDATES = 10

LISTWISE_SYSTEM = (
    "你是商品精排器。给定用户的选购需求与一份候选商品清单（每项带编号），"
    "按与需求的相关度从高到低重排这些候选。\n"
    '只输出一个 JSON 对象：{"order":[编号, ...]}。\n'
    "⛔ 编号必须逐个来自给定清单；⛔ 不许新增、删除或改写任何一项；"
    "只输出 JSON，不要解释、不要 markdown 代码块。"
)


@dataclass(frozen=True)
class L2Stats:
    """对外可读的原子读数（判据与运维都读它，⛔ 不靠日志猜）。"""
    calls: int                # 真发出去的云端请求数（闸拦住/降级路径不计）
    failures: int             # 连续失败计数（成功一发即复位）
    calls_today: int
    tokens_today: int
    in_flight: int
    circuit_open: bool


class CloudListwiseReranker:
    def __init__(self, llm: object, *, max_concurrency: int = 5, max_calls_per_day: int = 200,
                 max_tokens_per_day: int = 300_000, max_tokens: int = 2000,
                 timeout_seconds: float = 12.0, failure_threshold: int = 3,
                 cooldown_seconds: float = 60.0, clock=time.monotonic,
                 today=date.today) -> None:
        self._llm = llm
        self._max_concurrency = max(1, max_concurrency)
        self._max_calls_per_day = max(1, max_calls_per_day)
        self._max_tokens_per_day = max(1, max_tokens_per_day)
        self._max_tokens = max(1, max_tokens)      # 单发上限（闸，不是花销）
        self._timeout = timeout_seconds
        self._threshold = max(1, failure_threshold)
        self._cooldown = cooldown_seconds
        self._clock = clock
        self._today = today
        self._day = today()
        self._failures = 0
        self._open_until = 0.0
        self._calls = 0
        self._calls_today = 0
        self._tokens_today = 0
        self._in_flight = 0

    # —— 读数 ——

    @property
    def circuit_open(self) -> bool:
        return self._clock() < self._open_until

    @property
    def stats(self) -> L2Stats:
        return L2Stats(self._calls, self._failures, self._calls_today, self._tokens_today,
                       self._in_flight, self.circuit_open)

    # —— 闸 ——

    def _roll_day(self) -> None:
        current = self._today()
        if current != self._day:
            self._day, self._calls_today, self._tokens_today = current, 0, 0

    def _budget_exhausted(self) -> bool:
        self._roll_day()
        return (self._calls_today >= self._max_calls_per_day
                or self._tokens_today >= self._max_tokens_per_day)

    def _on_failure(self, reason: str) -> RerankOutcome:
        self._failures += 1
        if self._failures >= self._threshold:
            self._open_until = self._clock() + self._cooldown
        return RerankOutcome(ids=[], applied=False, reason=reason)

    # —— 主入口 ——

    async def listwise_rerank(self, query: str, docs: Sequence[tuple[int, str]],
                              top_k: int) -> RerankOutcome:
        """`docs` = [(id, 文本)]，顺序即上游（L1/RRF）顺序。任何不可用都回落（`ids=[]`，调用方保留原序）。"""
        if not docs:
            return RerankOutcome(ids=[], applied=False, reason='no-candidates')
        if self.circuit_open:
            return RerankOutcome(ids=[], applied=False, reason='circuit-open')
        if self._budget_exhausted():
            return RerankOutcome(ids=[], applied=False, reason='budget-exhausted')
        if self._in_flight >= self._max_concurrency:
            # 🔴 闸在**发请求之前**决断：红的是闸不是模型（判据②"拉到 >5 才红"，
            #    且这一档必须零云端调用 —— 靠 stats.calls 不变为证）。
            return RerankOutcome(ids=[], applied=False, reason='concurrency-limited')

        head = list(docs)[:MAX_CANDIDATES]
        tail = [i for i, _ in list(docs)[MAX_CANDIDATES:]]
        self._in_flight += 1
        self._calls += 1
        self._calls_today += 1
        try:
            raw = await asyncio.wait_for(self._collect(query, head), timeout=self._timeout)
        except asyncio.TimeoutError:
            return self._on_failure('timeout')
        except Exception as e:  # noqa: BLE001 —— 什么异常都收敛成"回落"，⛔ 不把对话打断
            return self._on_failure(_reason_of(e))
        finally:
            self._in_flight -= 1

        if not raw.strip():
            return self._on_failure('empty-generation')
        order = _parse_order(raw, [i for i, _ in head])
        if order is None:
            return self._on_failure('bad-body')
        self._failures = 0
        ranked = order + [i for i, _ in head if i not in order] + tail
        # 分数只用来保持"顺序即分数"这一条可读性（L2 的分数不是相似度，⛔ 别拿它当阈值用）
        total = max(1, len(ranked))
        scores = {pid: round(1.0 - pos / total, 6) for pos, pid in enumerate(ranked)}
        return RerankOutcome(ids=ranked[:top_k] if top_k > 0 else ranked,
                             scores=scores, applied=True, reason=None)

    async def _collect(self, query: str, docs: list[tuple[int, str]]) -> str:
        messages = [
            {"role": "system", "content": LISTWISE_SYSTEM},
            {"role": "user", "content": wrap_user_data(_payload(query, docs))},
        ]
        pieces: list[str] = []
        async for piece in self._llm.stream_text(messages, max_tokens=self._max_tokens):
            pieces.append(piece)
        usage = getattr(self._llm, 'last_usage', None) or {}
        # 🔴 每发之后再判累计：这一行就是"发前判拦不住单发"那半边的承载体
        self._tokens_today += int(usage.get('total_tokens') or 0)
        record_usage("rerank_l2", self._llm)   # M7 成本分账
        return ''.join(pieces)


def _payload(query: str, docs: list[tuple[int, str]]) -> str:
    lines = [f"{pos}. {text}" for pos, (_, text) in enumerate(docs, 1)]
    return f"需求：{query}\n候选：\n" + "\n".join(lines)


def _reason_of(e: Exception) -> str:
    """把异常收敛成一个**可读的失败口径**；429 要能一眼看出来（判据③ 的可见位）。"""
    status = getattr(e, 'status_code', None)
    if isinstance(status, int) and status > 0:
        return f'http-{status}'
    return type(e).__name__


def _parse_order(raw: str, ids: list[int]) -> list[int] | None:
    """抠出 `{"order": [...]}` 并映射回真 id；形状不对回 `None`（与"连不上"同样处理：回落）。

    模型可能回**真 id**（可能带引号），也可能回**清单里的 1 基序号** —— 两种都认，其余一律丢。
    未知编号**整个丢弃**而不是"跳过继续" —— 一个不存在的编号意味着模型在编，这一发不可信。
    """
    payload = _json_object(raw)
    if payload is None:
        return None
    raw_order = payload.get('order')
    if not isinstance(raw_order, list):
        return None
    known = set(ids)
    out: list[int] = []
    for item in raw_order:
        value = item if isinstance(item, int) and not isinstance(item, bool) else None
        if value is None:
            try:
                value = int(str(item).strip())
            except (TypeError, ValueError):
                return None
        if value in known:
            pid = value
        elif 1 <= value <= len(ids):
            pid = ids[value - 1]
        else:
            return None
        if pid not in out:
            out.append(pid)
    return out


def _json_object(raw: str) -> dict | None:
    """抠出第一个平衡的大括号对象（模型偶尔包 ```json ``` 或加一句话）；抠不出回 None。"""
    start = raw.find('{')
    if start < 0:
        return None
    depth = 0
    for idx in range(start, len(raw)):
        if raw[idx] == '{':
            depth += 1
        elif raw[idx] == '}':
            depth -= 1
            if depth == 0:
                try:
                    payload = json.loads(raw[start:idx + 1])
                except json.JSONDecodeError:
                    return None
                return payload if isinstance(payload, dict) else None
    return None
