package com.dev.mall.admin.ops.repair;

import com.dev.mall.admin.ops.repair.OpsPreconditionEvaluator;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 执行期前置复验支持集登记闸（P6-2 / R1，纯静态零 DB）。
 *
 * <p>双向钉死：支持集必须恰为登记的 7 个动作；扩集 = 改本断言 + 给新动作补 IT 证据，
 * 谁动了支持集谁改这条闸，防止「顺手扩面没有证据」。
 */
class OpsPreconditionEvaluatorShapeTest {

    @Test
    @DisplayName("支持集双向钉死：恰为 R1 登记的 7 个动作")
    void supportedSetIsExactlyTheSevenRegisteredActions() {
        assertThat(OpsPreconditionEvaluator.SUPPORTED)
                .containsExactlyInAnyOrder(
                        "close_paid_order",
                        "reconcile_receive_status",
                        "execute_approved_refund",
                        "reconcile_order_payment",
                        "reconcile_stock_lock_ledger",
                        "reconcile_order_stock_delta",
                        "handle_return_apply");
    }

    @Test
    @DisplayName("未登记动作诚实降级：UNSUPPORTED，不假装已复验")
    void unregisteredActionIsHonestlyUnsupported() throws Exception {
        OpsPreconditionEvaluator evaluator = new OpsPreconditionEvaluator(null);
        OpsPreconditionEvaluator.Evaluation evaluation = evaluator.evaluate("run_timeout_cancel_sweep", Map.of());
        assertThat(evaluation.kind()).isEqualTo(OpsPreconditionEvaluator.Kind.UNSUPPORTED);
        assertThat(evaluation.isNoop()).isFalse();
        assertThat(evaluation.isStale()).isFalse();
    }
}
