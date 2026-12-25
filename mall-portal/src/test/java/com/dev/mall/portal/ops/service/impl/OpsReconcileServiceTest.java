package com.dev.mall.portal.ops.service.impl;

import com.dev.mall.portal.ops.service.impl.OpsReconcileServiceImpl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 运维核对服务前置条件的纯逻辑单元测试：不启动容器、不加载 Spring，
 * 只固定修复执行在「取值 / 规范化 / 比较」这三处的确定性。
 *
 * <p>为什么单独测这三处：一旦它们漂移，执行依据就变了（契约要求确定性编码 = 固定字段序的规范化 JSON
 * 加金额的十进制字符串表示），而这些逻辑藏在事务里，集成测试只能间接观察到 —— 单测把它们直接验证出来。
 */
@Tag("unit")
class OpsReconcileServiceTest {

    @Test
    @DisplayName("① 冻结参数的取值：字符串金额 / 数字 pay_type / 缺键 ⇒ null（由调用方判为 PRECONDITION_FAILED）")
    void extractsFrozenParams() {
        String snapshot = "{\"amount\":\"99.00\",\"pay_type\":2}";
        assertThat(OpsReconcileServiceImpl.extract(snapshot, "amount")).isEqualTo("99.00");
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
                .hasMessageContaining("没有 amount");
    }

    @Test
    @DisplayName("③ 摘要确定性：同输入同摘要；金额用**十进制字符串**参与（⛔ 不依赖语言默认序列化）")
    void digestIsDeterministic() {
        String a = OpsReconcileServiceImpl.digest(1024L, "99.00", 88L, 45L);
        String b = OpsReconcileServiceImpl.digest(1024L, "99.00", 88L, 45L);
        assertThat(a).isEqualTo(b).hasSize(64);
        // 金额形态一变（99.0 / 99.00）摘要必变 —— 这正是「同幂等键异内容 ⇒ IDEMPOTENCY_KEY_CONFLICT」的判定基础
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
