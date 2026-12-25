package com.dev.mall.portal.payment.channel;

import com.alipay.api.AlipayApiException;
import com.alipay.api.AlipayClient;
import com.alipay.api.request.AlipayTradeQueryRequest;
import com.alipay.api.response.AlipayTradeQueryResponse;
import com.dev.mall.portal.shared.config.AlipayConfig;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 支付宝真实查单通道的单元测试（Mockito 桩掉 AlipayClient/录制钩子，不起 Spring）。
 *
 * <p>验证四件事：① 凭据缺一 ensureUsable 当场抛（先报环境问题，别伪装成业务失败）；
 * ② 查单成功逐字段映射 Fact、且带录制钩子；③ SDK 异常与响应不成功一律回 null（失败关闭）；
 * ④ 全程无落支付副作用——通道构造上就不依赖订单服务，这是比 verify 更强的形状约束。
 *
 * <p>不测与支付宝 SDK 的真实交互：本环境刻意不配真凭据（AGENTS 禁令），真通道档位=未验，
 * 活体验证归真实凭据到位之后。
 */
class AlipayPayQueryChannelTest {

    private final AlipayClient alipayClient = mock(AlipayClient.class);
    private final PayQueryRecorder recorder = mock(PayQueryRecorder.class);
    private final AlipayConfig config = new AlipayConfig();
    private final AlipayPayQueryChannel channel = new AlipayPayQueryChannel();

    @BeforeEach
    void install() {
        ReflectionTestUtils.setField(channel, "alipayClient", alipayClient);
        ReflectionTestUtils.setField(channel, "alipayConfig", config);
        ReflectionTestUtils.setField(channel, "recorder", recorder);
    }

    /** 查询成功的响应（subCode 留空 ⇒ 这枚 SDK 的 isSuccess() 为真，与退款侧夹具同一发现）。 */
    private AlipayTradeQueryResponse successResponse() {
        AlipayTradeQueryResponse response = new AlipayTradeQueryResponse();
        response.setCode("10000");
        response.setMsg("Success");
        response.setTradeStatus("TRADE_SUCCESS");
        response.setTotalAmount("88.00");
        return response;
    }

    @Test
    @DisplayName("凭据缺一（网关/appId/应用私钥/支付宝公钥）⇒ ensureUsable 抛 IllegalStateException")
    void missingCredentialThrowsBeforeAnyBusinessCheck() {
        config.setAppId("2026000000000000");
        config.setAppPrivateKey("not-a-real-key");
        config.setAlipayPublicKey("not-a-real-key");
        // 网关缺省为空 ⇒ 不可用

        assertThatThrownBy(channel::ensureUsable)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("凭据未配置")
                .hasMessageContaining("未验");
    }

    @Test
    @DisplayName("凭据齐全 ⇒ ensureUsable 静默通过；查单成功逐字段映射 + 录制一次")
    void usableWithFullCredentialsAndMapsFactWithRecording() throws Exception {
        config.setGatewayUrl("https://openapi-sandbox.dl.alipaydev.com/gateway.do");
        config.setAppId("2026000000000000");
        config.setAppPrivateKey("not-a-real-key");
        config.setAlipayPublicKey("not-a-real-key");
        when(alipayClient.execute(any(AlipayTradeQueryRequest.class))).thenReturn(successResponse());

        assertThatCode(channel::ensureUsable).doesNotThrowAnyException();

        PayQueryChannel.Fact fact = channel.query(7L, "SN-001", new BigDecimal("88.00"), 0);
        assertThat(fact.tradeStatus()).isEqualTo("TRADE_SUCCESS");
        assertThat(fact.amount()).isEqualByComparingTo("88.00");
        verify(recorder).record(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("SDK 异常 ⇒ null（失败关闭）且不录制；响应不成功同法")
    void sdkFailureAndUnsuccessfulResponseBothFailClosed() throws Exception {
        config.setGatewayUrl("https://openapi-sandbox.dl.alipaydev.com/gateway.do");
        config.setAppId("2026000000000000");
        config.setAppPrivateKey("not-a-real-key");
        config.setAlipayPublicKey("not-a-real-key");
        when(alipayClient.execute(any(AlipayTradeQueryRequest.class))).thenThrow(new AlipayApiException("mock"));

        assertThat(channel.query(7L, "SN-001", new BigDecimal("88.00"), 0)).isNull();
        verify(recorder, never()).record(anyString(), anyString(), anyString(), anyString());

        AlipayTradeQueryResponse rejected = successResponse();
        rejected.setSubCode("ACQ.TRADE_NOT_EXIST"); // subCode 非空 ⇒ isSuccess() 为假（同退款侧夹具发现）
        assertThat(rejected.isSuccess()).isFalse();
        when(alipayClient.execute(any(AlipayTradeQueryRequest.class))).thenReturn(rejected);
        assertThat(channel.query(7L, "SN-001", new BigDecimal("88.00"), 0)).isNull();
    }

    @Test
    @DisplayName("档位=未验（诚实标注）：真通道从未在本环境跑通")
    void tierIsUnverifiedUntilLiveValidation() {
        assertThat(channel.name()).isEqualTo("alipay");
        assertThat(channel.tier()).isEqualTo("未验");
    }
}
