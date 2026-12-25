package com.dev.mall.portal.payment.channel;

import java.math.BigDecimal;

/**
 * 支付查单<strong>通道</strong>的抽象接口：把「怎么向外部渠道问一笔支付」与「结果怎么判读」分开
 * （形制照退款侧 {@code RefundChannel}，P4-3）。
 *
 * <p>引入原因：现代码里查单没有通道层——{@code AlipayServiceImpl.query} 直连 SDK 且带
 * 「查单成功即落地支付」副作用，MallOps 对账口只能硬绑 local 桩。本接口只声明随通道种类变化的部分；
 * 服务侧（{@code InternalOpsPayQueryController}）持有通道无关的部分：订单定位、身份校验、失败关闭。
 *
 * <p>三个实现互斥，选用哪个由配置键 {@code mall.ops.pay-query.channel} 决定：
 * {@code local}（桩）/ {@code alipay}（真通道）/ {@code replay}（录制回放）。配置缺省 = 无通道，
 * 查单口整体 409 失败关闭——这不是缺陷，是不猜的口径。
 *
 * <p><b>档位语义（诚实标注，⛔ 运行时自动判绿）</b>：{@code 桩}=本地事实源不是通道；
 * {@code 未验}=代码面完整但真实通道从未跑通（本环境刻意不配支付宝凭据）；{@code 回放}=回放录制件非实时事实；
 * 真通道人工验证通过后才把档位翻 {@code 已验}（改常量 + 证据落 docs，不发自动检测）。
 */
public interface PayQueryChannel {

    /** 通道侧事实（出参）。{@code amount} 用 BigDecimal 禁浮点比较；null 表示通道没给这个值。 */
    record Fact(String tradeStatus, BigDecimal amount) {
    }

    /** 通道名（落响应 channel 字段，mall-ai 证据面透传它）：{@code local_stub} / {@code alipay} / {@code replay}。 */
    String name();

    /** 档位标注：{@code 桩} / {@code 未验} / {@code 回放} / {@code 已验}（语义见类注，人工翻牌）。 */
    String tier();

    /**
     * 检查通道当前是否可用；不可用直接抛 {@link IllegalStateException}，不要返回 false
     * （照 {@code RefundChannel.ensureUsable} 口径：先报环境问题，别让「没配凭据」伪装成业务失败）。
     */
    void ensureUsable();

    /**
     * 查一笔订单的通道侧事实。只读、无副作用——⛔ 不落地支付，那是 {@code AlipayServiceImpl.query} 的领域；
     * 对账口查单不能顺手把要观察的异常修掉。
     *
     * @return 事实；查不了（无此单事实/通道错误）返回 {@code null}，调用方失败关闭转 409，不猜测
     */
    Fact query(long orderId, String orderSn, BigDecimal localPayAmount, Integer orderStatus);
}
