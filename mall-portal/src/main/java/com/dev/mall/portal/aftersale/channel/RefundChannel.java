package com.dev.mall.portal.aftersale.channel;

import com.dev.mall.portal.aftersale.dto.RefundContext;

/**
 * 退款<strong>通道</strong>的抽象接口：把“这笔钱怎么退出去”与“这笔钱该不该退”分开。
 *
 * <p>服务侧（{@code AlipayRefundServiceImpl}）持有与通道无关的部分：状态校验、金额上限、
 * 幂等号先写库再调通道、抢到幂等号才算真正进入通道、结果回写；本接口只声明随通道种类变化的部分：
 * 怎么检查通道是否可用、怎么发起一次退款、以及崩在“请求已发出、结果未写回”窗口后怎么把结果查回来。
 *
 * <p>引入这层抽象的原因：真实支付宝通道需要三项凭据（appId/应用私钥/公钥），凭据未配置前整条退款链路无法真实执行。
 * 有了抽象即可接入 {@code local} 桩实现，把“执行→回填→查单”的流程形状跑通；
 * 但桩的结果只能证明我方代码逻辑正确，不代表真实通道退款成功，相关结论仍需在真实通道上验证。
 *
 * <p>选用哪个实现由配置键 {@code mall.refund.channel} 决定（两个实现互斥，见各自的 {@code @ConditionalOnProperty}）。
 */
public interface RefundChannel {

    /** 通道名，用于日志与结果标注：{@code alipay} / {@code local}。 */
    String name();

    /**
     * 检查通道当前是否可用；不可用时直接抛异常，不要返回 false。
     *
     * <p>该方法在服务流程中排在所有业务校验<strong>之前</strong>：通道未配置时先报环境问题，
     * 避免把“没配密钥”误报成“申请单没审批完”（调用顺序由 {@code RefundStatusGateTest.switchIsCheckedBeforeStatus} 固定）。
     */
    void ensureUsable();

    /**
     * 发一次退款。
     *
     * @return true = 通道确认这笔已退成功；false = 通道明确说没退成
     * @throws RuntimeException 结果未知（网络/SDK 异常），由调用方按失败写入数据库，并保留同一枚幂等号以便重发
     */
    boolean refund(RefundContext context);

    /**
     * 查单兜底：只在「幂等号已落库、状态还停在已发起(0)」时被调用 —— 那正是进程崩在「请求已发出、响应未写回」的形状。
     *
     * @return {@code TRUE} 通道确认已退成功；{@code FALSE} 通道明确说没退成；{@code null} 通道也说不清
     *         （没有这笔记录、或该通道不提供退款查询），调用方保持原状态，等待下一次重发
     */
    Boolean queryRefunded(RefundContext context);
}
