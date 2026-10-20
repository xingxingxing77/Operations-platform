package com.dev.mall.portal.it;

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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MO-WRAP-W5 判据（D-1 本地桩形状档）：B-3 `execute_approved_refund` 的执行链
 * `POST /internal/returnApply/{id}/refund`（portal 侧全部门：通道可用 / 申请单已完成(2) /
 * 物流单号非空 / 金额 0&lt;amount≤pay / bindRefundTrade 幂等号先落库再调通道）。
 *
 * <p>四格（{@code mall.refund.channel=local} 本地桩，读数一律标「通道未验」——桩证明的是
 * 我方链路形状，不是"退款成功"）：① 成功链（refund_status 0→1 + 幂等号绑定 + 成功收口）；
 * ② **幂等重放**（已成功 ⇒ 直接短路返回，幂等号/状态一字不动）；③ 状态门（申请单还在待处理 ⇒ 拒，
 * 零写）；④ 物流单号门（已完成但没单号 ⇒ 拒，零写 —— T-48：单号是"货真回来了"的唯一系统证据）。
 *
 * <p>🔴 变异锚点：本链路的守卫全在 {@code AlipayRefundServiceImpl}（既有件的既有判据族），
 * 本 IT 钉的是「桩档整链可达 + 门都真拦」。夹具号段 995_9xx 子段，{@code @AfterEach} 删净。
 */
@Tag("integration")
@ActiveProfiles("it")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-w5-refund-exec-placeholder-not-a-secret",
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
class ExecuteApprovedRefundStubIT {

    private static final String TOKEN = "it-w5-refund-exec-placeholder-not-a-secret";

    private static final long ORDER_OK = 995_911L;
    private static final long APPLY_OK = 995_912L;
    private static final long ORDER_PENDING = 995_921L;
    private static final long APPLY_PENDING = 995_922L;
    private static final long ORDER_NOEXPRESS = 995_931L;
    private static final long APPLY_NOEXPRESS = 995_932L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.start();
        registry.add("spring.datasource.url", MallMysqlContainer::jdbcUrl);
        registry.add("spring.datasource.username", MallMysqlContainer::username);
        registry.add("spring.datasource.password", MallMysqlContainer::password);
        registry.add("spring.data.redis.host", PortalItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(PortalItMiddleware.redisPort()));
    }

    /** 造「已支付」订单（积分/成长值列不种 ⇒ 冲销折算 0，会员不存在时 P-23 口径空操作不抛）。 */
    private void seedOrder(long id, String orderSn) {
        jdbc.update("DELETE FROM oms_order WHERE id = ?", id);
        jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                        + " source_type, total_amount, pay_amount, confirm_status, delete_status, payment_time,"
                        + " receiver_name, receiver_phone)"
                        + " VALUES (?, ?, ?, NOW() - INTERVAL 5 DAY, 1, 2, 0, 1, 10.00, 10.00, 0, 0,"
                        + " NOW() - INTERVAL 4 DAY, 'IT-W5', '19900000008')",
                id, id, orderSn);
    }

    /** 造申请单：status 由参数定（2=已完成可退 / 0=待处理），company_no 由参数定。 */
    private void seedApply(long applyId, long orderId, String orderSn, int status, String companyNo) {
        jdbc.update("DELETE FROM oms_order_return_apply WHERE id = ?", applyId);
        jdbc.update("INSERT INTO oms_order_return_apply (id, order_id, order_sn, create_time, member_username,"
                        + " return_amount, refund_status, status, product_count, product_price, product_real_price,"
                        + " reason, return_name, return_phone, company_no, handle_time, handle_man)"
                        + " VALUES (?, ?, ?, NOW() - INTERVAL 2 DAY, 'it-w5', 10.00, 0, ?, 1, 10.00, 10.00,"
                        + " 'IT-W5 fixture', 'W', '19900000008', ?, NOW() - INTERVAL 1 DAY, 'it-w5')",
                applyId, orderId, orderSn, status, companyNo);
    }

    private String refundPost(long applyId) throws Exception {
        return mockMvc.perform(post("/internal/returnApply/" + applyId + "/refund")
                        .header("X-Mall-Internal-Token", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .param("operator", "it-w5"))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private Integer refundStatusOf(long applyId) {
        return jdbc.queryForObject(
                "SELECT IFNULL(refund_status, 0) FROM oms_order_return_apply WHERE id = ?",
                Integer.class, applyId);
    }

    private String tradeNoOf(long applyId) {
        return jdbc.queryForObject(
                "SELECT refund_trade_no FROM oms_order_return_apply WHERE id = ?",
                String.class, applyId);
    }

    @AfterEach
    void cleanup() {
        for (long id : new long[]{APPLY_OK, APPLY_PENDING, APPLY_NOEXPRESS}) {
            jdbc.update("DELETE FROM oms_order_return_apply WHERE id = ?", id);
        }
        for (long id : new long[]{ORDER_OK, ORDER_PENDING, ORDER_NOEXPRESS}) {
            jdbc.update("DELETE FROM oms_order WHERE id = ?", id);
        }
    }

    @Test
    @DisplayName("W5①：已完成+有单号 ⇒ 桩档整链跑通，refund_status 0→1 且幂等号绑定")
    void localStubRefundSucceedsEndToEnd() throws Exception {
        seedOrder(ORDER_OK, "IT-W5-OK-1");
        seedApply(APPLY_OK, ORDER_OK, "IT-W5-OK-1", 2, "SF-IT-W5");

        String body = refundPost(APPLY_OK);
        org.assertj.core.api.Assertions.assertThat(body).contains("\"code\":200").contains("\"refundStatus\":1");

        org.assertj.core.api.Assertions.assertThat(refundStatusOf(APPLY_OK))
                .as("成功收口必须落库").isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(tradeNoOf(APPLY_OK))
                .as("幂等号必须已绑定（RF{applyId}-1）").isEqualTo("RF" + APPLY_OK + "-1");
    }

    @Test
    @DisplayName("W5②：幂等重放 ⇒ 直接短路返回成功，幂等号与状态一字不动")
    void replayIsShortCircuited() throws Exception {
        seedOrder(ORDER_OK, "IT-W5-OK-1");
        seedApply(APPLY_OK, ORDER_OK, "IT-W5-OK-1", 2, "SF-IT-W5");
        refundPost(APPLY_OK);
        String tradeNoBefore = tradeNoOf(APPLY_OK);

        String body = refundPost(APPLY_OK);
        org.assertj.core.api.Assertions.assertThat(body).contains("\"code\":200").contains("\"refundStatus\":1");
        org.assertj.core.api.Assertions.assertThat(tradeNoOf(APPLY_OK))
                .as("幂等号绝不更换").isEqualTo(tradeNoBefore);
        org.assertj.core.api.Assertions.assertThat(refundStatusOf(APPLY_OK)).isEqualTo(1);
    }

    @Test
    @DisplayName("W5③：状态门 —— 申请单还在待处理(0) ⇒ 拒，零写")
    void pendingApplyRejected() throws Exception {
        seedOrder(ORDER_PENDING, "IT-W5-P-1");
        seedApply(APPLY_PENDING, ORDER_PENDING, "IT-W5-P-1", 0, "SF-IT-W5");

        String body = refundPost(APPLY_PENDING);
        org.assertj.core.api.Assertions.assertThat(body).doesNotContain("\"refundStatus\":1");
        org.assertj.core.api.Assertions.assertThat(refundStatusOf(APPLY_PENDING))
                .as("被拒之后不许有任何状态写").isZero();
        org.assertj.core.api.Assertions.assertThat(tradeNoOf(APPLY_PENDING))
                .as("被拒之后不许占幂等号（ensureUsable/状态门排在 bindRefundTrade 之前）").isNull();
    }

    @Test
    @DisplayName("W5④：物流单号门 —— 已完成但没单号 ⇒ 拒，零写且不占幂等号")
    void missingExpressNoRejected() throws Exception {
        seedOrder(ORDER_NOEXPRESS, "IT-W5-N-1");
        seedApply(APPLY_NOEXPRESS, ORDER_NOEXPRESS, "IT-W5-N-1", 2, null);

        String body = refundPost(APPLY_NOEXPRESS);
        org.assertj.core.api.Assertions.assertThat(body).doesNotContain("\"refundStatus\":1");
        org.assertj.core.api.Assertions.assertThat(refundStatusOf(APPLY_NOEXPRESS)).isZero();
        org.assertj.core.api.Assertions.assertThat(tradeNoOf(APPLY_NOEXPRESS))
                .as("物流单号门排在 bindRefundTrade 之前 ⇒ 不许占号").isNull();
    }
}
