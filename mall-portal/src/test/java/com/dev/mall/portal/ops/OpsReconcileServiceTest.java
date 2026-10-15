package com.dev.mall.portal.ops;

import com.dev.mall.portal.service.impl.OpsReconcileServiceImpl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MO-M6 单测（`Plan1/cards/M6` 步骤 2）：**前置条件逐条的纯逻辑** —— 不碰容器、不碰 Spring，
 * 只钉住修复执行在「取值/规范化/比较」这三处的确定性。
 *
 * <p>🔴 为什么值得单独钉：这三处一旦漂移，**执行依据就换了**（04 §B2 要求「确定性编码 = 固定字段序
 * 规范化 JSON + 金额十进制字符串」），而它们藏在事务里、IT 只能间接看见 —— 单测把它们提到明面上。
 */
@Tag("unit")
class OpsReconcileServiceTest {

    @Test
    @DisplayName("① 冻结参数的取值：字符串金额 / 数字 pay_type / 缺键 ⇒ null（由调用方判为 PRECONDITION_FAILED）")
    void extractsFrozenParams() {
        String snapshot = "{\"expect_amount\":\"99.00\",\"pay_type\":2}";
        assertThat(OpsReconcileServiceImpl.extract(snapshot, "expect_amount")).isEqualTo("99.00");
        assertThat(OpsReconcileServiceImpl.extract(snapshot, "pay_type")).isEqualTo("2");
        assertThat(OpsReconcileServiceImpl.extract(snapshot, "nope")).isNull();
        assertThat(OpsReconcileServiceImpl.readAmount(snapshot)).isEqualTo("99.00");
        assertThat(OpsReconcileServiceImpl.readPayType(snapshot)).isEqualTo(2);
    }

    @Test
    @DisplayName("② 金额缺失 ⇒ readAmount 抛 PRECONDITION_FAILED（⛔ 不拿请求体的金额顶替）")
    void missingAmountIsRejected() {
        assertThatThrownBy(() -> OpsReconcileServiceImpl.readAmount("{\"pay_type\":2}"))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .hasMessageContaining("expect_amount");
    }

    @Test
    @DisplayName("③ 摘要确定性：同输入同摘要；金额用**十进制字符串**参与（⛔ 不依赖语言默认序列化）")
    void digestIsDeterministic() {
        String a = OpsReconcileServiceImpl.digest(1024L, "99.00", 88L, 45L);
        String b = OpsReconcileServiceImpl.digest(1024L, "99.00", 88L, 45L);
        assertThat(a).isEqualTo(b).hasSize(64);
        // 金额形态一变（99.0 / 99.00）摘要必变 —— 这正是「同幂等键异内容 ⇒ IDEMPOTENCY_KEY_CONFLICT」的判据基础
        assertThat(OpsReconcileServiceImpl.digest(1024L, "99.0", 88L, 45L)).isNotEqualTo(a);
        assertThat(OpsReconcileServiceImpl.digest(1024L, "99.00", 88L, 46L)).isNotEqualTo(a);
    }

    @Test
    @DisplayName("④ 小工具边界：truthy（1/true/'1'）/ intVal（null ⇒ -1）")
    void smallHelpers() {
        assertThat(OpsReconcileServiceImpl.truthy(1)).isTrue();
        assertThat(OpsReconcileServiceImpl.truthy("1")).isTrue();
        assertThat(OpsReconcileServiceImpl.truthy("true")).isTrue();
        assertThat(OpsReconcileServiceImpl.truthy(0)).isFalse();
        assertThat(OpsReconcileServiceImpl.truthy(null)).isFalse();
        assertThat(OpsReconcileServiceImpl.intVal(null)).isEqualTo(-1);
        assertThat(OpsReconcileServiceImpl.intVal("7")).isEqualTo(7);
    }
}
