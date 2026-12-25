package com.dev.mall.admin.ops.observability;

import com.dev.mall.admin.ops.observability.OpsPaymentChannelController;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.shared.client.PortalOpsClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P4-3 通道档位代理：成功透传三行 + 生效通道；下游不可用/失败时报没读到，⛔ 回空表。
 */
@DisplayName("P4-3 支付查单通道档位读口")
class OpsPaymentChannelControllerTest {

    private PortalOpsClient portalOpsClient;
    private OpsPaymentChannelController controller;

    @BeforeEach
    void setUp() {
        portalOpsClient = mock(PortalOpsClient.class);
        controller = new OpsPaymentChannelController();
        ReflectionTestUtils.setField(controller, "portalOpsClient", portalOpsClient);
    }

    @Test
    @DisplayName("成功：data 原样透传（静态三行 + active/active_tier）")
    void passesThroughRegistry() {
        Map<String, Object> registry = new LinkedHashMap<>();
        registry.put("channels", List.of(
                Map.of("name", "local", "tier", "桩", "note", "本地事实源"),
                Map.of("name", "alipay", "tier", "未验", "note", "未配真凭据"),
                Map.of("name", "replay", "tier", "回放", "note", "录制件")));
        registry.put("active", "local");
        registry.put("active_tier", "桩");
        when(portalOpsClient.paymentChannels()).thenReturn(Map.of("code", 200, "message", "操作成功", "data", registry));

        CommonResult<Map<String, Object>> result = controller.channels();

        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData()).isSameAs(registry);
    }

    @Test
    @DisplayName("下游失败：透传失败消息，data 必须为 null（⛔ 空表冒充“没有通道”）")
    void downstreamFailureDoesNotLookEmpty() {
        when(portalOpsClient.paymentChannels()).thenReturn(Map.of("code", 500, "message", "CHANNEL_UNAVAILABLE"));

        CommonResult<Map<String, Object>> result = controller.channels();

        assertThat(result.getCode()).isEqualTo(500);
        assertThat(result.getData()).isNull();
        assertThat(result.getMessage()).contains("CHANNEL_UNAVAILABLE");
    }

    @Test
    @DisplayName("调用异常：报没读到，data 必须为 null")
    void exceptionIsReadFailure() {
        when(portalOpsClient.paymentChannels()).thenThrow(new IllegalStateException("feign down"));

        CommonResult<Map<String, Object>> result = controller.channels();

        assertThat(result.getCode()).isEqualTo(500);
        assertThat(result.getData()).isNull();
        assertThat(result.getMessage()).contains("PAY_CHANNEL_REGISTRY_UNAVAILABLE");
    }
}
