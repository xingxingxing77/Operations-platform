package com.dev.mall.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 04 §H-3 待修债的修复判据（MO-M2c · 无容器，跑在默认门禁里）：
 * {@code WRITE_FAILED} 族**不再把专名子码顶在族名后面**（{@code error-codes.md} 第 9 行那笔债）——
 * 过程的结果码就是语义码，直接顶头；前端「按 {@code [:：]} 切、第一 token = 机器码」的规则
 * 由此对全族一致成立。
 *
 * <p>🔴 为什么值得单测：这条消息在真库里**几乎不可达**（已知六码在上面各支已拦截，fallthrough 只接
 * 过程契约外的新码/缺码）⇒ IT 打不到它，而它恰是前端解析规则的承重面 —— 抽成包内纯函数才能被钉住。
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
