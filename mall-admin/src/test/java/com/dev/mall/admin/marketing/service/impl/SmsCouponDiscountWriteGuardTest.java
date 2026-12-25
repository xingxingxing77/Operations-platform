package com.dev.mall.admin.marketing.service.impl;

import com.dev.mall.admin.marketing.service.impl.SmsCouponServiceImpl;

import com.dev.mall.admin.marketing.service.SmsCouponDiscountWriter;
import com.dev.mall.admin.marketing.dao.SmsCouponDiscountDao;
import com.dev.mall.admin.marketing.dto.SmsCouponParam;
import com.dev.mall.mapper.SmsCouponMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 折扣券落库守卫在券服务层的单元测试（不起 Spring 容器，纯 Mockito）。
 *
 * <p>为什么单开一类：守卫从 AI 专用的 {@code SmsCouponDiscountWriter} 下沉到
 * {@code SmsCouponServiceImpl.create/update} 之后，后台表单建券这条链才第一次被覆盖。要钉住的三条性质：
 * <ol>
 *   <li>在 insert 之前拒绝——discount 列不存在时 {@code insert} 一次都不许被调（不许建出 {@code amount=NULL} 的空壳券）；
 *       这一条只能靠调用顺序证明，所以断言用 {@code verify(never())} 而不是异常类型；</li>
 *   <li>满减券不多发一行 SQL——{@code discount == null} 时连「探测列是否存在」都不应发生（与守卫加入前的行为完全一致）；</li>
 *   <li>列存在则建券后必须补写折扣；补写影响行数为 0 时抛异常（由接口上的 {@code @Transactional} 回滚，不留半成品）。</li>
 * </ol>
 */
class SmsCouponDiscountWriteGuardTest {

    private SmsCouponMapper couponMapper;
    private SmsCouponDiscountDao discountDao;
    private SmsCouponServiceImpl service;

    @BeforeEach
    void setUp() {
        couponMapper = mock(SmsCouponMapper.class);
        discountDao = mock(SmsCouponDiscountDao.class);
        SmsCouponDiscountWriter writer = new SmsCouponDiscountWriter();
        ReflectionTestUtils.setField(writer, "smsCouponDiscountDao", discountDao);
        service = new SmsCouponServiceImpl();
        ReflectionTestUtils.setField(service, "couponMapper", couponMapper);
        ReflectionTestUtils.setField(service, "discountWriter", writer);
    }

    private static SmsCouponParam discountParam(String discount) {
        SmsCouponParam p = new SmsCouponParam();
        p.setName("后台折扣券");
        p.setDiscount(discount == null ? null : new BigDecimal(discount));
        p.setPublishCount(10);
        p.setUseType(0);
        return p;
    }

    @Test
    @DisplayName("批156 判据①：未迁移库上建折扣券 ⇒ 在 insert 之前就拒（insert 一次都没被调）")
    void discountCouponOnUnmigratedLibraryIsRejectedBeforeInsert() {
        when(discountDao.countDiscountColumn()).thenReturn(0);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.create(discountParam("8.50")));

        assertTrue(e.getMessage().contains("discount 列"), "拒的话要说清缺哪一列，实得：" + e.getMessage());
        assertTrue(e.getMessage().contains("ai-marketing-discount-change-order"), "还要指到该执行哪份件");
        verify(couponMapper, never()).insert(any());
        verify(discountDao, never()).updateDiscount(any(), any());
    }

    @Test
    @DisplayName("批156 判据②：满减券（discount == null）连探列都不发生，insert 照旧一次 —— 改前行为逐字不变")
    void amountCouponNeverTouchesTheDiscountColumn() {
        when(couponMapper.insert(any())).thenReturn(1);

        assertEquals(1, service.create(discountParam(null)));

        verify(discountDao, never()).countDiscountColumn();
        verify(discountDao, never()).updateDiscount(any(), any());
        verify(couponMapper).insert(any());
    }

    @Test
    @DisplayName("批156 判据③：列在 ⇒ 建完补写那一列（带 id 与折扣值）；影响行数 0 ⇒ 抛")
    void discountCouponOnMigratedLibraryWritesTheColumnAfterInsert() {
        when(discountDao.countDiscountColumn()).thenReturn(1);
        when(couponMapper.insert(any())).thenAnswer(inv -> {
            ((SmsCouponParam) inv.getArgument(0)).setId(77L);
            return 1;
        });
        when(discountDao.updateDiscount(anyLong(), any())).thenReturn(1);

        assertEquals(1, service.create(discountParam("8.50")));

        verify(discountDao).updateDiscount(77L, new BigDecimal("8.50"));
    }

    @Test
    @DisplayName("批156 判据④：折扣补写影响行数 0 ⇒ 抛（外层 @Transactional 回滚，不留空壳券）")
    void zeroAffectedRowsOnDiscountWriteFailsLoud() {
        when(discountDao.countDiscountColumn()).thenReturn(1);
        when(couponMapper.insert(any())).thenReturn(1);
        when(discountDao.updateDiscount(anyLong(), any())).thenReturn(0);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.create(discountParam("8.50")));

        assertTrue(e.getMessage().contains("影响行数"), e.getMessage());
    }
}
