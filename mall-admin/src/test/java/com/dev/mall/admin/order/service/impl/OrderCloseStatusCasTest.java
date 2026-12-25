package com.dev.mall.admin.order.service.impl;

import com.dev.mall.admin.order.service.impl.OmsOrderServiceImpl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.order.dao.OmsOrderOperateHistoryDao;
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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 后台批量关单（{@code OmsOrderServiceImpl#close}）的 status 条件更新（CAS）守卫测试。
 *
 * <p>关单会把订单置为状态 4，但这条路径不放库存、不退券、不退积分、也不退款 ——
 * 因此已付款/已发货的单绝不能被关掉。若只按 {@code delete_status=0 AND id IN ids} 更新，
 * 与支付回调并发时，刚被支付的单仍会被静默关闭，这是本守卫要挡的核心竞态。
 * 当前实现刻意只加守卫、不补释放逻辑（现网关单语义不变）。
 *
 * <p>这里验证两件事：一是前置查询与 UPDATE 的 WHERE 都必须带 {@code status = 0}
 * （只在前置查一遍的话，两句之间被支付的单照样会被关掉）；二是 UPDATE 实际改到的行数
 * 少于预期时整笔作废，且一条操作历史都不插。已删订单不留幽灵历史的部分由
 * {@code OrderCloseSameSetIT} 在真实表上覆盖，本类不重复。
 */
class OrderCloseStatusCasTest {

    private OmsOrderMapper orderMapper;
    private OmsOrderOperateHistoryDao historyDao;
    private OmsOrderServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new OmsOrderServiceImpl();
        orderMapper = mock(OmsOrderMapper.class);
        historyDao = mock(OmsOrderOperateHistoryDao.class);
        ReflectionTestUtils.setField(service, "orderMapper", orderMapper);
        ReflectionTestUtils.setField(service, "orderOperateHistoryDao", historyDao);
    }

    private static OmsOrder order(long id, int status) {
        OmsOrder o = new OmsOrder();
        o.setId(id);
        o.setStatus(status);
        o.setDeleteStatus(0);
        return o;
    }

    /** MBG 的 Criteria 只暴露 condition 串（形如 `status =` / `status <>`），所以按列名 + 值匹配。 */
    private static boolean carries(OmsOrderExample example, String column, Object value) {
        return example.getOredCriteria().stream()
                .flatMap(c -> c.getAllCriteria().stream())
                .anyMatch(cr -> {
                    String cond = cr.getCondition().replaceAll("\\s+", "");
                    return (cond.equals(column + "=") || cond.equals(column + "<>"))
                            && value.equals(cr.getValue());
                });
    }

    @Test
    @DisplayName("判据②a：前置查询与 UPDATE 都带 status=0（守卫必须落在写那一句的 WHERE 里）")
    void bothStatementsCarryTheUnpaidGuard() {
        when(orderMapper.selectByExample(any())).thenReturn(List.of(order(1L, 0)));
        when(orderMapper.updateByExampleSelective(any(), any())).thenReturn(1);

        assertEquals(1, service.close(List.of(1L, 2L), "测试关闭"));

        ArgumentCaptor<OmsOrderExample> query = ArgumentCaptor.forClass(OmsOrderExample.class);
        ArgumentCaptor<OmsOrderExample> update = ArgumentCaptor.forClass(OmsOrderExample.class);
        verify(orderMapper).selectByExample(query.capture());
        verify(orderMapper).updateByExampleSelective(any(), update.capture());
        assertTrue(carries(query.getValue(), "status", 0), "前置查询必须筛 status=0，实得 example 未含该条件");
        assertTrue(carries(update.getValue(), "status", 0), "UPDATE 的 WHERE 必须带 status=0（CAS），否则两句之间被支付照样关");
    }

    @Test
    @DisplayName("判据②b：CAS 少改到行（提交期间被支付）⇒ 整笔作废，历史行一条都不插")
    void casShortfallAbortsTheWholeBatch() {
        when(orderMapper.selectByExample(any())).thenReturn(List.of(order(1L, 0), order(2L, 0)));
        when(orderMapper.updateByExampleSelective(any(), any())).thenReturn(1);

        ApiException e = assertThrows(ApiException.class, () -> service.close(List.of(1L, 2L), "note"));
        assertTrue(e.getMessage().contains("已被支付"), "实得：" + e.getMessage());
        verify(historyDao, never()).insertList(any());
    }

    @Test
    @DisplayName("判据②c：空 ids ⇒ 直接返回 0（⛔ 不许走到 andIdIn(空列表) 那颗裸 500）")
    void emptyIdsNeverReachTheMapper() {
        assertEquals(0, service.close(List.of(), "note"));
        verifyNoInteractions(orderMapper);
        verifyNoInteractions(historyDao);
    }

    @Test
    @DisplayName("判据②d（阳性对照）：一条都没圈到 ⇒ 不更新、不插历史，返回 0（批181 那格不许漂）")
    void nothingClosableIsQuietZero() {
        when(orderMapper.selectByExample(any())).thenReturn(List.of());
        assertEquals(0, service.close(List.of(9L), "note"));
        verify(orderMapper, never()).updateByExampleSelective(any(), any());
        verify(historyDao, never()).insertList(any());
    }

    @Test
    @DisplayName("判据②e：正常关一单时历史行仍然按同集插入（守卫不许把正常路径一起挡掉）")
    void normalCloseStillWritesOneHistoryRow() {
        when(orderMapper.selectByExample(any())).thenReturn(List.of(order(3L, 0)));
        when(orderMapper.updateByExampleSelective(any(), any())).thenReturn(1);

        service.close(List.of(3L), "运营关闭");

        ArgumentCaptor<List<OmsOrderOperateHistory>> rows = ArgumentCaptor.forClass(List.class);
        verify(historyDao).insertList(rows.capture());
        assertEquals(1, rows.getValue().size());
        assertEquals(3L, rows.getValue().get(0).getOrderId());
        assertEquals(4, rows.getValue().get(0).getOrderStatus());
    }
}
