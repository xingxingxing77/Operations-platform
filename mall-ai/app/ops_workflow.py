# -*- coding: utf-8 -*-
"""跨域修复工作流的状态机纯逻辑层。

表结构由落库层维护，授权在执行计划审批环节给出；本模块只做两件事，不访问数据库、不创建执行计划、不调用网关：

1. **决定下一步动作**（`next_move`）：给定 run 与各步的当前状态，输出 开步 / 等人工审批 / 等验证 / 阻塞转人工 / 完成；
2. **校验状态迁移是否合法**（`assert_step_transition` / `assert_run_transition`）：只允许迁移表内的边，非法迁移当场抛异常。

三条规则：
- 一步一计划：每个 step 到达执行点后，由编排层为它单独创建一个 `ops_repair_plan`；
  工作流层不代替审批，每一步仍要走自己的 `approval_required`；
- 判断某步是否生效，只读权威业务事实（`oms_order_return_apply.refund_status`、`pms_sku_stock.lock_stock`、
  `oms_order.status` 等字段），不用 run 的中间状态推断；
- 没有安全的补偿手段时只能转人工：步骤 `FAILED` / `ESCALATED` 时整个 run 进入 `BLOCKED`，不存在自动回滚。

状态码取值与 `document/sql/upgrade-ops-tables.sql` 中的 DDL 定义一致。
"""

from __future__ import annotations

import datetime as dt
import secrets
from dataclasses import dataclass
from typing import Iterable, Mapping, Sequence

# ---------------------------------------------------------------------------
# 状态码（与 DDL COMMENT 中的定义逐字一致）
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

#: 决策种类：前端与日志只识别这几个字面量，不要新增自造的值
MOVE_START_STEP = "START_STEP"
MOVE_WAIT_APPROVAL = "WAIT_APPROVAL"
MOVE_WAIT_VERIFY = "WAIT_VERIFY"
MOVE_BLOCKED = "BLOCKED"
MOVE_DONE = "DONE"
MOVE_TERMINAL = "TERMINAL"

#: 合法的状态迁移边；不在表内的迁移一律拒绝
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
    """状态迁移不在合法迁移表内。"""


class MalformedSteps(Exception):
    """步骤集合不合法（为空 / 步号不连续 / 步号重复）：直接拒绝，不做猜测。"""


# ---------------------------------------------------------------------------
# 场景 → 步骤清单（scope 字段必须与动作注册表的 idempotency_scope 逐字一致）
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class StepSpec:
    step_no: int
    action_id: str
    scope: str


#: `cancel_paid_partially_shipped_order`：目前唯一登记在册的场景，
#: 覆盖"已支付订单部分发货后取消"的退款、还券、积分、库存、关单等收尾动作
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
    """取场景对应的固定步骤序列；未登记的场景抛 KeyError，不做猜测。"""
    return SCENARIO_STEPS[scenario]


# ---------------------------------------------------------------------------
# 编号与幂等键
# ---------------------------------------------------------------------------

_CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"


def new_run_no(now: dt.datetime | None = None) -> str:
    """生成 `WF-{yyyyMMdd}-{8 位 Crockford}` 格式的 run 编号。
    数据库唯一键 `uk_ops_wf_run_no` 兜底；撞号后的重新生成由写库层负责。"""
    day = (now or dt.datetime.now()).strftime("%Y%m%d")
    return "WF-" + day + "-" + "".join(secrets.choice(_CROCKFORD) for _ in range(8))


def step_idempotency_key(run_no: str, step_no: int, scope: str) -> str:
    """格式 `{run_no}:{step_no}:{注册表 scope}`：注册表原 scope 保证单个动作幂等，前缀区分属于哪次 run 的哪一步。"""
    return f"{run_no}:{step_no}:{scope}"


# ---------------------------------------------------------------------------
# 视图（把落库层读出的行转换为本模块的输入）
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class StepView:
    step_no: int
    status: int
    action_id: str
    plan_id: int | None = None    # 创建执行计划时写回，供编排器读取对应执行行


@dataclass(frozen=True)
class RunView:
    run_id: int
    run_no: str
    status: int
    current_step: int = 0
    scenario: str = ""        # 决策时按场景取对应的固定步骤序列
    incident_id: int = 0      # 编排器为该步创建执行计划时需要（一步一计划）
    order_id: int = 0         # 第 2、5 步 order_id 参数的自动补全来源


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
    """决定下一步，返回 `Move(kind, step_no, reason)`；输入不合法时抛 `MalformedSteps`。

    判定顺序：run 已是终态 ⇒ TERMINAL；否则取第一个未结算的步骤
    （`VERIFIED`/`SKIPPED` 视为已结算）：`PENDING` ⇒ START_STEP；`WAITING_APPROVAL` ⇒ WAIT_APPROVAL；
    `RUNNING` ⇒ WAIT_VERIFY；`FAILED`/`ESCALATED` ⇒ BLOCKED（附人工可读的原因）；全部结算 ⇒ DONE。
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


def step_is_skippable(action_id: str, *, configured: str | None = None) -> bool:
    """人工跳过只允许“非可执行动作”（未启用 / 只读）。

    enabled 的可执行动作必须走计划→审批→执行；⛔ 不允许用“跳过”绕开审批。
    未注册动作按不可执行处理（步骤配置坏了，人工可跳过收口）。
    """
    from app import ops_actions
    row = ops_actions.action_status(action_id, configured=configured)
    if row is None:
        return True
    if row.get("enabled") is not True:
        return True
    return str(row.get("status") or "") == "readonly"


def assert_step_transition(frm: int, to: int) -> None:
    if (frm, to) not in _STEP_EDGES:
        raise IllegalTransition(f"步状态迁移越界：{frm} → {to}（03 §3.12 的边之外）")


def assert_run_transition(frm: int, to: int) -> None:
    if (frm, to) not in _RUN_EDGES:
        raise IllegalTransition(f"run 状态迁移越界：{frm} → {to}（03 §3.11 的边之外）")


def ready_steps(steps: Iterable[StepView]) -> list[StepView]:
    """返回可以新建执行计划的步骤：状态为 `PENDING` 且其前面所有步骤都已结算（按序执行：第 1 步完成前其余步骤都处于挂起）。"""
    ordered = _validate(list(steps))
    out: list[StepView] = []
    for step in ordered:
        if step.status in STEP_SETTLED:
            continue
        if step.status == STEP_PENDING:
            out.append(step)
        break          # 遇到第一个未结算步骤就停止；是否并行开步由上层调度决定，本层不做该决定
    return out
