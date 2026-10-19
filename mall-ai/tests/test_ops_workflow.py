# -*- coding: utf-8 -*-
"""MO-M12wf-3 判据：跨域工作流的**状态机纯逻辑层**（`app/ops_workflow.py`）。

只测"决定下一步做什么 + 状态迁移合法性"，⛔ 不连库（落库读写是下一子批）。

判据分五组：
- A **冻结清单**：`cancel_paid_partially_shipped_order` 六步的动作与顺序（与 M12 纸面稿 §2 逐字一致）；
- B **幂等键文法**：`{run_no}:{step_no}:{注册表 scope}`（注册表原 scope 保证单动作幂等，前缀区分 run/step）；
- C **下一步决策**：PENDING ⇒ 开步；WAITING_APPROVAL ⇒ 等人；RUNNING ⇒ 等验证；FAILED/ESCALATED ⇒ 阻塞转人工；
  全 VERIFIED/SKIPPED ⇒ 收口；
- D **状态迁移合法性**：步与 run 各自的合法边（03 §3.11/§3.12），非法边当场 raise（⛔ 静默吞）；
- E **反例**：⛔ 用「步号不连续」「跳步」「终态再开」三种畸形输入砸决策函数，确认它不猜。
"""

from __future__ import annotations

import pytest

from app import ops_workflow as wf


# ---------------------------------------------------------------------------
# A 冻结清单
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
    # scope 是注册表 idempotency_scope 的原样（⛔ 这里不许自造）
    assert steps[0].scope == "refund:{apply_id}:execute"
    assert steps[4].scope == "order:{order_id}:close"


def test_unknown_scenario_is_rejected():
    with pytest.raises(KeyError):
        wf.steps_for("not_a_scenario")


# ---------------------------------------------------------------------------
# B 幂等键文法
# ---------------------------------------------------------------------------

def test_idempotency_key_grammar():
    key = wf.step_idempotency_key("WF-20261019-ABC12345", 4, "stock:{sku_id}:lock_ledger")
    assert key == "WF-20261019-ABC12345:4:stock:{sku_id}:lock_ledger"
    assert len(key) < 128          # DDL VARCHAR(128)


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
    """按 S1..Sn 造步骤视图（states 传 (status, step_no) 序列，缺省 PENDING）。"""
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
        assert mv.reason  # 必须带人读原因，⛔ 静默


def test_next_move_done_when_all_verified():
    mv = wf.next_move(_run(), _steps(wf.STEP_VERIFIED, wf.STEP_VERIFIED, wf.STEP_SKIPPED))
    assert mv.kind == wf.MOVE_DONE and mv.step_no is None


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
# E 反例：畸形输入不许被"猜"过去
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
