package com.dev.mall.portal.it;

import com.dev.mall.model.OmsRefundSideEffectFailLog;
import com.dev.mall.portal.marketing.dao.PortalCouponDao;
import com.dev.mall.portal.aftersale.dto.RefundContext;
import com.dev.mall.portal.payment.service.AlipayRefundService;
import com.dev.mall.portal.aftersale.service.RefundSideEffectService;
import com.dev.mall.portal.member.service.UmsMemberService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * T12：退款成功但优惠券/积分副作用失败时，退款仍成功且失败记录可查、可重试成功。
 *
 * <p>用两个独立的本地订单分别注入「券退还失败」与「抵扣积分退回失败」，
 * 验证失败账落库、重试后状态置 1 且只补做一次。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-mt5-fail-placeholder-not-a-secret",
        "mall.refund.channel=local",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        "seckill.preheat-scan-ms=3600000",
        "seckill.cancel-sweep-ms=3600000",
        "seckill.reconcile-scan-ms=3600000",
})
class RefundSideEffectFailIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-mt5-fail-" + UUID.randomUUID();
    private static final long MEMBER_ID = 994_881L;
    private static final long MERCHANT_ID = 994_181L;
    private static final long ORDER_A = 994_581L;
    private static final long ORDER_B = 994_582L;
    private static final long SUB_A = 994_681L;
    private static final long SUB_B = 994_682L;
    private static final long ITEM_A = 994_781L;
    private static final long ITEM_B = 994_782L;
    private static final long APPLY_A = 994_981L;
    private static final long APPLY_B = 994_982L;

    @Autowired
    private AlipayRefundService refundService;
    @Autowired
    private RefundSideEffectService sideEffectService;
    @MockBean
    private PortalCouponDao portalCouponDao;
    @MockBean
    private UmsMemberService umsMemberService;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.register(registry);
        registry.add("sa-token.jwt-secret-key", () -> TEST_ONLY_JWT_SECRET);
    }

    @BeforeEach
    void seed() {
        clean();
        reset(portalCouponDao, umsMemberService);
        MallMysqlContainer.update(
                "INSERT INTO ums_merchant (id, merchant_no, name, status, create_time, update_time) VALUES ("
                        + MERCHANT_ID + ", 'IT-MT5-FAIL', 'IT-MT5 失败账店', 1, NOW(), NOW())",
                "INSERT INTO ums_member (id, username, password, nickname, phone, status, member_level_id, growth, integration, create_time)"
                        + " VALUES (" + MEMBER_ID + ", 'it_mt5_fail', 'x', 'fail', '199000994881', 1, 1, 0, 0, NOW())",
                "INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type, source_type,"
                        + " total_amount, pay_amount, use_integration, integration, growth, confirm_status, delete_status,"
                        + " receiver_name, receiver_phone) VALUES "
                        + "(" + ORDER_A + ", " + MEMBER_ID + ", 'IT-MT5-FAIL-A', NOW(), 1, 2, 0, 1, 90.00, 90.00, 0, 0, 0, 0, 0, 'IT', '199000994881'),"
                        + "(" + ORDER_B + ", " + MEMBER_ID + ", 'IT-MT5-FAIL-B', NOW(), 1, 2, 0, 1, 90.00, 90.00, 100, 50, 30, 0, 0, 'IT', '199000994881')",
                "INSERT INTO oms_sub_order (id, parent_order_id, sub_order_sn, merchant_id, status, total_amount, pay_amount,"
                        + " freight_amount, promotion_amount, coupon_amount, integration_amount, discount_amount, refund_status, legacy,"
                        + " create_time, update_time) VALUES "
                        + "(" + SUB_A + ", " + ORDER_A + ", 'IT-MT5-FAIL-A-1', " + MERCHANT_ID + ", 1, 90.00, 90.00, 0, 0, 0, 0, 0, 0, 0, NOW(), NOW()),"
                        + "(" + SUB_B + ", " + ORDER_B + ", 'IT-MT5-FAIL-B-1', " + MERCHANT_ID + ", 1, 90.00, 90.00, 0, 0, 0, 0, 0, 0, 0, NOW(), NOW())",
                "INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_name, product_attr, product_pic,"
                        + " product_price, product_quantity, real_amount, sub_order_id) VALUES "
                        + "(" + ITEM_A + ", " + ORDER_A + ", 'IT-MT5-FAIL-A', 994381, '失败账商品A', '红', '', 100.00, 1, 90.00, " + SUB_A + "),"
                        + "(" + ITEM_B + ", " + ORDER_B + ", 'IT-MT5-FAIL-B', 994382, '失败账商品B', '蓝', '', 100.00, 1, 90.00, " + SUB_B + ")",
                "INSERT INTO oms_order_return_apply (id, order_id, order_sn, create_time, member_username, status, product_name,"
                        + " product_count, return_amount, sub_order_id, merchant_id, order_item_id, return_quantity, company_no,"
                        + " refund_request_no, reason) VALUES "
                        + "(" + APPLY_A + ", " + ORDER_A + ", 'IT-MT5-FAIL-A', NOW(), 'it_mt5_fail', 2, '失败账商品A', 1, 90.00, "
                        + SUB_A + ", " + MERCHANT_ID + ", " + ITEM_A + ", 1, 'SFFA', 'FAIL-A', 'IT'),"
                        + "(" + APPLY_B + ", " + ORDER_B + ", 'IT-MT5-FAIL-B', NOW(), 'it_mt5_fail', 2, '失败账商品B', 1, 90.00, "
                        + SUB_B + ", " + MERCHANT_ID + ", " + ITEM_B + ", 1, 'SFFB', 'FAIL-B', 'IT')");
    }

    @AfterEach
    void clean() {
        MallMysqlContainer.update(
                "DELETE FROM oms_refund_side_effect_fail_log WHERE order_id IN (" + ORDER_A + "," + ORDER_B + ")",
                "DELETE FROM oms_order_return_apply WHERE id IN (" + APPLY_A + "," + APPLY_B + ")",
                "DELETE FROM oms_order_item WHERE order_id IN (" + ORDER_A + "," + ORDER_B + ")",
                "DELETE FROM oms_sub_order WHERE parent_order_id IN (" + ORDER_A + "," + ORDER_B + ")",
                "DELETE FROM oms_order WHERE id IN (" + ORDER_A + "," + ORDER_B + ")",
                "DELETE FROM ums_merchant WHERE id = " + MERCHANT_ID,
                "DELETE FROM ums_member WHERE id = " + MEMBER_ID);
        reset(portalCouponDao, umsMemberService);
    }

    @Test
    @DisplayName("T12：券退还失败 → 退款成功 + COUPON_RETURN 失败账可查；重试成功置 1 且不重复")
    void couponFailureDoesNotBlockRefundAndCanBeRetried() {
        when(portalCouponDao.returnUsedCouponByOrder(ORDER_A)).thenThrow(new RuntimeException("simulated-coupon-fail"));

        RefundContext result = refundService.refund(APPLY_A, "it-admin");

        assertThat(result.getRefundStatus()).as("副作用失败不得阻断退款成功").isEqualTo(1);
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT refund_status FROM oms_order_return_apply WHERE id = " + APPLY_A)).isEqualTo(1L);
        List<OmsRefundSideEffectFailLog> logs = sideEffectService.listByStatus(0, 100);
        OmsRefundSideEffectFailLog row = logs.stream()
                .filter(l -> APPLY_A == l.getApplyId() && "COUPON_RETURN".equals(l.getEffectType()))
                .findFirst().orElse(null);
        assertThat(row).as("券退还失败应落失败账").isNotNull();
        assertThat(row.getStatus()).isZero();
        assertThat(row.getLastError()).contains("simulated-coupon-fail");
        assertThat(row.getAttempts()).isGreaterThanOrEqualTo(1);

        reset(portalCouponDao);
        when(portalCouponDao.returnUsedCouponByOrder(ORDER_A)).thenReturn(1);
        int ok = sideEffectService.retryFailLog(row.getId());
        assertThat(ok).as("重试成功返回 1").isEqualTo(1);
        OmsRefundSideEffectFailLog after = sideEffectService.listByStatus(1, 100).stream()
                .filter(l -> l.getId().equals(row.getId())).findFirst().orElse(null);
        assertThat(after).as("重试成功后状态置 1").isNotNull();
        assertThat(after.getReplayTime()).as("记录重放时间").isNotNull();
        verify(portalCouponDao).returnUsedCouponByOrder(ORDER_A);
        // 再次重试同一已成功记录：不重复执行
        assertThat(sideEffectService.retryFailLog(row.getId())).isZero();
    }

    @Test
    @DisplayName("T12：抵扣积分退回失败 → 退款成功 + POINTS_RETURN 失败账可查；重试补退一次")
    void pointsFailureDoesNotBlockRefundAndCanBeRetried() {
        when(portalCouponDao.returnUsedCouponByOrder(ORDER_B)).thenReturn(0);
        doThrow(new RuntimeException("simulated-points-fail"))
                .when(umsMemberService).addIntegrationAndGrowth(eq(MEMBER_ID), anyInt(), anyInt(), anyInt(), anyString());

        RefundContext result = refundService.refund(APPLY_B, "it-admin");

        assertThat(result.getRefundStatus()).isEqualTo(1);
        OmsRefundSideEffectFailLog row = sideEffectService.listByStatus(0, 100).stream()
                .filter(l -> APPLY_B == l.getApplyId() && "POINTS_RETURN".equals(l.getEffectType()))
                .findFirst().orElse(null);
        assertThat(row).as("积分退回失败应落失败账").isNotNull();
        assertThat(row.getLastError()).contains("simulated-points-fail");

        reset(umsMemberService, portalCouponDao);
        doNothing().when(umsMemberService).addIntegrationAndGrowth(anyLong(), anyInt(), anyInt(), anyInt(), anyString());
        doNothing().when(umsMemberService).reverseIntegrationAndGrowth(anyLong(), anyInt(), anyInt(), anyInt(), anyString());
        when(portalCouponDao.returnUsedCouponByOrder(ORDER_B)).thenReturn(0);
        int ok = sideEffectService.retryFailLog(row.getId());
        assertThat(ok).isEqualTo(1);
        // 整单全退：抵扣积分 100 一次退完
        verify(umsMemberService).addIntegrationAndGrowth(eq(MEMBER_ID), eq(100), eq(0),
                eq(com.dev.mall.portal.shared.constant.IntegrationChangeSource.REFUND_POINTS_RETURN), anyString());
        assertThat(sideEffectService.listByStatus(0, 100).stream()
                .filter(l -> l.getId().equals(row.getId())).findFirst().orElse(null)).isNull();
    }
}
