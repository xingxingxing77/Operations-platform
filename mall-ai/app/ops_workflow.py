# -*- coding: utf-8 -*-
"""M12 跨域工作流 —— **状态机纯逻辑层**（MO-M12wf-3；表由 MO-M12wf 建、授权由 MO-M12wf-2 给）。

本模块只回答两件事，⛔ 不连库、⛔ 不建计划、⛔ 不调网关：

1. **下一步该干什么**（`next_move`）：给定 run 与各步的当前状态 ⇒ 开步 / 等人审批 / 等验证 / 阻塞转人工 / 收口；
2. **迁移合不合法**（`assert_step_transition` / `assert_run_transition`）：03 §3.11/§3.12 的边，非法当场 raise。

🔴 三条口径（照 M12 纸面稿 §2/§3）：
- **一步一计划**：每个 step 到点后由编排层新建一个 `ops_repair_plan`（⛔ 工作流层不代放行审批，每步仍走自己的 `approval_required`）；
- **步的"生效没有"只读权威业务事实**（`oms_order_return_apply.refund_status` / `pms_sku_stock.lock_stock` / `oms_order.status` …），
  ⛔ 不用 run 的中间态推断；
- **无安全补偿 ⇒ 只能转人工**：`FAILED` / `ESCALATED` 一律 `BLOCKED`（⛔ 不存在"回滚整个 run"）。

状态码与 DDL 逐字一致（`document/sql/upgrade-ops-tables.sql` §3.11/§3.12）。
"""

from __future__ import annotations

import datetime as dt
import secrets
from dataclasses import dataclass
from typing import Iterable, Mapping, Sequence

# ---------------------------------------------------------------------------
# 状态码（与 DDL COMMENT 逐字一致）
# ---------------------------------------------------------------------------

RUN_RUNNING = 1
RUN_STEP_VERIFYING = 2
RUN_DONE = 4
RUN_BLOCKED = 5
RUN_CANCELLED = 6

RUN_TERMINAL = frozenset({RUN_DONE, RUN_BLOCKED, RUN_CANCELLED})

STEP_PENDING = 1
STEP_RUNNING = 2
STEP_WAITING_APPROVAL = 3
STEP_VERIFIED = 4
STEP_FAILED = 5
STEP_ESCALATED = 6
STEP_SKIPPED = 7

STEP_SETTLED = frozenset({STEP_VERIFIED, STEP_SKIPPED})

#: 决策种类（前端/日志只认这几个字面量，⛔ 别自造）
MOVE_START_STEP = "START_STEP"
MOVE_WAIT_APPROVAL = "WAIT_APPROVAL"
MOVE_WAIT_VERIFY = "WAIT_VERIFY"
MOVE_BLOCKED = "BLOCKED"
MOVE_DONE = "DONE"
MOVE_TERMINAL = "TERMINAL"

#: 合法边（03 §3.11/§3.12；⛔ 表外一律拒）
_STEP_EDGES = frozenset({
    (STEP_PENDING, STEP_RUNNING),
    (STEP_PENDING, STEP_SKIPPED),
    (STEP_RUNNING, STEP_WAITING_APPROVAL),
    (STEP_WAITING_APPROVAL, STEP_RUNNING),
    (STEP_WAITING_APPROVAL, STEP_ESCALATED),
    (STEP_RUNNING, STEP_VERIFIED),
    (STEP_RUNNING, STEP_FAILED),
    (STEP_RUNNING, STEP_ESCALATED),
})

_RUN_EDGES = frozenset({
    (RUN_RUNNING, RUN_STEP_VERIFYING),
    (RUN_STEP_VERIFYING, RUN_RUNNING),
    (RUN_RUNNING, RUN_DONE),
    (RUN_RUNNING, RUN_BLOCKED),
    (RUN_RUNNING, RUN_CANCELLED),
    (RUN_STEP_VERIFYING, RUN_BLOCKED),
    (RUN_STEP_VERIFYING, RUN_CANCELLED),
})


class IllegalTransition(Exception):
    """状态迁移越界（03 §3.11/§3.12 的边之外）。"""


class MalformedSteps(Exception):
    """步骤集畸形（空 / 步号不连续 / 重复） —— ⛔ 猜不得，当场拒。"""


# ---------------------------------------------------------------------------
# 场景 → 步骤清单（M12 纸面稿 §2 逐字；scope = 注册表 idempotency_scope 原样）
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class StepSpec:
    step_no: int
    action_id: str
    scope: str


#: `cancel_paid_partially_shipped_order`（M12 唯一在册场景；降维版 = 整单已发货后取消）
SCENARIO_STEPS: Mapping[str, tuple[StepSpec, ...]] = {
    "cancel_paid_partially_shipped_order": (
        StepSpec(1, "execute_approved_refund", "refund:{apply_id}:execute"),
        StepSpec(2, "return_coupon_by_order", "order:{order_id}:return_coupon"),
        StepSpec(3, "reconcile_member_integration", "member:{member_id}:integration"),
        StepSpec(4, "reconcile_stock_lock_ledger", "stock:{sku_id}:lock_ledger"),
        StepSpec(5, "close_paid_order", "order:{order_id}:close"),
        StepSpec(6, "close_refund_request", "refund:{apply_id}:close"),
    ),
}


def steps_for(scenario: str) -> tuple[StepSpec, ...]:
    """取场景的冻结步骤序列；未登记场景 ⇒ KeyError（⛔ 猜）。"""
    return SCENARIO_STEPS[scenario]


# ---------------------------------------------------------------------------
# 编号与幂等键
# ---------------------------------------------------------------------------

_CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"


def new_run_no(now: dt.datetime | None = None) -> str:
    """`WF-{yyyyMMdd}-{8 位 Crockford}`（唯一键 `uk_ops_wf_run_no` 兜底，撞号重生成由落库层做）。"""
    day = (now or dt.datetime.now()).strftime("%Y%m%d")
    return "WF-" + day + "-" + "".join(secrets.choice(_CROCKFORD) for _ in range(8))


def step_idempotency_key(run_no: str, step_no: int, scope: str) -> str:
    """`{run_no}:{step_no}:{注册表 scope}`：注册表原 scope 保证单动作幂等，前缀区分是哪一次 run 的哪一步。"""
    return f"{run_no}:{step_no}:{scope}"


# ---------------------------------------------------------------------------
# 视图（落库层的行 → 本层输入）
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class StepView:
    step_no: int
    status: int
    action_id: str
    plan_id: int | None = None    # 编排器读执行行用（建计划时写回）


@dataclass(frozen=True)
class RunView:
    run_id: int
    run_no: str
    status: int
    current_step: int = 0
    scenario: str = ""        # tick 里取该场景的冻结步骤用
    incident_id: int = 0      # 编排器建计划要用（一步一计划）
    order_id: int = 0         # S2/S5 的 order_id 自动补参来源


@dataclass(frozen=True)
class Move:
    kind: str
    step_no: int | None = None
    reason: str = ""


# ---------------------------------------------------------------------------
# 决策与校验
# ---------------------------------------------------------------------------

def _validate(steps: Sequence[StepView]) -> list[StepView]:
    if not steps:
        raise MalformedSteps("步骤集为空：工作流没有可执行的步（⛔ 当 DONE）")
    ordered = sorted(steps, key=lambda s: s.step_no)
    nos = [s.step_no for s in ordered]
    if len(set(nos)) != len(nos):
        raise MalformedSteps(f"步号重复：{nos}")
    if nos != list(range(1, len(nos) + 1)):
        raise MalformedSteps(f"步号不连续（应为 1..{len(nos)}）：{nos}")
    return ordered


def next_move(run: RunView, steps: Sequence[StepView]) -> Move:
    """决定下一步。返回 `Move(kind, step_no, reason)`；畸形输入 ⇒ `MalformedSteps`。

    判定序：run 终态 ⇒ TERMINAL；否则取**第一个未结算步**（`VERIFIED`/`SKIPPED` 算结算）：
    `PENDING` ⇒ START_STEP；`WAITING_APPROVAL` ⇒ WAIT_APPROVAL；`RUNNING` ⇒ WAIT_VERIFY；
    `FAILED`/`ESCALATED` ⇒ BLOCKED（带人读原因）；全部结算 ⇒ DONE。
    """
    ordered = _validate(steps)
    if run.status in RUN_TERMINAL:
        return Move(MOVE_TERMINAL, None, f"run 已终态（status={run.status}）")
    for step in ordered:
        if step.status in STEP_SETTLED:
            continue
        if step.status == STEP_PENDING:
            return Move(MOVE_START_STEP, step.step_no)
        if step.status == STEP_WAITING_APPROVAL:
            return Move(MOVE_WAIT_APPROVAL, step.step_no, "等人工审批该步计划")
        if step.status == STEP_RUNNING:
            return Move(MOVE_WAIT_VERIFY, step.step_no, "执行中/验证中，等终态")
        if step.status in (STEP_FAILED, STEP_ESCALATED):
            return Move(MOVE_BLOCKED, step.step_no,
                        f"第 {step.step_no} 步 {'失败' if step.status == STEP_FAILED else '已升级'}（{step.action_id}）"
                        " ⇒ 转人工（⛔ 无安全补偿，不自动重试）")
        raise MalformedSteps(f"未知步状态 {step.status}（step_no={step.step_no}）")
    return Move(MOVE_DONE, None, "全部步已结算（VERIFIED/SKIPPED）")


def assert_step_transition(frm: int, to: int) -> None:
    if (frm, to) not in _STEP_EDGES:
        raise IllegalTransition(f"步状态迁移越界：{frm} → {to}（03 §3.12 的边之外）")


def assert_run_transition(frm: int, to: int) -> None:
    if (frm, to) not in _RUN_EDGES:
        raise IllegalTransition(f"run 状态迁移越界：{frm} → {to}（03 §3.11 的边之外）")


def ready_steps(steps: Iterable[StepView]) -> list[StepView]:
    """可以**新建计划**的步：`PENDING` 且其前面全部已结算（依赖序：S1 之前全挂起）。"""
    ordered = _validate(list(steps))
    out: list[StepView] = []
    for step in ordered:
        if step.status in STEP_SETTLED:
            continue
        if step.status == STEP_PENDING:
            out.append(step)
        break          # 遇到第一个未结算步就停（⛔ 并发开步由上层决定，本层不越权）
    return out
