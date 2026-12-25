package com.dev.mall.admin.order.service.impl;

import com.dev.mall.admin.order.service.impl.OmsOrderServiceImpl;

import com.dev.mall.admin.order.dao.OmsOrderOperateHistoryDao;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderExample;
import com.dev.mall.model.OmsOrderOperateHistory;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 订单关闭时"UPDATE 影响的订单集合与写入操作历史的订单集合一致"的验证（纯 mock 单测）。
 *
 * <p>旧写法的问题：UPDATE 带 {@code delete_status=0} 守卫，历史行却对全部提交的 ids
 * 无条件插入，导致关闭已删订单（delete_status=1）时 UPDATE 影响 0 行、
 * 操作历史表却多出一行对不上任何真实更新的幽灵记录。本类验证两件事：
 * 混入已删 id 时历史行只落在对得上的订单上；全部已删时 0 行更新、0 行历史（不产生幽灵行）；
 * 外加正常关闭路径的历史行内容。
 */
class OrderCloseHistoryTest {

    private final OmsOrderMapper orderMapper = mock(OmsOrderMapper.class);
    private final OmsOrderOperateHistoryDao historyDao = mock(OmsOrderOperateHistoryDao.class);
    private final OmsOrderServiceImpl service = new OmsOrderServiceImpl();

    OrderCloseHistoryTest() {
        ReflectionTestUtils.setField(service, "orderMapper", orderMapper);
        ReflectionTestUtils.setField(service, "orderOperateHistoryDao", historyDao);
    }

    private OmsOrder order(long id) {
        OmsOrder o = new OmsOrder();
        o.setId(id);
        o.setDeleteStatus(0);
        return o;
    }

    @Test
    @DisplayName("批181 判据①：混入已删订单 ⇒ UPDATE 与历史行都只落对得上的 ids（幽灵历史行消失）")
    void deletedOrderGetsNoHistoryRow() {
        // ids=100(未删,可关) + 200(delete_status=1) + 300(不存在)
        when(orderMapper.selectByExample(any())).thenReturn(List.of(order(100L)));
        when(orderMapper.updateByExampleSelective(any(), any())).thenReturn(1);

        int count = service.close(List.of(100L, 200L, 300L), "超时未付款");

        assertThat(count).isEqualTo(1);
        ArgumentCaptor<List<OmsOrderOperateHistory>> historyCaptor = historyCaptor();
        verify(historyDao).insertList(historyCaptor.capture());
        assertThat(historyCaptor.getValue())
                .as("历史行只允许落在 select 对得上的订单上（100），⛔ 200/300 不许出现幽灵行")
                .extracting(OmsOrderOperateHistory::getOrderId)
                .containsExactly(100L);
        // UPDATE 的 WHERE 必须只用 closableIds，而不是原始 ids
        ArgumentCaptor<OmsOrderExample> exampleCaptor = ArgumentCaptor.forClass(OmsOrderExample.class);
        verify(orderMapper).updateByExampleSelective(any(), exampleCaptor.capture());
        assertThat(exampleCaptor.getValue().getOredCriteria().get(0).getAllCriteria())
                .anySatisfy(c -> assertThat(c.getCondition()).startsWith("id"));
    }

    @Test
    @DisplayName("批181 判据②：全部已删/不存在 ⇒ 0 行、0 历史行（旧写法会插一整排幽灵行）")
    void allDeletedClosesNothingAndWritesNothing() {
        when(orderMapper.selectByExample(any())).thenReturn(List.of());

        assertThat(service.close(List.of(200L, 300L), "备注")).isZero();

        verify(orderMapper).selectByExample(any());
        verify(historyDao, org.mockito.Mockito.never()).insertList(any());
        org.mockito.Mockito.verify(orderMapper, org.mockito.Mockito.never())
                .updateByExampleSelective(any(), any());
    }

    @Test
    @DisplayName("批181 判据③：正常关闭 ⇒ 每个 id 一行历史，status=4、note 带原话、操作人后台管理员")
    void normalCloseWritesOneHistoryPerOrder() {
        when(orderMapper.selectByExample(any())).thenReturn(List.of(order(100L), order(101L)));
        when(orderMapper.updateByExampleSelective(any(), any())).thenReturn(2);

        service.close(List.of(100L, 101L), "超时未付款");

        ArgumentCaptor<List<OmsOrderOperateHistory>> historyCaptor = historyCaptor();
        verify(historyDao).insertList(historyCaptor.capture());
        List<OmsOrderOperateHistory> rows = historyCaptor.getValue();
        assertThat(rows).hasSize(2);
        assertThat(rows).allSatisfy(h -> {
            assertThat(h.getOrderStatus()).isEqualTo(4);
            assertThat(h.getNote()).isEqualTo("订单关闭:超时未付款");
            assertThat(h.getOperateMan()).isEqualTo("后台管理员");
        });
        assertThat(rows).extracting(OmsOrderOperateHistory::getOrderId)
                .containsExactlyInAnyOrder(100L, 101L);
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<List<OmsOrderOperateHistory>> historyCaptor() {
        return ArgumentCaptor.forClass((Class) List.class);
    }
}
