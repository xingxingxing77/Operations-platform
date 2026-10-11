package com.dev.mall.portal;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.portal.dao.PortalPaymentDao;
import com.dev.mall.portal.domain.RefundContext;
import com.dev.mall.portal.service.impl.AlipayRefundServiceImpl;
import com.dev.mall.portal.service.refund.AlipayRefundChannel;
import com.dev.mall.portal.service.refund.RefundChannel;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 退款**状态门**的判据（缺陷来源 T-45）。
 *
 * <p>建表注释 {@code document/sql/mall.sql:760} 是权威口径：
 * {@code status} 0-&gt;待处理；1-&gt;退货中；2-&gt;已完成；3-&gt;已拒绝。
 * 原实现把"已完成"写成 1，等于货还没收到就能把钱退出去 —— 常量名和注释跟着一起标错。
 * 这组用例就是把"必须是 2"钉死，防止再被改回去。
 *
 * <p>不需要任何中间件：DAO 用手写桩。批14 抽出 {@link RefundChannel} 接缝之后，"没走到通道"的证据
 * 从原来的「alipayClient 没注入所以会 NPE」换成更直接的：<b>桩自己记被叫了几次</b>。
 */
class RefundStatusGateTest {

    /** 只返回预设上下文、并记录有没有被写库的桩 */
    private static final class StubDao implements PortalPaymentDao {
        private final RefundContext context;
        private int bindings;
        private int statusUpdates;

        StubDao(RefundContext context) {
            this.context = context;
        }

        @Override
        public int markPaidByOrderSn(String orderSn, Integer payType) {
            return 0;
        }

        @Override
        public int markPaidById(Long orderId, Integer payType) {
            return 0;
        }

        @Override
        public int bindRefundTrade(Long applyId, String refundTradeNo, BigDecimal refundAmount) {
            bindings++;
            return 1;
        }

        @Override
        public int updateRefundStatus(Long applyId, Integer refundStatus) {
            statusUpdates++;
            return 1;
        }

        @Override
        public int markRefundSuccessOnce(Long applyId) {
            statusUpdates++;
            return 1;
        }

        @Override
        public RefundContext selectRefundContext(Long applyId) {
            return context;
        }
    }

    /** 记录「到没到通道」的通道桩：本类的判据全靠它的计数，被叫一次就是真的走了一次 */
    private static final class RecordingChannel implements RefundChannel {
        private final List<String> called = new ArrayList<>();

        @Override
        public String name() {
            return "recording";
        }

        @Override
        public void ensureUsable() {
            called.add("usable");
        }

        @Override
        public boolean refund(RefundContext context) {
            called.add("refund:" + context.getRefundTradeNo());
            return true;
        }

        @Override
        public Boolean queryRefunded(RefundContext context) {
            called.add("query:" + context.getRefundTradeNo());
            return null;
        }

        private int refundCalls() {
            return (int) called.stream().filter(c -> c.startsWith("refund:")).count();
        }
    }

    private static AlipayRefundServiceImpl service(PortalPaymentDao dao, RefundChannel channel) {
        AlipayRefundServiceImpl svc = new AlipayRefundServiceImpl();
        ReflectionTestUtils.setField(svc, "paymentDao", dao);
        ReflectionTestUtils.setField(svc, "refundChannel", channel);
        return svc;
    }

    private static RefundContext ctx(int applyStatus, Integer refundStatus) {
        RefundContext c = new RefundContext();
        c.setApplyId(4L);
        c.setApplyStatus(applyStatus);
        c.setRefundStatus(refundStatus);
        c.setReturnAmount(new BigDecimal("10.00"));
        c.setOrderPayAmount(new BigDecimal("20.00"));
        return c;
    }

    @Test
    void status1IsRefundInProgressNotFinished() {
        // 1 = 退货中（货还没收到）⇒ 必须挡，且挡在落幂等键之前
        StubDao dao = new StubDao(ctx(1, null));
        RecordingChannel channel = new RecordingChannel();

        ApiException e = assertThrows(ApiException.class, () -> service(dao, channel).refund(4L, "test"));
        assertTrue(e.getMessage().contains("尚未处理完成"), e.getMessage());
        assertEquals(0, dao.bindings, "被状态门挡住时不该已经落退款单号");
        assertEquals(0, channel.refundCalls(), "🔴 被状态门挡住的一方一次都不许调通道");
    }

    @Test
    void status2PassesTheGate() {
        // 阳性对照：已完成(2) 的申请能通过状态门。
        // 这里让它再命中"已退成功"的短路，直接返回上下文 —— 既证明门过了，又不会去碰通道
        RefundContext finished = ctx(2, 1);
        StubDao dao = new StubDao(finished);
        RecordingChannel channel = new RecordingChannel();

        assertSame(finished, service(dao, channel).refund(4L, "test"));
        assertEquals(0, dao.bindings, "短路返回时不该重新落号");
        assertEquals(0, channel.refundCalls(), "已退成功走幂等短路，不得再调通道");
    }

    @Test
    void switchIsCheckedBeforeStatus() {
        // 顺序不能反：通道没开时先报"通道未开启"，否则会把环境问题说成业务问题。
        // 🔴 用的是**真的** AlipayRefundChannel（总开关 false），所以这条钉住的不是桩的措辞，
        // 而是「那句 alipay.refund.enabled 的读法还在生产代码里」+「它排在状态门之前」两件事
        AlipayRefundChannel alipay = new AlipayRefundChannel();
        ReflectionTestUtils.setField(alipay, "refundEnabled", false);
        StubDao dao = new StubDao(ctx(1, null));

        ApiException e = assertThrows(ApiException.class, () -> service(dao, alipay).refund(4L, "test"));
        assertTrue(e.getMessage().contains("alipay.refund.enabled"), e.getMessage());
        assertEquals(0, dao.bindings, "通道没开时连状态都不该去读、更不该落号");
    }

    /**
     * 批297（A5）· 通道就绪守卫的**钱的影响面**：开关被置 true、四格凭据还是空的 ⇒
     * 必须挡在 {@code bindRefundTrade} 之前，一次都不许占幂等号。
     *
     * <p>为什么这条不是把上面两条再抄一遍：上面钉的是「开关没开」，本类新那格钉的是「开关开了但凭据没齐」——
     * 半配状态恰恰是凭据到位那一刻最先撞到的形状（改了一格、漏了一格）。真通道在 dev/IT 都被
     * {@code mall.refund.channel=local} 换掉 ⇒ 这条只能拿真 {@code AlipayRefundChannel} 直接量，
     * 🔴 读数仍是「通道未验」，它证明的是我方那道守卫的位置，不是支付宝那边收下了这笔。
     */
    @Test
    void enabledSwitchWithoutCredentialsBindsNothing() {
        AlipayRefundChannel alipay = new AlipayRefundChannel();
        ReflectionTestUtils.setField(alipay, "refundEnabled", true);
        ReflectionTestUtils.setField(alipay, "alipayConfig", new com.dev.mall.portal.config.AlipayConfig());
        // 状态 2 已完成 + 单号已填 + 金额合法：三道门全过，只剩凭据这一格
        RefundContext c = ctx(2, null);
        c.setCompanyNo("SF1234567890");
        StubDao dao = new StubDao(c);

        ApiException e = assertThrows(ApiException.class, () -> service(dao, alipay).refund(4L, "test"));
        assertTrue(e.getMessage().contains("凭据"), e.getMessage());
        assertEquals(0, dao.bindings, "🔴 缺凭据的一方不许把 RF4-1 占上（占了之后重发会被读成「正在处理中」）");
        assertEquals(0, dao.statusUpdates, "凭据没齐更不许写退款状态");
    }

    // ---------------- T-48①：退款前「退货物流单号非空」这道门 ----------------
    // 三条一起才成网：① 挡得住（空/空白串）② 阳性对照（有单号能一路走到通道）③ 顺序（不许挡在幂等短路前面）。

    @Test
    void emptyTrackingNumberIsRejectedBeforeBindingIdempotencyKey() {
        // null 与空白串两半都要挡：只判 null 的实现会放过"填了一串空格"
        for (String blank : new String[]{null, "   "}) {
            RefundContext c = ctx(2, null);
            c.setCompanyNo(blank);
            StubDao dao = new StubDao(c);
            RecordingChannel channel = new RecordingChannel();

            ApiException e = assertThrows(ApiException.class, () -> service(dao, channel).refund(4L, "test"),
                    "单号为 " + (blank == null ? "null" : "空白串") + " 时必须挡");
            assertTrue(e.getMessage().contains("物流单号"), e.getMessage());
            assertEquals(0, dao.bindings, "被单号门挡住时不该已经落退款单号（否则下次重发会被读成「正在处理中」）");
            assertEquals(0, channel.refundCalls(), "🔴 被单号门挡住的一方一次都不许调通道");
        }
    }

    @Test
    void trackingNumberPresentReachesTheChannel() {
        // 阳性对照：填了单号 ⇒ 落号恰好 1 次、通道恰好被叫 1 次。
        // 缺这一半，上面那条"被挡"可能只是整条链路本来就坏
        RefundContext c = ctx(2, null);
        c.setCompanyNo("SF1234567890");
        StubDao dao = new StubDao(c);
        RecordingChannel channel = new RecordingChannel();

        service(dao, channel).refund(4L, "test");

        assertEquals(1, dao.bindings, "有单号时必须落到幂等键");
        assertEquals(1, channel.refundCalls(), "有单号时通道必须被调一次");
    }

    @Test
    void alreadyRefundedShortCircuitIsNotBlockedByTrackingGate() {
        // 顺序：单号门排在"已退成功"短路之后 ⇒ 已退成功的申请再查一次不能被这道门打死。
        // 后来人把 if 挪到 refund() 第一行，这条就红
        RefundContext refunded = ctx(2, 1);
        refunded.setCompanyNo(null);
        StubDao dao = new StubDao(refunded);
        RecordingChannel channel = new RecordingChannel();

        assertSame(refunded, service(dao, channel).refund(4L, "test"));
        assertEquals(0, dao.bindings, "短路返回时不该重新落号");
        assertEquals(0, channel.refundCalls(), "已退成功走幂等短路，不得再调通道");
    }
}
