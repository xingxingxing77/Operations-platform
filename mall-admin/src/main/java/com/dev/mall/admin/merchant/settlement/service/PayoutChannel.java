package com.dev.mall.admin.merchant.settlement.service;

/**
 * 提现打款通道抽象（B-MT9-3）：把“这笔钱怎么打给商家”与“提现单状态流转/扣冻结”分开。
 *
 * <p>真支付宝转账适配器本项不写（凭据按规矩不配）；只提供 {@code local} 本地模拟桩供 dev/IT 跑通形状，
 * 读数一律标「通道未验」。线下打款登记不经过本接口（平台财务线下转账后登记凭证）。
 */
public interface PayoutChannel {

    /** 通道名：{@code local}。 */
    String name();

    /** 检查通道可用性；不可用直接抛异常。 */
    void ensureUsable();

    /** 发起一次打款：true=成功；false=通道明确失败；抛异常=结果未知（调用方保持待打款并记 last_error）。 */
    boolean payout(PayoutContext context);
}
