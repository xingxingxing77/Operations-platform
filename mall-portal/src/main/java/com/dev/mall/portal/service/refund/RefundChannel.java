package com.dev.mall.portal.service.refund;

import com.dev.mall.portal.domain.RefundContext;

/**
 * 退款**通道**接缝：把「这笔钱怎么退出去」与「这笔钱该不该退」分开。
 *
 * <p>服务侧（{@code AlipayRefundServiceImpl}）拥有的是不变的那半：状态门、金额上限、幂等号先落库再调通道、
 * 抢到号才算走到通道、结果回写；本接口拥有的是随通道种类变的那半：怎么问一句「你开着吗」、怎么发一次退款、
 * 以及崩在「已发出未写回」窗口后怎么查回来。
 *
 * <p>为什么要有这层：真支付宝通道需要三样凭据（appId/应用私钥/公钥），凭据没到位前整条退款链路一行都跑不了
 * ⇒ 业务侧只能靠失败路径与单测覆盖（{@code docs/api/payment-refund.md} 的「未验」那几行）。
 * 有了接缝就能换上一个 {@code local} 桩把「执行→回填→查单」跑通看形状，
 * 🔴 而桩的读数一律是「**通道未验**」——它证明的是我方代码，不是「退款成功」。
 *
 * <p>选哪个实现由 {@code mall.refund.channel} 决定（两枚实现互斥，见各自的 {@code @ConditionalOnProperty}）。
 */
public interface RefundChannel {

    /** 进日志用：{@code alipay} / {@code local}。读数标注「通道未验」就看这个值 */
    String name();

    /**
     * 通道当前可用吗？不可用**直接抛**，不要返回 false。
     *
     * <p>🔴 这一步在服务里排在所有业务校验**之前**：通道没配时先报「环境问题」，
     * 否则会把「没配密钥」说成「申请单没审批完」（钉住这条顺序的判据是 {@code RefundStatusGateTest.switchIsCheckedBeforeStatus}）。
     */
    void ensureUsable();

    /**
     * 发一次退款。
     *
     * @return true = 通道确认这笔已退成功；false = 通道明确说没退成
     * @throws RuntimeException 结果未知（网络/SDK 异常），由调用方按「失败」落库并留同一枚幂等号重发
     */
    boolean refund(RefundContext context);

    /**
     * 查单兜底：只在「幂等号已落库、状态还停在已发起(0)」时被调用 —— 那正是进程崩在「请求已发出、响应未写回」的形状。
     *
     * @return {@code TRUE} 通道确认已退成功；{@code FALSE} 通道明确说没退成；{@code null} 通道也说不清
     *         （没有这笔记录、或该通道不提供退款查询）⇒ 调用方保持原状，等下一次重发
     */
    Boolean queryRefunded(RefundContext context);
}
