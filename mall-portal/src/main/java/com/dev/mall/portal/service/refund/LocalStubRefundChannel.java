package com.dev.mall.portal.service.refund;

import com.dev.mall.portal.domain.RefundContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本地退款桩 —— 存在的理由只有一个：<b>在没有支付宝三样凭据的情况下，把「执行→回填→查单」这条链路跑到能看形状</b>。
 * 用户 09-22 拍板 #3 的原话是「先跑通业务」，而真通道那半边在凭据到位前只能停在 {@code Asserts.fail}。
 *
 * <p>🔴 它**不动任何钱**：没有网络、没有签名、没有渠道流水号，成功是它自己答应的。
 * 所以每次退款都打一条 {@code warn} 并把它计入 {@link #refundCalls()}，
 * 读数一律要标「**通道未验**」——不许写成「退款成功已实测」（这条禁令来自队列 09-21 拍板表 B1 那行）。
 *
 * <p>只在 {@code mall.refund.channel=local} 时存在（仅 {@code application-dev.yml} 会这么配），
 * 与 {@link AlipayRefundChannel} 互斥 ⇒ 生产 profile 拿不到这枚 bean。
 *
 * <p>{@link #queryRefunded} 的"记忆"是**进程内**的（一个 {@code refundTradeNo} 集合）：
 * 它模拟的是「通道那边其实收下了、只是我方崩在写回之前」这个窗口，好让查单兜底那条分支有可断言的形状。
 * ⚪ 重启即失忆，这是桩的固有属性，不要把它当对账能力。
 */
@Component
@ConditionalOnProperty(name = "mall.refund.channel", havingValue = "local")
public class LocalStubRefundChannel implements RefundChannel {
    private static final Logger LOGGER = LoggerFactory.getLogger(LocalStubRefundChannel.class);

    private final Map<String, Boolean> settled = new ConcurrentHashMap<>();
    private volatile int refundCalls;
    private volatile int queryCalls;

    @Override
    public String name() {
        return "local";
    }

    @Override
    public void ensureUsable() {
        // 桩永远可用：这正是要它替真通道跑通链路的原因（三样凭据先不配）
    }

    @Override
    public boolean refund(RefundContext context) {
        refundCalls++;
        settled.put(context.getRefundTradeNo(), Boolean.TRUE);
        LOGGER.warn("【通道未验】local 退款桩生效：没有真的钱出去 applyId:{} orderSn:{} refundTradeNo:{} 金额:{}",
                context.getApplyId(), context.getOrderSn(), context.getRefundTradeNo(), context.getRefundAmount());
        return true;
    }

    @Override
    public Boolean queryRefunded(RefundContext context) {
        queryCalls++;
        String tradeNo = context.getRefundTradeNo();
        if (tradeNo == null || !settled.containsKey(tradeNo)) {
            LOGGER.warn("【通道未验】local 桩查单：这笔号它从没收过，按「说不清」处理 refundTradeNo:{}", tradeNo);
            return null;
        }
        return settled.get(tradeNo);
    }

    /** 给判据用的只读计数：区分「查单命中所以没重发」与「又发了一次」 */
    public int refundCalls() {
        return refundCalls;
    }

    public int queryCalls() {
        return queryCalls;
    }
}
