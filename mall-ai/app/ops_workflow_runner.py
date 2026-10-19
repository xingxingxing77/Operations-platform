# -*- coding: utf-8 -*-
"""M12 跨域工作流 —— **编排循环**（MO-M12wf-5；表/授权/状态机/落库层都已就位）。

`tick()` = 调一次 `ops_workflow.next_move`，把决策落到库：
- `START_STEP`  ⇒ 「一步一计划」：按注册表契约校验冻结参数 → `db_ops.draft_repair_plan`
  （`created_by = workflow:{run_no}`；⛔ 工作流层不代放行审批）→ 步 `PENDING→RUNNING→WAITING_APPROVAL`
  并写 `plan_id` 指针；
- `WAIT_APPROVAL` / `WAIT_VERIFY` ⇒ 读该步计划**最新的执行行**：终态 `VERIFIED` ⇒ 步结算 `VERIFIED`
  （带上执行行的 `verify_result`/`outcome_code`）；`FAILED`/`ESCALATED` ⇒ 步同态 + **run 转 BLOCKED**；
  其余 ⇒ 继续等；
- `BLOCKED` / `DONE` ⇒ `settle_run` 收口。

🔴 三条铁律（照 M12 纸面稿 §2/§3）：
- **每步仍走自己的审批**（编排层 ⛔ 不得调网关执行口 —— 执行由人按既有流程触发，本循环只**观察**执行行）；
- **步的"生效没有"只读权威业务事实** —— 本层不推断，`verify_result` 原样从执行行搬进步行；
- **参数必须按注册表契约给全**（`action_param_map` 的 `required` 字段），缺一枚 ⇒ `PARAMS_MISSING`
  且**零写**（`order_id` 例外：run 上就有，自动补）。
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Mapping

import pymysql

from app import db_ops, ops_actions
from app import ops_workflow as wf
from app import ops_workflow_store as store

#: tick 的结论种类（日志/判据只认这几个字面量）
TICK_CREATED_PLAN = "CREATED_PLAN"
TICK_WAITED_APPROVAL = "WAITED_APPROVAL"
TICK_WAIT_VERIFY = "WAIT_VERIFY"
TICK_STEP_SETTLED = "STEP_SETTLED"
TICK_RUN_DONE = "RUN_DONE"
TICK_RUN_BLOCKED = "RUN_BLOCKED"
TICK_TERMINAL = "TERMINAL"
TICK_PARAMS_MISSING = "PARAMS_MISSING"
TICK_PLAN_COLLISION = "PLAN_COLLISION"
TICK_ACTION_DISABLED = "ACTION_DISABLED"


@dataclass(frozen=True)
class TickOutcome:
    kind: str
    step_no: int | None = None
    detail: str = ""


def required_params(action: str, *, configured: str | None = None) -> list[str]:
    """注册表契约里该动作的**必填**参数名（`params_schema.fields[].required=true`）。"""
    fields = ops_actions.action_param_map(configured).get(action, [])
    return [str(f["name"]) for f in fields if f.get("required")]


def missing_params(action: str, params: Mapping[str, Any], *,
                   auto: Mapping[str, Any] | None = None,
                   configured: str | None = None) -> list[str]:
    """缺哪些必填参数。`auto`（如 run 自带的 `order_id`）先补再比，补完仍缺才算缺。"""
    merged = dict(params or {})
    merged.update(auto or {})
    have = {k for k, v in merged.items() if v is not None}
    return [name for name in required_params(action, configured=configured) if name not in have]


def _latest_execution(conn: pymysql.connections.Connection, plan_id: int | None) -> dict[str, Any] | None:
    if plan_id is None:
        return None
    with conn.cursor() as cur:
        cur.execute(
            "SELECT id, status, outcome_code, verify_result, error_msg"
            " FROM ops_repair_execution WHERE plan_id = %s ORDER BY id DESC LIMIT 1", (plan_id,))
        return cur.fetchone()


def tick(conn: pymysql.connections.Connection, run_id: int,
         step_params: Mapping[int, Mapping[str, Any]], *,
         configured: str | None = None) -> TickOutcome:
    """推进一步。返回 `TickOutcome`；⛔ 本函数**从不调网关执行口**，也从不跳过审批。"""
    run, steps = store.load(conn, run_id)
    move = wf.next_move(run, steps)

    if move.kind == wf.MOVE_TERMINAL:
        return TickOutcome(TICK_TERMINAL, None, move.reason)

    if move.kind == wf.MOVE_DONE:
        if store.settle_run(conn, run_id=run.run_id, from_status=run.status,
                            to_status=wf.RUN_DONE, outcome_code="ALL_STEPS_VERIFIED"):
            return TickOutcome(TICK_RUN_DONE, None, "全部步已结算 ⇒ run DONE")
        return TickOutcome(TICK_TERMINAL, None, "run 已被他方收口（条件写 0 行）")

    if move.kind == wf.MOVE_BLOCKED:
        if run.status == wf.RUN_RUNNING and store.settle_run(
                conn, run_id=run.run_id, from_status=wf.RUN_RUNNING,
                to_status=wf.RUN_BLOCKED, outcome_code="BLOCKED_AT_STEP"):
            return TickOutcome(TICK_RUN_BLOCKED, move.step_no, move.reason)
        return TickOutcome(TICK_RUN_BLOCKED, move.step_no, "run 已 BLOCKED（幂等重入）")

    step = next(s for s in steps if s.step_no == move.step_no)
    spec = wf.steps_for(run.scenario)[move.step_no - 1]

    if move.kind == wf.MOVE_START_STEP:
        # 🔴 先判动作档位（enabled）再判参数：档位是「能不能做」，参数是「怎么做」——次序反了会把
        #    「未启用」误报成「缺参数」（首跑即踩：S1 通道未验被报成缺 apply_id）
        registry = ops_actions.draft_spec(spec.action_id, configured=configured)
        if registry is None:
            # 未注册或**未启用**（如 S1 退款=通道未验、S3 积分=禁改分、S6 关售后单=L3）
            # ⇒ 该步按口径只能 **SKIPPED/转人工**，编排层 ⛔ 代起计划（fail-closed，与起草白名单同一闸）
            return TickOutcome(TICK_ACTION_DISABLED, move.step_no,
                               f"动作 {spec.action_id} 未注册或未启用（⛔ 计划不落库；该步须转人工或按场景显式 SKIPPED）")
        params = dict(step_params.get(move.step_no) or {})
        params.setdefault("order_id", run.order_id)          # run 上就有 ⇒ 自动补
        missing = missing_params(spec.action_id, params, configured=configured)
        if missing:
            return TickOutcome(TICK_PARAMS_MISSING, move.step_no,
                               f"缺必填参数 {missing}（⛔ 零写；参数由建 run 方随场景提供）")
        plan_id = db_ops.draft_repair_plan(
            conn, incident_id=run.incident_id, action=spec.action_id,
            preconditions=registry["preconditions"], params=params,
            risk_level=registry["risk_level"], reason=f"M12 工作流 {run.run_no} 第 {move.step_no} 步",
            created_by=f"workflow:{run.run_no}")
        if plan_id is None:
            return TickOutcome(TICK_PLAN_COLLISION, move.step_no,
                               "该 incident 已有活动计划（一 incident 一活动计划；旧版须先转终态）")
        store.advance_step(conn, run_id=run.run_id, step_no=move.step_no,
                           from_status=wf.STEP_PENDING, to_status=wf.STEP_RUNNING,
                           plan_id=plan_id)
        store.advance_step(conn, run_id=run.run_id, step_no=move.step_no,
                           from_status=wf.STEP_RUNNING, to_status=wf.STEP_WAITING_APPROVAL)
        return TickOutcome(TICK_CREATED_PLAN, move.step_no, f"plan_id={plan_id}")

    # WAIT_APPROVAL / WAIT_VERIFY：观察该步计划的执行行（⛔ 编排层不触发执行）
    if move.kind in (wf.MOVE_WAIT_APPROVAL, wf.MOVE_WAIT_VERIFY):
        execution = _latest_execution(conn, step.plan_id)
        if execution is None or int(execution["status"]) not in (4, 5, 6):
            kind = TICK_WAITED_APPROVAL if move.kind == wf.MOVE_WAIT_APPROVAL else TICK_WAIT_VERIFY
            return TickOutcome(kind, move.step_no, "执行行未到终态（或还没有执行行）")
        exec_status = int(execution["status"])
        if exec_status == 4:      # VERIFIED
            store.advance_step(conn, run_id=run.run_id, step_no=move.step_no,
                               from_status=step.status, to_status=wf.STEP_RUNNING)
            store.advance_step(conn, run_id=run.run_id, step_no=move.step_no,
                               from_status=wf.STEP_RUNNING, to_status=wf.STEP_VERIFIED,
                               verify_result=execution["verify_result"],
                               outcome_code=execution["outcome_code"])
            settled = [s if s.step_no != move.step_no
                       else wf.StepView(step_no=s.step_no, status=wf.STEP_VERIFIED,
                                        action_id=s.action_id) for s in steps]
            if wf.next_move(run, settled).kind == wf.MOVE_DONE:
                store.settle_run(conn, run_id=run.run_id, from_status=run.status,
                                 to_status=wf.RUN_DONE, outcome_code="ALL_STEPS_VERIFIED")
                return TickOutcome(TICK_RUN_DONE, None, "末步结算 ⇒ run DONE")
            return TickOutcome(TICK_STEP_SETTLED, move.step_no,
                               f"执行行 VERIFIED（outcome={execution['outcome_code']}）⇒ 步 VERIFIED")
        # FAILED / ESCALATED ⇒ 步同态，run 转 BLOCKED（⛔ 无安全补偿，转人工）
        target = wf.STEP_FAILED if exec_status == 5 else wf.STEP_ESCALATED
        store.advance_step(conn, run_id=run.run_id, step_no=move.step_no,
                           from_status=step.status, to_status=wf.STEP_RUNNING)
        store.advance_step(conn, run_id=run.run_id, step_no=move.step_no,
                           from_status=wf.STEP_RUNNING, to_status=target,
                           error_code=execution["outcome_code"], error_msg=execution["error_msg"])
        if run.status == wf.RUN_RUNNING:
            store.settle_run(conn, run_id=run.run_id, from_status=wf.RUN_RUNNING,
                             to_status=wf.RUN_BLOCKED, outcome_code="BLOCKED_AT_STEP")
        return TickOutcome(TICK_RUN_BLOCKED, move.step_no,
                           f"执行行 {execution['outcome_code'] or target} ⇒ 步 {target}，run BLOCKED")

    return TickOutcome(TICK_TERMINAL, move.step_no, f"未映射的决策 {move.kind}")
