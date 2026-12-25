package com.dev.mall.admin.ops.diagnosis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 运维诊断「取消申请」失败消息格式的测试（无容器，普通单元测试）。
 *
 * <p>验证 {@code WRITE_FAILED} 这一族消息：当取消流程返回了未单独映射的结果码时，
 * 直接把该结果码放在消息最前面，而不是让族名 {@code WRITE_FAILED} 抢在前面。
 * 前端的解析规则是"按 {@code [:：]} 切分、第一段当机器码"，这一族也必须符合该规则。
 *
 * <p>为什么值得单独测：这条消息在真实数据上几乎不会触发（已知的几个结果码都在上游分支被拦截，
 * 只有流程约定之外的新码或缺码才会走到这里），集成测试覆盖不到；而它恰恰影响前端解析，
 * 因此把消息拼装抽成包内纯函数，用单元测试固定其行为。
 */
class OpsDiagnosisCancelMessageTest {

    @Test
    @DisplayName("专名顶头：未登记结果码就是消息的第一 token（族名不再抢先）")
    void unmappedResultCodeHeadsTheMessage() {
        assertThat(OpsDiagnosisController.cancelUnmappedResultMessage("SOME_NEW_CODE", "并发里状态已变"))
                .as("结果码顶头，冒号后跟过程的 reason").isEqualTo("SOME_NEW_CODE：并发里状态已变");
    }

    @Test
    @DisplayName("缺结果码（null）⇒ 没有专名可用，回退族码（第一 token 规则仍成立）")
    void nullResultCodeFallsBackToTheFamilyCode() {
        assertThat(OpsDiagnosisController.cancelUnmappedResultMessage(null, "状态已变"))
                .isEqualTo("WRITE_FAILED：状态已变");
    }

    @Test
    @DisplayName("空结果码同样回退族码（⛔ 不许把空串当码顶头）")
    void emptyResultCodeFallsBackToTheFamilyCode() {
        assertThat(OpsDiagnosisController.cancelUnmappedResultMessage("", "状态已变"))
                .isEqualTo("WRITE_FAILED：状态已变");
    }

    @Test
    @DisplayName("缺 reason ⇒ 补固定细节，⛔ 不留光秃秃的冒号、⛔ 不出现 null 字面")
    void missingReasonGetsADefaultDetail() {
        assertThat(OpsDiagnosisController.cancelUnmappedResultMessage("SOME_NEW_CODE", null))
                .isEqualTo("SOME_NEW_CODE：ops_request_cancel 返回未登记结果");
        assertThat(OpsDiagnosisController.cancelUnmappedResultMessage("SOME_NEW_CODE", ""))
                .isEqualTo("SOME_NEW_CODE：ops_request_cancel 返回未登记结果");
        assertThat(OpsDiagnosisController.cancelUnmappedResultMessage(null, null))
                .as("两个都缺仍是族码打头").isEqualTo("WRITE_FAILED：ops_request_cancel 返回未登记结果");
    }

    @Test
    @DisplayName("形状回归：切完恰好两段、第一段是专名码（债务的判法）")
    void messageSplitsIntoExactlyCodeAndDetail() {
        String message = OpsDiagnosisController.cancelUnmappedResultMessage("SOME_NEW_CODE", "理由");
        String[] parts = message.split("[:：]", 2);
        assertThat(parts).as("切完必须恰好两段（码 + 细节）").hasSize(2);
        assertThat(parts[0]).as("第一段是专名码，⛔ 不再是 WRITE_FAILED").isEqualTo("SOME_NEW_CODE");
        assertThat(parts[1]).as("第二段是过程的 reason").isEqualTo("理由");
    }
}
