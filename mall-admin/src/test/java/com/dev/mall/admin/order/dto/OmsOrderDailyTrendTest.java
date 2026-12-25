package com.dev.mall.admin.order.dto;

import com.dev.mall.admin.order.dao.OmsOrderDao;
import com.dev.mall.admin.order.dto.OmsOrderDailyTrend;
import com.dev.mall.admin.order.service.impl.OmsOrderServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 订单日报（{@code OmsOrderServiceImpl.dailyTrend}）的行为测试：纯 Mockito 桩 DAO，不起任何服务。
 *
 * <p>覆盖三个易错点：① {@code days} 的夹逼（1~365，缺省 7）；② 零单的日子补 0
 * （SQL 只回有单的天，不补则前端图表横轴断档）；③ 窗口是 {@code [今天-(n-1) 00:00, 明天 00:00)}。
 */
@ExtendWith(MockitoExtension.class)
class OmsOrderDailyTrendTest {

    @Mock
    private OmsOrderDao orderDao;

    @InjectMocks
    private OmsOrderServiceImpl service;

    private static OmsOrderDailyTrend row(String date, long count, String amount) {
        OmsOrderDailyTrend r = new OmsOrderDailyTrend();
        r.setDate(date);
        r.setOrderCount(count);
        r.setOrderAmount(new BigDecimal(amount));
        return r;
    }

    @Test
    @DisplayName("days 夹逼：缺省 7 / 0→1 / 999→365 / 30 原样")
    void daysIsClamped() {
        when(orderDao.dailyTrend(any(), any())).thenReturn(Collections.emptyList());
        assertEquals(7, service.dailyTrend(null).size());
        assertEquals(1, service.dailyTrend(0).size());
        assertEquals(365, service.dailyTrend(999).size());
        assertEquals(30, service.dailyTrend(30).size());
    }

    @Test
    @DisplayName("🔴 零单的日子补 0（SQL 只回有单的天）—— 7 天里只有 2 天有单，其余 5 天必须是 0/0 而不是缺行")
    void zeroDaysAreFilledWithZero() {
        LocalDate today = LocalDate.now();
        // DAO 只回「今天」与「今天-2」两天
        when(orderDao.dailyTrend(any(), any())).thenReturn(List.of(
                row(today.minusDays(2).toString(), 3L, "30.00"),
                row(today.toString(), 5L, "88.50")));

        List<OmsOrderDailyTrend> out = service.dailyTrend(7);

        assertEquals(7, out.size(), "7 天必须回 7 行");
        // 顺序 = 从最早到今天，且日期逐日连续
        for (int i = 0; i < 7; i++) {
            assertEquals(today.minusDays(6L - i).toString(), out.get(i).getDate(), "第 " + i + " 行日期不连续");
        }
        // 有单那两天 = DAO 的值
        assertEquals(3L, out.get(4).getOrderCount());
        assertEquals(0, new BigDecimal("30.00").compareTo(out.get(4).getOrderAmount()));
        assertEquals(5L, out.get(6).getOrderCount());
        assertEquals(0, new BigDecimal("88.50").compareTo(out.get(6).getOrderAmount()));
        // 其余 5 天 = 0 / 0（不是 null、也不是缺行）
        List<Integer> zeroIdx = new ArrayList<>(List.of(0, 1, 2, 3, 5));
        for (int i : zeroIdx) {
            assertEquals(0L, out.get(i).getOrderCount(), "第 " + i + " 天应补 0 单");
            assertNotNull(out.get(i).getOrderAmount(), "第 " + i + " 天金额不许是 null");
            assertEquals(0, BigDecimal.ZERO.compareTo(out.get(i).getOrderAmount()), "第 " + i + " 天应补 0 元");
        }
    }

    @Test
    @DisplayName("窗口 = [今天-(n-1) 00:00, 明天 00:00)（左闭右开，不给 datetime 列拼 23:59:59）")
    void windowIsHalfOpenOnDayBoundaries() {
        when(orderDao.dailyTrend(any(), any())).thenReturn(Collections.emptyList());
        service.dailyTrend(7);

        ArgumentCaptor<Date> from = ArgumentCaptor.forClass(Date.class);
        ArgumentCaptor<Date> to = ArgumentCaptor.forClass(Date.class);
        org.mockito.Mockito.verify(orderDao).dailyTrend(from.capture(), to.capture());

        LocalDate today = LocalDate.now();
        assertEquals(java.sql.Timestamp.valueOf(today.minusDays(6).atStartOfDay()), from.getValue());
        assertEquals(java.sql.Timestamp.valueOf(today.plusDays(1).atStartOfDay()), to.getValue());
    }
}
