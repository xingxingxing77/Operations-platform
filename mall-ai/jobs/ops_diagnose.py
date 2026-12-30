# -*- coding: utf-8 -*-
"""MallOps 诊断作业：命令行入口、预算闸与 run 生命周期管理。

一次 run 的固定顺序（存储过程是唯一写入接口）：
  load_run(ops_reader) → `ops_run_lifecycle(op=1)` 领取（owner = 进程身份 `mall.ops.worker-id`，不取请求体或模型输出）
  → [后台心跳 op=2 续租] → 跑图（executor 被预算闸包住：每次调用前 `ops_budget_apply(op=1)` 预留保守上界、
    调用后 op=2 结算且沿用同一预留记录）
  → `op=4` 终结（诊断内容/假设/缺失证据 + agents/messages/step_trace + 终态 status + 终态事件同事务；
    内容列不再由 ops_writer 直写）

终态分派：图正常执行完 ⇒ DONE(3)｜BudgetExhausted ⇒ INSUFFICIENT_EVIDENCE(5) 并在 `missing_evidence`
标注（预算耗尽、调查未完成）｜RunCancelled ⇒ CANCELLING(6) 再收敛 CANCELLED(7)（首个终态转换生效，
由存储过程的条件更新保证）｜其余异常 ⇒ FAILED(4)。`recover_expired_run`：租约过期的 RUNNING ⇒
夺权(op=3) + 终结 FAILED（不自动重跑）。

依赖全部注入（`DiagnosisRuntime`）：生产用 `_db_runtime()`，外部逻辑可用同接口替身。
支付查单与支付事件表通过 portal 内部 HTTP 接口接入；订单时间线端点尚未实现，现传 None，
工具会带错误信封降级。
"""

from __future__ import annotations

import argparse
import asyncio
import dataclasses
import decimal
import hashlib
import json
import logging
import time
from collections import OrderedDict
from contextlib import asynccontextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable

from app import db_ops, log_shipping, ops_actions, ops_events, ops_rules, ops_state, tracing
from app.agents import ops_diagnosis, ops_investigators
from app.ops_concurrency import ModelCallGate
from app.tracecontext import TraceContext, parse_traceparent

LOGGER = logging.getLogger("mall-ai.ops_diagnose")

_FOUR = decimal.Decimal("0.0001")

#: 预算耗尽进入终态时写进 `missing_evidence` 的标注，表示调查未完成
BUDGET_EXHAUSTED_MARKER = "budget_exhausted_not_fully_investigated"

#: 预算闸拒绝时抛出的异常（定义在 app 层 `ops_state`——调查员/图上节点要能识别并重抛；此处仅重新导出）
BudgetExhausted = ops_state.BudgetExhausted


class LeaseLost(RuntimeError):
    """心跳/租约已失：⛔ 再发新模型/工具调用，⛔ 再收口业务结果（交恢复者收敛）。"""


_ENCODER = None


def count_input_tokens(messages: list[dict]) -> int:
    """按 cl100k_base 统计完整消息 token 数（StepFun 的保守代理；只用于费用闸，⛔ 当计费凭据）。"""
    global _ENCODER
    if _ENCODER is None:
        import tiktoken
        _ENCODER = tiktoken.get_encoding("cl100k_base")
    return len(_ENCODER.encode(json.dumps(messages, ensure_ascii=False, default=str)))

def estimate_call_cost_cny(input_tokens: int, output_tokens: int, *, price_per_1k_cny: str) -> decimal.Decimal:
    """单次调用预留金额 = (in+out)/1000×单价，向上取整到 4 位小数（取整会低估，可能导致超支）。"""
    raw = (decimal.Decimal(input_tokens + output_tokens) / decimal.Decimal(1000)
           * decimal.Decimal(price_per_1k_cny))
    return raw.quantize(_FOUR, rounding=decimal.ROUND_CEILING)


@dataclass
class DiagnosisRuntime:
    """适配器组：全部依赖以回调注入；生产实现见 `_db_runtime()`，替身实现须走同一接口。"""

    worker_id: str
    lease_seconds: int
    heartbeat_seconds: float
    max_input_tokens: int
    max_output_tokens: int
    price_per_1k_cny: str
    price_table_version: str
    fx_rate_version: str
    allowed_actions: frozenset
    action_params: dict          # action_id → params_schema.fields，供规划师填写 params 时参考
    load_run: Callable[[int], dict]
    load_incident: Callable[[int], dict | None]
    lifecycle: Callable[..., dict]
    budget_apply: Callable[..., dict]
    evidence_sink_factory: Callable[[int, str, int], Callable[[dict], int]]
    tools_for: Callable[..., dict]
    event_persist_factory: Callable[[int, str, int], Callable[[dict], int]]
    draft_plan_factory: Callable[[int, str, int], Callable[..., int | None]]
    runbook_retrieve: Callable | None = None
    #: L1c：worker 根 trace 与触发 trace 的关系行写入（缺触发 trace 时不调用）
    trace_link_writer: Callable[..., bool] | None = None
    #: P3 降费：场景已解析时按必派域确定性派单（生产由配置开启；测试替身默认关）
    deterministic_dispatch: bool = False
    #: P2-1 恢复：按 run 读已落库证据行 / 已写普通事件（续跑前灌回账本与事件写者）
    load_evidence: Callable[[int], list[dict]] | None = None
    load_events: Callable[[int], list[dict]] | None = None
    #: P2-2：补查轮次上限（生产由配置注入；替身默认 1 保持旧测试口径）
    max_followup_rounds: int = 1
    #: R4d：自适应轮次（先 1 轮，仍有 unknown/缺口才升到 max_followup_rounds）
    adaptive_rounds: bool = False
    #: P2-2：单次工具调用墙钟上限（超时转失败信封）
    tool_timeout_seconds: float = 5.0
    #: AG-P3 动态任务限额与分诊/协议配置（缺省即可运行；02 §8）
    max_tasks_per_run: int = 4
    max_task_steps: int = 4
    max_step_tool_calls: int = 4
    max_tool_calls_per_task: int = 12
    max_observation_chars: int = 4000
    max_playbook_chars: int = 2000
    triage_llm_enabled: bool = False
    tool_protocol: str = "json"


#: llm.completed 事件里 promptDigest / responseDigest 的长度（sha256 前若干位，⛔ 存原文）
_LLM_DIGEST_CHARS = 12




def _current_graph_registry():
    """当前已加载注册表（读不到返回 None → 图内走 registry_unavailable）。"""
    try:
        from app.ops_registry import current_registry
        return current_registry().registry
    except Exception:  # noqa: BLE001
        return None


def _prompt_version() -> str:
    """提示词模板内容共享指纹（sha256 前 12 位）；写进 run 快照与 llm.completed。"""
    try:
        from app.prompts import ops as ops_prompts
        return ops_prompts.prompt_version()
    except Exception:  # noqa: BLE001 —— 旧快照/缺失时如实空串，不伪造
        return ""

def _llm_prompt_digest(messages: Any) -> str:
    """提示词摘要（只存短 digest，⛔ 落原始提示词正文）。"""
    raw = json.dumps(messages, ensure_ascii=False, sort_keys=True, default=str)
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:_LLM_DIGEST_CHARS]


def _llm_usage_tokens(usage: Any) -> tuple[int | None, int | None, int | None]:
    """从 usage_getter 返回值取三枚 token 数：缺失/空 usage ⇒ 全为 None（⛔ 0）。"""
    if not isinstance(usage, dict) or not usage:
        return None, None, None

    def as_int(value):
        if value is None or isinstance(value, bool):
            return None
        try:
            return int(value)
        except (TypeError, ValueError):
            return None

    prompt = as_int(usage.get("prompt_tokens"))
    completion = as_int(usage.get("completion_tokens"))
    total = as_int(usage.get("total_tokens"))
    if total is None and prompt is not None and completion is not None:
        total = prompt + completion
    return prompt, completion, total


def _llm_cost(runtime: Any, prompt_tokens: int | None,
              completion_tokens: int | None) -> tuple[str | None, str | None, str | None]:
    """按运行时单价折算本次调用费用；无 token/无单价时 costCny 为 null（不造数）。"""
    if prompt_tokens is None or completion_tokens is None:
        return None, None, "no_usage"
    price = getattr(runtime, "price_per_1k_cny", None)
    if price is None or str(price).strip() == "":
        return None, None, "unpriced"
    try:
        if decimal.Decimal(str(price)) <= 0:
            return None, None, "unpriced"
        cost = estimate_call_cost_cny(prompt_tokens, completion_tokens,
                                      price_per_1k_cny=str(price))
    except (decimal.InvalidOperation, TypeError, ValueError):
        return None, None, "unpriced"
    version = getattr(runtime, "price_table_version", None)
    return str(cost), (str(version) if version else None), "priced"


def _recorded_llm_executor(executor: Callable, *, run_id: int, writer: ops_events.OpsEventWriter,
                           runtime: Any, model_version: str,
                           usage_getter: Callable[[], dict | None] | None,
                           finish_reason_getter: Callable[[], str | None] | None) -> Callable:
    """包一层 executor：每次实际发出的模型调用各发一条 `llm.completed`（含重试/回喂）。

    调用前记 t0，结束后读 usage_getter 与 finish_reason_getter 并计算耗时；异常/取消路径
    同样发事件（finishReason="error"、耗时照记、token 仍按 usage 是否可得为 null）；⛔ 不保存
    提示词与响应原文，只存短 digest 与 token/耗时/费用等可观测字段。
    """

    def safe_get(getter):
        if getter is None:
            return None
        try:
            return getter()
        except Exception:   # noqa: BLE001 —— 观测读数失败不改变业务结果，按缺失处理
            return None

    async def call(messages: list[dict]) -> str:
        context = ops_events.LLM_CALL_CONTEXT.get() or {}
        started = time.perf_counter()
        reply = None
        finish_reason = None
        call_failed = False
        try:
            reply = await executor(messages)
            finish_reason = safe_get(finish_reason_getter)
            return reply
        except BaseException:
            call_failed = True
            finish_reason = "error"
            raise
        finally:
            latency_ms = int((time.perf_counter() - started) * 1000)
            # 异常路径不采信可能残留的 last_usage：token 记 null（⛔ 0 或把上一发的用量记到这一发头上）
            usage = None if call_failed else safe_get(usage_getter)
            prompt_tokens, completion_tokens, total_tokens = _llm_usage_tokens(usage)
            cost_cny, pricing_version, pricing_reason = _llm_cost(
                runtime, prompt_tokens, completion_tokens)
            prompt_digest = _llm_prompt_digest(messages)
            response_digest = (
                hashlib.sha256(str(reply).encode("utf-8")).hexdigest()[:_LLM_DIGEST_CHARS]
                if reply is not None else None)
            event = ops_events.llm_completed(
                run_id, str(context.get("agentId") or ""), str(context.get("role") or ""),
                str(context.get("stage") or ""), model_version,
                prompt_tokens, completion_tokens, total_tokens, latency_ms, finish_reason,
                costCny=cost_cny, pricingVersion=pricing_version, pricingReason=pricing_reason,
                promptDigest=prompt_digest, responseDigest=response_digest,
                promptVersion=_prompt_version())
            try:
                writer.append(event)
            except Exception:
                if finish_reason != "error":
                    raise
                LOGGER.exception("llm.completed 事件写入失败（保留原异常）：run_id=%s", run_id)

    return call


class BudgetGate:
    """把 executor 包起来：先预留、后调用、再结算；预留被拒 ⇒ 抛 BudgetExhausted，不发出调用。"""

    def __init__(self, *, run_id: int, fence: int, runtime: DiagnosisRuntime,
                 usage_getter: Callable[[], dict | None] | None = None,
                 lease_lost: Callable[[], bool] | None = None) -> None:
        self._run_id = run_id
        self._fence = fence
        self._runtime = runtime
        self._usage_getter = usage_getter
        self._lease_lost = lease_lost
        self._seq = 0
        self.calls = 0

    def _apply(self, op: int, *, reservation_id: str, amount: decimal.Decimal | None) -> dict:
        return self._runtime.budget_apply(
            run_id=self._run_id, fence=self._fence, op=op, reservation_id=reservation_id,
            amount=None if amount is None else str(amount),
            price_table_version=self._runtime.price_table_version,
            fx_rate_version=self._runtime.fx_rate_version)

    def wrap(self, executor: Callable) -> Callable:
        """包出预算版 executor：预留上界 → 调用 → 按实际用量结算（拿不到用量时按预留额结算）。"""

        async def budgeted(messages: list[dict]) -> str:
            if self._lease_lost is not None and self._lease_lost():
                raise LeaseLost("租约已失：禁止新预留与模型调用")
            try:
                input_tokens = count_input_tokens(messages)
            except Exception as exc:   # tokenizer 不可用 ⇒ 费用闸无法成立，fail-closed
                raise BudgetExhausted("TOKENIZER_UNAVAILABLE", str(exc)) from exc
            if input_tokens > self._runtime.max_input_tokens:
                raise BudgetExhausted(
                    "INPUT_TOO_LARGE",
                    f"输入 {input_tokens} token 超过上限 {self._runtime.max_input_tokens}")
            self._seq += 1
            reservation_id = f"{self._run_id}-{self._seq}"   # reservation_id = run_id + 单调递增序号
            estimate = estimate_call_cost_cny(
                self._runtime.max_input_tokens, self._runtime.max_output_tokens,
                price_per_1k_cny=self._runtime.price_per_1k_cny)
            reserved = self._apply(1, reservation_id=reservation_id, amount=estimate)
            if reserved.get("result_code") != "RESERVED":
                raise BudgetExhausted(str(reserved.get("result_code")), str(reserved.get("reason")))
            try:
                reply = await executor(messages)
            except BaseException:
                # 请求可能已发出 ⇒ 按预留上界保守结算；⛔ 跳过结算（那会把已发生的费用记成零）
                try:
                    self._apply(2, reservation_id=reservation_id, amount=estimate)
                except Exception:
                    LOGGER.exception("executor 异常后的保守结算失败（保留预留交核账）：run_id=%s",
                                     self._run_id)
                raise
            usage = self._usage_getter() if self._usage_getter is not None else None
            # 超时或拿不到用量：按已预留的上限结算，不凭空释放
            actual = estimate if usage is None else estimate_call_cost_cny(
                int(usage.get("prompt_tokens") or 0), int(usage.get("completion_tokens") or 0),
                price_per_1k_cny=self._runtime.price_per_1k_cny)
            settled = self._apply(2, reservation_id=reservation_id, amount=actual)
            if settled.get("result_code") != "SETTLED":
                raise BudgetExhausted(str(settled.get("result_code")), str(settled.get("reason")))
            self.calls += 1
            return reply

        return budgeted


def stream_text_executor(llm: Any, *, max_tokens: int | None = None) -> Callable:
    """把 `LlmStream` 收流拼全文成 executor；`max_tokens` 必须透传到真实请求体（L2b/B-12）。"""

    async def call(messages: list[dict]) -> str:
        parts: list[str] = []
        async for chunk in llm.stream_text(messages, max_tokens=max_tokens):
            parts.append(chunk)
        return "".join(parts)

    return call


def call_with_length_retry(base_executor: Callable, make_retry: Callable[[int], Callable],
                           finish_reason_getter: Callable[[], str | None], retry_max_output: int,
                           *, on_retry: Callable[[], None] | None = None,
                           on_exhausted: Callable[[], None] | None = None) -> Callable:
    """R4c：`finish_reason=length` ⇒ 用更大输出上限重试一次。

    `base_executor` / `make_retry(...)` 都应已经过 `BudgetGate`：重试是**一次新的 executor 调用**，
    因此会重新预留/结算，⛔ 不能把重试藏进原始 LLM 内部（那样第二发不计费）。
    重试后仍 length ⇒ 返回第二发结果并触发 `on_exhausted`，由上层按原失败路径处理。
    """

    async def wrapped(messages):
        out = await base_executor(messages)
        if finish_reason_getter() != "length":
            return out
        if on_retry is not None:
            on_retry()
        out2 = await make_retry(retry_max_output)(messages)
        if finish_reason_getter() == "length" and on_exhausted is not None:
            on_exhausted()
        return out2

    return wrapped


def draft_plan_best_effort(*, draft_writer: Callable[..., int | None], events,
                           run_id: int, incident_id: int,
                           draft: dict | None, status_sink: dict | None = None) -> int | None:
    """诊断正常完成（DONE）且草稿非空时，起草一行 `PLAN_READY(1)` 计划；mall-ai 是唯一的起草方。

    - `action` 必须来自注册表白名单（`ops_actions.draft_spec`）；引用注册表外的动作名一律拒绝。
      `risk_level`/`preconditions` 也只从注册表取，不采信模型给出的档位。
    - 已有活动计划（一个 incident 只允许一个活动计划）⇒ 返回 None，不算失败。
    - 起草失败只记日志，不影响 run 的终态（run 的终态由诊断结果决定；与心跳续租同一规则）。
    - `status_sink` 收 `{status, reason}`，由 op=4 的终态快照写进 `plan_generation_status/reason`。
    """
    def mark(status: str, reason: str | None = None) -> None:
        if status_sink is not None:
            status_sink["status"] = status
            status_sink["reason"] = reason

    action = draft.get("action") if isinstance(draft, dict) else None
    if not action:
        mark("SKIPPED", "NO_DRAFT_ACTION")
        return None
    spec = ops_actions.draft_spec(str(action))
    if spec is None:
        mark("SKIPPED", "ACTION_NOT_REGISTERED")
        LOGGER.warning("草稿动作不在起草白名单（注册表未注册/未启用），⛔ 不落库：action=%r", action)
        return None
    try:
        plan_id = draft_writer(
            incident_id=incident_id, action=str(action), preconditions=spec["preconditions"],
            params=draft.get("params") or {}, risk_level=spec["risk_level"],
            risk_hint=draft.get("risk_hint"), reason=draft.get("reason") or "")
    except Exception as exc:
        mark("FAILED", type(exc).__name__)
        LOGGER.exception("起草修复计划失败（⛔ 不改 run 终态）：action=%s incident_id=%s", action, incident_id)
        return None
    if plan_id is None:
        mark("SKIPPED", "ACTIVE_PLAN_EXISTS")
    else:
        mark("DRAFTED")
        # 必须排在 `op=4` 终结之前：事件写入要求 owner+租约+fence 三件套，终结即失去持有权
        events.append(ops_events.repair_plan_created(run_id, int(plan_id), str(action), spec["risk_level"]))
    return None if plan_id is None else int(plan_id)


def record_root_trace_link(runtime: DiagnosisRuntime, run: dict,
                           root_ctx: TraceContext) -> bool:
    """把触发 trace → worker 新 trace 的关系行写进 `ops_trace_link`（L1c）。

    触发 trace 取 `ops_diagnosis_run.trace_id`（建 run 时由 admin 从当前 span 写入）；
    缺失/非法 ⇒ 不写关系行（⛔ 编一个源 span），worker 根 span 照常导出。
    """
    writer = getattr(runtime, "trace_link_writer", None)
    trigger = parse_traceparent(run.get("trace_id"))
    if writer is None or trigger is None:
        if writer is not None:
            LOGGER.info("run_id=%s 无触发 traceparent ⇒ 只导出 worker 根 span",
                        run.get("id"))
        return False
    try:
        return bool(writer(
            source_trace_id=trigger.trace_id, source_span_id=trigger.span_id,
            target_trace_id=root_ctx.trace_id, target_span_id=root_ctx.span_id,
            relation_type="async_new_trace", source_event_id=f"run:{run['id']}",
            object_type="incident", object_id=str(run["incident_id"]),
            order_id=run.get("order_id"), run_id=int(run["id"]),
            occurred_at=run.get("create_time"), source="mall-ai"))
    except Exception:   # noqa: BLE001 —— 关系行是旁账，失败不打断诊断
        LOGGER.warning("ops_trace_link 写入失败（不影响诊断）：run_id=%s",
                       run.get("id"), exc_info=True)
        return False


def _directed_marker(run: dict) -> dict | None:
    """读取 Q-P3 定向调查标记（ops_diagnosis_run.diagnosis 在建 run 时预埋）；非定向 run 返回 None。"""
    raw = (run or {}).get("diagnosis")
    if isinstance(raw, (bytes, bytearray)):
        raw = raw.decode("utf-8", errors="replace")
    if isinstance(raw, str):
        if not raw.strip():
            return None
        try:
            raw = json.loads(raw)
        except (TypeError, ValueError):
            return None
    if not isinstance(raw, dict) or raw.get("kind") != "directed_investigation":
        return None
    return raw


def _registry_meta_fields() -> dict:
    """AG-P2 §5.6：run 快照顶层的注册表绑定字段（version/digest/source/degraded/reason）。"""
    try:
        from app.ops_registry import current_registry
        return current_registry().to_meta()
    except Exception:  # noqa: BLE001 —— 快照缺字段时页面显示「版本未记录」，不伪造
        return {"registry_version": None, "registry_digest": None, "registry_source": None,
                "registry_degraded": None, "registry_degraded_reason": None}


def _directed_snapshot(*, domain: str, incident: dict, model_version: str,
                       findings=None, unresolved=None, missing=None, tool_calls=None,
                       agent_status: str = "DONE", error: str | None = None) -> dict:
    """定向调查终态快照：与正常诊断同形但只含单域结果，不产计划草稿。"""
    findings = findings or []
    unresolved = unresolved or []
    missing = missing or []
    if error:
        summary = f"{domain or '指定'} 域定向调查失败：{error}"
    else:
        summary = f"{domain} 域定向调查完成：{len(findings)} 条发现"
        if missing:
            summary += f"，{len(missing)} 项未补齐"
    diagnosis = {
        "kind": "directed_investigation",
        "domain": domain,
        "findings": findings,
        "unresolved": unresolved,
        "missing_evidence": missing,
        "summary": summary,
        "incident_type": (incident or {}).get("type") or "UNKNOWN",
        **_registry_meta_fields(),
    }
    if error:
        diagnosis["error"] = error
    return {
        "agents": [{
            "agent_id": domain,
            "role": "INVESTIGATOR",
            "status": agent_status,
            "objective": f"{domain} 域定向调查（只补查本域证据）",
            "tool_calls": len(tool_calls or []),
        }],
        "messages": [],
        "step_trace": tool_calls or [],
        "diagnosis": diagnosis,
        "hypotheses": [],
        "missing_evidence": missing,
        "model_version": model_version,
        "prompt_version": _prompt_version(),
        "plan_generation_status": "SKIPPED",
        "plan_generation_reason": "DIRECTED_INVESTIGATION",
        "terminal_reason": (f"DIRECTED_INVESTIGATION_FAILED:{error}" if error else "DIRECTED_INVESTIGATION")[:191],
    }


async def _run_directed_investigation(marker: dict, *, run: dict, run_id: int, runtime: DiagnosisRuntime,
                                      executor: Callable, log: "ops_diagnosis.EvidenceLog",
                                      writer: ops_events.OpsEventWriter | None, finish: Callable,
                                      model_version: str, cancel_check: Callable[[], bool],
                                      lease_lost: asyncio.Event) -> dict:
    """Q-P3：只跑指定业务域调查员（只读采集证据 + 补查结论/建议）。

    不触发整套多智能体诊断、不自动起草计划、不审批不执行、不改事件状态与修复计划；
    证据仍走 `ops_run_append_evidence`（run/owner/fence + 租约约束）与既有证据行。
    """
    domain = str(marker.get("domain") or "").strip()
    incident = runtime.load_incident(run_id) or {}
    if domain not in ops_investigators.INVESTIGATOR_DOMAINS:
        snapshot = _directed_snapshot(domain=domain, incident=incident, model_version=model_version,
                                      findings=[], unresolved=[], missing=[], tool_calls=[],
                                      agent_status="FAILED", error=f"invalid-domain:{domain}")
        done = finish(4, snapshot)
        return {"result": "FAILED", "run_id": run_id, "code": done.get("result_code"),
                "reason": "DIRECTED_INVALID_DOMAIN"}
    # AG-P3：定向调查 = 该 legacy 域能力映射出的单个通用调查任务（只跑该域工具，不触发整套诊断）
    registry = _current_graph_registry()
    caps = sorted(registry.capabilities_by_legacy_domain(domain)) if registry is not None else []
    task = ops_state.TaskSpec(task_id=f"directed-{domain.lower()}-1", domain=domain,
                              kind="investigate", title=f"{domain} 域定向调查",
                              objective=f"{domain} 域定向调查（只补查本域证据）",
                              evidence_kinds=[], allowed_tools=caps, tool_hints=[])
    ops_diagnosis._emit(writer, ops_events.node_started(run_id, "directed_investigate"))
    ops_diagnosis._emit(writer, ops_events.agent_started(run_id, domain, "INVESTIGATOR", task.task_id))
    tools = runtime.tools_for(domain, evidence_sink=log.sink, incident=incident)
    if caps:
        tools = {name: call for name, call in tools.items() if name in set(caps)}
    result = await ops_investigators.run_investigator_task(
        task, incident=incident, executor=executor, tools=tools,
        index=log.index, incident_id=int(incident.get("id") or run.get("incident_id") or 0),
        system_prompt=__import__("app.prompts.ops", fromlist=["INVESTIGATOR_SYSTEM"]).INVESTIGATOR_SYSTEM)
    if lease_lost.is_set():
        return {"result": "LEASE_LOST", "run_id": run_id, "code": "LEASE_LOST"}
    tool_results = [row for row in (result.get("tool_results") or []) if isinstance(row, dict)]
    tool_calls = [{
        "run_id": run_id, "round": 0, "phase": "directed", "agent": domain, "role": "INVESTIGATOR",
        "tool": row.get("tool") or row.get("reason") or "unknown",
        "params": row.get("params"), "object_ref": row.get("object_ref"),
        "dependency": row.get("dependency"), "ok": bool(row.get("ok")),
        "ms": int(row.get("ms") or 0), "attempts": int(row.get("attempts") or 1),
        "reason": row.get("reason"), "evidence_id": row.get("evidence_id"),
    } for row in tool_results]
    if cancel_check():
        finish(6, None)
        snapshot = _directed_snapshot(domain=domain, incident=incident, model_version=model_version,
                                      findings=[], unresolved=[], missing=[], tool_calls=tool_calls,
                                      agent_status="CANCELLED", error="cancelled-by-request")
        snapshot["terminal_reason"] = "CANCELLED_BY_REQUEST"
        done = finish(7, snapshot)
        return {"result": "CANCELLED", "run_id": run_id, "code": done.get("result_code"),
                "status": done.get("actual_status")}
    if not result.get("ok"):
        reason = str(result.get("reason") or "unknown")
        ops_diagnosis._emit(writer, ops_events.agent_failed(run_id, domain, reason))
        snapshot = _directed_snapshot(domain=domain, incident=incident, model_version=model_version,
                                      findings=[], unresolved=[], missing=[],
                                      tool_calls=tool_calls, agent_status="FAILED", error=reason)
        done = finish(4, snapshot)
        return {"result": "FAILED", "run_id": run_id, "code": done.get("result_code"),
                "reason": reason}
    final = result.get("result")
    findings = [item.model_dump(mode="json") for item in (final.findings if final else [])]
    unresolved = list(final.unresolved if final else [])
    missing = list(final.missing_evidence if final else [])
    ops_diagnosis._emit(writer, ops_events.agent_completed(run_id, domain, "DONE", "定向补查完成"))
    snapshot = _directed_snapshot(domain=domain, incident=incident, model_version=model_version,
                                  findings=findings, unresolved=unresolved, missing=missing,
                                  tool_calls=tool_calls, agent_status="DONE")
    done = finish(3, snapshot)
    return {"result": "DONE", "run_id": run_id, "code": done.get("result_code"),
            "status": done.get("actual_status"), "domain": domain,
            "findings": len(findings), "missing_evidence": len(missing)}


async def run_diagnosis(run_id: int, *, runtime: DiagnosisRuntime,
                        trace_settings=None, **kwargs) -> dict:
    """worker 入口：可选开一条后台根 trace（L1c），再交 `_run_diagnosis` 执行。

    `trace_settings` 缺省 None = 不导出（单测/离线路径）；生产 CLI 与常驻 worker 传设置。
    L1e：整条 run 的日志绑 run_id —— executor/账本/trace 关联的读数可在集中日志按 run 检索。
    """
    with log_shipping.log_fields(run_id=run_id):
        if trace_settings is None:
            return await _run_diagnosis(run_id, runtime=runtime, **kwargs)
        exporter = tracing.get_exporter(trace_settings)
        root_ctx, start_ns, token = tracing.begin_root()
        result: dict = {"result": "FAILED"}
        try:
            result = await _run_diagnosis(run_id, runtime=runtime,
                                          trace_ctx=root_ctx, **kwargs)
            return result
        finally:
            tracing.end_root(
                exporter, root_ctx, start_ns, token, name="ops.diagnosis.run",
                tags={"run_id": run_id, "worker_id": runtime.worker_id,
                      "result": result.get("result"),
                      "final_status": result.get("final_status")})


async def _run_diagnosis(run_id: int, *, runtime: DiagnosisRuntime,
                         executor: Callable | None = None,
                         executor_factory: Callable[[], Callable] | None = None,
                         usage_getter: Callable[[], dict | None] | None = None,
                         cancel_check: Callable[[], bool] | None = None,
                         model_version: str = "",
                         evidence_log: ops_diagnosis.EvidenceLog | None = None,
                         call_gate: ModelCallGate | None = None,
                         length_retry_factory: Callable[[int], Callable] | None = None,
                         length_retry_getter: Callable[[], str | None] | None = None,
                         finish_reason_getter: Callable[[], str | None] | None = None,
                         length_retry_max_output: int = 0,
                         trace_ctx: TraceContext | None = None,
                         checkpointer=None,
                         claim_fence: int | None = None) -> dict:
    """领取 → 跑图（executor 被预算闸包住）→ op=4 终结（内容+快照+终态同事务）；返回终态读数 dict。

    `checkpointer` 传入 LangGraph SQLite saver 时按 `ops-run-{run_id}` 线程断点续跑；
    `claim_fence` 非空 = 调用方已夺权（恢复扫描），跳过 op=1 领取并沿用该 fence。

    `call_gate`（L2b）：进程内共享的模型调用并发闸。worker 对同进程的所有 run 传**同一枚**
    实例，让协调器/调查员扇出/分析师/规划师/补查的每次模型调用都过同一闸；
    缺省 None = 不设闸（单 CLI 跑单 run 的旧路径，main() 已改为显式传入）。
    """
    if not runtime.worker_id:
        raise RuntimeError("缺配置 mall.ops.worker-id（进程身份；⛔ 请求体/模型输出）")
    run = runtime.load_run(run_id)
    if claim_fence is None:
        claim = runtime.lifecycle(run_id=run_id, op=1, owner=runtime.worker_id,
                                  lease_seconds=runtime.lease_seconds, expect_fence=0,
                                  final_status=None, snapshot=None)
        if claim.get("result_code") != "CLAIMED":
            return {"result": "NOT_CLAIMED", "run_id": run_id,
                    "code": claim.get("result_code"), "reason": claim.get("reason")}
        fence = int(claim.get("new_fence") or 0)
    else:
        fence = int(claim_fence)
        if fence <= 0:
            raise RuntimeError("claim_fence 必须为正整数（恢复扫描夺权后的新 fence）")
    if trace_ctx is not None:
        record_root_trace_link(runtime, run, trace_ctx)
    # L0b：只领到的任务才创建 executor（模型客户端等重件不许在建 run 前就建好）
    if executor is None:
        if executor_factory is None:
            raise RuntimeError("run_diagnosis 需要 executor 或 executor_factory")
        executor = executor_factory()
    persist = runtime.event_persist_factory(run_id, runtime.worker_id, fence)
    load_events = getattr(runtime, "load_events", None)
    existing_events = load_events(run_id) if load_events is not None else ()
    writer = ops_events.OpsEventWriter(run_id=run_id, persist=persist,
                                       existing_events=existing_events)
    lease_lost = asyncio.Event()
    gate = BudgetGate(run_id=run_id, fence=fence, runtime=runtime,
                      usage_getter=usage_getter, lease_lost=lease_lost.is_set)
    if evidence_log is not None:
        log = evidence_log
    else:
        log = ops_diagnosis.EvidenceLog(
            incident_id=int(run["incident_id"]),
            persist=runtime.evidence_sink_factory(run_id, runtime.worker_id, fence))
        load_evidence = getattr(runtime, "load_evidence", None)
        if load_evidence is not None:
            log.hydrate(load_evidence(run_id))

    stop_heartbeat = asyncio.Event()

    async def beat() -> None:
        while not stop_heartbeat.is_set():
            try:
                await asyncio.wait_for(stop_heartbeat.wait(), timeout=runtime.heartbeat_seconds)
                return
            except asyncio.TimeoutError:
                try:
                    renewed = runtime.lifecycle(run_id=run_id, op=2, owner=runtime.worker_id,
                                                lease_seconds=runtime.lease_seconds, expect_fence=fence,
                                                final_status=None, snapshot=None)
                except Exception:   # 续租失败 ⇒ 停止新调用；残留由恢复扫描收敛
                    LOGGER.exception("心跳续租失败 ⇒ 停止新调用：run_id=%s", run_id)
                    lease_lost.set()
                    return
                if renewed.get("result_code") != "RENEWED":
                    LOGGER.error("心跳续租未成立（%s）⇒ 停止新调用：run_id=%s",
                                 renewed.get("result_code"), run_id)
                    lease_lost.set()
                    return

    beat_task = asyncio.create_task(beat())

    def cancel_or_lease_lost() -> bool:
        """图节点边界：用户取消或租约已失都按取消处理；失租后不再发新调用。"""
        return lease_lost.is_set() or bool(cancel_check and cancel_check())

    def finish(final_status: int, snapshot: dict | None) -> dict:
        return runtime.lifecycle(run_id=run_id, op=4, owner=runtime.worker_id,
                                 lease_seconds=runtime.lease_seconds, expect_fence=fence,
                                 final_status=final_status, snapshot=snapshot)

    try:
        # L2b：并发闸包在预算闸**外层**——先排队拿许可再预留费用（等待期间不占预留），
        # 且闸在等待/调用前后都观测取消与失租位；预算闸负责租约检查与预留/结算。
        # W-P4：记录器在预算闸内层，只在真正发出模型调用时发 llm.completed（预留被拒/取消不发）。
        finish_getter = finish_reason_getter or length_retry_getter

        def wrap_recorded(inner_executor: Callable) -> Callable:
            return _recorded_llm_executor(
                inner_executor, run_id=run_id, writer=writer, runtime=runtime,
                model_version=model_version, usage_getter=usage_getter,
                finish_reason_getter=finish_getter)

        model_executor = gate.wrap(wrap_recorded(executor))
        if (length_retry_factory is not None and length_retry_getter is not None
                and length_retry_max_output > 0):
            model_executor = call_with_length_retry(
                model_executor,
                lambda max_tokens: gate.wrap(wrap_recorded(length_retry_factory(max_tokens))),
                length_retry_getter, length_retry_max_output,
                on_retry=lambda: LOGGER.warning(
                    "模型输出截断(length) ⇒ 用 %s 上限重试一次：run_id=%s",
                    length_retry_max_output, run_id),
                on_exhausted=lambda: LOGGER.warning("length_retry_exhausted：run_id=%s", run_id))
        if call_gate is not None:
            model_executor = call_gate.wrap(model_executor, cancel_check=cancel_or_lease_lost)
        directed = _directed_marker(run)
        if directed is not None:
            return await _run_directed_investigation(
                directed, run=run, run_id=run_id, runtime=runtime, executor=model_executor,
                log=log, writer=writer, finish=finish, model_version=model_version,
                cancel_check=cancel_or_lease_lost, lease_lost=lease_lost)
        max_rounds = int(getattr(runtime, "max_followup_rounds",
                                 ops_diagnosis.MAX_FOLLOWUP_ROUNDS) or 0)
        max_rounds = max(1, max_rounds)
        graph = ops_diagnosis.build_diagnosis_graph(
            run_id=run_id, incident_id=int(run["incident_id"]), executor=model_executor,
            load_incident=runtime.load_incident,
            tools_for=lambda domain, incident=None: runtime.tools_for(
                domain, evidence_sink=log.sink, incident=incident),
            allowed_actions=runtime.allowed_actions, evidence_log=log, events=writer,
            action_params=runtime.action_params,
            cancel_check=cancel_or_lease_lost,
            runbook_retrieve=getattr(runtime, "runbook_retrieve", None),
            deterministic_dispatch=getattr(runtime, "deterministic_dispatch", False),
            checkpointer=checkpointer, max_followup_rounds=max_rounds,
            adaptive_rounds=bool(getattr(runtime, "adaptive_rounds", False)),
            tool_timeout_seconds=float(getattr(runtime, "tool_timeout_seconds", 5.0)),
            registry=_current_graph_registry(),
            triage_llm_enabled=bool(getattr(runtime, "triage_llm_enabled", False)),
            max_tasks_per_run=int(getattr(runtime, "max_tasks_per_run", 4)),
            max_task_steps=int(getattr(runtime, "max_task_steps", 4)),
            max_step_tool_calls=int(getattr(runtime, "max_step_tool_calls", 4)),
            max_tool_calls_per_task=int(getattr(runtime, "max_tool_calls_per_task", 12)),
            max_observation_chars=int(getattr(runtime, "max_observation_chars", 4000)),
            max_playbook_chars=int(getattr(runtime, "max_playbook_chars", 2000)),
            tool_protocol=str(getattr(runtime, "tool_protocol", "json")),
            output_budget=int(getattr(runtime, "max_output_tokens", 4000)))
        # L2b 图闸：默认轮次沿用可被测试替换的常量（既有图限测试靠它把上限压到 4）；
        # 配置过非默认轮次时按真实拓扑推导（见 ops_diagnosis.graph_recursion_limit）。
        # ⛔ 依赖 LangGraph 默认值 25——那允许超出最长合法路径的步数，闸就没有牙了
        if max_rounds == ops_diagnosis.MAX_FOLLOWUP_ROUNDS:
            graph_limit = ops_diagnosis.GRAPH_RECURSION_LIMIT
        else:
            graph_limit = ops_diagnosis.graph_recursion_limit(max_rounds)
        graph_config: dict = {"recursion_limit": graph_limit}
        graph_input: dict | None = {"run_id": run_id}
        if checkpointer is not None:
            thread = {"configurable": {"thread_id": f"ops-run-{run_id}"}}
            graph_config.update(thread)
            if await checkpointer.aget_tuple(thread) is not None:
                graph_input = None
        final = await graph.ainvoke(graph_input, config=graph_config)
    except ops_diagnosis.RunCancelled:
        if lease_lost.is_set():   # 失租导致的“取消”不是用户取消：⛔ 拿旧 fence 收口
            return {"result": "LEASE_LOST", "run_id": run_id, "code": "LEASE_LOST",
                    "budget_calls": gate.calls}
        finish(6, None)   # CANCELLING（受理协作式取消请求）
        done = finish(7, {"terminal_reason": "CANCELLED_BY_REQUEST",
                          "plan_generation_status": "SKIPPED",
                          "plan_generation_reason": "RUN_CANCELLED"})
        await discard_checkpoint(checkpointer, run_id)
        return {"result": "CANCELLED", "run_id": run_id, "code": done.get("result_code"),
                "status": done.get("actual_status"), "budget_calls": gate.calls}
    except LeaseLost as exc:
        return {"result": "LEASE_LOST", "run_id": run_id, "code": "LEASE_LOST",
                "error": str(exc), "budget_calls": gate.calls}
    except ops_diagnosis.GraphRecursionError:
        # L2b 图闸：触达递归上限不是普通运行错误——显式终态 INSUFFICIENT_EVIDENCE(5) +
        # missing_evidence 打标记（与补查轮次上限的 FOLLOWUP_CAP_MARKER 同族），⛔ 静默截断或 FAILED
        if lease_lost.is_set():
            return {"result": "LEASE_LOST", "run_id": run_id, "code": "LEASE_LOST",
                    "budget_calls": gate.calls}
        done = finish(5, {"missing_evidence": [ops_diagnosis.GRAPH_LIMIT_MARKER],
                          "terminal_reason": "GRAPH_RECURSION_LIMIT",
                          "plan_generation_status": "SKIPPED",
                          "plan_generation_reason": "GRAPH_RECURSION_LIMIT"})
        await discard_checkpoint(checkpointer, run_id)
        return {"result": "GRAPH_LIMIT", "run_id": run_id,
                "finish_code": done.get("result_code"), "budget_calls": gate.calls}
    except BudgetExhausted as exc:
        if lease_lost.is_set():
            return {"result": "LEASE_LOST", "run_id": run_id, "code": "LEASE_LOST",
                    "budget_calls": gate.calls}
        done = finish(5, {"missing_evidence": [BUDGET_EXHAUSTED_MARKER],
                          "terminal_reason": "BUDGET_EXHAUSTED",
                          "plan_generation_status": "SKIPPED",
                          "plan_generation_reason": "BUDGET_EXHAUSTED"})
        await discard_checkpoint(checkpointer, run_id)
        return {"result": "BUDGET_EXHAUSTED", "run_id": run_id, "code": exc.code,
                "finish_code": done.get("result_code"), "budget_calls": gate.calls}
    except Exception as exc:   # 其余任何失败 ⇒ FAILED 终态，不留永久 RUNNING
        if lease_lost.is_set():   # 失租后 ⛔ 写终态；交恢复扫描按实际状态收敛
            return {"result": "LEASE_LOST", "run_id": run_id, "code": "LEASE_LOST",
                    "error": f"{type(exc).__name__}: {exc}", "budget_calls": gate.calls}
        LOGGER.exception("ops_diagnose 运行失败：run_id=%s", run_id)
        done = finish(4, {"terminal_reason": f"RUN_ERROR:{type(exc).__name__}",
                          "plan_generation_status": "SKIPPED",
                          "plan_generation_reason": "RUN_FAILED"})
        await discard_checkpoint(checkpointer, run_id)
        return {"result": "FAILED", "run_id": run_id, "error": f"{type(exc).__name__}: {exc}",
                "finish_code": done.get("result_code"), "budget_calls": gate.calls}
    finally:
        stop_heartbeat.set()
        await beat_task

    if lease_lost.is_set():   # 心跳已失：⛔ 写内容/起草/收口，交恢复者
        return {"result": "LEASE_LOST", "run_id": run_id, "code": "LEASE_LOST",
                "budget_calls": gate.calls}

    diagnosis = {**(final.get("diagnosis") or {}),
                 "scenario": final.get("scenario"),
                 "knowledge_context": final.get("knowledge_context"),
                 "evidence_snapshot": log.rows_by_id(),
                 **_registry_meta_fields()}
    draft_status: dict = {}
    # 起草必须排在终结之前：事件写入要持有租约；起草失败只记日志，不改 run 终态
    plan_id = draft_plan_best_effort(
        draft_writer=runtime.draft_plan_factory(run_id, runtime.worker_id, fence),
        events=writer, run_id=run_id, incident_id=int(run["incident_id"]),
        draft=final.get("plan_draft"), status_sink=draft_status)
    snapshot = {"agents": final.get("agents") or [],
                "messages": final.get("messages") or [],
                "step_trace": _dedupe_tool_calls(final.get("tool_calls") or []),
                "diagnosis": diagnosis,
                "knowledge": final.get("knowledge_context"),
                "hypotheses": final.get("hypotheses") or [],
                "missing_evidence": diagnosis.get("missing_evidence") or [],
                "model_version": model_version,
                "prompt_version": _prompt_version(),
                "plan_generation_status": draft_status.get("status", "NOT_ATTEMPTED"),
                "plan_generation_reason": draft_status.get("reason")}
    if lease_lost.is_set():   # 起草后失租：⛔ 拿旧 fence 收口；已写草稿留给恢复/人工核账
        return {"result": "LEASE_LOST", "run_id": run_id, "code": "LEASE_LOST",
                "budget_calls": gate.calls}
    # L3：场景未解析 / 要求人工分类 ⇒ 终态 INSUFFICIENT_EVIDENCE(5)，⛔ 记成 DONE；
    # 这类 run 进入 needs_human 统计，且没有可执行动作。
    scenario_status = (final.get("scenario") or {}).get("status")
    missing = diagnosis.get("missing_evidence") or []
    if scenario_status != "resolved":
        final_status = 5
        snapshot["terminal_reason"] = "UNKNOWN_SCENARIO"
    elif "manual_classification_required" in missing:
        final_status = 5
        snapshot["terminal_reason"] = "MANUAL_CLASSIFICATION_REQUIRED"
    else:
        final_status = 3
    done = finish(final_status, snapshot)
    await discard_checkpoint(checkpointer, run_id)
    result_label = "DONE" if final_status == 3 else "INSUFFICIENT_EVIDENCE"
    return {"result": result_label if done.get("result_code") == "FINISHED" else "FINISH_CONFLICT",
            "run_id": run_id, "code": done.get("result_code"), "status": done.get("actual_status"),
            "plan_draft": final.get("plan_draft"), "plan_id": plan_id,
            "plan_generation_status": snapshot["plan_generation_status"],
            "budget_calls": gate.calls}


def recover_expired_run(run_id: int, *, runtime: DiagnosisRuntime) -> dict:
    """崩溃恢复：租约过期的 RUNNING(2) ⇒ 夺权(op=3) + 终结 FAILED(4)；CANCELLING(6) ⇒ 夺权 + 收敛 CANCELLED(7)；不自动重跑。"""
    run = runtime.load_run(run_id)
    status = int(run.get("status") or 0)
    if status not in (2, 6):
        return {"result": "SKIPPED", "run_id": run_id, "status": status,
                "reason": "非 RUNNING/CANCELLING，不属崩溃残留"}
    took = runtime.lifecycle(run_id=run_id, op=3, owner=runtime.worker_id,
                             lease_seconds=runtime.lease_seconds, expect_fence=0,
                             final_status=None, snapshot=None)
    if took.get("result_code") != "TAKEN_OVER":
        return {"result": "NOT_RECOVERED", "run_id": run_id,
                "code": took.get("result_code"), "reason": took.get("reason")}
    fence = int(took.get("new_fence") or 0)
    # 🔴 用夺权过程锁内回读的实际状态裁决终态；⛔ 用夺权前读到的 status（中间可能已被取消）
    actual = int(took.get("actual_status") or 0)
    if actual not in (2, 6):
        return {"result": "NOT_RECOVERED", "run_id": run_id, "code": "NOT_ACTIVE",
                "status": actual, "reason": "夺权时实际状态已不是 RUNNING/CANCELLING"}
    final_status = 7 if actual == 6 else 4
    done = runtime.lifecycle(run_id=run_id, op=4, owner=runtime.worker_id,
                             lease_seconds=runtime.lease_seconds, expect_fence=fence,
                             final_status=final_status, snapshot=None)
    return {"result": "RECOVERED", "run_id": run_id, "final_status": final_status,
            "code": done.get("result_code")}


def _dedupe_tool_calls(rows):
    """续跑可能把同一工具调用再记一次：按 round/phase/agent/tool/params/evidence_id 去重，保留首次。

    round/phase 必须在键里：补查轮同参调用会命中工具缓存并复用同一证据 id，若按旧键
    （不含轮次）去重，补查轮轨迹会被初始轮的自动补采行吞掉（2026-11-20 现证）。
    """
    seen: set = set()
    out = []
    for row in rows:
        if not isinstance(row, dict):
            out.append(row)
            continue
        key = (row.get("round"), row.get("phase"), row.get("agent"), row.get("tool"),
               json.dumps(row.get("params") or {}, ensure_ascii=False, sort_keys=True, default=str),
               row.get("evidence_id"))
        if key in seen:
            continue
        seen.add(key)
        out.append(row)
    return out


async def discard_checkpoint(checkpointer, run_id: int) -> None:
    """终态后删除本 run 的 SQLite checkpoint；⛔ 不删失租/待恢复的 checkpoint。"""
    if checkpointer is None:
        return
    try:
        await checkpointer.adelete_thread(f"ops-run-{run_id}")
    except Exception:  # noqa: BLE001 —— 删除失败不改变业务终态，7 天 GC 兜底
        LOGGER.warning("checkpoint 删除失败（7 天 GC 兜底）：run_id=%s", run_id, exc_info=True)


async def resume_expired_run(run_id: int, *, runtime: DiagnosisRuntime, checkpointer,
                             **run_kwargs) -> dict:
    """恢复扫描：租约/截止到期的 RUNNING ⇒ 夺权后按 checkpoint 续跑；CANCELLING ⇒ 收敛 CANCELLED。"""
    if checkpointer is None:
        return recover_expired_run(run_id, runtime=runtime)
    run = runtime.load_run(run_id)
    status = int(run.get("status") or 0)
    if status not in (2, 6):
        return {"result": "SKIPPED", "run_id": run_id, "status": status,
                "reason": "非 RUNNING/CANCELLING，不属崩溃残留"}
    took = runtime.lifecycle(run_id=run_id, op=3, owner=runtime.worker_id,
                             lease_seconds=runtime.lease_seconds, expect_fence=0,
                             final_status=None, snapshot=None)
    if took.get("result_code") != "TAKEN_OVER":
        return {"result": "NOT_RECOVERED", "run_id": run_id,
                "code": took.get("result_code"), "reason": took.get("reason")}
    fence = int(took.get("new_fence") or 0)
    actual = int(took.get("actual_status") or 0)
    if actual == 6:
        done = runtime.lifecycle(run_id=run_id, op=4, owner=runtime.worker_id,
                                 lease_seconds=runtime.lease_seconds, expect_fence=fence,
                                 final_status=7, snapshot=None)
        await discard_checkpoint(checkpointer, run_id)
        return {"result": "RECOVERED", "run_id": run_id, "final_status": 7,
                "code": done.get("result_code")}
    if actual != 2:
        return {"result": "NOT_RECOVERED", "run_id": run_id, "code": "NOT_ACTIVE",
                "status": actual, "reason": "夺权时实际状态已不是 RUNNING/CANCELLING"}
    # AG-P2 §5.6：续跑前比对 checkpoint 里的场景 digest；不一致或缺失 ⇒ 不冒险续跑，
    # 直接收口 FAILED(4) + terminal_reason=REGISTRY_CHANGED_OR_UNKNOWN（转人工重新发起）。
    mismatch = await _checkpoint_registry_mismatch(checkpointer, run_id)
    if mismatch is not None:
        done = runtime.lifecycle(run_id=run_id, op=4, owner=runtime.worker_id,
                                 lease_seconds=runtime.lease_seconds, expect_fence=fence,
                                 final_status=4,
                                 snapshot={"terminal_reason": "REGISTRY_CHANGED_OR_UNKNOWN",
                                           "plan_generation_status": "SKIPPED",
                                           "plan_generation_reason": "REGISTRY_CHANGED_OR_UNKNOWN"})
        await discard_checkpoint(checkpointer, run_id)
        return {"result": "RECOVERED", "run_id": run_id, "final_status": 4,
                "reason": "REGISTRY_CHANGED_OR_UNKNOWN", "code": done.get("result_code")}
    result = await run_diagnosis(run_id, runtime=runtime, checkpointer=checkpointer,
                                 claim_fence=fence, **run_kwargs)
    return {**result, "resumed": True}


async def _checkpoint_registry_mismatch(checkpointer, run_id: int) -> str | None:
    """读 checkpoint 里的场景 digest 并与当前注册表比对；返回原因码（None = 可续跑）。

    - 拿不到 checkpoint 状态或场景节点尚未写入 digest ⇒ `checkpoint_digest_missing`
    - digest 不等于当前注册表 ⇒ `registry_digest_changed`
    """
    current_digest = None
    try:
        from app.ops_registry import current_registry
        loaded = current_registry()
        if loaded.registry is not None:
            current_digest = loaded.registry.digest()
    except Exception:  # noqa: BLE001 —— 当前注册表读不到 ⇒ 视为不一致
        current_digest = None
    if not current_digest:
        return "registry_unavailable"
    try:
        thread = {"configurable": {"thread_id": f"ops-run-{run_id}"}}
        checkpoint_tuple = await checkpointer.aget_tuple(thread)
    except Exception:  # noqa: BLE001 —— 读 checkpoint 失败按不可续跑处理
        return "checkpoint_unreadable"
    if checkpoint_tuple is None:
        return "checkpoint_missing"
    checkpoint = getattr(checkpoint_tuple, "checkpoint", None)
    if checkpoint is None and isinstance(checkpoint_tuple, (tuple, list)) and len(checkpoint_tuple) > 1:
        checkpoint = checkpoint_tuple[1]
    channel_values = (checkpoint or {}).get("channel_values") if isinstance(checkpoint, dict) else None
    scenario = (channel_values or {}).get("scenario") if isinstance(channel_values, dict) else None
    digest = scenario.get("registry_digest") if isinstance(scenario, dict) else None
    if not digest:
        return "checkpoint_digest_missing"
    if digest != current_digest:
        return "registry_digest_changed"
    return None


def checkpoint_path(settings) -> Path:
    """SQLite checkpoint 路径：配置优先；缺省 <mall-ai>/data/ops_checkpoints.sqlite（本地短存，⛔ 不进 git）。"""
    configured = (getattr(settings, "ops_checkpoint_path", "") or "").strip()
    if configured:
        return Path(configured)
    return Path(__file__).resolve().parents[1] / "data" / "ops_checkpoints.sqlite"


@asynccontextmanager
async def open_checkpointer(settings):
    """打开 AsyncSqliteSaver（调用方 async with）；目录不存在时先建。"""
    from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver
    path = checkpoint_path(settings)
    path.parent.mkdir(parents=True, exist_ok=True)
    async with AsyncSqliteSaver.from_conn_string(str(path)) as saver:
        yield saver


def _db_cancel_check(runtime: DiagnosisRuntime, run_id: int) -> Callable[[], bool]:
    """进程侧取消观测：每次调用读一次 `run.status`；6(CANCELLING) ⇒ True，其余或读不到 ⇒ False。

    图节点边界的 `_check_cancelled`（`ops_diagnosis.py`，三处边界）早已接收并使用 `cancel_check`，
    但之前 CLI 的 `main()` 从不传它 ⇒ 真正跑起来的 worker 观测不到库里的 6（只有 `--recover` 那一路
    会收敛 CANCELLING）。本函数把这半接上：不新造第二套取消机制，只读 `load_run` 返回的 `status`。
    读不到（连接失败/行缺失）时返回 False：观测失败按未取消处理，不打断诊断主流程。
    """
    def check() -> bool:
        try:
            run = runtime.load_run(run_id)
        except Exception:   # 观测失败按「未取消」继续（诊断主流程的成败由它自己的分支决定）
            LOGGER.warning("取消观测读库失败（失败关闭按未取消继续）：run_id=%s", run_id)
            return False
        return int(run.get("status") or 0) == 6

    return check


#: 单次只读 HTTP 的超时（秒）；总预算 = 5 + 1 退避 + 5 ≤ 11s
PAY_QUERY_TIMEOUT = 5.0
#: 只读 GET 可重试的状态（连接/超时另由 TransportError 分支处理）；429/401/403/404 一律不重试
RETRYABLE_HTTP_STATUS = frozenset({502, 503, 504})
RETRY_BACKOFF_SECONDS = 1.0


async def _http_get_readonly(client, url: str, *, params: dict, headers: dict):
    """只读 GET：连接/超时或 502/503/504 至多重试一次，退避 1 秒；其余状态原样返回。

    返回 `(resp, attempts)`：真实传输尝试次数（1 或 2），供工具信封的 `attempts` 字段上报
    进 L5c 调用轨迹——⛔ 轨迹里写死 1 而传输层偷偷重试。
    """
    import httpx
    # L1c：当前有 span（/ops 请求中间件设置）才把 traceparent 传给下游；没有就不编头。
    outbound = dict(headers or {})
    traceparent = tracing.outbound_traceparent()
    if traceparent:
        outbound["traceparent"] = traceparent
    attempts = 1
    try:
        resp = await client.get(url, params=params, headers=outbound)
    except httpx.TransportError:
        attempts = 2
        await asyncio.sleep(RETRY_BACKOFF_SECONDS)
        resp = await client.get(url, params=params, headers=outbound)
    if resp.status_code in RETRYABLE_HTTP_STATUS:
        attempts = 2
        await asyncio.sleep(RETRY_BACKOFF_SECONDS)
        resp = await client.get(url, params=params, headers=outbound)
    return resp, attempts


def _portal_pay_query(portal_base: str, internal_token: str, *, client_factory=None):
    """`active_pay_query(order_sn)` 的生产实现：`GET /internal/ops/payments/active-query`。

    此前 CLI 侧 `tools_for` 把 `pay_query` 写死 `None` ⇒ 支付域恒返回 channel-not-configured，
    拿不到权威通道读数 ⇒ 分析师判证据不足 ⇒ 无计划可起草。本函数返回工具层的信封形状
    （`ops_tools._pay_query_tool` 接收 `{"ok":…,"data":…}`）；通道不可用或查无订单一律
    `ok=False` + reason，不抛异常——工具层约定失败时降级而不中断。
    """
    base = portal_base.rstrip("/")

    async def query(order_sn: str) -> dict:
        import httpx
        factory = client_factory or (
            lambda: httpx.AsyncClient(timeout=httpx.Timeout(PAY_QUERY_TIMEOUT)))
        try:
            async with factory() as http:
                resp, attempts = await _http_get_readonly(
                    http, base + "/internal/ops/payments/active-query",
                    params={"orderSn": order_sn},
                    headers={"X-Mall-Internal-Token": internal_token})
        except Exception as exc:   # 连不上/超时 ⇒ 失败关闭，不静默改走真实支付渠道
            return {"ok": False, "reason": f"channel-error:{type(exc).__name__}"}
        if resp.status_code != 200:
            return {"ok": False, "reason": f"channel-http:{resp.status_code}", "attempts": attempts}
        try:
            body = resp.json()
        except Exception:
            return {"ok": False, "reason": "channel-bad-json", "attempts": attempts}
        if body.get("code") != 200:
            return {"ok": False, "reason": f"channel-code:{body.get('code')}", "attempts": attempts}
        data = body.get("data") or {}
        return {"ok": True, "attempts": attempts,
                "data": {"trade_status": data.get("trade_status"),
                         "amount": data.get("amount"),
                         "channel": data.get("channel")}}

    return query


def _portal_trade_events(portal_base: str, internal_token: str, limit: int = 50, *, client_factory=None):
    """`trade_events(order_id)` 的生产实现：`GET /internal/ops/trade-events`。

    区分不同故障假设要靠支付事件记录，而 `ops_trade_event` 表对 `ops_reader` 账号没有任何授权，
    mall-ai 只能走这条 HTTP 只读口；不要为了少一个端点给 ops 账号放权。
    返回工具层的信封形状（`ops_tools._trade_events_tool` 接收 `{"ok":…,"data":[…行]}`）；
    功能关闭（`mall.ops.enabled=false` ⇒ 路由不注册 404）与业务码非 200 一律 `ok=False` + reason，不抛。
    """
    base = portal_base.rstrip("/")

    async def read(order_id: int) -> dict:
        import httpx
        factory = client_factory or (
            lambda: httpx.AsyncClient(timeout=httpx.Timeout(PAY_QUERY_TIMEOUT)))
        try:
            async with factory() as http:
                resp, attempts = await _http_get_readonly(
                    http, base + "/internal/ops/trade-events",
                    params={"orderId": int(order_id), "limit": int(limit)},
                    headers={"X-Mall-Internal-Token": internal_token})
        except Exception as exc:   # 连不上/超时 ⇒ 失败关闭（读不到 ≠ 没有事件）
            return {"ok": False, "reason": f"read-error:{type(exc).__name__}"}
        if resp.status_code != 200:
            return {"ok": False, "reason": f"read-http:{resp.status_code}", "attempts": attempts}
        try:
            body = resp.json()
        except Exception:
            return {"ok": False, "reason": "read-bad-json", "attempts": attempts}
        if body.get("code") != 200:
            return {"ok": False, "reason": f"read-code:{body.get('code')}", "attempts": attempts}
        return {"ok": True, "attempts": attempts, "data": list(body.get("data") or [])}

    return read


class _TtlCache:
    """进程内短缓存：**只给静态检索结果用**。

    业务事实（订单/支付/库存/退款…）⛔ 不进这里——排查必须读当时的最新状态，
    跨任务复用旧快照会把诊断建立过期数据上。操作手册是静态知识，重复检索没有正确性代价。
    容量有界、按最近使用淘汰；过期即删（惰性，不挂定时器）。
    """

    def __init__(self, *, ttl_seconds: float = 300.0, max_entries: int = 128,
                 clock: Callable[[], float] = time.monotonic) -> None:
        self._ttl = max(0.0, float(ttl_seconds))
        self._max = max(1, int(max_entries))
        self._clock = clock
        self._items: OrderedDict[str, tuple[dict, float]] = OrderedDict()

    def get(self, key: str) -> dict | None:
        item = self._items.get(key)
        if item is None:
            return None
        value, expires_at = item
        if self._clock() >= expires_at:
            self._items.pop(key, None)
            return None
        self._items.move_to_end(key)
        return value

    def put(self, key: str, value: dict) -> None:
        if self._ttl <= 0:
            return
        self._items[key] = (value, self._clock() + self._ttl)
        self._items.move_to_end(key)
        while len(self._items) > self._max:
            self._items.popitem(last=False)

    def __len__(self) -> int:
        return len(self._items)


def _runbook_retrieve(settings, *, cache: _TtlCache | None = None):
    """L6-2 生产检索缝：专用 BM25（最多 3 块），失败返回 reason，⛔ 抛给图。

    `cache` 是进程内短缓存（缺省 300 秒 / 128 条）：同一查询在 TTL 内不再打 ES，
    只缓存成功结果（有 chunks 且无 reason）——通道恢复后下一个查询立即正常。
    """
    if not getattr(settings, "es_base_url", None):
        async def _unconfigured(query: str) -> dict:
            return {"reason": "search-unavailable", "items": [], "index_revision": None,
                    "observed_at": None, "query": query}
        return _unconfigured

    from app.retrieval import runbook

    store = cache if cache is not None else _TtlCache()

    async def _retrieve(query: str) -> dict:
        key = query.strip()
        cached = store.get(key)
        if cached is not None:
            return cached
        client = runbook.RunbookClient(es_base_url=settings.es_base_url)
        try:
            async with asyncio.timeout(11):
                result = await client.search(query, page_size=3)
                out: dict | None = None
                if result.status != 200:
                    out = {"reason": result.data.get("reason") or "search-unavailable",
                           "items": [], "index_revision": result.data.get("index_revision"),
                           "observed_at": None, "query": query}
                else:
                    chunks = []
                    for hit in result.data["items"]:
                        detail = await client.detail(hit["chunk_id"], version=hit["version"],
                                                     index_revision=result.data["index_revision"])
                        if detail.status != 200:
                            out = {**result.data, "items": [], "reason": detail.data.get("reason")}
                            break
                        if detail.data.get("content_hash") != hit.get("content_hash"):
                            out = {**result.data, "items": [], "reason": "source-changed"}
                            break
                        chunks.append(detail.data)
                    if out is None:
                        out = {**result.data, "items": chunks}
        except (TimeoutError, OSError):
            out = {"items": [], "reason": "search-unavailable", "query": query}
        finally:
            await client.close()
        if out.get("items") and not out.get("reason"):
            store.put(key, out)
        return out

    return _retrieve


def _db_runtime(settings) -> DiagnosisRuntime:
    """生产实现：ops_reader 读 / ops_writer 写；与数据库账号授权逐条对齐（只 CALL 已授权的存储过程，只写已授权的列）。"""
    cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                   database=settings.ops_db_name)

    def _writer_proc(sql: str, args: tuple) -> dict:
        """过程调用 = 一个显式短事务：begin → CALL → 消费全部结果 → commit；异常 rollback。
        `open_writer` 的连接是 autocommit=True，这里显式 begin 才能让「状态+内容+事件」同事务提交。"""
        conn = db_ops.open_writer(cfg)
        try:
            conn.begin()
            with conn.cursor() as cur:
                cur.execute(sql, args)
                row = cur.fetchone()
                while cur.nextset():
                    pass          # 过程可能先回更新计数、再回末尾 SELECT：必须消费干净才能 commit
            conn.commit()
            return dict(row or {})
        except Exception:
            conn.rollback()
            raise
        finally:
            conn.close()

    def _reader_one(sql: str, args: tuple) -> dict | None:
        conn = db_ops.open_reader(cfg)
        try:
            with conn.cursor() as cur:
                cur.execute(sql, args)
                row = cur.fetchone()
            return None if row is None else dict(row)
        finally:
            conn.close()

    def lifecycle(*, run_id, op, owner, lease_seconds, expect_fence, final_status, snapshot) -> dict:
        return _writer_proc("CALL ops_run_lifecycle(%s,%s,%s,%s,%s,%s,%s)", (
            run_id, op, owner, lease_seconds, expect_fence, final_status,
            None if snapshot is None else json.dumps(snapshot, ensure_ascii=False, default=str)))

    def budget_apply(*, run_id, fence, op, reservation_id, amount,
                     price_table_version, fx_rate_version) -> dict:
        return _writer_proc("CALL ops_budget_apply(%s,%s,%s,%s,%s,%s,%s)", (
            run_id, fence, op, reservation_id, amount, price_table_version, fx_rate_version))

    def load_run(run_id: int) -> dict:
        row = _reader_one(
            "SELECT r.id, r.incident_id, r.status, r.fence, r.budget_overrun, r.trace_id,"
            " r.create_time, r.diagnosis, i.order_id"
            " FROM ops_diagnosis_run r LEFT JOIN ops_incident i ON i.id = r.incident_id"
            " WHERE r.id = %s", (run_id,))
        if row is None:
            raise RuntimeError(f"run 不存在：{run_id}")
        return row

    def load_incident(run_id: int) -> dict | None:
        incident = _reader_one(
            "SELECT i.* FROM ops_incident i"
            " JOIN ops_diagnosis_run r ON r.incident_id = i.id WHERE r.id = %s", (run_id,))
        if incident is None:
            return None
        # 对象 id 补映射：C2 的 seckill_goods_id、售后单 apply_id、C1/C4 的 sku_id
        # 都只在 detector 证据快照的 row 里，incident 表本身没有这些列。
        evidence_rows = _reader_query(
            cfg,
            "SELECT payload FROM ops_incident_evidence"
            " WHERE incident_id = %(incident_id)s AND collected_by = 'detector' ORDER BY id",
            {"incident_id": incident["id"]})
        hints = ops_rules.incident_object_hints(
            incident.get("type"), [row.get("payload") for row in evidence_rows])
        incident.update({key: value for key, value in hints.items()
                         if incident.get(key) in (None, "")})
        return incident

    def load_evidence(run_id: int) -> list[dict]:
        """恢复用：按 run 读已落库诊断证据（collected_by = diag{run_id}:{domain}）。"""
        rows = _reader_query(
            cfg,
            "SELECT e.id, e.source_type, e.reference_id, e.payload, e.collected_by, e.observed_at"
            " FROM ops_incident_evidence e"
            " JOIN ops_diagnosis_run r ON r.incident_id = e.incident_id"
            " WHERE r.id = %(run_id)s AND e.collected_by LIKE %(prefix)s ORDER BY e.id",
            {"run_id": run_id, "prefix": f"diag{run_id}:%"})
        out = []
        for row in rows:
            payload = row.get("payload")
            if isinstance(payload, str):
                try:
                    payload = json.loads(payload)
                except ValueError:
                    payload = {}
            collected = str(row.get("collected_by") or "")
            out.append({"id": int(row["id"]),
                        "domain": collected.split(":", 1)[1] if ":" in collected else "",
                        "source_type": int(row.get("source_type") or 0),
                        "reference_id": str(row.get("reference_id") or ""),
                        "payload": payload or {},
                        "observed_at": row.get("observed_at")})
        return out

    def load_events(run_id: int) -> list[dict]:
        """恢复用：读本 run 已写普通事件，供 OpsEventWriter 按事件摘要去重。"""
        rows = _reader_query(
            cfg,
            "SELECT seq, event_type, agent_id, task_id, payload FROM ops_diagnosis_event"
            " WHERE run_id = %(run_id)s AND event_class = 1 ORDER BY seq",
            {"run_id": run_id})
        out = []
        for row in rows:
            payload = row.get("payload")
            if isinstance(payload, str):
                try:
                    payload = json.loads(payload)
                except ValueError:
                    payload = {}
            data = {"runId": run_id, "agentId": row.get("agent_id"),
                    "taskId": row.get("task_id"), **(payload or {}),
                    "seq": int(row.get("seq") or 0)}
            out.append({"event": row.get("event_type"), "data": data})
        return out

    def trace_link_writer(**kw) -> bool:
        """关系行只增不改：`INSERT IGNORE` 让重放幂等（ops_writer 无 UPDATE 权限）。"""
        sql = ("INSERT IGNORE INTO ops_trace_link (source_trace_id, source_span_id,"
               " target_trace_id, target_span_id, relation_type, source_event_id,"
               " object_type, object_id, order_id, run_id, occurred_at, source)"
               " VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,COALESCE(%s,CURRENT_TIMESTAMP(3)),%s)")
        conn = db_ops.open_writer(cfg)
        try:
            with conn.cursor() as cur:
                cur.execute(sql, (
                    kw["source_trace_id"], kw["source_span_id"],
                    kw["target_trace_id"], kw["target_span_id"],
                    kw["relation_type"], kw["source_event_id"],
                    kw["object_type"], kw["object_id"], kw["order_id"],
                    kw["run_id"], kw.get("occurred_at"), kw["source"]))
                return cur.rowcount > 0
        finally:
            conn.close()

    def evidence_sink_factory(run_id: int, owner: str, fence: int) -> Callable[[dict], int]:
        def sink(record: dict) -> int:
            row = _writer_proc("CALL ops_run_append_evidence(%s,%s,%s,%s,%s,%s,%s)", (
                run_id, owner, fence, int(record["source_type"]), str(record["reference_id"]),
                json.dumps(record.get("payload") or {}, ensure_ascii=False, default=str),
                f"diag{run_id}:{record.get('domain', '?')}"))
            if row.get("result_code") != "APPENDED":
                raise RuntimeError(f"证据落库失败：{row.get('result_code')} {row.get('reason')}")
            return int(row.get("evidence_id") or 0)
        return sink

    async def order_timeline(order_id: int) -> dict:
        from app.tools.ops_tools import QUERY_CATALOG_BY_ID
        history = await asyncio.to_thread(
            _reader_query, cfg, QUERY_CATALOG_BY_ID["order_history"].sql,
            {"order_id": order_id, "limit": 41})
        stages = await asyncio.to_thread(
            _reader_query, cfg,
            "SELECT id, stage_code, object_type, object_id, order_id, state, occurred_at,"
            " observed_at, source, source_event_id FROM ops_trade_fact"
            " WHERE order_id = %(order_id)s ORDER BY observed_at, id LIMIT 41",
            {"order_id": order_id})
        return {"ok": True, "source_type": 1,
                "data": {"order_id": order_id, "history": history, "stages": stages}}

    def tools_for(domain: str, *, evidence_sink=None, incident=None) -> dict:
        from app.tools import ops_tools
        scope = None
        if isinstance(incident, dict) and incident:
            scope = ops_tools.build_object_scope(
                incident, db_query=lambda sql, params: _reader_query(cfg, sql, params))
        return ops_tools.build_domain_tools(
            domain, db_query=lambda sql, params: _reader_query(cfg, sql, params),
            # 支付查单口：走 portal 的内部只读接口获取权威通道读数——
            # 此前写死 None ⇒ 支付域恒 channel-not-configured ⇒ 分析师无权威读数 ⇒ 无计划可起草
            pay_query=_portal_pay_query(settings.portal_base_url, settings.internal_token),
            order_timeline=None,     # 订单时间线：portal 侧端点尚未实现，现传 None，工具降级
            # 支付事件表只读口：区分不同故障假设所需的证据来源
            trade_events=_portal_trade_events(settings.portal_base_url, settings.internal_token),
            evidence_sink=evidence_sink, scope=scope)

    def event_persist_factory(run_id: int, owner: str, fence: int) -> Callable[[dict], int]:
        def persist(event: dict) -> int:
            data = event.get("data") or {}
            payload = {k: v for k, v in data.items() if k not in ("seq", "ts")}
            row = _writer_proc("CALL ops_event_append(%s,%s,%s,%s,%s,%s,%s)", (
                run_id, owner, fence, str(event.get("event")), data.get("agentId"), data.get("taskId"),
                json.dumps(payload, ensure_ascii=False, default=str)))
            if row.get("result_code") != "APPENDED":
                raise RuntimeError(f"事件落库失败：{row.get('result_code')} {row.get('reason')}")
            return int(row.get("new_seq") or 0)
        return persist

    def draft_plan_factory(run_id: int, owner: str, fence: int) -> Callable[..., int | None]:
        def draft(*, incident_id, action, preconditions, params, risk_level,
                  risk_hint, reason) -> int | None:
            row = _writer_proc("CALL ops_run_draft_plan(%s,%s,%s,%s,%s,%s,%s,%s,%s)", (
                run_id, owner, fence, str(action),
                json.dumps(dict(preconditions), ensure_ascii=False, default=str),
                None if params is None else json.dumps(params, ensure_ascii=False, default=str),
                int(risk_level), risk_hint, reason or ""))
            code = row.get("result_code")
            if code == "DRAFTED":
                return int(row.get("plan_id") or 0)
            if code == "ACTIVE_PLAN_EXISTS":
                return None
            raise RuntimeError(f"草稿落库失败：{code} {row.get('reason')}")
        return draft

    return DiagnosisRuntime(
        worker_id=settings.ops_worker_id,
        lease_seconds=settings.ops_diag_lease_seconds,
        heartbeat_seconds=float(settings.ops_diag_heartbeat_seconds),
        max_input_tokens=settings.ops_diag_max_input_tokens,
        max_output_tokens=settings.ops_diag_max_output_tokens,
        price_per_1k_cny=settings.ops_diag_price_per_1k_cny,
        price_table_version=settings.ops_diag_price_table_version,
        fx_rate_version=settings.ops_diag_fx_rate_version,
        allowed_actions=ops_actions.draftable_action_names(),
        action_params=ops_actions.action_param_map(),
        load_run=load_run, load_incident=load_incident, lifecycle=lifecycle,
        budget_apply=budget_apply, evidence_sink_factory=evidence_sink_factory,
        tools_for=tools_for, event_persist_factory=event_persist_factory,
        runbook_retrieve=_runbook_retrieve(settings),
        draft_plan_factory=draft_plan_factory,
        trace_link_writer=trace_link_writer,
        deterministic_dispatch=settings.ops_diag_deterministic_dispatch,
        load_evidence=load_evidence, load_events=load_events,
        max_followup_rounds=getattr(settings, "ops_diag_max_followup_rounds", 1),
        adaptive_rounds=getattr(settings, "ops_diag_adaptive_rounds", False),
        tool_timeout_seconds=getattr(settings, "ops_diag_tool_timeout_seconds", 5.0),
        max_tasks_per_run=getattr(settings, "ops_diag_max_tasks_per_run", 4),
        max_task_steps=getattr(settings, "ops_diag_max_task_steps", 4),
        max_step_tool_calls=getattr(settings, "ops_diag_max_step_tool_calls", 4),
        max_tool_calls_per_task=getattr(settings, "ops_diag_max_tool_calls_per_task", 12),
        max_observation_chars=getattr(settings, "ops_diag_max_observation_chars", 4000),
        max_playbook_chars=getattr(settings, "ops_diag_max_playbook_chars", 2000),
        triage_llm_enabled=getattr(settings, "ops_diag_triage_llm_enabled", False),
        tool_protocol=getattr(settings, "ops_diag_tool_protocol", "json"))


def _reader_query(cfg: db_ops.DbConfig, sql: str, params: dict) -> list:
    """只读查询（ops_reader；`db_ops.scan` 的 SELECT-only 守卫同样生效）。"""
    conn = db_ops.open_reader(cfg)
    try:
        return db_ops.scan(conn, sql, params)
    finally:
        conn.close()


def main(argv: list[str] | None = None) -> int:
    """CLI：`python -m jobs.ops_diagnose --run-id N [--recover]`。"""
    parser = argparse.ArgumentParser(prog="jobs.ops_diagnose", description="MallOps 诊断作业（单次 CLI）")
    parser.add_argument("--run-id", type=int, required=True)
    parser.add_argument("--recover", action="store_true",
                        help="崩溃恢复：租约过期的 RUNNING/CANCELLING ⇒ 夺权+收口（⛔ 不重跑）")
    parser.add_argument("--resume", action="store_true",
                        help="崩溃续跑：夺权后从 SQLite checkpoint 继续（P2-1；CANCELLING 仍只收口）")
    parser.add_argument("--worker-id", default=None,
                        help="覆盖 mall.ops.worker-id（缺省取配置；本地实跑/演示用，⛔ 仍非请求体身份）")
    args = parser.parse_args(argv)
    from app.config import load_settings
    settings = load_settings()
    if args.worker_id:   # 进程身份只来自配置或本参数；请求体和模型输出永远不能作为 owner
        settings = dataclasses.replace(settings, ops_worker_id=args.worker_id)
    runtime = _db_runtime(settings)
    if args.recover:
        result = recover_expired_run(args.run_id, runtime=runtime)
    elif args.resume:
        from app.main import app as product_app
        from app.main import lifespan as product_lifespan

        async def _amain_resume() -> dict:
            async with product_lifespan(product_app):
                llm = getattr(product_app.state, "llm_ops", product_app.state.llm_no_retry)
                async with open_checkpointer(settings) as saver:
                    return await resume_expired_run(
                        args.run_id, runtime=runtime, checkpointer=saver,
                        trace_settings=settings,
                        executor=stream_text_executor(llm, max_tokens=settings.ops_diag_max_output_tokens),
                        usage_getter=lambda: llm.last_usage, model_version=settings.llm_model,
                        cancel_check=_db_cancel_check(runtime, args.run_id),
                        call_gate=ModelCallGate(settings.ops_diag_max_model_call_concurrency),
                        length_retry_factory=lambda mt: stream_text_executor(llm, max_tokens=mt),
                        length_retry_getter=lambda: llm.last_finish_reason,
                        length_retry_max_output=getattr(
                            settings, "ops_diag_length_retry_max_output", 0))

        result = asyncio.run(_amain_resume())
    else:
        from app.main import app as product_app
        from app.main import lifespan as product_lifespan   # 与产品服务同一套装配（经 FastAPI lifespan 起依赖）

        async def _amain() -> dict:
            async with product_lifespan(product_app):
                # ops 专用：关闭 SDK 隐式重试（max_retries=0），并把输出上限透传到真实请求
                llm = getattr(product_app.state, "llm_ops", product_app.state.llm_no_retry)
                async with open_checkpointer(settings) as saver:
                    return await run_diagnosis(
                        args.run_id, runtime=runtime, trace_settings=settings,
                        executor=stream_text_executor(llm, max_tokens=settings.ops_diag_max_output_tokens),
                        usage_getter=lambda: llm.last_usage, model_version=settings.llm_model,
                        # 接上图节点边界的取消观测：库中出现状态 6(CANCELLING) 时收敛为已取消
                        cancel_check=_db_cancel_check(runtime, args.run_id),
                        # L2b：CLI 单 run 也过同一枚进程内并发闸（容量来自配置，验收档默认 2）
                        call_gate=ModelCallGate(settings.ops_diag_max_model_call_concurrency),
                        # R4c：截断自动补发（重试是新的 executor 调用 ⇒ 逐次过预算闸）
                        length_retry_factory=lambda mt: stream_text_executor(llm, max_tokens=mt),
                        length_retry_getter=lambda: llm.last_finish_reason,
                        length_retry_max_output=getattr(
                            settings, "ops_diag_length_retry_max_output", 0),
                        checkpointer=saver)

        result = asyncio.run(_amain())
        # 单次 CLI 马上退出：显式关闭导出器把队列里最后一枚根 span 发出去（⛔ 常驻 worker 不走这里）
        tracing.get_exporter(settings).close()
    print(json.dumps(result, ensure_ascii=False, default=str))
    return 0 if result.get("result") in ("DONE", "RECOVERED") else 1


if __name__ == "__main__":
    raise SystemExit(main())
