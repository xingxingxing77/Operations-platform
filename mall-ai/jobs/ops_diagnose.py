# -*- coding: utf-8 -*-
"""MallOps 诊断作业（卡 M5d · jobs/ops_diagnose）：CLI + 钱闸 + run 生命周期。

一次 run 的固定序（03 §5.1 三过程是唯一写入面）：
  load_run(ops_reader) → `ops_run_lifecycle(op=1)` 领取（owner = 进程身份 `mall.ops.worker-id`，⛔ 请求体/模型输出）
  → [后台心跳 op=2 续租] → 跑图（executor 被**钱闸包**：每次调用前 `ops_budget_apply(op=1)` 预留保守上界、
    调用后 op=2 结算且沿用同一预留记录）→ 内容四列直接 UPDATE（G-25 授权面）
  → `op=4` 收口（终态快照 agents/messages/step_trace + 终态 status + 终态事件同事务）

终态分派：图正常 ⇒ DONE(3)｜BudgetExhausted ⇒ INSUFFICIENT_EVIDENCE(5) + `missing_evidence` 标注
（"预算耗尽未补查"）｜RunCancelled ⇒ CANCELLING(6) 再收敛 CANCELLED(7)（首个终态转换获胜由过程条件更新兜底）
｜其余异常 ⇒ FAILED(4)。`recover_expired_run`：租约过期的 RUNNING ⇒ 夺权(op=3) + 收口 FAILED（⛔ 不自动重跑）。

依赖全注入（`DiagnosisRuntime`）：判据用假件；真件 `_db_runtime()` 逐条对齐授权面（reader 读 / writer 写）。
⛔ 本模块不建 HTTP 客户端：查单与时间线两工具的依赖由 M5g 接（现传 None ⇒ 工具信封化降级，fail-soft）。
"""

from __future__ import annotations

import argparse
import asyncio
import dataclasses
import decimal
import json
import logging
from dataclasses import dataclass
from typing import Any, Callable

from app import db_ops, ops_actions, ops_events, ops_state
from app.agents import ops_diagnosis

LOGGER = logging.getLogger("mall-ai.ops_diagnose")

_FOUR = decimal.Decimal("0.0001")

#: 预算耗尽终态时写进 `missing_evidence` 的标注（卡：达上限 ⇒ 明确终态 + 如实标注）
BUDGET_EXHAUSTED_MARKER = "budget_exhausted_not_fully_investigated"

#: 钱闸拒绝异常（定义在 `ops_state` 的 app 层——调查员/图上节点要能识别并重抛；此处仅重导出）
BudgetExhausted = ops_state.BudgetExhausted

#: `update_content` 允许的列（逐字 = G-25 的列级 UPDATE 授权面；⛔ 多一列就 1143）
_CONTENT_COLUMNS = frozenset({"hypotheses", "missing_evidence", "diagnosis",
                              "step_trace", "agents", "messages", "model_version"})


def estimate_call_cost_cny(input_tokens: int, output_tokens: int, *, price_per_1k_cny: str) -> decimal.Decimal:
    """单次调用预留 = CEILING((in+out)/1000×单价 ×10⁴)/10⁴（v1.13：⛔ ROUND 半进位会低估 ⇒ 可超支）。"""
    raw = (decimal.Decimal(input_tokens + output_tokens) / decimal.Decimal(1000)
           * decimal.Decimal(price_per_1k_cny))
    return raw.quantize(_FOUR, rounding=decimal.ROUND_CEILING)


@dataclass
class DiagnosisRuntime:
    """adapter 组：真件 = `_db_runtime()`；判据用假件（同一接口）。"""

    worker_id: str
    lease_seconds: int
    heartbeat_seconds: float
    max_input_tokens: int
    max_output_tokens: int
    price_per_1k_cny: str
    price_table_version: str
    fx_rate_version: str
    allowed_actions: frozenset
    action_params: dict          # 🔴 MO-M7p（7f-H）：action_id → params_schema.fields（规划师填 params 用）
    load_run: Callable[[int], dict]
    load_incident: Callable[[int], dict | None]
    lifecycle: Callable[..., dict]
    budget_apply: Callable[..., dict]
    update_content: Callable[[int, dict], None]
    evidence_sink: Callable[[dict], int]
    tools_for: Callable[..., dict]
    event_persist_factory: Callable[[int, str, int], Callable[[dict], int]]
    draft_plan: Callable[..., int | None]


class BudgetGate:
    """把 executor 包起来：**先预留后调用再结算**；预留被拒 ⇒ BudgetExhausted（⛔ 不发出调用）。"""

    def __init__(self, *, run_id: int, fence: int, runtime: DiagnosisRuntime,
                 usage_getter: Callable[[], dict | None] | None = None) -> None:
        self._run_id = run_id
        self._fence = fence
        self._runtime = runtime
        self._usage_getter = usage_getter
        self._seq = 0
        self.calls = 0

    def _apply(self, op: int, *, reservation_id: str, amount: decimal.Decimal | None) -> dict:
        return self._runtime.budget_apply(
            run_id=self._run_id, fence=self._fence, op=op, reservation_id=reservation_id,
            amount=None if amount is None else str(amount),
            price_table_version=self._runtime.price_table_version,
            fx_rate_version=self._runtime.fx_rate_version)

    def wrap(self, executor: Callable) -> Callable:
        """包出预算版 executor：预留上界 → 调用 → 按实际用量结算（缺用量按预留额结算，⛔ 不回放）。"""

        async def budgeted(messages: list[dict]) -> str:
            self._seq += 1
            reservation_id = f"{self._run_id}-{self._seq}"   # reservation_id = run_id + 单调序号
            estimate = estimate_call_cost_cny(
                self._runtime.max_input_tokens, self._runtime.max_output_tokens,
                price_per_1k_cny=self._runtime.price_per_1k_cny)
            reserved = self._apply(1, reservation_id=reservation_id, amount=estimate)
            if reserved.get("result_code") != "RESERVED":
                raise BudgetExhausted(str(reserved.get("result_code")), str(reserved.get("reason")))
            reply = await executor(messages)
            usage = self._usage_getter() if self._usage_getter is not None else None
            # 超时/未获用量 ⇒ 按已预留上限结算（v1.10：预备不回放；⛔ 不凭空释放）
            actual = estimate if usage is None else estimate_call_cost_cny(
                int(usage.get("prompt_tokens") or 0), int(usage.get("completion_tokens") or 0),
                price_per_1k_cny=self._runtime.price_per_1k_cny)
            settled = self._apply(2, reservation_id=reservation_id, amount=actual)
            if settled.get("result_code") != "SETTLED":
                raise BudgetExhausted(str(settled.get("result_code")), str(settled.get("reason")))
            self.calls += 1
            return reply

        return budgeted


def stream_text_executor(llm: Any) -> Callable:
    """把 `LlmStream` 收流拼全文成 executor（与图/调查员的注入缝同形）。"""

    async def call(messages: list[dict]) -> str:
        parts: list[str] = []
        async for chunk in llm.stream_text(messages):
            parts.append(chunk)
        return "".join(parts)

    return call


def draft_plan_best_effort(*, runtime, events, run_id: int, incident_id: int,
                           draft: dict | None) -> int | None:
    """终态 DONE 且草稿非空 ⇒ 起草一行 `PLAN_READY(1)` 计划（7f-A：mall-ai 是起草的唯一权限方）。

    - `action` 必须来自注册表白名单（`ops_actions.draft_spec`；04 §A6：引用注册表外名字一律拒）——
      ⛔ 不硬编码动作名，`risk_level`/`preconditions` 两格也只从注册表取（⛔ 不信模型给的档位）。
    - 已有活动计划（一 incident 一活动计划）⇒ 返回 None，**不算失败**。
    - 起草失败只记日志、⛔ 不打断主流程（与心跳续租同一条口径：run 的终态由诊断结果决定）。
    """
    action = draft.get("action") if isinstance(draft, dict) else None
    if not action:
        return None
    spec = ops_actions.draft_spec(str(action))
    if spec is None:
        LOGGER.warning("草稿动作不在起草白名单（注册表未注册/未启用），⛔ 不落库：action=%r", action)
        return None
    try:
        plan_id = runtime.draft_plan(
            incident_id=incident_id, action=str(action), preconditions=spec["preconditions"],
            params=draft.get("params") or {}, risk_level=spec["risk_level"],
            risk_hint=draft.get("risk_hint"), reason=draft.get("reason") or "")
    except Exception:
        LOGGER.exception("起草修复计划失败（⛔ 不改 run 终态）：action=%s incident_id=%s", action, incident_id)
        return None
    if plan_id is not None:
        # 🔴 必须排在 `op=4` 收口之前：事件写入要 owner+租约+fence 三件套（收口即失权）
        events.append(ops_events.repair_plan_created(run_id, int(plan_id), str(action), spec["risk_level"]))
    return None if plan_id is None else int(plan_id)


async def run_diagnosis(run_id: int, *, runtime: DiagnosisRuntime, executor: Callable,
                        usage_getter: Callable[[], dict | None] | None = None,
                        cancel_check: Callable[[], bool] | None = None,
                        model_version: str = "",
                        evidence_log: ops_diagnosis.EvidenceLog | None = None) -> dict:
    """领取 → 跑图（钱闸包着 executor）→ 内容落库 → op=4 收口；返回终态读数 dict。"""
    if not runtime.worker_id:
        raise RuntimeError("缺配置 mall.ops.worker-id（进程身份；⛔ 请求体/模型输出）")
    run = runtime.load_run(run_id)
    claim = runtime.lifecycle(run_id=run_id, op=1, owner=runtime.worker_id,
                              lease_seconds=runtime.lease_seconds, expect_fence=0,
                              final_status=None, snapshot=None)
    if claim.get("result_code") != "CLAIMED":
        return {"result": "NOT_CLAIMED", "run_id": run_id,
                "code": claim.get("result_code"), "reason": claim.get("reason")}
    fence = int(claim.get("new_fence") or 0)
    persist = runtime.event_persist_factory(run_id, runtime.worker_id, fence)
    writer = ops_events.OpsEventWriter(run_id=run_id, persist=persist)
    gate = BudgetGate(run_id=run_id, fence=fence, runtime=runtime, usage_getter=usage_getter)
    log = evidence_log if evidence_log is not None else ops_diagnosis.EvidenceLog(
        incident_id=int(run["incident_id"]), persist=runtime.evidence_sink)

    stop_heartbeat = asyncio.Event()

    async def beat() -> None:
        while not stop_heartbeat.is_set():
            try:
                await asyncio.wait_for(stop_heartbeat.wait(), timeout=runtime.heartbeat_seconds)
                return
            except asyncio.TimeoutError:
                try:
                    runtime.lifecycle(run_id=run_id, op=2, owner=runtime.worker_id,
                                      lease_seconds=runtime.lease_seconds, expect_fence=fence,
                                      final_status=None, snapshot=None)
                except Exception:   # 续租失败只记日志：租约到期后由恢复面收敛（⛔ 卡死主流程）
                    LOGGER.exception("心跳续租失败：run_id=%s", run_id)

    beat_task = asyncio.create_task(beat())

    def finish(final_status: int, snapshot: dict | None) -> dict:
        return runtime.lifecycle(run_id=run_id, op=4, owner=runtime.worker_id,
                                 lease_seconds=runtime.lease_seconds, expect_fence=fence,
                                 final_status=final_status, snapshot=snapshot)

    try:
        graph = ops_diagnosis.build_diagnosis_graph(
            run_id=run_id, incident_id=int(run["incident_id"]), executor=gate.wrap(executor),
            load_incident=runtime.load_incident,
            tools_for=lambda domain: runtime.tools_for(domain, evidence_sink=log.sink),
            allowed_actions=runtime.allowed_actions, evidence_log=log, events=writer,
            action_params=runtime.action_params,
            cancel_check=cancel_check)
        final = await graph.ainvoke({"run_id": run_id})
    except ops_diagnosis.RunCancelled:
        finish(6, None)   # CANCELLING（协作式取消受理）
        done = finish(7, None)
        return {"result": "CANCELLED", "run_id": run_id, "code": done.get("result_code"),
                "status": done.get("actual_status"), "budget_calls": gate.calls}
    except BudgetExhausted as exc:
        runtime.update_content(run_id, {"missing_evidence": [BUDGET_EXHAUSTED_MARKER]})
        done = finish(5, None)
        return {"result": "BUDGET_EXHAUSTED", "run_id": run_id, "code": exc.code,
                "finish_code": done.get("result_code"), "budget_calls": gate.calls}
    except Exception as exc:   # 任何未归因失败 ⇒ FAILED 终态（⛔ 留永久 RUNNING）
        LOGGER.exception("ops_diagnose 运行失败：run_id=%s", run_id)
        done = finish(4, None)
        return {"result": "FAILED", "run_id": run_id, "error": f"{type(exc).__name__}: {exc}",
                "finish_code": done.get("result_code"), "budget_calls": gate.calls}
    finally:
        stop_heartbeat.set()
        await beat_task

    diagnosis = final.get("diagnosis") or {}
    runtime.update_content(run_id, {
        "diagnosis": diagnosis,
        "hypotheses": final.get("hypotheses") or [],
        "missing_evidence": diagnosis.get("missing_evidence") or [],
        "model_version": model_version,
    })
    snapshot = {"agents": final.get("agents") or [],
                "messages": final.get("messages") or [],
                "step_trace": final.get("tool_calls") or []}
    # 🔴 起草排在收口之前：事件落库要持有租约；起草失败只记日志（⛔ 不改 run 终态）
    plan_id = draft_plan_best_effort(runtime=runtime, events=writer, run_id=run_id,
                                     incident_id=int(run["incident_id"]),
                                     draft=final.get("plan_draft"))
    done = finish(3, snapshot)
    return {"result": "DONE" if done.get("result_code") == "FINISHED" else "FINISH_CONFLICT",
            "run_id": run_id, "code": done.get("result_code"), "status": done.get("actual_status"),
            "plan_draft": final.get("plan_draft"), "plan_id": plan_id, "budget_calls": gate.calls}


def recover_expired_run(run_id: int, *, runtime: DiagnosisRuntime) -> dict:
    """崩溃恢复：租约过期的 RUNNING(2) ⇒ 夺权(op=3) + 收口 FAILED(4)；CANCELLING(6) ⇒ 夺权 + 收敛 CANCELLED(7)；⛔ 不自动重跑。"""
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
    final_status = 7 if status == 6 else 4
    done = runtime.lifecycle(run_id=run_id, op=4, owner=runtime.worker_id,
                             lease_seconds=runtime.lease_seconds, expect_fence=fence,
                             final_status=final_status, snapshot=None)
    return {"result": "RECOVERED", "run_id": run_id, "final_status": final_status,
            "code": done.get("result_code")}


def _db_cancel_check(runtime: DiagnosisRuntime, run_id: int) -> Callable[[], bool]:
    """进程侧取消观测缝：每次调用读一次 `run.status`；6(CANCELLING) ⇒ True，其余/读不到 ⇒ False。

    🔴 MO-M8-D3e（MO-D104-5 收口欠账）：`run_diagnosis` 与图节点边界的 `_check_cancelled`
    （`ops_diagnosis.py:264`，三处边界）早已收/用 `cancel_check`，但 CLI 的 `main()` 从不传它
    ⇒ 真跑起来的 worker 观测不到库里的 6（只有 `--recover` 那一路会收 CANCELLING）。
    本函数把已有那半接上：⛔ 不新造第二套取消位，只把 `load_run` 返回的 `status` 读出来。
    读不到（连接失败/行缺）⇒ 失败关闭返回 False（⛔ 不把观测失败当取消，也不打断诊断主流程）。
    """
    def check() -> bool:
        try:
            run = runtime.load_run(run_id)
        except Exception:   # 观测失败按「未取消」继续（诊断主流程的成败由它自己的分支决定）
            LOGGER.warning("取消观测读库失败（失败关闭按未取消继续）：run_id=%s", run_id)
            return False
        return int(run.get("status") or 0) == 6

    return check


#: 04 §B1 查单口的 HTTP 超时（秒）
PAY_QUERY_TIMEOUT = 5.0


def _portal_pay_query(portal_base: str, internal_token: str):
    """`active_pay_query(order_sn)` 的真接线（04 §B1：`GET /internal/ops/payments/active-query`）。

    🔴 MO-M7n（7f-F）：此前 CLI 侧 `tools_for` 把 `pay_query` 写死 `None` ⇒ 支付域恒
    `channel-not-configured` ⇒ 拿不到权威通道读数 ⇒ 分析师判证据不足 ⇒ 无计划可起草。
    本函数返回工具层信封形状（`ops_tools._pay_query_tool` 吃的 `{"ok":…,"data":…}`）；
    通道不可用/查无订单一律 `ok=False` + reason（⛔ 不抛 —— 工具层承诺 fail-soft）。
    """
    base = portal_base.rstrip("/")

    async def query(order_sn: str) -> dict:
        try:
            import httpx
            with httpx.Client(timeout=PAY_QUERY_TIMEOUT) as http:
                resp = http.get(base + "/internal/ops/payments/active-query",
                                params={"orderSn": order_sn},
                                headers={"X-Mall-Internal-Token": internal_token})
        except Exception as exc:   # 连不上/超时 ⇒ 失败关闭（⛔ 不静默改走真渠道）
            return {"ok": False, "reason": f"channel-error:{type(exc).__name__}"}
        if resp.status_code != 200:
            return {"ok": False, "reason": f"channel-http:{resp.status_code}"}
        try:
            body = resp.json()
        except Exception:
            return {"ok": False, "reason": "channel-bad-json"}
        if body.get("code") != 200:
            return {"ok": False, "reason": f"channel-code:{body.get('code')}"}
        data = body.get("data") or {}
        return {"ok": True, "data": {"trade_status": data.get("trade_status"),
                                     "amount": data.get("amount"),
                                     "channel": data.get("channel")}}

    return query


def _portal_trade_events(portal_base: str, internal_token: str, limit: int = 50):
    """`trade_events(order_id)` 的真接线（MO-D104-7c：`GET /internal/ops/trade-events`）。

    台账口的价值全在「H1 与 H2 分得开」，而 `ops_trade_event` 对 `ops_reader` **零授权**（7b 的 T6）⇒
    mall-ai 只能走这条 HTTP 口，⛔ 不许为了少一枚端点去给 ops 账号放权。
    返回工具层信封形状（`ops_tools._trade_events_tool` 吃 `{"ok":…,"data":[…行]}`）；
    门控关（`mall.ops.enabled=false` ⇒ 路由不注册 404）与业务码非 200 一律 `ok=False` + reason（⛔ 不抛）。
    """
    base = portal_base.rstrip("/")

    async def read(order_id: int) -> dict:
        try:
            import httpx
            with httpx.Client(timeout=PAY_QUERY_TIMEOUT) as http:
                resp = http.get(base + "/internal/ops/trade-events",
                                params={"orderId": int(order_id), "limit": int(limit)},
                                headers={"X-Mall-Internal-Token": internal_token})
        except Exception as exc:   # 连不上/超时 ⇒ 失败关闭（读不到 ≠ 没有事件）
            return {"ok": False, "reason": f"read-error:{type(exc).__name__}"}
        if resp.status_code != 200:
            return {"ok": False, "reason": f"read-http:{resp.status_code}"}
        try:
            body = resp.json()
        except Exception:
            return {"ok": False, "reason": "read-bad-json"}
        if body.get("code") != 200:
            return {"ok": False, "reason": f"read-code:{body.get('code')}"}
        return {"ok": True, "data": list(body.get("data") or [])}

    return read


def _db_runtime(settings) -> DiagnosisRuntime:
    """真件：ops_reader 读 / ops_writer 写；逐条对齐 03 §5 授权面（过程 CALL + G-22/24/25/27 列级面）。"""
    cfg = db_ops.DbConfig.from_env(host=settings.ops_db_host, port=settings.ops_db_port,
                                   database=settings.ops_db_name)

    def _writer_proc(sql: str, args: tuple) -> dict:
        conn = db_ops.open_writer(cfg)
        try:
            with conn.cursor() as cur:
                cur.execute(sql, args)
                row = cur.fetchone()
            return dict(row or {})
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
        row = _reader_one("SELECT id, incident_id, status, fence, budget_overrun FROM ops_diagnosis_run"
                          " WHERE id = %s", (run_id,))
        if row is None:
            raise RuntimeError(f"run 不存在：{run_id}")
        return row

    def load_incident(run_id: int) -> dict | None:
        return _reader_one(
            "SELECT i.* FROM ops_incident i"
            " JOIN ops_diagnosis_run r ON r.incident_id = i.id WHERE r.id = %s", (run_id,))

    def update_content(run_id: int, fields: dict) -> None:
        columns = [k for k in fields if k in _CONTENT_COLUMNS]
        if not columns:
            return
        sets = ", ".join(f"`{column}` = %s" for column in columns)   # 列名来自冻结白名单，⛔ 非用户输入
        args = [fields[c] if c == "model_version"
                else json.dumps(fields[c], ensure_ascii=False, default=str) for c in columns]
        conn = db_ops.open_writer(cfg)
        try:
            with conn.cursor() as cur:
                cur.execute(f"UPDATE ops_diagnosis_run SET {sets} WHERE id = %s", (*args, run_id))
        finally:
            conn.close()

    def evidence_sink(record: dict) -> int:
        conn = db_ops.open_writer(cfg)
        try:
            return db_ops.append_evidence(
                conn, incident_id=int(record["incident_id"]), source_type=int(record["source_type"]),
                reference_id=str(record["reference_id"]), payload=record.get("payload") or {},
                collected_by=f"diagnosis:{record.get('domain', '?')}")
        finally:
            conn.close()

    def tools_for(domain: str, *, evidence_sink=None) -> dict:
        from app.tools import ops_tools
        return ops_tools.build_domain_tools(
            domain, db_query=lambda sql, params: _reader_query(cfg, sql, params),
            # 🔴 MO-M7n（7f-F）：04 §B1 查单口真接线（portal local 桩只读事实口）——
            # 此前写死 None ⇒ 支付域恒 channel-not-configured ⇒ 分析师无权威读数 ⇒ 无计划可起草
            pay_query=_portal_pay_query(settings.portal_base_url, settings.internal_token),
            order_timeline=None,     # 04 §B3 时间线：portal 侧端点尚未实现（另立批），现 fail-soft
            # 🔴 MO-D104-7c：支付域事件台账只读口真接线（H2 从 unknown 转实的那半证据源）
            trade_events=_portal_trade_events(settings.portal_base_url, settings.internal_token),
            evidence_sink=evidence_sink)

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

    def draft_plan(*, incident_id, action, preconditions, params, risk_level,
                   risk_hint, reason) -> int | None:
        """起草口：`ops_writer` 的 9 列列级 INSERT（G-29）—— mall-ai 是这条 INSERT 的唯一持有者。"""
        conn = db_ops.open_writer(cfg)
        try:
            return db_ops.draft_repair_plan(
                conn, incident_id=int(incident_id), action=action,
                preconditions=dict(preconditions), params=params, risk_level=int(risk_level),
                risk_hint=risk_hint, reason=reason, created_by="agent")
        finally:
            conn.close()

    return DiagnosisRuntime(
        worker_id=settings.ops_worker_id,
        lease_seconds=settings.ops_diag_lease_seconds,
        heartbeat_seconds=float(settings.ops_diag_heartbeat_seconds),
        max_input_tokens=settings.ops_diag_max_input_tokens,
        max_output_tokens=settings.ops_diag_max_output_tokens,
        price_per_1k_cny=settings.ops_diag_price_per_1k_cny,
        price_table_version=settings.ops_diag_price_table_version,
        fx_rate_version=settings.ops_diag_fx_rate_version,
        allowed_actions=ops_actions.enabled_action_names(),
        action_params=ops_actions.action_param_map(),
        load_run=load_run, load_incident=load_incident, lifecycle=lifecycle,
        budget_apply=budget_apply, update_content=update_content, evidence_sink=evidence_sink,
        tools_for=tools_for, event_persist_factory=event_persist_factory,
        draft_plan=draft_plan)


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
    parser.add_argument("--worker-id", default=None,
                        help="覆盖 mall.ops.worker-id（缺省取配置；本地实跑/演示用，⛔ 仍非请求体身份）")
    args = parser.parse_args(argv)
    from app.config import load_settings
    settings = load_settings()
    if args.worker_id:   # 进程身份只从「配置或本参数」来；⛔ 请求体/模型输出永不当 owner
        settings = dataclasses.replace(settings, ops_worker_id=args.worker_id)
    runtime = _db_runtime(settings)
    if args.recover:
        result = recover_expired_run(args.run_id, runtime=runtime)
    else:
        from app.main import app as product_app
        from app.main import lifespan as product_lifespan   # 与产品同一套装配（nightly 同款 lifespan）

        async def _amain() -> dict:
            async with product_lifespan(product_app):
                llm = product_app.state.llm
                return await run_diagnosis(
                    args.run_id, runtime=runtime, executor=stream_text_executor(llm),
                    usage_getter=lambda: llm.last_usage, model_version=settings.llm_model,
                    # 🔴 MO-M8-D3e：把图节点边界的取消观测接上（库态 6 ⇒ CANCELLING 收敛）
                    cancel_check=_db_cancel_check(runtime, args.run_id))

        result = asyncio.run(_amain())
    print(json.dumps(result, ensure_ascii=False, default=str))
    return 0 if result.get("result") in ("DONE", "RECOVERED") else 1


if __name__ == "__main__":
    raise SystemExit(main())
