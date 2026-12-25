package com.dev.mall.admin.ops.repair;

import com.dev.mall.admin.ops.repair.OpsRepairDryRunService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * dry-run 支持集登记闸（P6-1 / R1b，纯静态零 DB）。
 *
 * <p>双向钉死：支持集必须恰为 R1 登记的 7 个动作；扩集 = 改本断言 + 给新动作补 IT 证据，
 * 删集同理——谁动了支持集谁改这条闸，防止「顺手扩面没有证据」。
 */
class OpsRepairDryRunShapeTest {

    @Test
    @DisplayName("支持集双向钉死：恰为 R1 登记的 7 个动作")
    void supportedSetIsExactlyTheSevenRegisteredActions() {
        assertThat(OpsRepairDryRunService.SUPPORTED)
                .containsExactlyInAnyOrder(
                        "close_paid_order",
                        "reconcile_receive_status",
                        "execute_approved_refund",
                        "reconcile_order_payment",
                        "reconcile_stock_lock_ledger",
                        "reconcile_order_stock_delta",
                        "handle_return_apply");
    }
}
