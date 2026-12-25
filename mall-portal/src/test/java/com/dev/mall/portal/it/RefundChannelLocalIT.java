package com.dev.mall.portal.it;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.portal.aftersale.dto.RefundContext;
import com.dev.mall.portal.payment.service.AlipayRefundService;
import com.dev.mall.portal.aftersale.channel.LocalStubRefundChannel;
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

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 退款链路在<b>不依赖支付宝真实凭据</b>的情况下走通整条形状 —— 用 {@code local} 桩把
 * 「审批已完成的申请 → 执行 → 回填 {@code refund_trade_no}/成功态 → 查单兜底」整条走一遍。
 *
 * <p>覆盖范围先说清：本类每一条通过证明的都是<b>我方代码</b>（三道闸门、幂等号先落库、抢到号才调通道、
 * 结果未知时先查单不重发），<b>不是</b>「退款成功已在真实通道实测」—— 桩不动钱、不签名、不联网，
 * 真实通道的成功分支不在本类覆盖范围内。
 *
 * <p>为什么必须起完整 Spring 上下文而不是直调：通道是按配置注入的
 * （{@code mall.refund.channel=local} ⇒ 容器里只有桩、生产配置拿不到它），
 * 用 {@code @SpringBootTest} 才能同时证明 it profile 下真能装配出一条完整退款链路。
 *
 * <p>夹具号段 99.6 万（{@code PaymentCallbackIT} 用 99.5 万、{@code SeckillConcurrencyIT} 用 990_xxx），
 * 夹具一律在 {@code @AfterEach} 清理干净 —— 该号段之上有按号段的全局残留断言在其他测试类里守着。
 *
 * <p>桩是单例：{@code refundCalls}/{@code queryCalls} 与桩内部的记忆都<b>跨测试方法累计</b>（同一个 Spring 上下文），
 * 所以本类所有计数断言一律取<b>增量</b>；查单兜底那条的因果不靠桩的记忆，靠「没有重发」这个计数差。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-trans-placeholder-not-a-secret",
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
class RefundChannelLocalIT {

    /** 每次跑都不同的随机串：只为让 sa-token 的 jwt 模式起得来，不落任何像凭据的字面量 */
    private static final String TEST_ONLY_JWT_SECRET = "it-transient-" + UUID.randomUUID();

    private static final long ORDER_ID = 996_101L;
    private static final long APPLY_OK = 996_201L;
    private static final long APPLY_NOT_FINISHED = 996_202L;
    private static final long APPLY_OVERAMOUNT = 996_203L;
    /** 状态已到 2（已完成），但退货物流单号为空 ⇒ 必须被单号闸门挡住 */
    private static final long APPLY_NO_TRACKING = 996_204L;
    /** 平台仲裁通过、状态 2，无寄回单号（商家从待处理直接拒绝，会员没有可填单号的档位） */
    private static final long APPLY_ARB_NO_TRACKING = 996_205L;
    private static final String ORDER_SN = "IT-RF-996101";
    /** 订单实付 600.00：退款金额取 591.05（明显小于实付，不会误触金额闸门） */
    private static final String PAY_AMOUNT = "600.00";
    private static final String RETURN_AMOUNT = "591.05";
    /** 退货物流单号（单号闸门读取的就是它）；只有 APPLY_NO_TRACKING 故意留空 */
    private static final String COMPANY_NO = "SF9961010001";
    /** 券夹具的号（仍在本类 99.6 万号段内，不与申请号 996_2xx 及订单 996_101 冲突）。 */
    private static final long COUPON_ID = 996_301L;
    /** 本单当初入账的积分/成长值（挂在 oms_order 上）—— 退款冲销要按比例减掉的就是这两个数。 */
    private static final int ORDER_INTEGRATION = 100;
    private static final int ORDER_GROWTH = 50;

    @Autowired
    private AlipayRefundService refundService;
    @Autowired
    private LocalStubRefundChannel channel;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.register(registry);
        registry.add("sa-token.jwt-secret-key", () -> TEST_ONLY_JWT_SECRET);
    }

    @BeforeEach
    void fixture() {
        removeFixtures();
        MallMysqlContainer.update(
                "INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                        + " source_type, total_amount, pay_amount, confirm_status, delete_status,"
                        + " receiver_name, receiver_phone, integration, growth)"
                        + " VALUES (" + ORDER_ID + ", 7, '" + ORDER_SN + "', NOW(), 1, 1, 0, 1, 600.00, " + PAY_AMOUNT
                        + ", 0, 0, 'IT name', '19900099600', " + ORDER_INTEGRATION + ", " + ORDER_GROWTH + ")",
                insertApply(APPLY_OK, 2, RETURN_AMOUNT, COMPANY_NO),
                insertApply(APPLY_NOT_FINISHED, 1, RETURN_AMOUNT, COMPANY_NO),
                insertApply(APPLY_OVERAMOUNT, 2, "601.00", COMPANY_NO),
                insertApply(APPLY_NO_TRACKING, 2, RETURN_AMOUNT, null),
                insertApply(APPLY_ARB_NO_TRACKING, 2, RETURN_AMOUNT, null, "APPROVE"));
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update(
                "DELETE FROM oms_order_return_apply WHERE id IN (" + APPLY_OK + "," + APPLY_NOT_FINISHED + ","
                        + APPLY_OVERAMOUNT + "," + APPLY_NO_TRACKING + "," + APPLY_ARB_NO_TRACKING + ")",
                "DELETE FROM oms_order WHERE id = " + ORDER_ID,
                // 券夹具只在需要它的那条用例里铺，清场时一律删掉（不留残留给其他测试类读）
                "DELETE FROM sms_coupon_history WHERE coupon_id = " + COUPON_ID,
                "DELETE FROM sms_coupon WHERE id = " + COUPON_ID);
        assertThat(selectString("SELECT GROUP_CONCAT(id) FROM oms_order_return_apply WHERE id >= 980000"))
                .as("本类不得在 98 万段以上留退货申请残留").isNull();
        assertThat(selectString("SELECT GROUP_CONCAT(id) FROM oms_order WHERE id >= 980000"))
                .as("本类不得在 98 万段以上留订单残留").isNull();
    }

    /**
     * 前三条夹具都带上 {@link #COMPANY_NO}：这样「状态闸门 / 金额闸门」两条失败用例的归因才唯一 ——
     * 否则它们也会被单号闸门挡住，报出来的是「物流单号为空」，用例就变成测错对象了。
     * 单号闸门自己的用例用 {@link #APPLY_NO_TRACKING}（状态 2、单号留空）。
     */
    private static String insertApply(long id, int status, String returnAmount, String companyNo) {
        return insertApply(id, status, returnAmount, companyNo, null);
    }

    private static String insertApply(long id, int status, String returnAmount, String companyNo, String arbitrateResult) {
        return "INSERT INTO oms_order_return_apply (id, order_id, order_sn, create_time, member_username,"
                + " return_amount, status, product_name, product_count, reason, company_no, arbitrate_result)"
                + " VALUES (" + id + ", " + ORDER_ID + ", '" + ORDER_SN + "', NOW(), 'it-refund-member',"
                + " " + returnAmount + ", " + status + ", 'IT-refund-probe', 1, 'IT fixture', "
                + (companyNo == null ? "NULL" : "'" + companyNo + "'") + ", "
                + (arbitrateResult == null ? "NULL" : "'" + arbitrateResult + "'") + ")";
    }

    private static String selectString(String sql) {
        try (Connection c = MallMysqlContainer.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) {
            throw new IllegalStateException("回读失败: " + e.getMessage(), e);
        }
    }

    private static int refundStatus(long applyId) {
        return (int) MallMysqlContainer.scalarLong(
                "SELECT IFNULL(refund_status, -1) FROM oms_order_return_apply WHERE id = " + applyId);
    }

    @Test
    @DisplayName("⚪ 前置自证：IT profile 下容器里选中的是 local 桩，不是真通道（否则下面的读数全是假的）")
    void theStubIsTheChannelUnderTest() {
        assertThat(channel.name()).isEqualTo("local");
        assertThat(refundService).isNotNull();
    }

    /**
     * 主链路：执行 → 幂等号先落库 → 通道 → 回填成功态。
     * 断的是<b>形状</b>（单号规则 {@code RF{applyId}-1}、状态 1、金额回填）；
     * 「退款成功」在本类里只表示桩答应了，不代表真实通道已验证。
     */
    @Test
    @DisplayName("通道未验·主链路：执行退款 ⇒ refund_trade_no=RF{id}-1 且 refund_status 落 1，桩只被叫一次")
    void stubChannelExecutesRefundAndWritesBackTradeNoAndStatus() {
        int callsBefore = channel.refundCalls();

        RefundContext result = refundService.refund(APPLY_OK, "it-admin");

        assertThat(result.getRefundTradeNo()).as("幂等号规则 RF{applyId}-{retry}").isEqualTo("RF" + APPLY_OK + "-1");
        assertThat(result.getRefundStatus()).as("服务返回的上下文里状态已是 1").isEqualTo(1);
        assertThat(refundStatus(APPLY_OK)).as("🔴 库里真的回填了成功态").isEqualTo(1);
        assertThat(new java.math.BigDecimal(
                selectString("SELECT refund_amount FROM oms_order_return_apply WHERE id = " + APPLY_OK)))
                .as("实际发起金额按申请金额落库").isEqualByComparingTo(RETURN_AMOUNT);
        assertThat(channel.refundCalls() - callsBefore).as("一次执行只调通道一次").isEqualTo(1);
    }

    /**
     * 幂等短路：已退成功的单再调一次 ⇒ 直接返回上下文，一次都不许多调通道。
     * 这是运营重复点击退款时系统的真实行为（换号才会产生第二笔退款，见 {@code buildRefundTradeNo} 的注释）。
     */
    @Test
    @DisplayName("通道未验·幂等：已退成功的单再调一次 ⇒ 不再碰通道、号不换、状态仍是 1")
    void alreadyRefundedApplyDoesNotTouchTheChannelAgain() {
        refundService.refund(APPLY_OK, "it-admin");
        int callsAfterFirst = channel.refundCalls();

        RefundContext again = refundService.refund(APPLY_OK, "it-admin");

        assertThat(again.getRefundTradeNo()).isEqualTo("RF" + APPLY_OK + "-1");
        assertThat(channel.refundCalls()).as("🔴 第二次连通道都不该到（多调一次就是多退一次钱的机会）")
                .isEqualTo(callsAfterFirst);
        assertThat(refundStatus(APPLY_OK)).isEqualTo(1);
    }

    /**
     * 查单兜底：幂等号已在库、状态却退回 0 = 上一次崩在「请求已发出、响应未写回」的窗口。
     * 验证要点是<b>没有重发</b>：查到已退成功就只回填状态，通道调用计数与查单前相同。
     * 缺了这条，重发在真实通道上就是第二次退款请求（支付宝按 out_request_no 幂等去重，但我方也不应主动重发）。
     */
    @Test
    @DisplayName("通道未验·查单兜底：状态退回 0 时先问通道一句 ⇒ 回填 1 且一次都不重发")
    void unknownResultIsResolvedByQueryInsteadOfResending() {
        int callsBefore = channel.refundCalls();
        int queriesBefore = channel.queryCalls();
        refundService.refund(APPLY_OK, "it-admin");
        assertThat(channel.refundCalls()).as("前置：这一支自己先把号退出去过").isEqualTo(callsBefore + 1);
        // 模拟崩溃窗口：号留着，成功态丢掉
        MallMysqlContainer.update("UPDATE oms_order_return_apply SET refund_status = 0 WHERE id = " + APPLY_OK);
        assertThat(refundStatus(APPLY_OK)).as("前置：状态确实退回到「已发起」").isZero();

        RefundContext result = refundService.refund(APPLY_OK, "it-admin");

        assertThat(result.getRefundStatus()).as("查单说「已退成功」⇒ 直接回填").isEqualTo(1);
        assertThat(refundStatus(APPLY_OK)).as("🔴 库里回到 1").isEqualTo(1);
        assertThat(channel.queryCalls() - queriesBefore).as("查单被问了恰好一次").isEqualTo(1);
        assertThat(channel.refundCalls()).as("🔴 一次都没有重发（重发在真通道上就是第二笔退款请求）")
                .isEqualTo(callsBefore + 1);
    }

    @Test
    @DisplayName("资损门仍挡得住：申请状态是「退货中(1)」⇒ 抛「尚未处理完成」，且不落号不调通道")
    void approvalNotFinishedIsStillRejected() {
        int callsBefore = channel.refundCalls();

        assertThatThrownBy(() -> refundService.refund(APPLY_NOT_FINISHED, "it-admin"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("尚未处理完成");

        assertThat(selectString("SELECT refund_trade_no FROM oms_order_return_apply WHERE id = " + APPLY_NOT_FINISHED))
                .as("🔴 被挡住的一方不能先把幂等号占上").isNull();
        assertThat(refundStatus(APPLY_NOT_FINISHED)).as("没写过状态").isEqualTo(-1);
        assertThat(channel.refundCalls()).as("也没调过通道").isEqualTo(callsBefore);
    }

    @Test
    @DisplayName("资损门仍挡得住：退款金额 601.00 > 订单实付 600.00 ⇒ 抛「超过实付」，不落号")
    void overAmountIsStillRejected() {
        int callsBefore = channel.refundCalls();

        assertThatThrownBy(() -> refundService.refund(APPLY_OVERAMOUNT, "it-admin"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("超过订单实付");

        assertThat(selectString("SELECT refund_trade_no FROM oms_order_return_apply WHERE id = " + APPLY_OVERAMOUNT))
                .isNull();
        assertThat(channel.refundCalls() - callsBefore).as("金额门在通道之前").isZero();
    }

    /**
     * 单号闸门的验证，也是唯一能证明 {@code selectRefundContext} 真把
     * {@code company_no} 读进上下文的一条 —— 单元测试里的 DAO 是手写桩，暴露不出列映射缺了哪列。
     *
     * <p>夹具 {@link #APPLY_NO_TRACKING} 状态已经是 2（已完成）、金额也合法，唯一缺的就是单号：
     * ⇒ 必须抛「物流单号为空」，且<b>不落幂等号、不调通道</b>（落了号，下次重试会被误读成「正在处理中」）。
     * 正向对照是 {@code stubChannelExecutesRefundAndWritesBackTradeNoAndStatus}：夹具只差这一列，它能通过。
     */
    @Test
    @DisplayName("T-48①：状态已完成但退货物流单号为空 ⇒ 抛「物流单号为空」，不落号不调通道")
    void missingTrackingNumberIsRejectedEvenWhenApprovalFinished() {
        int callsBefore = channel.refundCalls();
        assertThat(selectString("SELECT company_no FROM oms_order_return_apply WHERE id = " + APPLY_NO_TRACKING))
                .as("前置：夹具这一列确实是 NULL").isNull();

        assertThatThrownBy(() -> refundService.refund(APPLY_NO_TRACKING, "it-admin"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("物流单号为空");

        assertThat(selectString("SELECT refund_trade_no FROM oms_order_return_apply WHERE id = " + APPLY_NO_TRACKING))
                .as("🔴 被单号门挡住的一方不能先把幂等号占上").isNull();
        assertThat(refundStatus(APPLY_NO_TRACKING)).as("没写过状态").isEqualTo(-1);
        assertThat(channel.refundCalls()).as("也没调过通道").isEqualTo(callsBefore);
    }

    /**
     * 平台仲裁通过（{@code arbitrate_result='APPROVE'}）的退款不要求寄回单号：
     * 商家在"待处理"就拒绝了申请，会员没有"退货中"这一步可填单号，平台裁决通过后必须能出钱。
     * 反向对照：同样无单号、但仲裁标记为空的 {@link #APPLY_NO_TRACKING} 仍被单号闸门挡住。
     */
    @Test
    @DisplayName("平台仲裁通过：无退货物流单号也允许退款（APPROVE 标记），且仍只调一次通道")
    void platformArbitratedApproveRefundsWithoutTrackingNumber() {
        assertThat(selectString("SELECT company_no FROM oms_order_return_apply WHERE id = " + APPLY_ARB_NO_TRACKING))
                .as("前置：夹具这一列确实是 NULL").isNull();
        int callsBefore = channel.refundCalls();

        RefundContext result = refundService.refund(APPLY_ARB_NO_TRACKING, "platform-arbitrate");

        assertThat(result.getRefundStatus()).as("返回上下文已是成功态").isEqualTo(1);
        assertThat(refundStatus(APPLY_ARB_NO_TRACKING)).as("库里回填成功态").isEqualTo(1);
        assertThat(channel.refundCalls() - callsBefore).as("一次执行只调通道一次").isEqualTo(1);
    }

    /**
     * 退款对优惠券的影响：退款成功 ⇒ 券按 {@code order_id} 精确退还 ——
     * {@code sms_coupon_history.use_status} 回 0、{@code order_id}/{@code order_sn} 清空；
     * 券模板的 {@code use_count} 不动（它代表发放量，不随单次退款回退）。
     *
     * <p>断言分两半，缺任何一半这条都测不到东西：① 前置先证<b>券真的被这张单占用</b>
     * （否则「券状态变了」可能只是夹具没铺对或铺在了别的单上）；② 退款自己的两列必须<b>真的变了</b>
     * （{@code refund_status} NULL→1、幂等号回填）——它排除的是「这一轮退款压根没执行」那个混淆，
     * 不做这层对照，看券的状态变化什么也证明不了。
     */
    /**
     * 实现约束：券回退的条件必须带 {@code order_id}。同一会员可能有多张订单使用同一券模板的券，
     * 若按（会员, 券模板, 已使用）这类宽条件匹配，会误清其他订单的使用记录；
     * 另外同一申请的二次退款不得把券再退一次（幂等由下一条用例单独验证）。
     */
    @Test
    @DisplayName("批176 判据①：退款跑到成功 ⇒ **券按 order_id 精确退还**（use_status 回 0、order_id/order_sn 清空；⛔ use_count 不动）（use_status 仍 1、order_id/order_sn 仍挂这张单），而退款自己那两列确实变了")
    void successfulRefundReturnsTheUsedCouponExactlyByOrderId() {
        MallMysqlContainer.update(
                "INSERT INTO sms_coupon (id, type, name, platform, count, amount, per_limit, min_point,"
                        + " start_time, end_time, use_type, note, publish_count, use_count, receive_count, enable_time)"
                        + " VALUES (" + COUPON_ID + ", 0, 'IT-B168 满减券', 0, 10, 10.00, 1, 0,"
                        + " NOW() - INTERVAL 30 DAY, NOW() + INTERVAL 30 DAY, 0, 'it-b168', 10, 1, 1, NOW())",
                "INSERT INTO sms_coupon_history (coupon_id, member_id, coupon_code, member_nickname, get_type,"
                        + " create_time, use_status, order_id, order_sn)"
                        + " VALUES (" + COUPON_ID + ", 7, 'ITB168-1', 'it-refund-member', 1, NOW(), 1,"
                        + " " + ORDER_ID + ", '" + ORDER_SN + "')",
                "UPDATE oms_order SET coupon_id = " + COUPON_ID + " WHERE id = " + ORDER_ID);

        // 防止断言恒真的前置：券确实正被本单占用（use_status=1 且 order_id 指向这张单）
        assertThat(MallMysqlContainer.scalarLong("SELECT COUNT(*) FROM sms_coupon_history"
                + " WHERE coupon_id = " + COUPON_ID + " AND use_status = 1 AND order_id = " + ORDER_ID))
                .as("前置：这张券必须正处于「被本单占用」的状态").isEqualTo(1L);
        long useCountBefore = MallMysqlContainer.scalarLong(
                "SELECT use_count FROM sms_coupon WHERE id = " + COUPON_ID);

        refundService.refund(APPLY_OK, "it-admin");

        // 正向对照：这一轮退款确实走到了成功回填（否则后面关于券的断言无法归因到退款本身）
        assertThat(refundStatus(APPLY_OK)).as("阳性对照：refund_status 从 NULL 走到 1").isEqualTo(1);
        assertThat(selectString("SELECT refund_trade_no FROM oms_order_return_apply WHERE id = " + APPLY_OK))
                .as("阳性对照：幂等号真的落库了").isEqualTo("RF" + APPLY_OK + "-1");

        // 期望行为：退款成功 ⇒ 券回未使用态、按 order_id 精确回退
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT use_status FROM sms_coupon_history WHERE coupon_id = " + COUPON_ID))
                .as("裁决：退款完成后券必须回到「未使用」").isZero();
        assertThat(selectString("SELECT CAST(order_id AS CHAR) FROM sms_coupon_history WHERE coupon_id = " + COUPON_ID))
                .as("清掉占用订单（与取消/超时那一支同口径）").isNull();
        assertThat(selectString("SELECT order_sn FROM sms_coupon_history WHERE coupon_id = " + COUPON_ID))
                .as("order_sn 同样清空").isNull();
        assertThat(MallMysqlContainer.scalarLong("SELECT use_count FROM sms_coupon WHERE id = " + COUPON_ID))
                .as("券模板的 use_count 不动（它代表发放量，不随单次退款回退 —— 与取消那支同口径）")
                .isEqualTo(useCountBefore);
    }

    /**
     * 幂等：同一张申请再退一次 ⇒ 券不会被「退第二次」。
     *
     * <p>这条锁定的是「退券写在成功回填之后」这个顺序：第二次调用在 {@code refundStatus == REFUND_SUCCESS}
     * 处短路返回，连 {@code markRefunded} 都不进 ⇒ 券状态逐字不变（而不是「又清一遍」或抛异常）。
     * 反过来说，若有人把退券挪到那条短路之前，本用例会失败 —— 那是资损级顺序错误（券被重复释放给同一单）。
     */
    @Test
    @DisplayName("批176 判据②：同一申请二次退款 ⇒ 券状态逐字不变（退券排在成功短路之后，⛔ 不会退第二次）")
    void secondRefundCallDoesNotReturnTheCouponTwice() {
        MallMysqlContainer.update(
                "INSERT INTO sms_coupon (id, type, name, platform, count, amount, per_limit, min_point,"
                        + " start_time, end_time, use_type, note, publish_count, use_count, receive_count, enable_time)"
                        + " VALUES (" + COUPON_ID + ", 0, 'IT-B176 满减券', 0, 10, 10.00, 1, 0,"
                        + " NOW() - INTERVAL 30 DAY, NOW() + INTERVAL 30 DAY, 0, 'it-b176', 10, 1, 1, NOW())",
                "INSERT INTO sms_coupon_history (coupon_id, member_id, coupon_code, member_nickname, get_type,"
                        + " create_time, use_status, order_id, order_sn)"
                        + " VALUES (" + COUPON_ID + ", 7, 'ITB176-1', 'it-refund-member', 1, NOW(), 1,"
                        + " " + ORDER_ID + ", '" + ORDER_SN + "')",
                "UPDATE oms_order SET coupon_id = " + COUPON_ID + " WHERE id = " + ORDER_ID);

        refundService.refund(APPLY_OK, "it-admin");
        long afterFirst = MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM sms_coupon_history WHERE coupon_id = " + COUPON_ID + " AND use_status = 0");
        assertThat(afterFirst).as("前置：第一次退款就该把券退回未使用").isEqualTo(1L);

        // 第二次：走的是「已退成功 ⇒ 直接返回上下文」那条短路
        refundService.refund(APPLY_OK, "it-admin");

        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM sms_coupon_history WHERE coupon_id = " + COUPON_ID + " AND use_status = 0"))
                .as("第二次不得再改动（条件更新此时应影响 0 行）").isEqualTo(1L);
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM sms_coupon_history WHERE coupon_id = " + COUPON_ID + " AND use_status = 1"))
                .as("也不许被「再退一次」弄成已使用").isZero();
    }

    /**
     * 真库回读：退款成功 ⇒ 本单当初入账的积分/成长值按「退款额 / 实付额」比例冲回。
     *
     * <p>本夹具 {@code RETURN_AMOUNT=591.05} / {@code PAY_AMOUNT=600.00} ⇒ 比例 = 591.05/600 = 0.985083…；
     * 订单 {@code integration=100} / {@code growth=50} ⇒ 期望冲 100×0.985083…=98.5083→**99**（HALF_UP）、
     * 50×0.985083…=49.254→**49**。
     *
     * <p>断言取<b>前后差值</b>，不断言会员那行的绝对值 —— {@code ums_member} 是共享数据，绝对值不受本类控制。
     * 正向对照：先断 {@code refundStatus(APPLY_OK)==1}（这一笔真的退成功了），否则「积分没变」分不清是闸门挡了还是代码没执行。
     */
    @Test
    @DisplayName("D95：退款成功把积分/成长值按比例冲回（真库前后差值）")
    void refundSuccessReversesPointsProportionallyInTheRealDb() {
        long beforeIntegration = memberScalar("integration");
        long beforeGrowth = memberScalar("growth");

        refundService.refund(APPLY_OK, "it-admin");

        assertThat(refundStatus(APPLY_OK)).as("阳性对照：这一发必须真的退成功").isEqualTo(1);
        assertThat(memberScalar("integration") - beforeIntegration)
                .as("积分按 100×591.05/600 冲回").isEqualTo(-99L);
        assertThat(memberScalar("growth") - beforeGrowth)
                .as("成长值按 50×591.05/600 冲回").isEqualTo(-49L);
    }

    private static long memberScalar(String column) {
        return MallMysqlContainer.scalarLong(
                "SELECT IFNULL(" + column + ",0) FROM ums_member WHERE id = 7");
    }
}
