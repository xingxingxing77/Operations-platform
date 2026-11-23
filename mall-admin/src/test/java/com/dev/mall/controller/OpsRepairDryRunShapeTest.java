package com.dev.mall.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * dry-run 支持集登记闸（P6-1，纯静态零 DB）。
 *
 * <p>双向钉死：支持集必须恰为这两个单表 CAS 动作（lock_rule 的 WHERE/目标态在 actions.yaml 里逐字可抄）；
 * 扩集 = 改本断言 + 给新动作补 IT 证据，删集同理——谁动了支持集谁改这条闸，防止「顺手扩面没有证据」。
 */
class OpsRepairDryRunShapeTest {

    @Test
    @DisplayName("支持集双向钉死：恰为 close_paid_order / reconcile_receive_status 两个单表 CAS 动作")
    void supportedSetIsExactlyTheTwoSingleTableCasActions() {
        assertThat(OpsRepairDryRunController.SUPPORTED)
                .containsExactlyInAnyOrder("close_paid_order", "reconcile_receive_status");
    }
}
