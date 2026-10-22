package com.dev.mall.portal.service.sms;

/**
 * 短信通道接口：把「这条凭据要不要发、发给谁」与「凭据怎么投递出去」分开。
 *
 * <p>与退款侧的 {@code service/refund/RefundChannel} 同一形状：接口 + 多实现互斥装配，
 * 通道是否可用由所选通道自己回答（{@link #ensureUsable()}），而不是写在服务里。
 *
 * <p>引入这层之前，{@code /sso/getAuthCode} 只把验证码写进 Redis，开发调试只能靠
 * {@code mall.member.auth-code-echo} 把凭据印在 HTTP 响应体里取走。有了这层，
 * 「通道未配置」成为一种能被明确表达的状态（{@link DisabledSmsChannel}），而不是假装发送成功。
 *
 * <p>选哪个实现由配置键 {@code mall.sms.channel} 决定（三个实现互斥，见各自的 {@code @ConditionalOnProperty}），
 * 默认是 {@code disabled}：生产环境不改配置时，不会启用「把凭据打进日志」的那个实现。
 */
public interface SmsChannel {

    /** 通道名，用于日志：{@code aliyun} / {@code logging} / {@code disabled}。 */
    String name();

    /**
     * 校验通道当前是否可用；不可用时直接抛异常（项目的统一失败响应），不要用返回值表达。
     *
     * <p>服务侧把它排在所有配额计数之前：通道未配置时先报环境问题，
     * 否则每次发送失败都会白白消耗该手机号当日 10 次的发码配额。
     */
    void ensureUsable();

    /**
     * 发一条短信。
     *
     * @param telephone  收方手机号（已通过 {@code \d{11}} 格式校验，下游拼 Redis 键的服务不会拿到脏值）
     * @param scene      场景，取值见 {@code AuthCodeScene}（{@code register} / {@code pwd-reset}）
     * @param credential 要投递的凭据：注册/降级路径下是 6 位数字码，自助找回下是 256 位一次性 token；
     *                   只允许进入通道实现与日志，绝不允许出现在任何 HTTP 响应体里
     * @throws RuntimeException 投递失败（已按通道自身的重试策略尝试过），由调用方按「未发出」处理
     */
    void send(String telephone, String scene, String credential);
}
