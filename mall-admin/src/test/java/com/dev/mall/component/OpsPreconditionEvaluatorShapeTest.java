package com.dev.mall.component;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 执行期前置复验支持集登记闸（P6-2，纯静态零 DB）。
 *
 * <p>双向钉死：支持集必须恰为两个单表 CAS 动作；扩集 = 改本断言 + 给新动作补 IT 证据，
 * 谁动了支持集谁改这条闸，防止「顺手扩面没有证据」。
 */
class OpsPreconditionEvaluatorShapeTest {

    @Test
    @DisplayName("支持集双向钉死：恰为 close_paid_order / reconcile_receive_status 两个单表 CAS 动作")
    void supportedSetIsExactlyTheTwoSingleTableCasActions() {
        assertThat(OpsPreconditionEvaluator.SUPPORTED)
                .containsExactlyInAnyOrder("close_paid_order", "reconcile_receive_status");
    }

    @Test
    @DisplayName("未登记动作诚实降级：UNSUPPORTED，不假装已复验")
    void unregisteredActionIsHonestlyUnsupported() throws Exception {
        OpsPreconditionEvaluator evaluator = new OpsPreconditionEvaluator(null);
        OpsPreconditionEvaluator.Evaluation evaluation = evaluator.evaluate("reconcile_order_payment", Map.of());
        assertThat(evaluation.kind()).isEqualTo(OpsPreconditionEvaluator.Kind.UNSUPPORTED);
        assertThat(evaluation.isNoop()).isFalse();
        assertThat(evaluation.isStale()).isFalse();
    }
}
