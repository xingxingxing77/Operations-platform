# -*- coding: utf-8 -*-
"""MallOps 诊断事件层（卡 M5 · ops_events；04 §C1 词表 + v1.5 单写者形制）。

- **构造器**（纯函数）：§C1 词表逐型一个构造器；data 键名照 §C1（camelCase）；`seq`/`ts` ⛔ 不在这里盖。
- **单写者 `OpsEventWriter`**：串行「落库 → 盖 seq/ts → 进缓冲 → 推流」；`persist` 可注入
  （真件 = 过程 `ops_event_append`，M5d 接线）。🔴 落库失败 ⇒ 不进缓冲（先落库再推流）；
  seq 非严格递增（唯一键冲突的等价形状）⇒ `EventSeqViolation` 当场抛（v1.6 ⛔ 不静默）；
  推流回调抛错 ⛔ 不影响已落库事件（重连按游标从缓冲/库补齐）。
"""

from __future__ import annotations

import datetime as dt
from typing import Callable

#: §C1 事件词表（冻结清单；新增事件必须回写 04 §C1 再进本表）
EVENT_TYPES: tuple[str, ...] = (
    "run_queued", "agent.started", "agent.handoff", "tool.completed", "evidence.added",
    "agent.message", "agent.completed", "agent.failed", "hypothesis_updated",
    "evidence_collected", "node_started", "node_completed", "diagnosis_completed",
    "repair_plan_created", "run_cancelled", "run_failed", "heartbeat",
)


class EventSeqViolation(RuntimeError):
    """落库返回的 seq 非严格递增（唯一键冲突形状）——v1.6 要求当场抛，⛔ 不静默续跑。"""


def _evt(name: str, run_id: int, **fields) -> dict:
    """盖壳：`{"event": …, "data": {"runId": …, …}}`（seq/ts 由单写者统一盖）。"""
    return {"event": name, "data": {"runId": run_id, **fields}}


def run_queued(run_id: int) -> dict:
    """run 入队（A3 POST diagnose 受理后第一发）。"""
    return _evt("run_queued", run_id)


def agent_started(run_id: int, agent_id: str, role: str, task_id: str) -> dict:
    """某 Agent 开始干活。"""
    return _evt("agent.started", run_id, agentId=agent_id, role=role, taskId=task_id)


def agent_handoff(run_id: int, from_: str, to: str, task_id: str, objective: str) -> dict:
    """派单交接（coordinator → investigator）。"""
    return _evt("agent.handoff", run_id, **{"from": from_, "to": to, "taskId": task_id,
                                            "objective": objective})


def tool_completed(run_id: int, agent_id: str, tool: str, digest: str, ms: int) -> dict:
    """一次工具调用的收口读数（digest = 可读摘要，⛔ 不塞全量 payload）。"""
    return _evt("tool.completed", run_id, agentId=agent_id, tool=tool, digest=digest, ms=ms)


def evidence_added(run_id: int, agent_id: str, evidence_id: int, source_type: str,
                   summary: str, trust_level: str) -> dict:
    """证据入库（调查 Agent 视角）。"""
    return _evt("evidence.added", run_id, agentId=agent_id, evidenceId=evidence_id,
                sourceType=source_type, summary=summary, trustLevel=trust_level)


def evidence_collected(run_id: int, evidence_id: int, source_type: str,
                       summary: str, trust_level: str) -> dict:
    """证据入库（无 Agent 归属侧，如补查/核验链）。"""
    return _evt("evidence_collected", run_id, evidenceId=evidence_id, sourceType=source_type,
                summary=summary, trustLevel=trust_level)


def agent_message(run_id: int, from_: str, to: str, task_id: str, kind: str, summary: str) -> dict:
    """Agent 间消息（与 `messages` 落库同一份内容的推流面）。"""
    return _evt("agent.message", run_id, **{"from": from_, "to": to, "taskId": task_id,
                                            "kind": kind, "summary": summary})


def agent_completed(run_id: int, agent_id: str, status: str, summary: str) -> dict:
    """某 Agent 完成（status=DONE）。"""
    return _evt("agent.completed", run_id, agentId=agent_id, status=status, summary=summary)


def agent_failed(run_id: int, agent_id: str, error: str) -> dict:
    """某 Agent 失败（单域失败其余域照跑的观察点）。"""
    return _evt("agent.failed", run_id, agentId=agent_id, error=error)


def hypothesis_updated(run_id: int, hypothesis_id: str, state: str, why: str) -> dict:
    """假设态变更（supported/refuted/unknown）。"""
    return _evt("hypothesis_updated", run_id, **{"id": hypothesis_id, "state": state, "why": why})


def node_started(run_id: int, node: str) -> dict:
    """非 Agent 的内建节点开始（load_incident 等）。"""
    return _evt("node_started", run_id, node=node)


def node_completed(run_id: int, node: str) -> dict:
    """非 Agent 的内建节点收口。"""
    return _evt("node_completed", run_id, node=node)


def diagnosis_completed(run_id: int, confidence: float,
                        root_cause_candidates: list, missing_evidence: list) -> dict:
    """诊断定稿（§C1 保留既有名 diagnosis_completed，⛔ 不叫 run.completed）。"""
    return _evt("diagnosis_completed", run_id, confidence=confidence,
                rootCauseCandidates=list(root_cause_candidates),
                missingEvidence=list(missing_evidence))


def repair_plan_created(run_id: int, plan_id: int, action: str, risk_level: int) -> dict:
    """修复计划落库（PLAN_READY）。"""
    return _evt("repair_plan_created", run_id, planId=plan_id, action=action, riskLevel=risk_level)


def run_cancelled(run_id: int, reason: str) -> dict:
    """取消收敛（协作式；终态 CANCELLED）。"""
    return _evt("run_cancelled", run_id, reason=reason)


def run_failed(run_id: int, error: str) -> dict:
    """run 终态 FAILED。"""
    return _evt("run_failed", run_id, error=error)


def heartbeat(run_id: int) -> dict:
    """租约续报（SSE 保活面；租约本身走 ops_run_lifecycle op=2）。"""
    return _evt("heartbeat", run_id)


class OpsEventWriter:
    """单写者：事件**先落库**（persist）再推流（on_event）；缓冲保重放（重连按游标补齐）。"""

    def __init__(self, *, run_id: int, persist: Callable[[dict], int],
                 now: Callable[[], dt.datetime] | None = None,
                 on_event: Callable[[dict], None] | None = None) -> None:
        self.run_id = run_id
        self._persist = persist
        self._now = now or dt.datetime.now
        self._on_event = on_event
        self._last_seq = 0
        self._buffer: list[dict] = []

    def append(self, event: dict) -> dict:
        """串行落库 + 盖章（seq/ts）+ 缓冲 + 推流；落库失败/seq 冲突 ⇒ 抛且不进缓冲。"""
        seq = self._persist(event)
        if not isinstance(seq, int) or seq <= self._last_seq:
            raise EventSeqViolation(
                f"seq 非严格递增：last={self._last_seq} new={seq}（唯一键冲突形状，⛔ 静默续跑）")
        self._last_seq = seq
        event["data"]["seq"] = seq
        event["data"]["ts"] = self._now().isoformat()
        self._buffer.append(event)
        if self._on_event is not None:
            try:
                self._on_event(event)
            except Exception:   # 推流失败不回滚已落库事件——重连按游标补齐（v1.5）
                pass
        return event

    def replay(self, since_seq: int = 0) -> list[dict]:
        """重连游标：返回 seq > since_seq 的缓冲事件（游标早于最小 ⇒ 全量，靠 seq 去重）。"""
        return [event for event in self._buffer if event["data"]["seq"] > since_seq]
