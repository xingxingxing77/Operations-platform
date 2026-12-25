package com.dev.mall.portal.aftersale.channel;

import com.dev.mall.portal.aftersale.channel.AlipayRefundChannel;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.portal.shared.config.AlipayConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 支付宝真退款通道的“凭据就绪”校验：{@code alipay.refund.enabled=true} 只说明开关打开了，
 * 不说明四项凭据（网关 / appId / 应用私钥 / 支付宝公钥）都配置到位。
 * 半配状态（开关先开、密钥还没换）如果不拦，会被当成“通道可用”，
 * 先占掉幂等退款号 {@code RF{applyId}-1}、再撞进 SDK 的签名异常、最后把退款单写成 {@code refund_status=2}。
 *
 * <p>本测试环境刻意不配置任何真实凭据（配置里 {@code alipay.refund.enabled} 保持 {@code false}），
 * 因此验证的是代码行为：缺任意一项凭据必须点名那一项，四项齐全必须放行。
 * 真实通道上的退款能否成功不在本类覆盖范围（通道未验）。
 *
 * <p>与同族测试 {@code RefundStatusGateTest} 的分工，不是重复验证：
 * {@code RefundStatusGateTest.switchIsCheckedBeforeStatus} 验证服务侧“开关判断排在退款状态门之前”；
 * 本类验证通道内部“开关判断排在凭据校验之前”+“缺失凭据逐项点名”；
 * {@code RefundStatusGateTest.enabledSwitchWithoutCredentialsBindsNothing} 验证这条守卫对钱的影响面
 * （缺凭据时不许占幂等号）。
 *
 * <p>不需要 Spring 上下文也不需要网络：{@code AlipayClient} 在本类里根本不参与（{@code ensureUsable()} 不碰它）。
 */
class AlipayRefundChannelCredentialTest {

    /** 四项凭据都齐时使用的形状值：不是真实凭据的通用假串，长度与形态像真值就够了，本类不发网络请求 */
    private static final String GATEWAY = "https://openapi-sandbox.dl.alipaydev.com/gateway.do";
    private static final String APP_ID = "2021000000000000";
    private static final String PRIVATE_KEY = "it-shape-only-private-key-material";
    private static final String PUBLIC_KEY = "it-shape-only-alipay-public-key-material";

    private static AlipayConfig configured() {
        AlipayConfig config = new AlipayConfig();
        config.setGatewayUrl(GATEWAY);
        config.setAppId(APP_ID);
        config.setAppPrivateKey(PRIVATE_KEY);
        config.setAlipayPublicKey(PUBLIC_KEY);
        return config;
    }

    private static AlipayRefundChannel channel(boolean enabled, AlipayConfig config) {
        AlipayRefundChannel alipay = new AlipayRefundChannel();
        ReflectionTestUtils.setField(alipay, "refundEnabled", enabled);
        ReflectionTestUtils.setField(alipay, "alipayConfig", config);
        return alipay;
    }

    @Test
    @DisplayName("阳性对照：四格齐 + 开关开 ⇒ ensureUsable() 放行（缺这一半，下面所有「被拒」都可能是整条链路本来就坏）")
    void fullyConfiguredChannelIsUsable() {
        assertDoesNotThrow(() -> channel(true, configured()).ensureUsable());
        assertEquals(List.of(), channel(true, configured()).unconfiguredCredentials());
    }

    @Test
    @DisplayName("开关没开时先报开关：不许把「没配凭据」和「通道没开」混成一条（顺序判据）")
    void switchIsReportedBeforeCredentials() {
        AlipayRefundChannel alipay = channel(false, new AlipayConfig());

        ApiException e = assertThrows(ApiException.class, alipay::ensureUsable);
        assertTrue(e.getMessage().contains("alipay.refund.enabled"), e.getMessage());
        assertTrue(!e.getMessage().contains("凭据未配置完整"),
                "开关挡下的那一发不该同时报凭据缺失，否则后来人分不清是哪种没配：" + e.getMessage());
    }

    /**
     * 逐项缺一枚必须点名恰好那一枚；四项各跑一遍 —— 只测一项抓不出“某一项压根没接线”。
     */
    @Test
    @DisplayName("四格各缺一枚 ⇒ 点名恰好缺的那一枚（null 与全空白两半都算没配）")
    void eachMissingCredentialIsNamed() {
        for (String key : List.of("alipay.gatewayUrl", "alipay.appId", "alipay.appPrivateKey", "alipay.alipayPublicKey")) {
            for (String blank : new String[]{null, "   "}) {
                AlipayConfig config = configured();
                apply(config, key, blank);
                AlipayRefundChannel alipay = channel(true, config);

                List<String> missing = alipay.unconfiguredCredentials();
                assertEquals(List.of(key), missing, key + " 置为 " + (blank == null ? "null" : "空白串") + " 时必须被点名");

                ApiException e = assertThrows(ApiException.class, alipay::ensureUsable);
                assertTrue(e.getMessage().contains(key), "报错文案要写配置名，拿着这句话就能去改配置：" + e.getMessage());
            }
        }
    }

    /**
     * 仓库配置文件里那几串占位值（“your appId” / “your alipayPublicKey” / “CHANGE_ME” 等，
     * 见 {@code config/portal/mall-portal-dev.yaml} 与 {@code mall-portal-prod.yaml}）
     * 在开关被置 true 之后<b>仍然算没配置</b>：只把 {@code enabled} 改成 true、没把占位符换掉，
     * 必须当场被拒，而不是带着 {@code appId=your appId} 去撞签名。
     */
    @Test
    @DisplayName("仓库占位值不算凭据：your appId / your alipayPublicKey / CHANGE_ME / your appPrivateKey 各点名一次并当场拒")
    void repoPlaceholderValuesAreRejected() {
        // 两半都要断：只断“被点名”不够 —— 把 ensureUsable() 里那句 Asserts.fail 摘掉，unconfiguredCredentials() 照样返回缺项，
        // 所以下面再用 assertThrows 钉住 ensureUsable() 必须真的抛异常
        for (Object[] pair : new Object[][]{
                {"alipay.appId", "your appId"},
                {"alipay.alipayPublicKey", "your alipayPublicKey"},
                {"alipay.appPrivateKey", "CHANGE_ME"},
                {"alipay.appPrivateKey", "your appPrivateKey"},
                // 占位串外面套空格也算占位（Nacos 里手改容易多一个空格）
                {"alipay.appId", "  your appId  "}}) {
            String key = (String) pair[0];
            String placeholder = (String) pair[1];
            AlipayRefundChannel alipay = channel(true, with(configured(), key, placeholder));

            assertEquals(List.of(key), alipay.unconfiguredCredentials(),
                    key + " 还是仓库占位串「" + placeholder + "」时必须被点名");
            ApiException e = assertThrows(ApiException.class, alipay::ensureUsable,
                    key + " 是占位串时通道不许放行：" + placeholder);
            assertTrue(e.getMessage().contains(key), e.getMessage());
        }

        // 对照断言：占位集之外的串一律放行 —— 守卫不能做成“含 your 就拒”，那会误杀真值里合法的字符组合
        assertDoesNotThrow(() -> channel(true, with(configured(), "alipay.appId", "9021000yourownappid12345")).ensureUsable());
    }

    @Test
    @DisplayName("多格同时缺 ⇒ 一次全列出来（凭据到手要能看见还剩几格，不能修一格报一格）")
    void multipleMissingCredentialsAreAllListed() {
        AlipayConfig config = new AlipayConfig();
        config.setGatewayUrl(GATEWAY);
        AlipayRefundChannel alipay = channel(true, config);

        assertEquals(List.of("alipay.appId", "alipay.appPrivateKey", "alipay.alipayPublicKey"),
                alipay.unconfiguredCredentials());
        ApiException e = assertThrows(ApiException.class, alipay::ensureUsable);
        assertTrue(e.getMessage().contains("alipay.appId") && e.getMessage().contains("alipay.alipayPublicKey"),
                e.getMessage());
    }

    // ---------------- 工装：按配置名写值，避免出现“字段名与配置名对不上”那种笔误 ----------------

    private static AlipayConfig with(AlipayConfig config, String key, String value) {
        apply(config, key, value);
        return config;
    }

    private static void apply(AlipayConfig config, String key, String value) {
        setter(config, key).accept(value);
    }

    private static java.util.function.Consumer<String> setter(AlipayConfig config, String key) {
        switch (key) {
            case "alipay.gatewayUrl":
                return config::setGatewayUrl;
            case "alipay.appId":
                return config::setAppId;
            case "alipay.appPrivateKey":
                return config::setAppPrivateKey;
            case "alipay.alipayPublicKey":
                return config::setAlipayPublicKey;
            default:
                throw new IllegalArgumentException("未知配置名: " + key);
        }
    }
}
