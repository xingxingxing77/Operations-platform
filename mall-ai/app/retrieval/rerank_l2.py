"""云端 listwise 精排（模型 step-3.5-flash），只服务于推荐结果与评价摘要的最终产出。

对上游粗排（L1，CrossEncoderReranker）召回的候选做二次排序。三条约定与 L1 一致，调用方只认一套：
1. 只调整顺序，不改变候选集合：输入是上游已召回的那批（不超过 MAX_CANDIDATES），输出还是同一批。
   不引入新文档——召回范围由 ES/RRF 决定，模型只决定顺序。
2. 模型不可用绝不返回 500：并发闸拦截、429、超时、5xx、输出形状不对，都回落为 L1（RRF）顺序并
   置 applied=False，由调用方保留原序，对外仍是 HTTP 200 + X-AI-Fallback: true。
3. 成本控制分三道闸：并发闸（在途请求数超限则不发请求）、每日调用次数上限、单发 max_tokens；
   每次调用结束后还要累计 token——只在使用前检查拦不住单次超大输出（曾出现过极短输入产生异常高额账单）。

本模块不在检索热路径上：只被推荐与摘要的最终产出调用；/retrieval/search 与 /aiSearch 链路
不会发起任何云端生成调用（tests/test_rerank_l2.py 的 test_not_on_hot_path_source 检查这一点）。

客户端复用装配处注入的 app.llm.LlmStream 单例，本模块不自行创建第二个客户端。
曾计划让旁路生成（洞察、评价分析、L2 精排）以 max_retries=0 快速失败，但改动重试策略会同时
影响对话链路的容错，因此本模块不做该变更。
"""

from __future__ import annotations

import asyncio
import json
import time
from collections.abc import Sequence
from dataclasses import dataclass
from datetime import date

from app.cost import BudgetExceeded, record_usage
from app.json_extract import first_json_object
from app.retrieval.rerank import RerankOutcome
from app.security.prompt_boundary import wrap_user_data

#: 送进模型的候选上限。它是控制成本与延迟的旋钮，不是业务阈值。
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
    """对外暴露的运行计数，测试和运维都直接读它，不依赖日志。"""
    calls: int                # 真实发出的云端请求数（被闸拦截或走降级路径不计）
    failures: int             # 连续失败计数（任一成功即清零）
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
        self._max_tokens = max(1, max_tokens)      # 单发 token 上限，是限制不是预期花销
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
        """docs 为 [(id, 文本)] 列表，顺序即上游（L1/RRF）顺序。任何不可用情况都回落：
        返回 ids=[]、applied=False，调用方保留原序。
        """
        if not docs:
            return RerankOutcome(ids=[], applied=False, reason='no-candidates')
        if self.circuit_open:
            return RerankOutcome(ids=[], applied=False, reason='circuit-open')
        if self._budget_exhausted():
            return RerankOutcome(ids=[], applied=False, reason='budget-exhausted')
        if self._in_flight >= self._max_concurrency:
            # 并发闸在发请求之前拦截：超限直接回落，且这一档必须零云端调用
            # （以 stats.calls 不增加为证，失败的是限流而不是模型）。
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
        except BudgetExceeded:                  # 预算闸是策略性停止（本次运行到此为止），不能折叠成「回落」
            raise
        except Exception as e:  # noqa: BLE001 —— 任何异常都收敛为回落，不能把对话链路打断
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
        # 分数按名次合成，只为保持「顺序即分数」的可读性；L2 的分数不是相似度，不能当阈值用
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
        # 累计 token 在使用之后检查：仅在调用前判断拦不住单次超大输出
        self._tokens_today += int(usage.get('total_tokens') or 0)
        record_usage("rerank_l2", self._llm)   # 按能力名 "rerank_l2" 记账成本
        return ''.join(pieces)


def _payload(query: str, docs: list[tuple[int, str]]) -> str:
    lines = [f"{pos}. {text}" for pos, (_, text) in enumerate(docs, 1)]
    return f"需求：{query}\n候选：\n" + "\n".join(lines)


def _reason_of(e: Exception) -> str:
    """把异常收敛成统一的失败原因字符串；429 等 HTTP 状态要能直接看出来（http-429）。"""
    status = getattr(e, 'status_code', None)
    if isinstance(status, int) and status > 0:
        return f'http-{status}'
    return type(e).__name__


def _parse_order(raw: str, ids: list[int]) -> list[int] | None:
    """解析 {"order": [...]} 并映射回真实 id；形状不对返回 None，调用方按不可用处理（回落）。

    模型可能回真实 id（可能带引号），也可能回清单里 1 起的序号，两种都接受，其余值丢弃。
    遇到未知编号时整个结果作废而不是跳过——不存在的编号说明模型在编造，这一发的排序不可信。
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
    """取第一个大括号平衡的 JSON 对象（模型偶尔包 ```json 代码块或加说明文字）；取不到返回 None。

    括号扫描实现在 app.json_extract 的 first_json_object：它识别字符串字面量，
    字符串里落单的 { 或 } 不会带偏计数。
    """
    candidate = first_json_object(raw)
    if candidate is None:
        return None
    try:
        payload = json.loads(candidate)
    except json.JSONDecodeError:
        return None
    return payload if isinstance(payload, dict) else None
