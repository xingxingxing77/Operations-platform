# -*- coding: utf-8 -*-
"""MO-M5d1 判据：起草侧动作注册表读取（`app/ops_actions.py`；M10 卡起草侧件）。

口径：唯一真源 = `document/ops/actions.yaml`；起草白名单 = `enabled=true` 的 action_id（注册 ≠ 允许执行，8.53）。
本文件只验读取面（装载/筛选/回显/缺件 fail-loud）；起草校验的引用侧判据在 M5e/起草链上再补。
"""

from __future__ import annotations

import pytest

from app import ops_actions

#: 🔴 2026-10-16（MO-M7f，用户 07:0x 授权）：`reconcile_order_payment` 翻 `enabled=true`
#: （阶段 4 示范动作，走完整审批/执行/验证闭环）⇒ 白名单 4 → **5** 条 = 4 条只读 + 1 条真实受控执行。
#: 🔴 2026-10-16（MO-M10card，用户令「按甲做」）：L1 免审批档首件 `return_coupon_by_order` 翻
#: `enabled=true`（网关分派 + portal 受控口 + D1/V6 判定集 + 组15 四腿 IT）⇒ 白名单 5 → **6** 条。
#: 🔴 2026-10-16（MO-M11card，卡 M11 C-2）：L1 第二件 `reconcile_seckill_stock` 翻 `enabled=true`
#: （网关本地执行器分派 + Redis 读数缝 S1/V6 判定集 + 组16 四腿 IT）⇒ 白名单 6 → **7** 条。
#: 🔴 2026-10-16（卡 M11 第三件）：L1 第三件 `replay_es_sync_failure` 翻 `enabled=true`
#: （网关本地执行器 + 判定集 E1/V6 + 「异步动作」非终态轮询收口 + 组17 IT）⇒ 白名单 7 → **8** 条。
#: 🔴 2026-10-16（卡 M11 第五件）：L1 第四件 `run_timeout_cancel_sweep` 翻 `enabled=true`
#: （触发口 MO-M11 工单 11-5 转正 + 网关 Feign 执行器分派 + 判定集 W1/V6 + 组18 IT）⇒ 白名单 8 → **9** 条。
#: ⚠️ 本行是**冻结口径**：注册表里翻任何 `enabled` 都要连带改这里（MO-M7f 当时漏了，M7j 补账）。
_ENABLED = {"flag_stale_unshipped", "flag_refund_amount_mismatch",
            "flag_low_stock", "flag_return_refund_mismatch", "reconcile_order_payment",
            "return_coupon_by_order", "reconcile_seckill_stock", "replay_es_sync_failure",
            "run_timeout_cancel_sweep", "reconcile_stock_lock_ledger",
            # 🔴 2026-10-19 MO-M12a-3：`close_paid_order` 过组20 端到端验收后翻 enabled ⇒ 10 → 11 条
            "close_paid_order",
            # 🔴 2026-10-20 第八轮/MO-WRAP-W2/W3：端到端验收后翻 enabled ⇒ 11 → 15 条
            "reconcile_coupon_quota", "reconcile_order_stock_delta",
            "restore_order_visibility", "handle_return_apply",
            # 🔴 MO-A4（2026-10-19）翻 enabled 但白名单漏更 ⇒ 16 条（本批勾账）
            "reconcile_receive_status"}


def test_enabled_actions_match_registry():
    """起草白名单 = 注册表里 enabled=true 的 15 条（4 只读 + 示范动作 + 三个 L1 动作 + ES 失败账重放 + 超时关单扫描 + 锁定账修复 + 订单收口 + 券配额 + 订单库存差 + 恢复可见性 + 处理退货申请；盘上文件实读）。"""
    assert ops_actions.enabled_action_names() == frozenset(_ENABLED)
    assert len(ops_actions.load_actions()) == 20


def test_disabled_action_echoes_reason_and_stays_out_of_whitelist():
    """禁用动作可回显（带 status_reason），但⛔ 不进白名单（L3 的 close_refund_request 为负样本）。"""
    action = ops_actions.action_status("close_refund_request")
    assert action is not None and action["enabled"] is False
    assert action["status_reason"] and action["status"] == "l3_forbidden"
    assert "close_refund_request" not in ops_actions.enabled_action_names()
    assert ops_actions.action_status("not_registered_xyz") is None


def test_missing_file_fails_loud(tmp_path):
    """文件缺位 ⇒ fail-loud（⛔ 内置降级清单）。"""
    with pytest.raises(ops_actions.ActionsFileError):
        ops_actions.enabled_action_names(str(tmp_path / "nope.yaml"))
