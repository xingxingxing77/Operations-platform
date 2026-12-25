package com.dev.mall.portal.ops.component;

import com.dev.mall.portal.shared.constant.TradeEventType;
import com.dev.mall.portal.ops.dao.TradeEventDao;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 交易事件落库写口（{@link TradeEventRecorder}）的单测，用 mock 直接驱动、不需要数据库，不归入集成测试档。
 *
 * <p>它覆盖三件集成测试不好验证的事：<b>开关短路</b>（{@code enabled=false} 是最里层的短路）、
 * <b>幂等键的构造</b>（各退化形态要能单独读出来）、
 * <b>来源常量彼此不等</b>（四个来源常量一旦有人抄错成相同值，集成测试只会报「source 相同」，这里当场报哪一对撞了）。
 */
class TradeEventRecorderTest {

    private TradeEventDao dao;
    private TradeEventRecorder recorder;

    @BeforeEach
    void setUp() {
        dao = mock(TradeEventDao.class);
        recorder = new TradeEventRecorder();
        ReflectionTestUtils.setField(recorder, "tradeEventDao", dao);
        ReflectionTestUtils.setField(recorder, "enabled", true);
    }

    @Test
    @DisplayName("开关关 ⇒ 三个写口一律 verifyNoInteractions（§8 代码面回滚的最里层）")
    void disabledSwitchTouchesNothing() {
        ReflectionTestUtils.setField(recorder, "enabled", false);
        Map<String, String> params = new HashMap<>();
        params.put("out_trade_no", "SN-1");

        recorder.recordPaid(11L, "SN-1", TradeEventRecorder.SOURCE_DEV_OPS, 1, 2);
        recorder.recordCallbackReceived("SN-1", 11L, params);
        recorder.recordCallbackRejected("SN-1", "sign", "signature-verify-failed", params);

        verifyNoInteractions(dao);
    }

    @Test
    @DisplayName("入账事件的七列逐字可读：类型、来源、键、payload、schema_version")
    void paidEventCarriesItsOwnKeyAndPayload() {
        recorder.recordPaid(11L, "SN-1", TradeEventRecorder.SOURCE_OPS_REPAIR, 2, 3);

        ArgumentCaptor<String> type = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> source = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Long> orderId = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<String> orderSn = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> schema = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(dao).insertIdempotent(type.capture(), source.capture(), orderId.capture(), orderSn.capture(),
                schema.capture(), payload.capture(), key.capture());

        assertThat(type.getValue()).isEqualTo(TradeEventType.ORDER_PAID.code());
        assertThat(source.getValue()).isEqualTo("ops-repair");
        assertThat(orderId.getValue()).isEqualTo(11L);
        assertThat(orderSn.getValue()).isEqualTo("SN-1");
        assertThat(schema.getValue()).isEqualTo("v1");
        assertThat(key.getValue()).isEqualTo("order.paid:11");
        assertThat(payload.getValue()).contains("\"pay_type\":2").contains("\"item_count\":3");
    }

    @Test
    @DisplayName("被拒事件：来源恒 alipay-notify、order_id 允许为空、键退到 out_trade_no；两线索都缺 ⇒ 键只剩类型（封顶行为）")
    void rejectedEventFallsBackToOutTradeNo() {
        Map<String, String> params = new HashMap<>();
        params.put("trade_status", "TRADE_SUCCESS");
        params.put("total_amount", "198.00");

        recorder.recordCallbackRejected("SN-9", "verdict", "AMOUNT_MISMATCH", params);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(dao).insertIdempotent(anyString(), anyString(), any(), anyString(), anyString(),
                payload.capture(), key.capture());
        assertThat(key.getValue()).isEqualTo("pay.callback.rejected:SN-9");
        assertThat(payload.getValue()).contains("\"stage\":\"verdict\"").contains("\"detail\":\"AMOUNT_MISMATCH\"");

        // 乱串通知（连 out_trade_no 都没有）：不许抛，键退化成 "<type>:" ⇒ 同一阶段并成一行，细节留在 payload
        recorder.recordCallbackRejected(null, "sign", "x", null);
        ArgumentCaptor<String> both = ArgumentCaptor.forClass(String.class);
        verify(dao, org.mockito.Mockito.times(2))
                .insertIdempotent(anyString(), anyString(), any(), any(), anyString(), anyString(), both.capture());
        assertThat(both.getAllValues().get(1)).isEqualTo("pay.callback.rejected:");
    }

    @Test
    @DisplayName("四枚来源常量两两不等（T4 的前置：一旦有人抄错，这格当场报哪一对撞了）")
    void fourEntrySourcesAreDistinct() {
        assertThat(java.util.List.of(TradeEventRecorder.SOURCE_ALIPAY_NOTIFY, TradeEventRecorder.SOURCE_PAY_QUERY,
                TradeEventRecorder.SOURCE_DEV_OPS, TradeEventRecorder.SOURCE_OPS_REPAIR))
                .as("四源必须互不相同，且每枚都不超过 source VARCHAR(32)")
                .doesNotHaveDuplicates()
                .allSatisfy(s -> assertThat(s).hasSizeLessThanOrEqualTo(32));
    }

    @Test
    @DisplayName("列长守卫：source 超 32 字符 must not 被静默截断 ⇒ 交给 STRICT 模式抛（T2 的注入手段就靠这一条）")
    void overlongSourceIsPassedThroughUntouched() {
        String overlong = "x".repeat(40);
        recorder.recordPaid(12L, "SN-12", overlong, 1, 1);

        ArgumentCaptor<String> source = ArgumentCaptor.forClass(String.class);
        verify(dao).insertIdempotent(any(), source.capture(), anyLong(), any(), any(), any(), any());
        assertThat(source.getValue()).as("写口不替调用方修长度：撑爆列要在 DAO 那一发炸出来，⛔ 在这里悄悄截断")
                .hasSize(40);
    }
}
