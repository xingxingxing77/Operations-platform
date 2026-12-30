# -*- coding: utf-8 -*-
"""MallOps 诊断事件层：事件构造器 + 单写者写入器。

- 构造器（纯函数）：每种事件类型一个，data 里的键名固定为 camelCase；
  seq/ts 不在构造器里生成。
- 单写者 `OpsEventWriter`：按「落库 → 盖 seq/ts → 进缓冲 → 推流」的顺序串行执行；
  缓冲只保留最近 `MAX_BUFFERED_EVENTS` 条（防止长 run 无限占内存）；
  persist 回调可注入（生产实现是过程 `ops_event_append`）。落库失败的事件不进缓冲
  （先落库、后推流）；persist 返回的 seq 不是严格递增时（唯一键冲突的表现）当场抛
  `EventSeqViolation`，不允许静默继续；推流回调抛错不影响已落库的事件，
  客户端重连时按游标从缓冲或库里补齐。
"""

from __future__ import annotations

import datetime as dt
import hashlib
import json
from contextvars import ContextVar
from typing import Any, Callable, Iterable

#: 系统内允许的事件类型名单；新增事件类型必须先加入此表再使用
EVENT_TYPES: tuple[str, ...] = (
    "run_queued", "agent.started", "agent.handoff", "tool.completed", "evidence.added",
    "agent.message", "agent.completed", "agent.failed", "hypothesis_updated",
    "evidence_collected", "node_started", "node_completed", "diagnosis_completed",
    "repair_plan_created", "run_completed", "run_insufficient_evidence", "run_cancelling",
    "run_cancelled", "run_failed", "heartbeat", "llm.completed",
    # AG-P3 任务级事件（载荷 camelCase）
    "triage_resolved", "task_created", "task_step", "task_completed", "task_failed",
    "task_budget_exhausted", "followup_requested", "verification_passed",
    "verification_failed", "case_dossier_loaded", "needs_human",
)

#: 当前正在进行的模型调用上下文（agentId/role/stage），由图节点在调用 executor 前设置、
#: job 侧的调用记录器读取后填入 llm.completed 载荷；不改变 executor(messages) 的既有签名。
LLM_CALL_CONTEXT: ContextVar[dict[str, str] | None] = ContextVar("ops_llm_call_context",
                                                                default=None)


#: 内存缓冲保留上限：长 run 的事件不无限占内存。生产 SSE 从事件表按 seq 重放，
#: 本缓冲只服务测试/同进程重放，因此截断不会造成客户端漏事件。
MAX_BUFFERED_EVENTS = 1000


class EventSeqViolation(RuntimeError):
    """落库返回的 seq 不是严格递增（数据库唯一键冲突的表现）——必须当场抛出，不允许静默继续写。"""


def _evt(name: str, run_id: int, **fields) -> dict:
    """生成事件外壳 `{"event": …, "data": {"runId": …, …}}`；seq/ts 由 `OpsEventWriter` 统一补盖。"""
    return {"event": name, "data": {"runId": run_id, **fields}}


def run_queued(run_id: int) -> dict:
    """run 进入队列（diagnose 请求受理后的第一个事件）。"""
    return _evt("run_queued", run_id)


def agent_started(run_id: int, agent_id: str, role: str, task_id: str) -> dict:
    """某 Agent 开始干活。"""
    return _evt("agent.started", run_id, agentId=agent_id, role=role, taskId=task_id)


def agent_handoff(run_id: int, from_: str, to: str, task_id: str, objective: str) -> dict:
    """派单交接（coordinator → investigator）。"""
    return _evt("agent.handoff", run_id, **{"from": from_, "to": to, "taskId": task_id,
                                            "objective": objective})


#: 可选字段「未传入」标记：显式传 None 与未传要区分（旧调用方载荷形状不变）。
_UNSET = object()


def tool_completed(run_id: int, agent_id: str, tool: str, digest: str, ms: int, *,
                   dependency: Any = _UNSET, ok: Any = _UNSET, attempts: Any = _UNSET,
                   round: Any = _UNSET, phase: Any = _UNSET,
                   evidence_id: Any = _UNSET) -> dict:
    """一次工具调用完成（digest 是简短可读摘要，不放完整 payload）。

    保留旧键 `agentId / tool / digest / ms`；可选来源与状态键 `dependency / ok / attempts /
    round / phase / evidence_id` 只在调用方显式传入时加入载荷（旧调用方无需改、形状不变）。
    """
    fields: dict[str, Any] = {"agentId": agent_id, "tool": tool, "digest": digest, "ms": ms}
    optional = {"dependency": dependency, "ok": ok, "attempts": attempts,
                "round": round, "phase": phase, "evidence_id": evidence_id}
    fields.update({key: value for key, value in optional.items() if value is not _UNSET})
    return _evt("tool.completed", run_id, **fields)


def llm_completed(run_id: int, agent_id: str, role: str, stage: str, model: str,
                  prompt_tokens: int | None, completion_tokens: int | None,
                  total_tokens: int | None, latency_ms: int,
                  finish_reason: str | None, **extra) -> dict:
    """一次模型调用完成（W-P4；每次实际发出调用各一条，含重试/回喂）。

    无 usage 时三个 token 字段为 null（⛔ 0）；不保存提示词/响应原文，只允许调用方补
    ``costCny/pricingVersion/promptDigest/responseDigest`` 等可观测字段。
    """
    fields: dict[str, Any] = {
        "agentId": agent_id, "role": role, "stage": stage, "model": model,
        "promptTokens": prompt_tokens, "completionTokens": completion_tokens,
        "totalTokens": total_tokens, "latencyMs": int(latency_ms),
        "finishReason": finish_reason,
    }
    fields.update(extra)
    return _evt("llm.completed", run_id, **fields)


def evidence_added(run_id: int, agent_id: str, evidence_id: int, source_type: str,
                   summary: str, trust_level: str) -> dict:
    """证据入库（调查 Agent 视角）。"""
    return _evt("evidence.added", run_id, agentId=agent_id, evidenceId=evidence_id,
                sourceType=source_type, summary=summary, trustLevel=trust_level)


def evidence_collected(run_id: int, evidence_id: int, source_type: str,
                       summary: str, trust_level: str) -> dict:
    """证据入库（不归属某个 Agent 的场景，如补查、核验链路）。"""
    return _evt("evidence_collected", run_id, evidenceId=evidence_id, sourceType=source_type,
                summary=summary, trustLevel=trust_level)


def agent_message(run_id: int, from_: str, to: str, task_id: str, kind: str, summary: str) -> dict:
    """Agent 间消息；内容与写入 messages 表的那份相同，供 SSE 推流使用。"""
    return _evt("agent.message", run_id, **{"from": from_, "to": to, "taskId": task_id,
                                            "kind": kind, "summary": summary})


def agent_completed(run_id: int, agent_id: str, status: str, summary: str) -> dict:
    """某 Agent 完成（status=DONE）。"""
    return _evt("agent.completed", run_id, agentId=agent_id, status=status, summary=summary)


def agent_failed(run_id: int, agent_id: str, error: str) -> dict:
    """某个 Agent 失败；单个域失败不影响其余域继续调查。"""
    return _evt("agent.failed", run_id, agentId=agent_id, error=error)


def hypothesis_updated(run_id: int, hypothesis_id: str, state: str, why: str) -> dict:
    """假设态变更（supported/refuted/unknown）。"""
    return _evt("hypothesis_updated", run_id, **{"id": hypothesis_id, "state": state, "why": why})


def node_started(run_id: int, node: str) -> dict:
    """非 Agent 的内建节点开始（load_incident 等）。"""
    return _evt("node_started", run_id, node=node)


def node_completed(run_id: int, node: str) -> dict:
    """非 Agent 的内建节点执行完成。"""
    return _evt("node_completed", run_id, node=node)


def diagnosis_completed(run_id: int, confidence: float,
                        root_cause_candidates: list, missing_evidence: list) -> dict:
    """诊断分析阶段定稿（**不是 run 终态**；run 终态另发 run_completed/run_failed/…）。"""
    return _evt("diagnosis_completed", run_id, confidence=confidence,
                rootCauseCandidates=list(root_cause_candidates),
                missingEvidence=list(missing_evidence))


def repair_plan_created(run_id: int, plan_id: int, action: str, risk_level: int) -> dict:
    """修复计划落库（PLAN_READY）。"""
    return _evt("repair_plan_created", run_id, planId=plan_id, action=action, riskLevel=risk_level)


def run_cancelled(run_id: int, reason: str) -> dict:
    """run 已收敛到终态 CANCELLED（协作式取消的结果）。"""
    return _evt("run_cancelled", run_id, reason=reason)


def run_failed(run_id: int, error: str) -> dict:
    """run 终态 FAILED。"""
    return _evt("run_failed", run_id, error=error)


def run_completed(run_id: int) -> dict:
    """run 终态 DONE（唯一正常完成终态；与阶段完成 diagnosis_completed 分开）。"""
    return _evt("run_completed", run_id)


def run_insufficient_evidence(run_id: int, reason: str = "") -> dict:
    """run 终态 INSUFFICIENT_EVIDENCE。"""
    return _evt("run_insufficient_evidence", run_id, reason=reason)


def run_cancelling(run_id: int, actor: str) -> dict:
    """取消请求已受理（CANCELLING，非终态；收敛到 CANCELLED 后发 run_cancelled）。"""
    return _evt("run_cancelling", run_id, actor=actor)


# ---------------------------------------------------------------------------
# AG-P3 任务级事件（载荷 camelCase）
# ---------------------------------------------------------------------------

def triage_resolved(run_id: int, *, taxonomyNode: str | None, scenarioId: str | None,
                    status: str, needsHuman: bool) -> dict:
    """分诊完成（场景命中零模型 / 未知转人工）。"""
    return _evt("triage_resolved", run_id, taxonomyNode=taxonomyNode, scenarioId=scenarioId,
                status=status, needsHuman=needsHuman)


def task_created(run_id: int, *, taskId: str, kind: str, title: str,
                 evidenceKinds: list, allowedToolsVersion: str = "") -> dict:
    """一个调查任务被派生并派发。"""
    return _evt("task_created", run_id, taskId=taskId, kind=kind, title=title,
                evidenceKinds=list(evidenceKinds), allowedToolsVersion=allowedToolsVersion)


def task_step(run_id: int, *, taskId: str, step: int, action: str, status: str,
              summary: str = "") -> dict:
    """任务循环的一步（工具调用/修复/终稿）。"""
    return _evt("task_step", run_id, taskId=taskId, step=int(step), action=action,
                status=status, summary=summary)


def task_completed(run_id: int, *, taskId: str, status: str, stopReason: str,
                   evidenceIds: list) -> dict:
    """任务正常完成（带停止原因与产出证据 id）。"""
    return _evt("task_completed", run_id, taskId=taskId, status=status,
                stopReason=stopReason, evidenceIds=list(evidenceIds))


def task_failed(run_id: int, *, taskId: str, reason: str) -> dict:
    """任务失败（非预算耗尽类）。"""
    return _evt("task_failed", run_id, taskId=taskId, reason=reason)


def task_budget_exhausted(run_id: int, *, taskId: str, stopReason: str) -> dict:
    """任务因步数/工具调用/无进展停止线结束。"""
    return _evt("task_budget_exhausted", run_id, taskId=taskId, stopReason=stopReason)


def followup_requested(run_id: int, *, evidenceKinds: list, questions: list, reason: str) -> dict:
    """分析师请求补查（只声明证据缺口，无工具字段）。"""
    return _evt("followup_requested", run_id, evidenceKinds=list(evidenceKinds),
                questions=list(questions), reason=reason)


def verification_passed(run_id: int, *, passed: bool, errorCount: int) -> dict:
    """确定性校验通过。"""
    return _evt("verification_passed", run_id, passed=bool(passed), errorCount=int(errorCount))


def verification_failed(run_id: int, *, passed: bool, errors: list) -> dict:
    """确定性校验未通过（带违规 code 列表）。"""
    return _evt("verification_failed", run_id, passed=bool(passed), errors=list(errors))


def case_dossier_loaded(run_id: int, *, sections: int, truncated: bool) -> dict:
    """案件档案摘要加载（AG-P4 完整实现前可消 0 sections）。"""
    return _evt("case_dossier_loaded", run_id, sections=int(sections),
                truncated=bool(truncated))


def needs_human(run_id: int, *, reason: str) -> dict:
    """转人工队列（未知场景/校验仍不过等）。"""
    return _evt("needs_human", run_id, reason=reason)


def heartbeat(run_id: int) -> dict:
    """心跳事件，用于 SSE 保活；真正的租约续期走 `ops_run_lifecycle` op=2，不靠这个事件。"""
    return _evt("heartbeat", run_id)


class OpsEventWriter:
    """单写者：事件先落库（persist）再推流（on_event）；内存缓冲只保留最近
    `MAX_BUFFERED_EVENTS` 条，用于测试/同进程按游标重放（生产 SSE 走事件表）。"""

    def __init__(self, *, run_id: int, persist: Callable[[dict], int],
                 now: Callable[[], dt.datetime] | None = None,
                 on_event: Callable[[dict], None] | None = None,
                 existing_events: Iterable[dict] = ()) -> None:
        self.run_id = run_id
        self._persist = persist
        self._now = now or dt.datetime.now
        self._on_event = on_event
        self._last_seq = 0
        self._buffer: list[dict] = []
        #: 恢复用：已在事件表里的同形事件（按“类型 + 去 seq/ts 的 data”去重），
        #: 续跑节点重发同一事件时不再落库，避免事件流重复。
        self._seen: dict[str, dict] = {}
        for event in existing_events:
            seq = (event.get("data") or {}).get("seq")
            if isinstance(seq, int) and seq > self._last_seq:
                self._last_seq = seq
            self._seen[self._digest(event)] = event

    @staticmethod
    def _digest(event: dict) -> str:
        data = {k: v for k, v in (event.get("data") or {}).items() if k not in ("seq", "ts")}
        raw = json.dumps({"event": event.get("event"), "data": data},
                         ensure_ascii=False, sort_keys=True, default=str)
        return hashlib.sha256(raw.encode("utf-8")).hexdigest()

    def append(self, event: dict) -> dict:
        """串行执行：落库 → 盖 seq/ts → 进缓冲 → 推流。落库失败或 seq 冲突时抛异常，事件不进缓冲。"""
        digest = self._digest(event)
        if digest in self._seen:
            return self._seen[digest]
        seq = self._persist(event)
        if not isinstance(seq, int) or seq <= self._last_seq:
            raise EventSeqViolation(
                f"seq 非严格递增：last={self._last_seq} new={seq}（唯一键冲突形状，⛔ 静默续跑）")
        self._last_seq = seq
        event["data"]["seq"] = seq
        event["data"]["ts"] = self._now().isoformat()
        self._buffer.append(event)
        if len(self._buffer) > MAX_BUFFERED_EVENTS:
            del self._buffer[:-MAX_BUFFERED_EVENTS]
        if self._on_event is not None:
            try:
                self._on_event(event)
            except Exception:   # 推流失败不回滚已落库的事件——客户端重连时按游标补齐
                pass
        return event

    def replay(self, since_seq: int = 0) -> list[dict]:
        """重连补齐：返回缓冲中 seq 大于 since_seq 的事件。缓冲只保留最近
        `MAX_BUFFERED_EVENTS` 条，游标更旧时返回保留尾部；生产 SSE 走事件表，不受此限制。"""
        return [event for event in self._buffer if event["data"]["seq"] > since_seq]
