package com.dev.mall.admin.order.service.impl;

import com.dev.mall.admin.order.service.impl.OmsOrderServiceImpl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.order.dao.OmsOrderDao;
import com.dev.mall.admin.order.dao.OmsOrderOperateHistoryDao;
import com.dev.mall.admin.order.dto.OmsOrderDeliveryParam;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderExample;
import com.dev.mall.model.OmsOrderOperateHistory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证批量发货（{@code OmsOrderServiceImpl#delivery}）写入的操作历史与实际被更新的订单是同一批。
 *
 * <p>修复前：{@code orderDao.delivery(全部提交 ids)} 的 SQL 自带 {@code AND status = 1}
 * （见 {@code dao/OmsOrderDao.xml:64}），只更新真正待发货的订单，操作历史却按提交的全部 id
 * 插入「完成发货 status=2」—— 混入一条未付款/已关闭的订单时，数据库 0 行改动、日志里却写着发货完成。
 * {@code close()} 修过同样的问题，发货这一支漏了。本类钉住「写进去的历史行 = 真被改到的那批单」。
 *
 * <p>防断言恒真：① 必须捕获 {@code orderDao.delivery} 的实参列表（只断历史行数的话，
 * "整个请求没执行"也会被误判成通过）；② 全部合法的用例必须两条都发出、两行历史都在
 * （否则"永远只发第一条"的实现也能通过）。
 */
class OrderDeliverySameSetTest {

    private OmsOrderMapper orderMapper;
    private OmsOrderDao orderDao;
    private OmsOrderOperateHistoryDao historyDao;
    private OmsOrderServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new OmsOrderServiceImpl();
        orderMapper = mock(OmsOrderMapper.class);
        orderDao = mock(OmsOrderDao.class);
        historyDao = mock(OmsOrderOperateHistoryDao.class);
        ReflectionTestUtils.setField(service, "orderMapper", orderMapper);
        ReflectionTestUtils.setField(service, "orderDao", orderDao);
        ReflectionTestUtils.setField(service, "orderOperateHistoryDao", historyDao);
        // L1b 事实记录器默认关闭（mock.isEnabled()=false）⇒ 不写库，但字段必须非空
        ReflectionTestUtils.setField(service, "tradeFactRecorder",
                mock(com.dev.mall.admin.shared.observability.TradeFactRecorder.class));
    }

    private static OmsOrderDeliveryParam param(long orderId) {
        OmsOrderDeliveryParam p = new OmsOrderDeliveryParam();
        p.setOrderId(orderId);
        p.setDeliveryCompany("SF");
        p.setDeliverySn("SN-" + orderId);
        return p;
    }

    private static OmsOrder order(long id, int status) {
        OmsOrder o = new OmsOrder();
        o.setId(id);
        o.setStatus(status);
        o.setDeleteStatus(0);
        return o;
    }

    @Test
    @DisplayName("判据③a：混单提交 ⇒ 只对真「待发货」的那条发货、也只给它插一行历史")
    void mixedBatchShipsAndLogsOnlyTheShippableOne() {
        when(orderMapper.selectByExample(any())).thenReturn(List.of(order(2L, 1)));
        when(orderDao.delivery(any())).thenReturn(1);

        assertEquals(1, service.delivery(List.of(param(1L), param(2L), param(3L))));

        ArgumentCaptor<List<OmsOrderDeliveryParam>> shipped = ArgumentCaptor.forClass(List.class);
        verify(orderDao).delivery(shipped.capture());
        assertEquals(List.of(2L), shipped.getValue().stream().map(OmsOrderDeliveryParam::getOrderId).toList());

        ArgumentCaptor<List<OmsOrderOperateHistory>> rows = ArgumentCaptor.forClass(List.class);
        verify(historyDao).insertList(rows.capture());
        assertEquals(1, rows.getValue().size());
        assertEquals(2L, rows.getValue().get(0).getOrderId());
    }

    @Test
    @DisplayName("判据③b：前置查询必须带 status=1（与 SQL 的条件同形状，否则同集判定本身是错的）")
    void preQueryIsScopedToPendingShipment() {
        when(orderMapper.selectByExample(any())).thenReturn(List.of(order(1L, 1)));
        when(orderDao.delivery(any())).thenReturn(1);

        service.delivery(List.of(param(1L)));

        ArgumentCaptor<OmsOrderExample> query = ArgumentCaptor.forClass(OmsOrderExample.class);
        verify(orderMapper).selectByExample(query.capture());
        boolean hasStatusOne = query.getValue().getOredCriteria().stream()
                .flatMap(c -> c.getAllCriteria().stream())
                .anyMatch(cr -> cr.getCondition().replaceAll("\\s+", "").equals("status=")
                        && Integer.valueOf(1).equals(cr.getValue()));
        assertTrue(hasStatusOne, "发货前置查询必须筛 status=1");
    }

    @Test
    @DisplayName("判据③c：一条都不是待发货 ⇒ 业务失败，不发 UPDATE、不插历史（改前会插幽灵行 + 回 code:200）")
    void nothingShippableFailsLoud() {
        when(orderMapper.selectByExample(any())).thenReturn(List.of());

        ApiException e = assertThrows(ApiException.class, () -> service.delivery(List.of(param(1L), param(2L))));
        assertTrue(e.getMessage().contains("待发货"), "实得：" + e.getMessage());
        verify(orderDao, never()).delivery(any());
        verify(historyDao, never()).insertList(any());
    }

    @Test
    @DisplayName("判据③d：空提交 / 全空订单号 ⇒ 拒（MBG 的 andIdIn(空列表) 会抛成裸 500）")
    void emptySubmissionsAreRejected() {
        assertThrows(ApiException.class, () -> service.delivery(List.of()));
        assertThrows(ApiException.class, () -> service.delivery(List.of(new OmsOrderDeliveryParam())));
        verify(orderMapper, never()).selectByExample(any());
    }

    @Test
    @DisplayName("判据③e（阳性对照）：全部待发货 ⇒ 两条都发、两行历史都在")
    void allShippableShipsAll() {
        when(orderMapper.selectByExample(any())).thenReturn(List.of(order(1L, 1), order(2L, 1)));
        when(orderDao.delivery(any())).thenReturn(2);

        assertEquals(2, service.delivery(List.of(param(1L), param(2L))));

        ArgumentCaptor<List<OmsOrderOperateHistory>> rows = ArgumentCaptor.forClass(List.class);
        verify(historyDao).insertList(rows.capture());
        assertEquals(2, rows.getValue().size());
    }
}
