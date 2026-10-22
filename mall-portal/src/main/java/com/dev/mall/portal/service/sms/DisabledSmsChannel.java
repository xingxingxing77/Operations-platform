package com.dev.mall.portal.service.sms;

import com.dev.mall.common.exception.Asserts;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 未配置短信通道时的默认实现（{@code application.yml} 里 {@code mall.sms.channel: disabled}，
 * 且 {@code matchIfMissing = true}，即完全不配置时也落到这里）。
 *
 * <p>存在的意义是把「没有短信通道」从假装成功改成明确失败：在此实现之前，{@code /sso/getAuthCode}
 * 在没有通道的情况下照样返回「验证码已生成」，验证码实际无法送达。现在「通道未配置」由服务自己
 * 明确回答，找回密码入口据此整体降级为引导态（前端提示「暂未开通，请联系客服」），而不是把报错抛给用户。
 *
 * <p>不要为了让本地流程能走通而把它改成可用：开发环境需要拿到验证码时，请改用
 * {@link LoggingSmsChannel}（{@code mall.sms.channel=logging}），凭据只进日志、不进响应体。
 */
@Component
@ConditionalOnProperty(name = "mall.sms.channel", havingValue = "disabled", matchIfMissing = true)
public class DisabledSmsChannel implements SmsChannel {

    @Override
    public String name() {
        return "disabled";
    }

    @Override
    public void ensureUsable() {
        Asserts.fail("短信通道未配置（mall.sms.channel=disabled），验证码与重置凭据无法投递，请联系客服");
    }

    @Override
    public void send(String telephone, String scene, String credential) {
        ensureUsable(); // 正常流程到不了这里（ensureUsable 必然抛异常）；显式调用可防止绕过可用性检查直接当作已发送
    }
}
