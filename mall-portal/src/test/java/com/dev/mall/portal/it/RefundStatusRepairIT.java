package com.dev.mall.portal.it;

import com.dev.mall.portal.domain.RefundContext;
import com.dev.mall.portal.service.refund.LocalStubRefundChannel;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MO-WRAP-W4 判据：B-4 `reconcile_refund_status` 执行口
 * `POST /internal/ops/reconcile/refund-status`（方案甲：查询+回填同口在 portal）。
 *
 * <p>四格（本地桩档，读数一律标「通道未验」——桩证明的是我方代码形状，不是"退款成功"）：
 * ① **UNKNOWN 承重格**：通道没见过的幂等号 ⇒ `result=UNKNOWN`、refund_status 保持 0、零写
 * （⛔ 不把「查不到」当「没退成」）；② 通道答 TRUE ⇒ CAS 回填 refund_status 0→1、
 * 幂等重放 `ALREADY_CONSISTENT`；③ 幂等号缺位（从未发过通道）⇒ 409 `REFUND_TRADE_NO_MISSING`；
 * ④ 申请单不存在 ⇒ 404 `REFUND_APPLY_NOT_FOUND`。
 *
 * <p>🔴 变异锚点：摘服务层 TRUE 分支的条件回写 ⇒ ② 恰红。号段 995_6xx 子段，
 * {@code @AfterEach} 删净（只删本类造的行）。
 */
@Tag("integration")
@ActiveProfiles("it")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-w4-refund-status-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        "seckill.preheat-scan-ms=3600000",
        "seckill.cancel-sweep-ms=3600000",
        "seckill.reconcile-scan-ms=3600000",
        "mall.order.timeout-cancel.enabled=false",
        "mall.refund.channel=local",
})
@AutoConfigureMockMvc
class RefundStatusRepairIT {

    private static final String TOKEN = "it-w4-refund-status-placeholder-not-a-secret";
    private static final String PATH = "/internal/ops/reconcile/refund-status";

    private static final long ORDER_UNKNOWN = 995_611L;
    private static final long APPLY_UNKNOWN = 995_612L;
    private static final long ORDER_OK = 995_621L;
    private static final long APPLY_OK = 995_622L;
    private static final long ORDER_NOTRADE = 995_631L;
    private static final long APPLY_NOTRADE = 995_632L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private LocalStubRefundChannel stubChannel;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.start();
        registry.add("spring.datasource.url", MallMysqlContainer::jdbcUrl);
        registry.add("spring.datasource.username", MallMysqlContainer::username);
        registry.add("spring.datasource.password", MallMysqlContainer::password);
        registry.add("spring.data.redis.host", PortalItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(PortalItMiddleware.redisPort()));
    }

    private void seedOrder(long id, String orderSn) {
        jdbc.update("DELETE FROM oms_order WHERE id = ?", id);
        jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                        + " source_type, total_amount, pay_amount, confirm_status, delete_status, payment_time,"
                        + " receiver_name, receiver_phone)"
                        + " VALUES (?, ?, ?, NOW() - INTERVAL 5 DAY, 1, 2, 0, 1, 10.00, 10.00, 0, 0,"
                        + " NOW() - INTERVAL 4 DAY, 'IT-W4', '19900000007')",
                id, id, orderSn);
    }

    private void seedApply(long applyId, long orderId, String orderSn, String refundTradeNo) {
        jdbc.update("DELETE FROM oms_order_return_apply WHERE id = ?", applyId);
        jdbc.update("INSERT INTO oms_order_return_apply (id, order_id, order_sn, create_time, member_username,"
                        + " return_amount, refund_trade_no, refund_status, status, product_count, product_price,"
                        + " product_real_price, reason, return_name, return_phone)"
                        + " VALUES (?, ?, ?, NOW() - INTERVAL 2 DAY, 'it-w4', 10.00, ?, 0, 2, 1, 10.00, 10.00,"
                        + " 'IT-W4 fixture', 'W', '19900000007')",
                applyId, orderId, orderSn, refundTradeNo);
    }

    private void refundStatus(Long applyId, String expectedJsonPathValue) throws Exception {
        mockMvc.perform(post(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apply_id\":" + applyId + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.result").value(expectedJsonPathValue));
    }

    @AfterEach
    void cleanup() {
        for (long id : new long[]{APPLY_UNKNOWN, APPLY_OK, APPLY_NOTRADE}) {
            jdbc.update("DELETE FROM oms_order_return_apply WHERE id = ?", id);
        }
        for (long id : new long[]{ORDER_UNKNOWN, ORDER_OK, ORDER_NOTRADE}) {
            jdbc.update("DELETE FROM oms_order WHERE id = ?", id);
        }
    }

    @Test
    @DisplayName("W4①：通道没见过的幂等号 ⇒ UNKNOWN，refund_status 保持 0、零写（承重格）")
    void unknownStaysUnknownAndWritesNothing() throws Exception {
        seedOrder(ORDER_UNKNOWN, "IT-W4-U-1");
        seedApply(APPLY_UNKNOWN, ORDER_UNKNOWN, "IT-W4-U-1", "RF-W4-UNKNOWN-1");

        mockMvc.perform(post(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apply_id\":" + APPLY_UNKNOWN + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.result").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.channel_answer").value("null"))
                .andExpect(jsonPath("$.data.refund_status_after").value(0))
                .andExpect(jsonPath("$.data.updated_rows").value(0));

        Integer after = jdbc.queryForObject(
                "SELECT IFNULL(refund_status, 0) FROM oms_order_return_apply WHERE id = ?", Integer.class, APPLY_UNKNOWN);
        org.assertj.core.api.Assertions.assertThat(after).as("unknown 不许落任何终态写").isZero();
    }

    @Test
    @DisplayName("W4②：通道答 TRUE ⇒ CAS 回填 refund_status 0→1；重放 ALREADY_CONSISTENT 零写")
    void channelTrueBackfillsOnceThenIdempotent() throws Exception {
        seedOrder(ORDER_OK, "IT-W4-OK-1");
        seedApply(APPLY_OK, ORDER_OK, "IT-W4-OK-1", "RF-W4-OK-2");
        // 本地桩的"记忆"：通道那边其实收下了这笔（幂等号已应答），我方崩在写回之前 —— 正是 B-4 要兜的窗口
        RefundContext planted = new RefundContext();
        planted.setApplyId(APPLY_OK);
        planted.setOrderId(ORDER_OK);
        planted.setOrderSn("IT-W4-OK-1");
        planted.setRefundTradeNo("RF-W4-OK-2");
        planted.setRefundAmount(new BigDecimal("10.00"));
        stubChannel.refund(planted);

        mockMvc.perform(post(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apply_id\":" + APPLY_OK + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("RECONCILED"))
                .andExpect(jsonPath("$.data.refund_status_after").value(1))
                .andExpect(jsonPath("$.data.updated_rows").value(1));

        // 幂等重放：已是 1 ⇒ ALREADY_CONSISTENT、零写
        refundStatus(APPLY_OK, "ALREADY_CONSISTENT");
        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM oms_order_return_apply WHERE id = ? AND refund_status = 1",
                Integer.class, APPLY_OK);
        org.assertj.core.api.Assertions.assertThat(rows).isEqualTo(1);
    }

    @Test
    @DisplayName("W4③：幂等号缺位（从未发过通道）⇒ 409 REFUND_TRADE_NO_MISSING")
    void missingTradeNoRejected() throws Exception {
        seedOrder(ORDER_NOTRADE, "IT-W4-N-1");
        seedApply(APPLY_NOTRADE, ORDER_NOTRADE, "IT-W4-N-1", null);

        mockMvc.perform(post(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apply_id\":" + APPLY_NOTRADE + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.data.code").value("REFUND_TRADE_NO_MISSING"));
    }

    @Test
    @DisplayName("W4④：申请单不存在 ⇒ 404 REFUND_APPLY_NOT_FOUND")
    void missingApplyRejected() throws Exception {
        mockMvc.perform(post(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apply_id\":999999}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.data.code").value("REFUND_APPLY_NOT_FOUND"));
    }
}
