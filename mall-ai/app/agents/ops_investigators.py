# -*- coding: utf-8 -*-
"""五域调查 Agent 运行时：每个调查域一次独立的模型调用。

实现"独立职责、独立上下文、独立结构化输出"（另一半按域分权在 `ops_tools`）：
- 每个域一枚独立的系统提示词（`INVESTIGATOR_SYSTEM_PROMPTS`）；一次调查的上下文只含本域任务与工具结果；
- 两相迷你循环：第一相由模型给出 `tool_requests`（只读工具），代码按域白名单执行，
  越权请求整条丢弃（连尝试都不尝试）；第二相回喂工具结果，产出 `InvestigationResult`（Pydantic 校验）；
- 终稿必须通过同域检查与证据校验（证据要存在、属于本 incident、本域可见），任一不过该域返回
  failed 信封；单域失败不影响其余域，归并规则在图上层。

LLM 执行器是注入的 `executor(messages) -> str`，与 `LlmStream.stream_text` 同形：
真实接线就是收流拼全文。
数据最小化：进模型话术的 incident 字段只允许 `PROMPT_INCIDENT_FIELDS` 白名单里的，
手机号、原始载荷等敏感或无关字段不进 prompt。
"""

from __future__ import annotations

import json
import time
from typing import Any, Callable, Mapping

from pydantic import ValidationError

from app import json_extract, ops_state
from app.prompts import ops as ops_prompts
from app.tools import ops_tools

#: 调查域（五个字母域；与 ops_rules / actions.yaml 里的域码同一套）
INVESTIGATOR_DOMAINS: tuple[str, ...] = ("A", "B", "C", "D", "E")

#: 第一相工具请求的硬上限，超出丢弃，防模型一次把工具清单刷满
MAX_TOOL_REQUESTS = 6

#: 允许进模型话术的 incident 字段（数据最小化白名单；手机号、原始载荷等字段不进 prompt）
PROMPT_INCIDENT_FIELDS: tuple[str, ...] = (
    "incident_no", "type", "severity", "title", "order_sn", "order_id", "detected_at",
    # 售后单主键：D/B 域的 return_apply_state/refund_state 需要它；缺了就如实走 missing
    "apply_id",
    # 库存行主键：C1/C4 的 stock_snapshot 需要它（检测行主键即 sku id）
    "sku_id",
    # 秒杀库存场景的对象 id：C 调查员要靠它调 `redis_stock_mismatch`；缺了就如实走 missing
    "seckill_goods_id",
)

#: 输出契约与各域系统提示词的正文在 `app/prompts/ops/*.txt`（改提示词只改文本文件）
_OUTPUT_CONTRACT = ops_prompts.OUTPUT_CONTRACT
INVESTIGATOR_SYSTEM_PROMPTS: dict[str, str] = dict(ops_prompts.INVESTIGATOR_SYSTEM_PROMPTS)

#: 单条工具结果回喂模型前的行数上限（截断保上下文与数据最小化）
DIGEST_MAX_ROWS = 20

#: C 域确定性补查上限：订单明细里的 SKU 最多自动补查两个库存快照
AUTO_FOLLOW_MAX_SKUS = 2

#: C 域补查工具（订单明细 → 库存快照）；链路固定，不交给模型决定
_AUTO_FOLLOW_STOCK_TOOL = "db_readonly:stock_snapshot"

#: 调查员话术是否逐工具附 JSON Schema（P2-2 默认开；P2-3 金额族 A/B 可显式关，⛔ 不改默认）
TOOL_SCHEMA_IN_PROMPT = True


def _render_tool_catalog(tools: Mapping[str, Callable]) -> str:
    """把本域工具清单连同每个工具要求的参数名渲染进模型话术。

    工具名与参数名同列一行：`- <工具名>  params: a, b`。参数名取自 `ops_tools.tool_param_names`
    （与校验器的精确键集同源）——此前只渲染工具名，模型不知道要带 `limit`/`apply_id` 等键，
    发出的请求因键集不齐被整条拒（真跑时 6 次调用全拒，诊断拿不到证据）。
    """
    lines = []
    for name in sorted(tools):
        params = ops_tools.tool_param_names(name)
        line = f"- {name}  params: {', '.join(params) if params else '（无）'}"
        if TOOL_SCHEMA_IN_PROMPT:
            line += f"  schema: {json.dumps(ops_tools.tool_schema(name), ensure_ascii=False)}"
        lines.append(line)
    return "\n".join(lines)


def _build_messages(domain: str, incident: Mapping[str, Any], task: ops_state.TaskSpec,
                    tools: Mapping[str, Callable]) -> list[dict[str, str]]:
    """装配两相共用的首轮消息（最小化 incident + 本域工具清单含参数 + 输出形状约定）。"""
    safe = {key: incident.get(key) for key in PROMPT_INCIDENT_FIELDS if incident.get(key) is not None}
    user = (
        "Incident（最小化）：" + json.dumps(safe, ensure_ascii=False, default=str) + "\n"
        f"任务：{task.task_id}（{task.objective}）\n"
        "可用只读工具（⚠️ params 必须**精确**给出下列键：多一个、少一个都会被服务端拒；"
        "取值一律为**正整数**，仅 order_sn/query 为字符串，limit ≤ 200）：\n"
        + _render_tool_catalog(tools) + "\n"
        f"第一相：输出 {{\"tool_requests\":[{{\"tool\":\"<工具名>\",\"params\":{{...}}}}]}}"
        f"（最多 {MAX_TOOL_REQUESTS} 条）；若证据已足，可直接输出最终 InvestigationResult JSON。"
    )
    return [{"role": "system", "content": INVESTIGATOR_SYSTEM_PROMPTS[domain]},
            {"role": "user", "content": user}]


def _iter_payloads(raw: str):
    """候选 JSON 对象：先走括号配对（含围栏），再补 `raw_decode` 扫出的独立对象。

    补扫是为了真模型现证的一种形状（2026-11-02 本地 qwen）：多个 tool_requests 小对象
    被中文逗号粘在同一行，括号扫描会切出一个整块不可解析的候选；`raw_decode` 能逐个取出。
    """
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


def _try_final_result(raw: str) -> ops_state.InvestigationResult | None:
    """逐个候选试完整校验（`json_extract` 的取候选方式）：第一个过 Pydantic 的即终稿；抠不出返回 None。"""
    for payload in _iter_payloads(raw):
        if "tool_requests" in payload:
            continue
        try:
            # 校验前先做保守归一：剥掉契约之外的键（含 findings 元素那一层）；值或必需键的问题照旧被拒
            payload = ops_state.strip_extra_keys(payload, ops_state.InvestigationResult,
                                                 list_fields={"findings": ops_state.Finding})
            return ops_state.InvestigationResult.model_validate(payload)
        except ValidationError:
            continue
    return None


def _extract_tool_requests(raw: str) -> list[tuple[str, dict]]:
    """抠出第一相的工具请求：兼容 `{"tool_requests":[...]}` 与被标点粘开的裸请求对象。

    形状不合的条目整条丢弃，不因一条坏请求毁掉整轮；重复请求保留原顺序（上限由调用方截断）。
    """
    out: list[tuple[str, dict]] = []

    def add(name, params):
        if not isinstance(name, str) or not isinstance(params, dict):
            return
        out.append((name, params))

    for payload in _iter_payloads(raw):
        requests = payload.get("tool_requests")
        if isinstance(requests, list):
            for item in requests:
                if isinstance(item, dict):
                    add(item.get("tool"), item.get("params"))
        elif "tool" in payload:
            add(payload.get("tool"), payload.get("params"))
    return out


def _resolve_index(index) -> Mapping[int, ops_state.EvidenceRef]:
    """index 可以是映射也可以是可调用（图上直接传证据账的 `index()`，校验时现算，含本轮新增的证据）。"""
    return index() if callable(index) else index


def _digest_tool_result(envelope: Mapping[str, Any], name: str, params: dict, ms: int = 0) -> dict:
    """工具结果回喂模型前的摘要：行数封顶、保留信封里的失败原因、带上证据 id 供 findings 引用。

    `ms` 是本次工具调用的实测耗时（毫秒），`/agents` 读侧装配 `tool.completed.digest/ms` 时要用。
    `object_ref/dependency/attempts` 一并透传：图侧把它们写进 L5c 调用轨迹（step_trace），
    其中 `attempts` 由传输层上报（HTTP 只读重试=2，其余=1），`dependency` 是工具的依赖键。
    """
    data = envelope.get("data")
    truncated = bool(envelope.get("truncated"))
    if isinstance(data, list) and len(data) > DIGEST_MAX_ROWS:
        data = data[:DIGEST_MAX_ROWS]
        truncated = True
    return {"tool": name, "ok": bool(envelope.get("ok")), "params": params, "data": data,
            "reason": envelope.get("reason"), "truncated": truncated, "ms": ms,
            "evidence_id": envelope.get("evidence_id"),
            "object_ref": envelope.get("object_ref"), "dependency": envelope.get("dependency"),
            "attempts": int(envelope.get("attempts") or 1)}


async def _auto_follow_stock(tools: Mapping[str, Callable], tool_results: list[dict]) -> None:
    """C 域确定性补查：订单明细拿到 `product_sku_id` 后自动读库存快照。

    2026-10-26 真机现证：模型只调 `order_stock_items` 就出终稿，H6「库存锁定账不一致」
    缺 `stock_snapshot` 证据只能标 unknown。这里补一条固定链路（范围仍受 `ObjectScope.sku_ids`
    约束、失败如实返回信封），不改模型决策、不越过本域白名单。
    """
    if _AUTO_FOLLOW_STOCK_TOOL not in tools:
        return
    queried: set[int] = set()
    for row in tool_results:
        if row.get("tool") != _AUTO_FOLLOW_STOCK_TOOL:
            continue
        sku = (row.get("params") or {}).get("sku_id")
        if type(sku) is int and sku > 0:   # 模型可能发非整数 sku_id（真机现证 "SKU-EVAL-98"），工具层已拒，这里只记合法值
            queried.add(sku)
    skus: list[int] = []
    for row in tool_results:
        if row.get("tool") != "db_readonly:order_stock_items" or not row.get("ok"):
            continue
        data = row.get("data")
        for item in data if isinstance(data, list) else []:
            if not isinstance(item, dict):
                continue
            sku = item.get("product_sku_id")
            if type(sku) is int and sku > 0 and sku not in queried and sku not in skus:
                skus.append(sku)
    for sku in skus[:AUTO_FOLLOW_MAX_SKUS]:
        started = time.perf_counter()
        try:
            envelope = await tools[_AUTO_FOLLOW_STOCK_TOOL]({"sku_id": sku})
        except ops_state.STOP_EXCEPTIONS:
            raise   # 停止异常不是工具失败：向上传播（与 executor 缝同规）
        except Exception as exc:
            envelope = {"ok": False, "tool": _AUTO_FOLLOW_STOCK_TOOL,
                        "reason": f"tool-error:{type(exc).__name__}"}
        tool_results.append(_digest_tool_result(
            envelope, _AUTO_FOLLOW_STOCK_TOOL, {"sku_id": sku},
            ms=int((time.perf_counter() - started) * 1000)))


async def run_investigator(domain: str, *, incident: Mapping[str, Any], task: ops_state.TaskSpec,
                           executor: Callable[[list[dict]], Any], tools: Mapping[str, Callable],
                           index: Mapping[int, ops_state.EvidenceRef], incident_id: int,
                           max_tool_requests: int = MAX_TOOL_REQUESTS,
                           final_retries: int = 1) -> dict:
    """跑一个域的调查：两相循环 + 同域检查 + 证据闸；返回 `{"ok": …, "result"/"reason", …}` 信封。

    `final_retries`：终稿无法解析或 domain 不符时，带原因回喂一次（有界；同一 executor/预算）。
    2026-11-02 本地 qwen 现证：调查员偶发把 A 域终稿写成 `domain=C`，整域判 failed，
    但工具证据已经落账 ⇒ 不重试会让“有证据但无 findings”的域白丢。
    """
    if domain not in INVESTIGATOR_DOMAINS:
        raise ValueError(f"未知调查域：{domain}（只有 A~E）")
    messages = _build_messages(domain, incident, task, tools)
    tool_results: list[dict] = []   # 失败信封也带上它：工具确实执行过，图侧据此照发 tool.completed 事件
    try:
        first_raw = await executor(messages)
    except ops_state.STOP_EXCEPTIONS:
        raise   # 预算拒绝/协作式取消属于策略性停止，不当作"单域失败"吞掉（终态由作业侧统一分派）
    except Exception as exc:   # 模型超时/连不上：该域记 failed，图上层按缺失处理
        return {"ok": False, "domain": domain, "reason": f"executor-error:{type(exc).__name__}",
                "tool_results": tool_results}

    final = _try_final_result(first_raw)
    final_raw = first_raw
    if final is None:
        requests = _extract_tool_requests(first_raw)
        for name, params in requests[:max_tool_requests]:
            if name not in tools:   # 不在本域白名单里的名字直接丢弃，连尝试都不尝试
                continue
            started = time.perf_counter()
            try:
                envelope = await tools[name](params)
            except ops_state.STOP_EXCEPTIONS:
                raise   # 停止异常不是工具失败：向上传播（与 executor 缝同规）
            except Exception as exc:   # 工具本应返回信封不抛异常，这里是兜底
                envelope = {"ok": False, "tool": name, "reason": f"tool-error:{type(exc).__name__}"}
            tool_results.append(_digest_tool_result(
                envelope, name, params, ms=int((time.perf_counter() - started) * 1000)))
        if domain == "C":
            await _auto_follow_stock(tools, tool_results)
        messages = messages + [
            {"role": "assistant", "content": first_raw},
            {"role": "user", "content": "工具结果（截断）："
             + json.dumps(tool_results, ensure_ascii=False, default=str)
             + "\n现在只输出最终 InvestigationResult JSON。"},
        ]
        try:
            final_raw = await executor(messages)
            final = _try_final_result(final_raw)
        except ops_state.STOP_EXCEPTIONS:
            raise   # 同上：预算拒绝/协作式取消必须向上传播，不能被当成模型失败
        except Exception as exc:
            return {"ok": False, "domain": domain, "reason": f"executor-error:{type(exc).__name__}",
                    "tool_results": tool_results}

    if final_retries > 0 and (final is None or final.domain != domain):
        reason = "输出无法解析为 InvestigationResult" if final is None \
            else f"domain={final.domain} 不是 {domain}"
        retry_messages = messages + [
            {"role": "assistant", "content": final_raw or ""},
            {"role": "user", "content": f"上一份输出不可用（{reason}）。只输出 domain=\"{domain}\" 的"
                                        "最终 InvestigationResult JSON（findings/unresolved/missing_evidence），"
                                        "不要解释、不要工具请求。"},
        ]
        try:
            final_raw = await executor(retry_messages)
            final = _try_final_result(final_raw)
        except ops_state.STOP_EXCEPTIONS:
            raise
        except Exception as exc:
            return {"ok": False, "domain": domain, "reason": f"executor-error:{type(exc).__name__}",
                    "tool_results": tool_results}

    if final is None:
        return {"ok": False, "domain": domain, "reason": "invalid-output", "tool_results": tool_results}
    if final.domain != domain:
        return {"ok": False, "domain": domain, "reason": f"domain-mismatch: {final.domain} != {domain}",
                "tool_results": tool_results}
    try:
        ops_state.validate_investigation_result(final, index=_resolve_index(index),
                                                incident_id=incident_id,
                                                visible_domains=frozenset({domain}))
    except ops_state.EvidenceGateViolation as exc:
        return {"ok": False, "domain": domain, "reason": f"evidence-gate: {exc}",
                "tool_results": tool_results}
    return {"ok": True, "domain": domain, "result": final, "tool_results": tool_results}

async def run_investigator_task(task: ops_state.TaskSpec, *, incident: Mapping[str, Any],
                                executor: Callable[[list[dict]], Any],
                                tools: Mapping[str, Callable], index, incident_id: int,
                                **kwargs) -> dict:
    """AG-P3 通用调查入口：按任务（`allowed_tools`/`evidence_kinds`/`max_steps`）跑有界循环。

    与旧 `run_investigator(domain, ...)` 的区别：不绑域码、不读五域提示词；工具面由
    `task.allowed_tools` 决定；返回信封与旧包装同族（`ok/domain/result/reason/tool_results`，
    另带 `task_id/steps/steps_used/tool_calls_used/stop_reason`）。
    """
    from app.agents import ops_task_loop

    if task.domain is not None and task.domain not in INVESTIGATOR_DOMAINS:
        raise ValueError(f"未知调查域：{task.domain}（只有 A~E）")
    envelope = await ops_task_loop.run_task(
        task, incident=incident, tools=tools, executor=executor, index=index,
        incident_id=incident_id, **kwargs)
    # 兼容字段：旧图读 `result.domain`（InvestigationResult 的 domain 已可选）；task.domain 有则回填
    result = envelope.get("result")
    if result is not None and result.domain is None and task.domain is not None:
        envelope["result"] = result.model_copy(update={"domain": task.domain})
    return envelope
