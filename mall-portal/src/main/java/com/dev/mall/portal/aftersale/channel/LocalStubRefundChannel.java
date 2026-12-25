package com.dev.mall.portal.aftersale.channel;

import com.dev.mall.portal.aftersale.dto.RefundContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本地退款桩：在没有支付宝凭据的情况下，把「执行退款 → 回填 → 查单」这条链路完整跑通。
 * 真通道在凭据配置好之前会在 {@code ensureUsable()} 处直接失败，业务联调需要一个不依赖凭据的替身。
 *
 * <p>它不动任何真钱：没有网络调用、没有签名、没有渠道流水号，成功是它自己答应的。
 * 因此每次退款都打一条 {@code warn} 并计入 {@link #refundCalls()}，
 * 经此通道得到的结果一律视为「通道未验」，不得当作真实退款成功来对待。
 *
 * <p>只在 {@code mall.refund.channel=local} 时装配（仅 {@code application-dev.yml} 会这么配），
 * 与 {@link AlipayRefundChannel} 互斥，生产 profile 拿不到这个 bean。
 *
 * <p>{@link #queryRefunded} 的记忆是进程内的（一个 {@code refundTradeNo} 集合）：
 * 它模拟「通道已收下退款、我方却崩在写回之前」的窗口，让查单兜底分支有可断言的形状。
 * 重启即失忆，这是桩的固有属性，不能当作对账能力。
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
        // 桩不依赖任何外部凭据，永远可用，因此能替真通道把链路先跑通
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

    /** 退款执行次数的只读计数：用于区分「查单命中所以没有重发退款」与「又执行了一次退款」。 */
    public int refundCalls() {
        return refundCalls;
    }

    public int queryCalls() {
        return queryCalls;
    }
}
