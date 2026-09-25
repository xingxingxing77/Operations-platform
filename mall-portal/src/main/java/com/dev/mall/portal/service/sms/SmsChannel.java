package com.dev.mall.portal.service.sms;

/**
 * 短信**通道**接缝：把「这条凭据要不要发、发给谁」与「凭据怎么投递出去」分开。
 *
 * <p>形状照抄本仓已经确立的退款接缝（{@code service/refund/RefundChannel}）：接口 + 多实现互斥装配 +
 * <b>能力由所选通道回答</b>（{@link #ensureUsable()} 不住在服务里）+ 桩的读数一律标「通道未验」。
 * 契约：{@code E:\java-agent\mall-agent-web\plan\06} §6。
 *
 * <p>为什么必须有这层：批29 之前这条链路<b>压根不发任何东西</b> —— {@code /sso/getAuthCode} 只把码写进 Redis，
 * 开发靠 {@code mall.member.auth-code-echo} 把凭据印在 HTTP 响应体里拿走（那颗雷的引信）。有了接缝，
 * 「通道没配」就变成一个能回答的问题（{@link DisabledSmsChannel}），而不是一个假装成功的形状。
 *
 * <p>选哪枚实现由 {@code mall.sms.channel} 决定（三枚互斥，见各自的 {@code @ConditionalOnProperty}），
 * 基线是 {@code disabled} ⇒ 生产不改配置就拿不到「把凭据打进日志」那枚。
 */
public interface SmsChannel {

    /** 进日志用：{@code aliyun} / {@code logging} / {@code disabled}。台账标「通道未验」就看这个值 */
    String name();

    /**
     * 通道当前可用吗？不可用<b>直接抛</b>（本仓统一失败体），不要返回 false。
     *
     * <p>🔴 服务侧把它排在<b>所有配额计数之前</b>：通道没配时先报「环境问题」，否则每次撞墙都在烧该手机号
     * 当日那 10 次发码配额（钉住这条顺序的判据是 {@code AuthCodeRateLimitTest.channelIsCheckedBeforeQuota}，
     * 与退款侧 {@code RefundStatusGateTest.switchIsCheckedBeforeStatus} 同一条根因）。
     */
    void ensureUsable();

    /**
     * 发一条短信。
     *
     * @param telephone  收方手机号（已过 {@code \d{11}} 校验，直接进 Redis 键的服务不会拿到脏值）
     * @param scene      场景，取值见 {@code AuthCodeScene}（{@code register} / {@code pwd-reset}）
     * @param credential 要投递的凭据：注册/降级路径下是 6 位数字码，自助找回下是 256bit 一次性 token。
     *                   🔴 它<b>只许进通道与日志，绝不允许出现在任何 HTTP 响应体里</b>
     * @throws RuntimeException 投递失败（已按通道自己的重试策略试过），由调用方按「没发出去」处理
     */
    void send(String telephone, String scene, String credential);
}
