package com.dev.mall.admin.merchant.settlement.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地打款模拟桩：在没有真实打款通道凭据时把「申请→审核→打款」链条跑通。
 *
 * <p>不动任何真钱，只在内存里记下“已打款”的单号并返回成功；每次打款都打 warn 标「通道未验」。
 * 只在 {@code mall.settlement.payout.channel=local} 时装配（dev/IT），与真实通道适配器互斥。
 */
@Component
@ConditionalOnProperty(name = "mall.settlement.payout.channel", havingValue = "local")
public class LocalStubPayoutChannel implements PayoutChannel {

    private static final Logger LOGGER = LoggerFactory.getLogger(LocalStubPayoutChannel.class);

    private final Set<String> paid = ConcurrentHashMap.newKeySet();
    private final AtomicInteger payoutCalls = new AtomicInteger();

    @Override
    public String name() {
        return "local";
    }

    @Override
    public void ensureUsable() {
        // 桩不依赖外部凭据，始终可用
    }

    @Override
    public boolean payout(PayoutContext context) {
        payoutCalls.incrementAndGet();
        paid.add(context.getPayoutTradeNo());
        LOGGER.warn("【通道未验】local 打款桩生效：没有真的钱出去 withdrawalId:{} withdrawalNo:{} tradeNo:{} 金额:{}",
                context.getWithdrawalId(), context.getWithdrawalNo(), context.getPayoutTradeNo(), context.getAmount());
        return true;
    }

    /** 桩累计打款调用次数（用于测试验证幂等只调一次）。 */
    public int payoutCalls() {
        return payoutCalls.get();
    }

    public boolean hasPaid(String payoutTradeNo) {
        return payoutTradeNo != null && paid.contains(payoutTradeNo);
    }
}
