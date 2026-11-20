# -*- coding: utf-8 -*-
"""运营动作注册表读取的单元测试（`app/ops_actions.py`）。

唯一数据源 = `document/ops/actions.yaml`；已启用全集 = `enabled=true` 的 action_id，
可起草集 = 再排除只读旗标（无执行器）。动作被注册不等于允许执行。
本文件只覆盖读取面（装载、按 enabled 筛选、状态回显、文件缺失时 fail-loud）。
"""

from __future__ import annotations

import pytest

from app import ops_actions

#: 白名单随注册表逐项启用的记录：
#: `reconcile_order_payment`（示范动作，走完整审批/执行/验证闭环）启用后 4 → 5 条 = 4 条只读 + 1 条真实受控执行；
#: `return_coupon_by_order`（免审批档首件，网关分派 + portal 受控接口）启用后 5 → 6 条；
#: `reconcile_seckill_stock`（免审批档第二件，网关本地执行器 + Redis 读数）启用后 6 → 7 条；
#: `replay_es_sync_failure`（免审批档第三件，网关本地执行器 + 异步动作的非终态轮询）启用后 7 → 8 条；
#: `run_timeout_cancel_sweep`（免审批档第四件，网关 Feign 执行器）启用后 8 → 9 条。
#: 注意：本清单是硬编码快照，注册表里任何 `enabled` 变更都必须同步更新这里（历史上漏更过，已补）。
_ENABLED = {"flag_stale_unshipped", "flag_refund_amount_mismatch",
            "flag_low_stock", "flag_return_refund_mismatch", "reconcile_order_payment",
            "return_coupon_by_order", "reconcile_seckill_stock", "replay_es_sync_failure",
            "run_timeout_cancel_sweep", "reconcile_stock_lock_ledger",
            # 2026-10-19：`close_paid_order` 端到端验收通过后翻 enabled，10 → 11 条
            "close_paid_order",
            # 2026-10-20：以下四条端到端验收通过后翻 enabled，11 → 15 条
            "reconcile_coupon_quota", "reconcile_order_stock_delta",
            "restore_order_visibility", "handle_return_apply",
            # 2026-10-19：`reconcile_receive_status` 翻 enabled 时漏更新本清单，后补记，共 16 条
            "reconcile_receive_status",
            # 2026-10-28（MO-R9）：两枚退款动作按用户口径「功能正常即验收（local 桩端到端）」翻 enabled，16 → 18 条；
            #   真通道对账不作为验收前置（凭据到位后另行补读数）
            "execute_approved_refund", "reconcile_refund_status"}


def test_enabled_actions_match_registry():
    """起草白名单 = 注册表里 enabled=true 的全部动作（4 条只读标记 + 受控执行/免审批动作等，共 18 条；从磁盘上的注册表文件实际读取）。"""
    assert ops_actions.enabled_action_names() == frozenset(_ENABLED)
    assert len(ops_actions.load_actions()) == 20


#: 只读旗标没有执行器；规划师的动作空间必须排除它们。
_READONLY_FLAGS = {"flag_stale_unshipped", "flag_refund_amount_mismatch",
                   "flag_low_stock", "flag_return_refund_mismatch"}


def test_draftable_actions_exclude_readonly_flags():
    draftable = ops_actions.draftable_action_names()
    assert draftable == frozenset(_ENABLED) - _READONLY_FLAGS
    assert len(draftable) == 14
    assert draftable.isdisjoint(_READONLY_FLAGS)
    assert "reconcile_receive_status" in draftable
    assert "reconcile_refund_status" in draftable


def test_disabled_action_echoes_reason_and_stays_out_of_whitelist():
    """禁用动作可以回显状态与 status_reason，但不进白名单（close_refund_request 是 status=l3_forbidden 的反例）。"""
    action = ops_actions.action_status("close_refund_request")
    assert action is not None and action["enabled"] is False
    assert action["status_reason"] and action["status"] == "l3_forbidden"
    assert "close_refund_request" not in ops_actions.enabled_action_names()
    assert ops_actions.action_status("not_registered_xyz") is None


def test_missing_file_fails_loud(tmp_path):
    """注册表文件缺失时直接报错，不允许内置降级清单。"""
    with pytest.raises(ops_actions.ActionsFileError):
        ops_actions.enabled_action_names(str(tmp_path / "nope.yaml"))
