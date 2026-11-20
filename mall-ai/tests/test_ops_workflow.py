# -*- coding: utf-8 -*-
"""跨域运营工作流的状态机测试（被测对象是 `app/ops_workflow.py` 这一层纯逻辑）。

只验证"决定下一步做什么"和"状态迁移是否合法"，不连数据库（读写在另一层）。

分五组：
- A 固定步骤清单：`cancel_paid_partially_shipped_order` 六个步骤的动作与顺序；
- B 幂等键格式：`{run_no}:{step_no}:{注册表 scope}`。scope 直接取注册表里的值，用来保证单个动作幂等，
  前缀负责区分不同的 run 和步骤；
- C 下一步决策：PENDING 开步、WAITING_APPROVAL 等人审批、RUNNING 等验证、FAILED/ESCALATED 阻塞转人工、
  全部 VERIFIED 或 SKIPPED 则结束；
- D 状态迁移合法性：步骤和 run 各自的合法边，非法迁移当场抛异常，不静默放过；
- E 非法输入：步骤号不连续、重复步骤号、空步骤列表，决策函数遇到这些情况要报错而不是猜。
"""

from __future__ import annotations

import pytest

from app import ops_workflow as wf


# ---------------------------------------------------------------------------
# A 固定步骤清单
# ---------------------------------------------------------------------------

def test_scenario_steps_are_frozen_six_steps():
    steps = wf.SCENARIO_STEPS["cancel_paid_partially_shipped_order"]
    assert [(s.step_no, s.action_id) for s in steps] == [
        (1, "execute_approved_refund"),
        (2, "return_coupon_by_order"),
        (3, "reconcile_member_integration"),
        (4, "reconcile_stock_lock_ledger"),
        (5, "close_paid_order"),
        (6, "close_refund_request"),
    ]
    # scope 必须原样取自动作注册表里的 idempotency_scope，这一层不自己编
    assert steps[0].scope == "refund:{apply_id}:execute"
    assert steps[4].scope == "order:{order_id}:close"


def test_unknown_scenario_is_rejected():
    with pytest.raises(KeyError):
        wf.steps_for("not_a_scenario")


# ---------------------------------------------------------------------------
# B 幂等键格式
# ---------------------------------------------------------------------------

def test_idempotency_key_grammar():
    key = wf.step_idempotency_key("WF-20261019-ABC12345", 4, "stock:{sku_id}:lock_ledger")
    assert key == "WF-20261019-ABC12345:4:stock:{sku_id}:lock_ledger"
    assert len(key) < 128          # 表结构里这一列是 VARCHAR(128)


def test_run_no_shape():
    run_no = wf.new_run_no()
    assert run_no.startswith("WF-")
    parts = run_no.split("-")
    assert len(parts) == 3 and len(parts[1]) == 8 and len(parts[2]) == 8


# ---------------------------------------------------------------------------
# C 下一步决策
# ---------------------------------------------------------------------------

def _run(status=wf.RUN_RUNNING):
    return wf.RunView(run_id=1, run_no="WF-20261019-ABC12345", status=status, current_step=0)


def _steps(*states):
    """按顺序造步骤视图；states 传各步的状态，动作 id 只是占位。"""
    out = []
    for i, st in enumerate(states, start=1):
        out.append(wf.StepView(step_no=i, status=st, action_id=f"a{i}"))
    return out


def test_next_move_starts_first_pending_step():
    mv = wf.next_move(_run(), _steps(wf.STEP_PENDING, wf.STEP_PENDING))
    assert mv.kind == wf.MOVE_START_STEP and mv.step_no == 1


def test_next_move_waits_for_approval():
    mv = wf.next_move(_run(), _steps(wf.STEP_WAITING_APPROVAL))
    assert mv.kind == wf.MOVE_WAIT_APPROVAL and mv.step_no == 1


def test_next_move_waits_while_running():
    mv = wf.next_move(_run(), _steps(wf.STEP_RUNNING))
    assert mv.kind == wf.MOVE_WAIT_VERIFY and mv.step_no == 1


def test_next_move_skips_verified_steps():
    mv = wf.next_move(_run(), _steps(wf.STEP_VERIFIED, wf.STEP_SKIPPED, wf.STEP_PENDING))
    assert mv.kind == wf.MOVE_START_STEP and mv.step_no == 3


def test_next_move_blocks_on_failed_or_escalated():
    for bad in (wf.STEP_FAILED, wf.STEP_ESCALATED):
        mv = wf.next_move(_run(), _steps(wf.STEP_VERIFIED, bad))
        assert mv.kind == wf.MOVE_BLOCKED and mv.step_no == 2
        assert mv.reason  # 阻塞决策必须带上人能读的原因，不能只给一个状态


def test_next_move_done_when_all_verified():
    mv = wf.next_move(_run(), _steps(wf.STEP_VERIFIED, wf.STEP_VERIFIED, wf.STEP_SKIPPED))
    assert mv.kind == wf.MOVE_DONE and mv.step_no is None


def test_next_move_continues_after_l3_step_is_skipped():
    """L3 第 3 步人工跳过后，工作流继续到第 4 步，而不是卡死。"""
    mv = wf.next_move(_run(), _steps(wf.STEP_VERIFIED, wf.STEP_VERIFIED,
                                     wf.STEP_SKIPPED, wf.STEP_PENDING))
    assert mv.kind == wf.MOVE_START_STEP and mv.step_no == 4


def test_only_non_executable_steps_are_skippable():
    assert wf.step_is_skippable("reconcile_member_integration")   # L3 禁用
    assert wf.step_is_skippable("close_refund_request")           # L3 禁用
    assert wf.step_is_skippable("flag_low_stock")                 # 只读旗标
    assert not wf.step_is_skippable("execute_approved_refund")    # enabled 可执行
    assert not wf.step_is_skippable("reconcile_stock_lock_ledger")


def test_next_move_terminal_run_is_terminal():
    for st in (wf.RUN_DONE, wf.RUN_BLOCKED, wf.RUN_CANCELLED):
        mv = wf.next_move(_run(status=st), _steps(wf.STEP_PENDING))
        assert mv.kind == wf.MOVE_TERMINAL


# ---------------------------------------------------------------------------
# D 状态迁移合法性
# ---------------------------------------------------------------------------

def test_step_transitions_legal_edges_only():
    legal = [
        (wf.STEP_PENDING, wf.STEP_RUNNING),
        (wf.STEP_RUNNING, wf.STEP_WAITING_APPROVAL),
        (wf.STEP_WAITING_APPROVAL, wf.STEP_RUNNING),
        (wf.STEP_WAITING_APPROVAL, wf.STEP_ESCALATED),
        (wf.STEP_RUNNING, wf.STEP_VERIFIED),
        (wf.STEP_RUNNING, wf.STEP_FAILED),
        (wf.STEP_RUNNING, wf.STEP_ESCALATED),
        (wf.STEP_PENDING, wf.STEP_SKIPPED),
    ]
    for frm, to in legal:
        wf.assert_step_transition(frm, to)          # 不抛就是合法

    illegal = [
        (wf.STEP_VERIFIED, wf.STEP_RUNNING),         # 终态不许回退
        (wf.STEP_FAILED, wf.STEP_RUNNING),
        (wf.STEP_ESCALATED, wf.STEP_WAITING_APPROVAL),
        (wf.STEP_PENDING, wf.STEP_VERIFIED),         # 跳过执行直接成功
        (wf.STEP_SKIPPED, wf.STEP_RUNNING),
    ]
    for frm, to in illegal:
        with pytest.raises(wf.IllegalTransition):
            wf.assert_step_transition(frm, to)


def test_run_transitions_legal_edges_only():
    wf.assert_run_transition(wf.RUN_RUNNING, wf.RUN_STEP_VERIFYING)
    wf.assert_run_transition(wf.RUN_STEP_VERIFYING, wf.RUN_RUNNING)
    wf.assert_run_transition(wf.RUN_RUNNING, wf.RUN_BLOCKED)
    wf.assert_run_transition(wf.RUN_RUNNING, wf.RUN_DONE)
    wf.assert_run_transition(wf.RUN_RUNNING, wf.RUN_CANCELLED)
    for frm, to in [(wf.RUN_DONE, wf.RUN_RUNNING), (wf.RUN_CANCELLED, wf.RUN_RUNNING),
                    (wf.RUN_BLOCKED, wf.RUN_DONE)]:
        with pytest.raises(wf.IllegalTransition):
            wf.assert_run_transition(frm, to)


# ---------------------------------------------------------------------------
# E 非法输入：不能靠猜测蒙混过关
# ---------------------------------------------------------------------------

def test_gaps_in_step_numbers_are_rejected():
    steps = [wf.StepView(step_no=1, status=wf.STEP_VERIFIED, action_id="a1"),
             wf.StepView(step_no=3, status=wf.STEP_PENDING, action_id="a3")]
    with pytest.raises(wf.MalformedSteps):
        wf.next_move(_run(), steps)


def test_duplicate_step_numbers_are_rejected():
    steps = [wf.StepView(step_no=1, status=wf.STEP_PENDING, action_id="a1"),
             wf.StepView(step_no=1, status=wf.STEP_PENDING, action_id="a1b")]
    with pytest.raises(wf.MalformedSteps):
        wf.next_move(_run(), steps)


def test_empty_steps_is_malformed_not_done():
    with pytest.raises(wf.MalformedSteps):
        wf.next_move(_run(), [])


def test_blocked_step_after_verified_still_blocks():
    mv = wf.next_move(_run(), _steps(wf.STEP_VERIFIED, wf.STEP_VERIFIED, wf.STEP_ESCALATED))
    assert mv.kind == wf.MOVE_BLOCKED and mv.step_no == 3
