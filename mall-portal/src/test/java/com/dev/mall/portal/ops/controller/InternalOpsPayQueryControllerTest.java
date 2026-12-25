package com.dev.mall.portal.ops.controller;

import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderExample;
import com.dev.mall.portal.payment.channel.PayQueryChannel;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 主动查单口（{@code InternalOpsPayQueryController}）的通道选择与失败关闭行为（纯 Mockito，不起 Spring）。
 *
 * <p>验证六件事：① 通道 bean 缺席（配置缺省）⇒ 409 CHANNEL_UNAVAILABLE；② 通道在场但 ensureUsable
 * 抛 ⇒ 409 带通道名；③ 通道回 null（无此单事实）⇒ 409；④ 订单号查无 ⇒ 404；
 * ⑤ orderSn 与 orderId 指向不一致 ⇒ 409 ORDER_IDENTITY_MISMATCH；⑥ 成功路径透传事实 +
 * channel/channel_tier 两个字段；⑦ 档位登记口返回静态全集 + 当前生效通道。
 *
 * <p>为什么不起 Spring：查单口本身无状态（订单定位 + 委托通道 + 失败关闭），Mockito 足够钉住行为；
 * 通道端到端形状由 {@code PayQueryChannelEndpointIT} 在容器夹具上验证。
 */
class InternalOpsPayQueryControllerTest {

    private static final String ORDER_SN = "IT-P43-UNIT-001";

    private final OmsOrderMapper orderMapper = mock(OmsOrderMapper.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<PayQueryChannel> channelProvider = mock(ObjectProvider.class);
    private final PayQueryChannel channel = mock(PayQueryChannel.class);

    private final InternalOpsPayQueryController controller = new InternalOpsPayQueryController();

    @BeforeEach
    void install() {
        ReflectionTestUtilsProxy.setField(controller, "orderMapper", orderMapper);
        ReflectionTestUtilsProxy.setField(controller, "payQueryChannel", channelProvider);
        when(channel.name()).thenReturn("replay");
        when(channel.tier()).thenReturn("回放");
    }

    /** ReflectionTestUtils 的本地静态引用（避免每个测试类各 import 一次）。 */
    private static final class ReflectionTestUtilsProxy {
        static void setField(Object target, String name, Object value) {
            org.springframework.test.util.ReflectionTestUtils.setField(target, name, value);
        }
    }

    private OmsOrder order() {
        OmsOrder order = new OmsOrder();
        order.setId(996_901L);
        order.setOrderSn(ORDER_SN);
        order.setPayAmount(new BigDecimal("88.00"));
        order.setStatus(0);
        return order;
    }

    @Test
    @DisplayName("通道 bean 缺席（配置缺省）⇒ 409 CHANNEL_UNAVAILABLE，绝不静默换通道")
    void absentChannelFailsClosed() {
        when(channelProvider.getIfAvailable()).thenReturn(null);
        when(orderMapper.selectByExample(any(OmsOrderExample.class))).thenReturn(List.of(order()));

        var result = controller.activeQuery(ORDER_SN, null);

        assertThat(result.getCode()).isEqualTo(409);
        assertThat(result.getMessage()).contains("CHANNEL_UNAVAILABLE").contains("查单通道未配置");
    }

    @Test
    @DisplayName("通道在场但 ensureUsable 抛 ⇒ 409 且 message 带通道名（环境问题先报）")
    void unusableChannelReportsChannelName() {
        when(channelProvider.getIfAvailable()).thenReturn(channel);
        when(orderMapper.selectByExample(any(OmsOrderExample.class))).thenReturn(List.of(order()));
        doThrow(new IllegalStateException("回放件不存在：x.jsonl")).when(channel).ensureUsable();

        var result = controller.activeQuery(ORDER_SN, null);

        assertThat(result.getCode()).isEqualTo(409);
        assertThat(result.getMessage()).contains("replay").contains("回放件不存在");
    }

    @Test
    @DisplayName("通道查不到该单事实（回 null）⇒ 409 该单无通道事实")
    void nullFactFailsClosed() {
        when(channelProvider.getIfAvailable()).thenReturn(channel);
        when(orderMapper.selectByExample(any(OmsOrderExample.class))).thenReturn(List.of(order()));
        when(channel.query(anyLong(), any(), any(), any())).thenReturn(null);

        var result = controller.activeQuery(ORDER_SN, null);

        assertThat(result.getCode()).isEqualTo(409);
        assertThat(result.getMessage()).contains("该单无通道事实");
    }

    @Test
    @DisplayName("订单号查无（或已删）⇒ 404 ORDER_NOT_FOUND")
    void unknownOrderSnIs404() {
        when(channelProvider.getIfAvailable()).thenReturn(channel);
        when(orderMapper.selectByExample(any(OmsOrderExample.class))).thenReturn(List.of());

        var result = controller.activeQuery("IT-P43-NOPE", null);

        assertThat(result.getCode()).isEqualTo(404);
        assertThat(result.getMessage()).contains("ORDER_NOT_FOUND");
    }

    @Test
    @DisplayName("orderSn 与 orderId 指向不一致 ⇒ 409 ORDER_IDENTITY_MISMATCH")
    void identityMismatchIs409() {
        when(channelProvider.getIfAvailable()).thenReturn(channel);
        when(orderMapper.selectByExample(any(OmsOrderExample.class))).thenReturn(List.of(order()));

        var result = controller.activeQuery(ORDER_SN, 42L);

        assertThat(result.getCode()).isEqualTo(409);
        assertThat(result.getMessage()).contains("ORDER_IDENTITY_MISMATCH");
    }

    @Test
    @DisplayName("成功路径：事实透传 + channel/channel_tier 逐字来自通道自报")
    void successPassesFactThroughWithChannelLabels() {
        when(channelProvider.getIfAvailable()).thenReturn(channel);
        when(orderMapper.selectByExample(any(OmsOrderExample.class))).thenReturn(List.of(order()));
        when(channel.query(anyLong(), any(), any(), any()))
                .thenReturn(new PayQueryChannel.Fact("TRADE_SUCCESS", new BigDecimal("88.00")));

        var result = controller.activeQuery(ORDER_SN, 996_901L);

        assertThat(result.getCode()).isEqualTo(200);
        Map<String, Object> data = result.getData();
        assertThat(data.get("trade_status")).isEqualTo("TRADE_SUCCESS");
        assertThat(data.get("amount")).isEqualTo("88.00");
        assertThat(data.get("channel")).isEqualTo("replay");
        assertThat(data.get("channel_tier")).isEqualTo("回放");
        assertThat(data.get("order_id")).isEqualTo(996_901L);
    }

    @Test
    @DisplayName("档位登记口：静态三行全集 + active/active_tier 来自在场通道（缺席 = null）")
    void channelsRegistryListsAllThreeWithActive() {
        when(channelProvider.getIfAvailable()).thenReturn(channel);

        var result = controller.channels();

        assertThat(result.getCode()).isEqualTo(200);
        Map<String, Object> data = result.getData();
        assertThat((List<?>) data.get("channels")).hasSize(3);
        assertThat(data.get("active")).isEqualTo("replay");
        assertThat(data.get("active_tier")).isEqualTo("回放");

        // 通道缺席（配置缺省）时登记表仍然可读，active 两字段为 null——档位表不依赖选路
        when(channelProvider.getIfAvailable()).thenReturn(null);
        Map<String, Object> empty = controller.channels().getData();
        assertThat(empty.get("active")).isNull();
        assertThat(empty.get("active_tier")).isNull();
    }
}
