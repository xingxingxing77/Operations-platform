"""本地 cross-encoder 精排（每个查询零云端费用）。

三条规则在本模块内固定，不散落到调用方：
  1. 精排只改顺序、不改候选集：输入是 RRF 融合去重后的候选池（默认前 100），输出是 top-k；
     精排不引入新文档 —— 否则"召回由 RRF 决定、排序由模型决定"的边界就没了，结果无法解释来源。
  2. 不可用绝不变成 500：sidecar 起不来 / 超时 / 非 200 响应时，回落为 RRF 原顺序并返回
     `applied=False`（对外仍是 200）；并按连续失败次数触发熔断，冷却期内直接跳过，
     避免每个查询都白等一次超时。
  3. 零每查询费用是结构事实：目标地址是本地 sidecar，本模块不发送任何云端请求。

不允许为了省内存把本地精排换成云端服务 —— 那属于设计变更，需要单独决策。
"""

from __future__ import annotations

import time
from dataclasses import dataclass, field

import httpx


class RerankUnavailable(RuntimeError):
    """sidecar 不可用（连不上/超时/非 200）。调用方回落到 RRF 顺序。"""


@dataclass(frozen=True)
class RerankOutcome:
    ids: list[int]                       # 重排后的 id（已截到 top_k）
    scores: dict[int, float] = field(default_factory=dict)
    applied: bool = False
    reason: str | None = None


class CrossEncoderReranker:
    def __init__(self, client: httpx.AsyncClient, base_url: str, internal_token: str, *,
                 timeout_seconds: float = 8.0, failure_threshold: int = 3,
                 cooldown_seconds: float = 60.0, clock=time.monotonic) -> None:
        self._client = client
        self._base = base_url.rstrip('/')
        self._token = internal_token
        self._timeout = timeout_seconds
        self._threshold = max(1, failure_threshold)
        self._cooldown = cooldown_seconds
        self._clock = clock
        self._failures = 0
        self._open_until = 0.0
        self.calls = 0          # 统计用：真发出去的精排请求数（熔断期与降级路径不计）

    @property
    def circuit_open(self) -> bool:
        return self._clock() < self._open_until

    def _on_failure(self, reason: str) -> RerankOutcome:
        self._failures += 1
        if self._failures >= self._threshold:
            self._open_until = self._clock() + self._cooldown
        return RerankOutcome(ids=[], applied=False, reason=reason)

    async def rerank(self, query: str, docs: list[tuple[int, str]], top_k: int) -> RerankOutcome:
        """`docs` = [(id, 文本)]，顺序即 RRF 顺序。失败一律回落（返回 `ids=[]`，由调用方保留原序）。"""
        if not docs:
            return RerankOutcome(ids=[], applied=False, reason='no-candidates')
        if self.circuit_open:
            return RerankOutcome(ids=[], applied=False, reason='circuit-open')
        self.calls += 1
        try:
            resp = await self._client.post(
                f'{self._base}/rerank',
                headers={'X-Mall-Internal-Token': self._token},
                json={'query': query, 'documents': [text for _, text in docs]},
                timeout=self._timeout)
        except httpx.HTTPError as e:
            return self._on_failure(f'{type(e).__name__}')
        if resp.status_code != 200:
            return self._on_failure(f'http-{resp.status_code}')
        try:
            scores = resp.json()['scores']
            if len(scores) != len(docs):
                return self._on_failure(f'shape-{len(scores)}!={len(docs)}')
        except Exception:  # noqa: BLE001 - 形状不对与连不上同样处理：回落，不把脏数据当分数
            return self._on_failure('bad-body')
        self._failures = 0
        ranked = sorted(((docs[i][0], float(s)) for i, s in enumerate(scores)),
                        key=lambda x: (-x[1], x[0]))       # 同分按 id 升序 ⇒ 结果稳定可复现
        return RerankOutcome(ids=[i for i, _ in ranked[:top_k]],
                             scores={i: s for i, s in ranked}, applied=True, reason=None)
