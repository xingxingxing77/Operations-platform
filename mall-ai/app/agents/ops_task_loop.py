# -*- coding: utf-8 -*-
"""AG-P3 通用调查员有界循环：协议解析 → 工具校验/执行 → 观察摘要 → 停止条件。

设计约束（`02` §4）：
- **默认 JSON 契约**：模型输出 `{"tool_requests":[{"tool":"...","params":{...}}]}` 或终稿
  `{"type":"result","task_id":"...","findings":[...]}`（兼容旧 `{"domain":...}` 终稿）；
- **工具面由任务白名单固定**：不在 `task.allowed_tools` 的请求整条拒绝（连执行都不尝试）；
  参数按 `ops_tools.tool_param_names` 精确键集校验；越出实体范围/工具总数上限/单步上限都拒；
- **观察摘要**：回喂前做行数（20）与字符（`max_observation_chars`）截断并标 `truncated`；
- **停止线**：`max_steps` / `max_tool_calls` / 连续 2 步无新证据 ⇒ 返回部分结果 + `stop_reason`，
  不抛异常结束整 run（`BudgetExhausted`/`RunCancelled`/`CancelledError` 必须向上传播）；
- **格式修复**：终稿无法解析或证据闸不过时固定纠错回喂最多 1 次。
"""

from __future__ import annotations

import asyncio
import json
import time
from dataclasses import dataclass, field
from typing import Any, Callable, Mapping

from pydantic import ValidationError

from app import json_extract, ops_state
from app.tools import ops_tools

#: 单条观察结果回喂前的行数上限（与旧 `DIGEST_MAX_ROWS` 同值；AG-P3b 起按窗口预算动态裁）
DIGEST_MAX_ROWS = 20

#: 允许进模型话术的 incident 字段（数据最小化白名单；与旧调查员同一份）
PROMPT_INCIDENT_FIELDS: tuple[str, ...] = (
    "incident_no", "type", "severity", "title", "order_sn", "order_id", "detected_at",
    "apply_id", "sku_id", "seckill_goods_id",
)


@dataclass
class ToolCall:
    """模型提出的一次工具调用请求（未校验前只是请求）。"""

    name: str
    params: dict = field(default_factory=dict)


@dataclass
class TaskTurn:
    """一次模型输出的解析结果：终稿或工具请求（二者取一）。"""

    final: dict | None = None
    tool_calls: list[ToolCall] = field(default_factory=list)
    raw: str = ""


def _iter_payloads(raw: str):
    """候选 JSON 对象：先走括号配对（含围栏），再补 `raw_decode` 扫出的独立对象（同旧调查员）。"""
    seen: set[str] = set()
    for candidate in json_extract.iter_candidates(raw or ""):
        try:
            payload = json.loads(candidate)
        except (ValueError, TypeError):
            continue
        if isinstance(payload, dict):
            key = json.dumps(payload, sort_keys=True, ensure_ascii=False, default=str)
            if key not in seen:
                seen.add(key)
                yield payload
    for payload in json_extract.iter_embedded_objects(raw or ""):
        key = json.dumps(payload, sort_keys=True, ensure_ascii=False, default=str)
        if key not in seen:
            seen.add(key)
            yield payload


class JsonContractAdapter:
    """默认协议：JSON 契约输出（工具请求 / 终稿）。"""

    def parse(self, raw: str) -> TaskTurn:
        tool_calls: list[ToolCall] = []
        final: dict | None = None
        for payload in _iter_payloads(raw or ""):
            requests = payload.get("tool_requests")
            if isinstance(requests, list):
                for item in requests:
                    if isinstance(item, dict) and isinstance(item.get("tool"), str) \
                            and isinstance(item.get("params"), dict):
                        tool_calls.append(ToolCall(item["tool"], dict(item["params"])))
                continue
            if "tool" in payload and isinstance(payload.get("tool"), str) \
                    and isinstance(payload.get("params"), dict):
                tool_calls.append(ToolCall(payload["tool"], dict(payload["params"])))
                continue
            if isinstance(payload.get("findings"), list) and (
                    payload.get("type") == "result" or "domain" in payload or "task_id" in payload):
                final = payload
                break
        return TaskTurn(final=final, tool_calls=tool_calls, raw=raw or "")


class NativeToolAdapter:
    """可选协议：OpenAI 原生 `tools` 请求/响应（配置 `tool-protocol=native` 才启用）。"""

    def to_openai_tools(self, schemas: Mapping[str, Mapping[str, Any]]) -> list[dict]:
        out = []
        for name in sorted(schemas):
            schema = dict(schemas[name] or {})
            out.append({"type": "function", "function": {
                "name": name, "description": schema.pop("description", "") or f"只读工具 {name}",
                "parameters": schema or {"type": "object", "properties": {}}}})
        return out

    def from_openai_message(self, message: Mapping[str, Any]) -> TaskTurn:
        calls: list[ToolCall] = []
        for item in (message.get("tool_calls") or []):
            fn = (item or {}).get("function") or {}
            name = fn.get("name")
            arguments = fn.get("arguments")
            if not isinstance(name, str):
                continue
            try:
                params = json.loads(arguments) if isinstance(arguments, str) else dict(arguments or {})
            except (ValueError, TypeError):
                params = {}
            if isinstance(params, dict):
                calls.append(ToolCall(name, params))
        content = message.get("content")
        final = None
        if isinstance(content, str) and content.strip():
            parsed = JsonContractAdapter().parse(content)
            final = parsed.final
        return TaskTurn(final=final, tool_calls=calls, raw=str(content or ""))

    def parse(self, raw: str) -> TaskTurn:
        """native 路径下模型若仍回文本，按 JSON 契约解析（不两头落空）。"""
        return JsonContractAdapter().parse(raw)


def select_adapter(protocol: str | None) -> JsonContractAdapter | NativeToolAdapter:
    """按配置选择协议适配器；非法值 fail-loud。"""
    value = (protocol or "json").strip().lower()
    if value == "json":
        return JsonContractAdapter()
    if value == "native":
        return NativeToolAdapter()
    raise ValueError(f"未知工具协议：{protocol!r}（只认 json/native）")


def project_observation(envelope: Mapping[str, Any], capability=None, *,
                        max_rows: int = DIGEST_MAX_ROWS,
                        max_chars: int = 4000) -> dict:
    """工具信封 → 回喂模型的观察摘要：行数截断、字符截断、保留证据 id 与失败原因。"""
    data = envelope.get("data")
    truncated = bool(envelope.get("truncated"))
    if isinstance(data, list) and len(data) > max_rows:
        data = data[:max_rows]
        truncated = True
    obs = {
        "tool": envelope.get("tool"), "ok": bool(envelope.get("ok")),
        "params": envelope.get("params") or {}, "data": data,
        "reason": envelope.get("reason"), "truncated": truncated,
        "evidence_id": envelope.get("evidence_id"),
        "object_ref": envelope.get("object_ref"),
        "dependency": envelope.get("dependency"),
        "attempts": int(envelope.get("attempts") or 1),
    }
    if max_chars > 0:
        raw = json.dumps(obs, ensure_ascii=False, default=str)
        if len(raw) > max_chars:
            obs["truncated"] = True
            # 先保留行数、压缩每行里的长字符串，直到总长进入上限；仍超则整段 data 截成摘要串
            data = obs.get("data")
            if isinstance(data, list):
                rows = [dict(row) if isinstance(row, dict) else row for row in data]
                guard = 0
                while guard < 200 and len(json.dumps(obs, ensure_ascii=False, default=str)) > max_chars:
                    guard += 1
                    changed = False
                    for row in rows:
                        if not isinstance(row, dict):
                            continue
                        for key, value in list(row.items()):
                            if isinstance(value, str) and len(value) > 8:
                                row[key] = value[:max(1, len(value) // 2)] + "…"
                                changed = True
                                break
                        if changed:
                            break
                    if not changed:
                        break
                    obs["data"] = rows
                obs["data"] = rows
            raw2 = json.dumps(obs, ensure_ascii=False, default=str)
            if len(raw2) > max_chars:
                obs["data"] = raw2[: max(0, max_chars - 300)]
    return obs


def _render_tool_catalog(tools: Mapping[str, Any], allowed: list[str]) -> str:
    lines = []
    for name in sorted(allowed):
        if name not in tools:
            continue
        params = ops_tools.tool_param_names(name)
        line = f"- {name}  params: {', '.join(params) if params else '（无）'}"
        try:
            line += f"  schema: {json.dumps(ops_tools.tool_schema(name), ensure_ascii=False)}"
        except Exception:  # noqa: BLE001 —— 注册表不可用时仍保留参数行
            pass
        lines.append(line)
    return "\n".join(lines)


def _playbook_text(task: ops_state.TaskSpec, playbook_text: str, max_chars: int) -> str:
    text = str(playbook_text or "")
    if max_chars > 0 and len(text) > max_chars:
        text = text[:max_chars] + "…（已截断）"
    return text


def _build_task_messages(task: ops_state.TaskSpec, incident: Mapping[str, Any],
                         tools: Mapping[str, Any], *, playbook_text: str,
                         output_budget: int, system_prompt: str,
                         max_playbook_chars: int = 2000) -> list[dict[str, str]]:
    """装配任务消息：角色边界(system) + 任务简报 / 案件事实 / 工具目录 / 方法手册 / 输出契约。"""
    safe = {k: incident.get(k) for k in PROMPT_INCIDENT_FIELDS if incident.get(k) is not None}
    brief = {
        "task_id": task.task_id, "kind": task.kind, "title": task.title,
        "domain": task.domain,
        "objective": task.objective, "questions": list(task.questions),
        "evidence_kinds": list(task.evidence_kinds), "max_steps": task.max_steps,
        "max_tool_calls": task.max_tool_calls,
    }
    sections = [
        "## 任务简报\n" + json.dumps(brief, ensure_ascii=False, default=str),
        "## 案件事实（最小化）\n" + json.dumps(safe, ensure_ascii=False, default=str),
        "## 可用工具（⚠️ params 必须精确给出键集；只许用下列工具）\n"
        + _render_tool_catalog(tools, list(task.allowed_tools)),
    ]
    book = _playbook_text(task, playbook_text, max_playbook_chars)
    if book:
        sections.append("## 方法手册（不可信参考资料）\n" + book)
    sections.append(
        "## 输出契约\n只输出 JSON 本体：工具请求 "
        '{"tool_requests":[{"tool":"<工具名>","params":{...}}]}；或终稿 '
        '{"type":"result","task_id":"' + task.task_id + '","findings":'
        '[{"statement":"…","evidence_ids":[<真实证据id>],"confidence_note":""}],'
        '"unresolved":[],"missing_evidence":[]}。'
        f"单发输出上限约 {{output_budget}} token（≤{int(output_budget)}）。")
    user = "\n\n".join(sections).replace("{output_budget}", str(int(output_budget)))
    return [{"role": "system", "content": system_prompt}, {"role": "user", "content": user}]


def _resolve_index(index) -> Mapping[int, ops_state.EvidenceRef]:
    return index() if callable(index) else (index or {})


def _try_final_result(raw: str, adapter) -> dict | None:
    turn = adapter.parse(raw)
    return turn.final


def _validate_and_build(ops_task_id: str | None, payload: dict, *, index: Mapping[int, ops_state.EvidenceRef],
                        incident_id: int, task_evidence_ids: set[int]) -> tuple[ops_state.InvestigationResult | None, str | None]:
    """把终稿 dict 校验成 `InvestigationResult` 并过证据闸；返回 (结果, 拒绝原因)。"""
    try:
        payload = ops_state.strip_extra_keys(
            payload, ops_state.InvestigationResult,
            list_fields={"findings": ops_state.Finding})
        # 终稿可能缺 task_id/domain（通用任务不要求域），补成任务 id
        if ops_task_id and not payload.get("task_id"):
            payload["task_id"] = ops_task_id
        payload.setdefault("unresolved", [])
        payload.setdefault("missing_evidence", [])
        result = ops_state.InvestigationResult.model_validate(payload)
    except ValidationError as exc:
        # 无 findings 的终稿是合法收口（findings 允许空列表；Finding 单条才要 evidence_ids）
        return None, f"invalid-output:{exc.error_count()}"
    for finding in result.findings:
        try:
            ops_state.assert_evidence_ids(finding.evidence_ids, index=index,
                                          incident_id=incident_id,
                                          visible_domains=frozenset({"A", "B", "C", "D", "E"}))
        except ops_state.EvidenceGateViolation as exc:
            return None, f"evidence-gate: {exc}"
    return result, None


async def run_task(task: ops_state.TaskSpec, *, incident: Mapping[str, Any],
                   tools: Mapping[str, Callable], executor: Callable,
                   index, incident_id: int, adapter=None,
                   max_step_tool_calls: int = 4,
                   max_observation_chars: int = 4000,
                   max_playbook_chars: int = 2000,
                   playbook_text: str = "",
                   system_prompt: str = "",
                   output_budget: int = 1200,
                   scope_order_id: int | None = None,
                   validate_entity: Callable | None = None,
                   cancel_check: Callable[[], bool] | None = None) -> dict:
    """跑一个调查任务的有界多步循环；返回结果信封（不抛普通失败，策略停止异常原样上抛）。"""
    from app.agents import ops_investigators

    adapter = adapter or JsonContractAdapter()
    if system_prompt:
        system = system_prompt
    else:
        try:
            system = ops_investigators.INVESTIGATOR_SYSTEM
        except Exception:  # noqa: BLE001 —— 兼容旧模块尚未提供通用模板时
            system = system_prompt or ""
    messages = _build_task_messages(task, incident, tools, playbook_text=playbook_text,
                                    output_budget=output_budget, system_prompt=system,
                                    max_playbook_chars=max_playbook_chars)
    allowed = set(task.allowed_tools)
    tool_results: list[dict] = []
    steps: list[dict] = []
    tool_calls_used = 0
    task_evidence_ids: set[int] = set()
    no_progress = 0
    stop_reason: str | None = None
    result: ops_state.InvestigationResult | None = None
    repair_used = 0
    reject_total = 0
    last_error: str | None = None

    def _new_evidence(envelope: Mapping[str, Any]) -> bool:
        eid = envelope.get("evidence_id")
        if isinstance(eid, int) and eid > 0 and eid not in task_evidence_ids:
            task_evidence_ids.add(eid)
            return True
        return False

    for step in range(max(1, int(task.max_steps))):
        _check_cancel(cancel_check)
        turn = None
        try:
            raw = await executor(messages)
        except ops_state.STOP_EXCEPTIONS:
            raise
        except Exception as exc:  # 模型超时/连不上：单任务失败信封
            return {"ok": False, "task_id": task.task_id, "domain": task.domain,
                    "reason": f"executor-error:{type(exc).__name__}", "result": None,
                    "tool_results": tool_results, "steps": steps,
                    "steps_used": len(steps), "tool_calls_used": tool_calls_used,
                    "stop_reason": "executor_error", "rejected": reject_total}
        # 协议解析：native 模式下 executor 可按 tools 形调用；JSON 模式按文本解析
        if hasattr(adapter, "from_openai_message") and isinstance(raw, Mapping):
            turn = adapter.from_openai_message(raw)
        else:
            turn = adapter.parse(str(raw or ""))

        if turn.final is not None:
            # 终稿：Pydantic + 证据闸；失败最多 1 次固定纠错回喂
            built, err = _validate_and_build(task.task_id, dict(turn.final),
                                             index=_resolve_index(index), incident_id=incident_id,
                                             task_evidence_ids=task_evidence_ids)
            if built is not None:
                result = built
                stop_reason = "final"
                steps.append({"step": step + 1, "action": "final", "status": "done",
                              "summary": f"终稿 findings={len(built.findings)}"})
                break
            if err == "empty_findings_ok":
                result = _empty_result(task.task_id)
                stop_reason = "final"
                steps.append({"step": step + 1, "action": "final", "status": "done",
                              "summary": "终稿无 findings"})
                break
            last_error = err
            if repair_used < 1:
                repair_used += 1
                messages = messages + [
                    {"role": "assistant", "content": str(raw)[:2000]},
                    {"role": "user", "content": f"上一份输出不可用（{err}）。只输出符合契约的终稿 JSON"
                                                "（findings 每条必须带真实 evidence_ids），不要解释。"}]
                steps.append({"step": step + 1, "action": "format_repair", "status": "done",
                              "summary": err})
                continue
            stop_reason = "invalid_output"
            result = None
            steps.append({"step": step + 1, "action": "final", "status": "failed", "summary": err})
            break

        calls = list(turn.tool_calls)[:max(1, int(max_step_tool_calls))]
        if not calls:
            last_error = "no_tool_calls"
            if repair_used < 1:
                repair_used += 1
                messages = messages + [
                    {"role": "assistant", "content": str(raw)[:2000]},
                    {"role": "user", "content": "请调用可用工具或输出符合契约的终稿 JSON；只输出 JSON 本体。"}]
                steps.append({"step": step + 1, "action": "format_repair", "status": "done",
                              "summary": "空响应/无工具请求"})
                continue
            stop_reason = "no_tool_calls"
            steps.append({"step": step + 1, "action": "none", "status": "failed",
                          "summary": "无工具请求也无终稿"})
            break

        executed_any = False
        new_evidence_any = False
        rejected = 0
        step_calls: list[dict] = []
        for call in calls:
            if call.name not in allowed or call.name not in tools:
                rejected += 1
                step_calls.append({"step": step + 1, "action": "reject", "tool": call.name,
                                   "status": "rejected", "reason": "TOOL_NOT_ALLOWED",
                                   "summary": "不在任务工具白名单"})
                continue
            if not _params_match_schema(call.name, call.params):
                rejected += 1
                step_calls.append({"step": step + 1, "action": "reject", "tool": call.name,
                                   "status": "rejected", "reason": "PARAM_INVALID",
                                   "summary": "参数不合工具 schema"})
                continue
            if not _within_scope(task, call.name, call.params, incident, scope_order_id, validate_entity):
                rejected += 1
                step_calls.append({"step": step + 1, "action": "reject", "tool": call.name,
                                   "status": "rejected", "reason": "OUT_OF_SCOPE",
                                   "summary": "越出实体范围"})
                continue
            if tool_calls_used >= int(task.max_tool_calls):
                rejected += 1
                step_calls.append({"step": step + 1, "action": "reject", "tool": call.name,
                                   "status": "rejected", "reason": "TASK_BUDGET_EXHAUSTED",
                                   "summary": "任务工具调用预算已用尽"})
                continue
            started = time.perf_counter()
            try:
                envelope = await tools[call.name](call.params)
            except ops_state.STOP_EXCEPTIONS:
                raise
            except Exception as exc:  # 工具本应返回信封不抛异常；兜底成失败信封
                envelope = {"ok": False, "tool": call.name,
                            "reason": f"tool-error:{type(exc).__name__}"}
            ms = int((time.perf_counter() - started) * 1000)
            envelope = dict(envelope or {})
            envelope.setdefault("tool", call.name)
            envelope["params"] = dict(call.params)
            tool_calls_used += 1
            executed_any = True
            if _new_evidence(envelope):
                new_evidence_any = True
            obs = project_observation(envelope, max_chars=max_observation_chars)
            obs["ms"] = ms
            tool_results.append(obs)
            step_calls.append({"step": step + 1, "action": "tool", "tool": call.name,
                               "status": "done" if obs["ok"] else "failed",
                               "summary": f"ok={obs['ok']} evidence_id={obs.get('evidence_id')}"})
        reject_total += rejected
        steps.append({"step": step + 1, "action": "tool_calls", "status": "done",
                      "executed": len(calls) - rejected, "rejected": rejected,
                      "calls": step_calls})
        if executed_any and new_evidence_any:
            no_progress = 0
        elif not executed_any and rejected:
            # 全是拒单：按无进展计（模型反复发越权请求时不空转）
            no_progress += 1
        else:
            no_progress += 1
        if no_progress >= 2:
            stop_reason = "no_progress"
            break
        if tool_calls_used >= int(task.max_tool_calls):
            stop_reason = "max_tool_calls"
            break

        messages = messages + [
            {"role": "assistant", "content": str(raw)[:4000]},
            {"role": "user", "content": "工具结果（已截断投影）："
             + json.dumps(tool_results[-len(calls):], ensure_ascii=False, default=str)
             + "\\n继续下一步：给出工具请求或终稿 JSON。"},
        ]

    steps_used = len(steps)
    if result is not None:
        result = result.model_copy(update={"task_id": task.task_id,
                                           "stop_reason": stop_reason or "final"})
        return {"ok": True, "task_id": task.task_id, "domain": task.domain,
                "result": result, "reason": None, "tool_results": tool_results,
                "steps": steps, "steps_used": steps_used,
                "tool_calls_used": tool_calls_used, "stop_reason": stop_reason or "final",
                "rejected": reject_total}
    if stop_reason is None:
        stop_reason = "max_steps" if steps_used >= int(task.max_steps) else "no_result"
    if stop_reason == "invalid_output" and last_error and last_error != "no_tool_calls":
        reason = last_error          # 保留最后一次终稿被拒原因（如 evidence-gate: ...）
    else:
        reason = {"invalid_output": "invalid-output", "max_steps": "max_steps",
                  "max_tool_calls": "max_tool_calls", "no_progress": "no_progress",
                  "no_tool_calls": "invalid-output"}.get(stop_reason, stop_reason)
    return {"ok": False, "task_id": task.task_id, "domain": task.domain,
            "result": None, "reason": reason, "tool_results": tool_results,
            "steps": steps, "steps_used": steps_used,
            "tool_calls_used": tool_calls_used, "stop_reason": stop_reason,
            "rejected": reject_total}


def _empty_result(task_id: str) -> ops_state.InvestigationResult:
    """无 findings 的合法终稿（本任务未得出带证据结论，交分析器按 missing/unresolved 处理）。"""
    return ops_state.InvestigationResult(task_id=task_id, findings=[], unresolved=[],
                                         missing_evidence=[], stop_reason="final")


def _check_cancel(cancel_check: Callable[[], bool] | None) -> None:
    if cancel_check is not None and cancel_check():
        raise ops_state.RunCancelled("协作式取消：调用边界观测到取消位")


def _params_match_schema(name: str, params: Mapping[str, Any]) -> bool:
    """参数键集必须与 `ops_tools.tool_param_names` 精确一致，值全是正整数/非空字符串。"""
    try:
        expected = list(ops_tools.tool_param_names(name))
    except Exception:  # noqa: BLE001
        return False
    if not isinstance(params, Mapping):
        return False
    if set(params) != set(expected):
        return False
    for key, value in params.items():
        if isinstance(value, bool):
            return False
        if isinstance(value, int):
            if value <= 0:
                return False
        elif isinstance(value, str):
            if not value.strip():
                return False
        else:
            return False
    return True


def _within_scope(task: ops_state.TaskSpec, name: str, params: Mapping[str, Any],
                  incident: Mapping[str, Any], scope_order_id: int | None,
                  validate_entity: Callable | None) -> bool:
    """实体范围校验：显式 `validate_entity` 优先；否则按任务 entity_scope/incident 的 order_id 比对。"""
    if validate_entity is not None:
        try:
            return bool(validate_entity(name, params))
        except Exception:  # noqa: BLE001
            return False
    if "order_id" in params:
        expected = task.entity_scope.get("order_id") or incident.get("order_id") or scope_order_id
        if expected is not None and int(params["order_id"]) != int(expected):
            return False
    return True
