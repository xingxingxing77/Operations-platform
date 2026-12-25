package com.dev.mall.portal.order.service.impl;

import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.portal.ops.component.TradeFactRecorder;
import com.dev.mall.portal.order.dao.PortalOrderDao;
import com.dev.mall.portal.order.service.impl.OmsPortalOrderServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * R3 自动确认收货的服务层判据（纯 Mock，零容器）：
 * CAS 成功才写事实、CAS 0 行/订单不存在一律跳过。
 */
class OmsPortalOrderAutoConfirmServiceTest {

    private OmsPortalOrderServiceImpl service;
    private OmsOrderMapper orderMapper;
    private PortalOrderDao portalOrderDao;
    private TradeFactRecorder recorder;

    @BeforeEach
    void setUp() {
        service = new OmsPortalOrderServiceImpl();
        orderMapper = mock(OmsOrderMapper.class);
        portalOrderDao = mock(PortalOrderDao.class);
        recorder = mock(TradeFactRecorder.class);
        ReflectionTestUtils.setField(service, "orderMapper", orderMapper);
        ReflectionTestUtils.setField(service, "portalOrderDao", portalOrderDao);
        ReflectionTestUtils.setField(service, "tradeFactRecorder", recorder);
        ReflectionTestUtils.setField(service, "subOrderMapper",
                mock(com.dev.mall.mapper.OmsSubOrderMapper.class));
    }

    private static OmsOrder order(long id, String sn) {
        OmsOrder order = new OmsOrder();
        order.setId(id);
        order.setOrderSn(sn);
        return order;
    }

    @Test
    @DisplayName("CAS 成功才推进并写 auto-confirm 事实；CAS 0 行跳过")
    void onlyCasWinnerWritesFact() {
        when(portalOrderDao.selectAutoConfirmCandidates(200)).thenReturn(List.of(1L, 2L));
        when(orderMapper.selectByPrimaryKey(1L)).thenReturn(order(1L, "SN1"));
        when(orderMapper.selectByPrimaryKey(2L)).thenReturn(order(2L, "SN2"));
        when(portalOrderDao.casAutoConfirmReceive(1L)).thenReturn(1);
        when(portalOrderDao.casAutoConfirmReceive(2L)).thenReturn(0);

        assertThat(service.autoConfirmReceive(200)).isEqualTo(1);

        verify(recorder, times(1)).recordOrderStage(
                eq("receive"), eq(TradeFactRecorder.FLOW_NORMAL), eq(1L), eq("SN1"), eq("SN1"),
                eq(TradeFactRecorder.STATE_SUCCEEDED), any(Date.class),
                eq(TradeFactRecorder.SOURCE_AUTO_CONFIRM), any(Map.class));
        verify(recorder, never()).recordOrderStage(
                eq("receive"), any(), eq(2L), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("订单行不存在：跳过且不发事实")
    void missingOrderIsSkipped() {
        when(portalOrderDao.selectAutoConfirmCandidates(200)).thenReturn(List.of(3L));
        when(orderMapper.selectByPrimaryKey(3L)).thenReturn(null);

        assertThat(service.autoConfirmReceive(200)).isZero();
        verify(portalOrderDao, never()).casAutoConfirmReceive(3L);
        verify(recorder, never()).recordOrderStage(
                any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("CAS 0 行（并发/售后在途）：不发事实")
    void casZeroDoesNotWriteFact() {
        when(portalOrderDao.selectAutoConfirmCandidates(200)).thenReturn(List.of(4L));
        when(orderMapper.selectByPrimaryKey(4L)).thenReturn(order(4L, "SN4"));
        when(portalOrderDao.casAutoConfirmReceive(4L)).thenReturn(0);

        assertThat(service.autoConfirmReceive(200)).isZero();
        verify(recorder, never()).recordOrderStage(
                any(), any(), any(), any(), any(), any(), any(), any(), any());
    }
}
