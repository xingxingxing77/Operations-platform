package com.dev.mall.portal.it;

import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.portal.aftersale.dto.RefundContext;
import com.dev.mall.portal.payment.service.AlipayRefundService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B-MT9-2a 整子单全退运费：退款执行时复核补记 freight_refund_amount，创建阶段不动金额。
 *
 * <p>夹具号段 995_8xx（与其他 IT 的 994_xxx/996_xxx 错开），@BeforeEach/@AfterEach 删净；
 * 订单 50 元商品 + 5 元运费，会员初始积分/成长值 100，订单赠送积分/成长值 55（=pay_amount），
 * 用来证明比例基数按「退款额 − 运费」计算。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token={{SECRET_sfx9it}}",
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
class SubOrderFullRefundFreightIT {

    private static final long MEMBER_ID = 995_801L;
    private static final String USERNAME = "it_mt9a_user";
    private static final String PASSWORD = "it-mt9a-" + Long.toHexString(System.nanoTime());
    private static final long MERCHANT_ID = 995_101L;
    private static final long ORDER_ID = 995_501L;
    private static final long SUB_ID = 995_601L;
    private static final long ITEM_1 = 995_701L;
    private static final long ITEM_2 = 995_702L;
    private static final long APPLY_1 = 995_901L;
    private static final long APPLY_2 = 995_902L;
    private static final String ORDER_SN = "IT-MT9A-995501";

    @Autowired
    private AlipayRefundService refundService;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.register(registry);
        registry.add("sa-token.jwt-secret-key", () -> "it-mt9a-" + UUID.randomUUID());
    }

    @BeforeEach
    void cleanBefore() {
        clean();
    }

    @AfterEach
    void cleanAfter() {
        clean();
    }

    private static void clean() {
        MallMysqlContainer.update(
                "DELETE FROM oms_refund_side_effect_fail_log WHERE order_id = " + ORDER_ID,
                "DELETE FROM oms_order_return_apply WHERE order_id = " + ORDER_ID,
                "DELETE FROM oms_order_item WHERE order_id = " + ORDER_ID,
                "DELETE FROM oms_sub_order WHERE parent_order_id = " + ORDER_ID,
                "DELETE FROM oms_order WHERE id = " + ORDER_ID,
                "DELETE FROM ums_merchant WHERE id = " + MERCHANT_ID,
                "DELETE FROM ums_member WHERE id = " + MEMBER_ID);
    }

    /** 50 元商品（30+20）+ 指定运费；会员初始积分/成长值 100；订单赠送积分/成长值 55。 */
    private static void seedOrder(String freight) {
        BigDecimal freightAmount = new BigDecimal(freight);
        BigDecimal pay = new BigDecimal("50.00").add(freightAmount);
        MallMysqlContainer.update(
                "INSERT INTO ums_member (id, username, password, nickname, phone, status, member_level_id, growth, integration, create_time)"
                        + " VALUES (" + MEMBER_ID + ", '" + USERNAME + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                        + "', '" + USERNAME + "', '199000995801', 1, 1, 100, 100, NOW())",
                "INSERT INTO ums_merchant (id, merchant_no, name, status, create_time, update_time) VALUES "
                        + "(" + MERCHANT_ID + ", 'IT-MT9A-A', 'IT-MT9A 商家', 1, NOW(), NOW())",
                "INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type, source_type,"
                        + " total_amount, pay_amount, freight_amount, use_integration, integration, growth, coupon_id, confirm_status,"
                        + " delete_status, receiver_name, receiver_phone) VALUES "
                        + "(" + ORDER_ID + ", " + MEMBER_ID + ", '" + ORDER_SN + "', NOW(), 1, 2, 0, 1,"
                        + " 50.00, " + pay.toPlainString() + ", " + freightAmount.toPlainString()
                        + ", 0, 55, 55, NULL, 0, 0, 'IT 收件人', '199000995801')",
                "INSERT INTO oms_sub_order (id, parent_order_id, sub_order_sn, merchant_id, status, total_amount, pay_amount,"
                        + " freight_amount, promotion_amount, coupon_amount, integration_amount, discount_amount, refund_status, legacy,"
                        + " create_time, update_time) VALUES "
                        + "(" + SUB_ID + ", " + ORDER_ID + ", 'IT-MT9A-995501-A', " + MERCHANT_ID + ", 3, 50.00, "
                        + pay.toPlainString() + ", " + freightAmount.toPlainString() + ", 0, 0, 0, 0, 0, 0, NOW(), NOW())",
                "INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_name, product_attr, product_pic,"
                        + " product_price, product_quantity, real_amount, promotion_amount, coupon_amount, integration_amount, sub_order_id) VALUES "
                        + "(" + ITEM_1 + ", " + ORDER_ID + ", '" + ORDER_SN + "', 995311, '商品1', '红', '', 30.00, 1, 30.00, 0, 0, 0, " + SUB_ID + "),"
                        + "(" + ITEM_2 + ", " + ORDER_ID + ", '" + ORDER_SN + "', 995312, '商品2', '蓝', '', 20.00, 1, 20.00, 0, 0, 0, " + SUB_ID + ")");
    }

    private static void insertApply(long applyId, long itemId, int qty, String amount, int status, String freight,
                                    Integer refundStatus, String companyNo, String arbitrateResult, String requestNo) {
        MallMysqlContainer.update(
                "INSERT INTO oms_order_return_apply (id, order_id, order_sn, member_username, product_id, product_name,"
                        + " product_count, return_amount, freight_refund_amount, status, sub_order_id, merchant_id, order_item_id,"
                        + " return_quantity, refund_request_no, refund_status, company_no, arbitrate_result, create_time)"
                        + " VALUES (" + applyId + ", " + ORDER_ID + ", '" + ORDER_SN + "', '" + USERNAME + "', "
                        + (itemId == ITEM_1 ? 995311 : 995312) + ", '商品', 1, " + amount + ", " + freight + ", "
                        + status + ", " + SUB_ID + ", " + MERCHANT_ID + ", " + itemId + ", " + qty + ", '"
                        + requestNo + "', " + (refundStatus == null ? "NULL" : refundStatus) + ", "
                        + (companyNo == null ? "NULL" : "'" + companyNo + "'") + ", "
                        + (arbitrateResult == null ? "NULL" : "'" + arbitrateResult + "'") + ", NOW())");
    }

    private static String amount(long applyId) {
        return MallMysqlContainer.scalarString("SELECT return_amount FROM oms_order_return_apply WHERE id = " + applyId);
    }

    private static String freight(long applyId) {
        return MallMysqlContainer.scalarString("SELECT freight_refund_amount FROM oms_order_return_apply WHERE id = " + applyId);
    }

    private static long memberIntegration() {
        return MallMysqlContainer.scalarLong("SELECT integration FROM ums_member WHERE id = " + MEMBER_ID);
    }

    private static long memberGrowth() {
        return MallMysqlContainer.scalarLong("SELECT growth FROM ums_member WHERE id = " + MEMBER_ID);
    }

    private void refundSuccess(long applyId) {
        RefundContext ctx = refundService.refund(applyId, "it-admin");
        assertThat(ctx.getRefundStatus()).as("退款应成功 applyId=%s", applyId).isEqualTo(1);
    }

    @Test
    @DisplayName("整子单全退：最后一笔成功退款补记运费一次、额度含运费通过、积分/成长值比例不含运费")
    void fullRefundAddsFreightOnceAndExcludesFreightFromPoints() {
        seedOrder("5.00");
        insertApply(APPLY_1, ITEM_1, 1, "30.00", 2, "0.00", null, "SF1", null, "REQ-A1");
        refundSuccess(APPLY_1);
        assertThat(new BigDecimal(amount(APPLY_1))).isEqualByComparingTo("30.00");
        assertThat(new BigDecimal(freight(APPLY_1))).isEqualByComparingTo("0.00");
        assertThat(MallMysqlContainer.scalarLong("SELECT refund_status FROM oms_sub_order WHERE id = " + SUB_ID)).isEqualTo(2);
        // 首笔 30/55：赠送积分 55 → 目标 30，会员 100-30=70
        assertThat(memberIntegration()).isEqualTo(70);
        assertThat(memberGrowth()).isEqualTo(70);

        insertApply(APPLY_2, ITEM_2, 1, "20.00", 2, "0.00", null, "SF2", null, "REQ-A2");
        RefundContext ctx2 = refundService.refund(APPLY_2, "it-admin");
        assertThat(ctx2.getRefundStatus()).isEqualTo(1);
        assertThat(new BigDecimal(amount(APPLY_2))).isEqualByComparingTo("25.00");
        assertThat(new BigDecimal(freight(APPLY_2))).isEqualByComparingTo("5.00");
        assertThat(ctx2.getReturnAmount()).isEqualByComparingTo("25.00");
        assertThat(ctx2.getFreightRefundAmount()).isEqualByComparingTo("5.00");
        assertThat(MallMysqlContainer.scalarLong("SELECT refund_status FROM oms_sub_order WHERE id = " + SUB_ID)).isEqualTo(3);
        // 第二笔累计商品额 50（不含运费）：赠送积分 55 → 目标 50，会员 70-20=50；成长值同理
        assertThat(memberIntegration()).isEqualTo(50);
        assertThat(memberGrowth()).isEqualTo(50);
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM oms_order_return_apply WHERE sub_order_id = " + SUB_ID + " AND freight_refund_amount > 0"))
                .isEqualTo(1);
        assertThat(MallMysqlContainer.scalarString(
                "SELECT SUM(return_amount) FROM oms_order_return_apply WHERE sub_order_id = " + SUB_ID + " AND refund_status = 1"))
                .startsWith("55");

        // 已成功申请再调：金额/运费不变
        refundService.refund(APPLY_1, "it-admin");
        refundService.refund(APPLY_2, "it-admin");
        assertThat(new BigDecimal(amount(APPLY_1))).isEqualByComparingTo("30.00");
        assertThat(new BigDecimal(freight(APPLY_1))).isEqualByComparingTo("0.00");
        assertThat(new BigDecimal(amount(APPLY_2))).isEqualByComparingTo("25.00");
        assertThat(new BigDecimal(freight(APPLY_2))).isEqualByComparingTo("5.00");
    }

    @Test
    @DisplayName("包邮（运费 0）全退：不补运费，退款金额保持商品金额")
    void freeShippingFullRefundHasNoFreight() {
        seedOrder("0.00");
        insertApply(APPLY_1, ITEM_1, 1, "30.00", 2, "0.00", null, "SF1", null, "REQ-F1");
        insertApply(APPLY_2, ITEM_2, 1, "20.00", 2, "0.00", null, "SF2", null, "REQ-F2");
        refundSuccess(APPLY_1);
        refundSuccess(APPLY_2);
        assertThat(new BigDecimal(amount(APPLY_1))).isEqualByComparingTo("30.00");
        assertThat(new BigDecimal(amount(APPLY_2))).isEqualByComparingTo("20.00");
        assertThat(new BigDecimal(freight(APPLY_1))).isEqualByComparingTo("0.00");
        assertThat(new BigDecimal(freight(APPLY_2))).isEqualByComparingTo("0.00");
        assertThat(MallMysqlContainer.scalarLong("SELECT refund_status FROM oms_sub_order WHERE id = " + SUB_ID)).isEqualTo(3);
    }

    @Test
    @DisplayName("有运费部分退：先退一件商品不补运费，子单投影部分退")
    void partialRefundDoesNotAddFreight() {
        seedOrder("5.00");
        insertApply(APPLY_1, ITEM_1, 1, "30.00", 2, "0.00", null, "SF1", null, "REQ-P1");
        refundSuccess(APPLY_1);
        assertThat(new BigDecimal(amount(APPLY_1))).isEqualByComparingTo("30.00");
        assertThat(new BigDecimal(freight(APPLY_1))).isEqualByComparingTo("0.00");
        assertThat(MallMysqlContainer.scalarLong("SELECT refund_status FROM oms_sub_order WHERE id = " + SUB_ID)).isEqualTo(2);
    }

    @Test
    @DisplayName("被拒绝申请不计入全退；拒绝后仲裁通过再执行时重新复核并补记运费")
    void rejectedApplyExcludedUntilArbitrationApproved() {
        seedOrder("5.00");
        insertApply(APPLY_1, ITEM_1, 1, "30.00", 3, "0.00", null, null, null, "REQ-R1");
        insertApply(APPLY_2, ITEM_2, 1, "20.00", 2, "0.00", null, "SF2", null, "REQ-R2");
        refundSuccess(APPLY_2);
        assertThat(new BigDecimal(amount(APPLY_2))).isEqualByComparingTo("20.00");
        assertThat(new BigDecimal(freight(APPLY_2))).isEqualByComparingTo("0.00");

        // 拒绝后仲裁通过：状态改为已完成、仲裁 APPROVE（无寄回单号也放行）
        MallMysqlContainer.update("UPDATE oms_order_return_apply SET status = 2, arbitrate_result = 'APPROVE' WHERE id = " + APPLY_1);
        refundSuccess(APPLY_1);
        assertThat(new BigDecimal(amount(APPLY_1))).isEqualByComparingTo("35.00");
        assertThat(new BigDecimal(freight(APPLY_1))).isEqualByComparingTo("5.00");
        assertThat(new BigDecimal(freight(APPLY_2))).isEqualByComparingTo("0.00");
        assertThat(MallMysqlContainer.scalarLong("SELECT refund_status FROM oms_sub_order WHERE id = " + SUB_ID)).isEqualTo(3);
    }

    @Test
    @DisplayName("前一笔退款失败：后一笔成功不提前补运费；前一笔重试成功时补记运费一次")
    void priorRefundFailedDelaysFreightUntilRetrySucceeds() {
        seedOrder("5.00");
        insertApply(APPLY_1, ITEM_1, 1, "30.00", 2, "0.00", 2, "SF1", null, "REQ-FAIL1");
        // 模拟前一笔已绑定幂等号后通道失败
        MallMysqlContainer.update("UPDATE oms_order_return_apply SET refund_trade_no = 'RFA-1', refund_amount = 30.00 WHERE id = " + APPLY_1);
        insertApply(APPLY_2, ITEM_2, 1, "20.00", 2, "0.00", null, "SF2", null, "REQ-FAIL2");
        refundSuccess(APPLY_2);
        assertThat(new BigDecimal(amount(APPLY_2))).isEqualByComparingTo("20.00");
        assertThat(new BigDecimal(freight(APPLY_2))).isEqualByComparingTo("0.00");

        refundSuccess(APPLY_1);
        assertThat(new BigDecimal(amount(APPLY_1))).isEqualByComparingTo("35.00");
        assertThat(new BigDecimal(freight(APPLY_1))).isEqualByComparingTo("5.00");
        assertThat(new BigDecimal(freight(APPLY_2))).isEqualByComparingTo("0.00");
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM oms_order_return_apply WHERE sub_order_id = " + SUB_ID + " AND freight_refund_amount = 5.00"))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("并发两笔退款：同一子单至多一笔带运费，不重复补记，金额冻结后不再变化")
    void concurrentRefundsOnlyOneCarriesFreight() throws Exception {
        seedOrder("5.00");
        insertApply(APPLY_1, ITEM_1, 1, "30.00", 2, "0.00", null, "SF1", null, "REQ-C1");
        insertApply(APPLY_2, ITEM_2, 1, "20.00", 2, "0.00", null, "SF2", null, "REQ-C2");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        try {
            Future<?> f1 = pool.submit(() -> runRefund(APPLY_1, start, ok));
            Future<?> f2 = pool.submit(() -> runRefund(APPLY_2, start, ok));
            start.countDown();
            f1.get(30, TimeUnit.SECONDS);
            f2.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(ok.get()).isEqualTo(2);
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM oms_order_return_apply WHERE sub_order_id = " + SUB_ID + " AND freight_refund_amount > 0"))
                .isLessThanOrEqualTo(1);
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM oms_order_return_apply WHERE sub_order_id = " + SUB_ID + " AND refund_status = 1"))
                .isEqualTo(2);
        BigDecimal sum = new BigDecimal(MallMysqlContainer.scalarString(
                "SELECT SUM(return_amount) FROM oms_order_return_apply WHERE sub_order_id = " + SUB_ID + " AND refund_status = 1"));
        assertThat(sum).isBetween(new BigDecimal("50.00"), new BigDecimal("55.00"));
        String amount1 = amount(APPLY_1);
        String amount2 = amount(APPLY_2);
        String freight1 = freight(APPLY_1);
        String freight2 = freight(APPLY_2);
        // 再调两笔：金额与运费冻结不变
        refundSuccess(APPLY_1);
        refundSuccess(APPLY_2);
        assertThat(amount(APPLY_1)).isEqualTo(amount1);
        assertThat(amount(APPLY_2)).isEqualTo(amount2);
        assertThat(freight(APPLY_1)).isEqualTo(freight1);
        assertThat(freight(APPLY_2)).isEqualTo(freight2);
    }

    private void runRefund(long applyId, CountDownLatch start, AtomicInteger ok) {
        try {
            start.await();
            refundService.refund(applyId, "it-admin");
            ok.incrementAndGet();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
