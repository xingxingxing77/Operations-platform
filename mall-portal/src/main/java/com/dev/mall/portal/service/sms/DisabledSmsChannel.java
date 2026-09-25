package com.dev.mall.portal.service.sms;

import com.dev.mall.common.exception.Asserts;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 默认装配（{@code application.yml} 里 {@code mall.sms.channel: disabled}，且 {@code matchIfMissing = true}）。
 *
 * <p>存在的意义是把「没有短信通道」这件事从<b>假装成功</b>改成<b>明确失败</b>：改前
 * {@code /sso/getAuthCode} 在没有通道的情况下照样回「验证码已生成」，而开发要拿到码只能开
 * {@code auth-code-echo} 让凭据进响应体（06 §0.2 那颗雷）。现在这枚实现让「通道未配置」成为一个
 * 服务自己就能回答的问题 ⇒ 找回入口整体降级成引导态（前端显示「暂未开通，请联系客服」），而不是报错给用户。
 *
 * <p>⛔ 不许为了「本地能走完流程」把它改成可用：dev 要拿码请装 {@link LoggingSmsChannel}
 * （{@code mall.sms.channel=logging}），那是本仓给开发留的正规口子。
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
        ensureUsable(); // 不可达：ensureUsable 已抛。留着是为了「没人能在跳过检查的情况下把这条当成可发」
    }
}
