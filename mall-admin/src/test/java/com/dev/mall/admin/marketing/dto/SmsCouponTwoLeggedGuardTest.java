package com.dev.mall.admin.marketing.dto;

import com.dev.mall.admin.marketing.service.impl.SmsCouponServiceImpl;

import com.dev.mall.admin.marketing.service.SmsCouponDiscountWriter;
import com.dev.mall.admin.marketing.dao.SmsCouponDao;
import com.dev.mall.admin.marketing.dao.SmsCouponDiscountDao;
import com.dev.mall.admin.marketing.dto.SmsCouponParam;
import com.dev.mall.mapper.SmsCouponMapper;
import com.dev.mall.model.SmsCoupon;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 券服务层对「一张券只能是一种类型」这条不变量的守卫测试（纯 Mockito，不启动 Spring）。
 *
 * <p>防止的缺陷是静默算错钱，不只是展示问题。该不变量要求折扣券 {@code amount=NULL}、满减券
 * {@code discount=NULL}，此前只在 AI 建券入口成立：后台 {@code update} 走固定列清单的
 * {@code updateByPrimaryKey}（无条件写 {@code amount}），折扣补写又只在"传了折扣时"才动 {@code discount}，
 * 因此给一张折扣券填上抵扣金额后，读回来 {@code amount=50} 与 {@code discount=8.50} 会同时成立。
 * 而下单计费 {@code OmsPortalOrderServiceImpl.couponBenefit} 优先按 discount 计算，后台读接口当时又不返回
 * discount，结果界面显示"减 50"、实际按八五折算，且不报任何错。
 *
 * <p>守卫必须发生在任何写 SQL 之前，因此用 {@code verify(never())} 断言调用顺序，而不是只看"结果为零"：
 * {@code SmsCouponService} 接口上有 {@code @Transactional}，守卫若晚一步，异常照样抛、写入照样回滚，
 * 对调用方的可见结果完全相同，只有"这条 SQL 到底有没有被调"能分辨两种实现。
 */
class SmsCouponTwoLeggedGuardTest {

    private SmsCouponMapper couponMapper;
    private SmsCouponDao couponDao;
    private SmsCouponDiscountDao discountDao;
    private SmsCouponServiceImpl service;

    @BeforeEach
    void setUp() {
        couponMapper = mock(SmsCouponMapper.class);
        couponDao = mock(SmsCouponDao.class);
        discountDao = mock(SmsCouponDiscountDao.class);
        SmsCouponDiscountWriter writer = new SmsCouponDiscountWriter();
        ReflectionTestUtils.setField(writer, "smsCouponDiscountDao", discountDao);
        service = new SmsCouponServiceImpl();
        ReflectionTestUtils.setField(service, "couponMapper", couponMapper);
        ReflectionTestUtils.setField(service, "couponDao", couponDao);
        ReflectionTestUtils.setField(service, "discountWriter", writer);
        ReflectionTestUtils.setField(service, "discountDao", discountDao);
        // update() 现在会先确认这张券存在（此前不查：给一个不存在的 id 也会照删关系表、还把整行写空），
        // 因此夹具补一行"库里现值"；本类要验证的点（守卫排在任何写之前）不受影响
        SmsCoupon existing = new SmsCoupon();
        existing.setId(66L);
        existing.setUseType(0);
        when(couponMapper.selectByPrimaryKey(66L)).thenReturn(existing);
    }

    /** 后台表单形状的最小集：{@code useType=0} 全场通用（{@code update} 会读 {@code getUseType()}，不能为 null）。 */
    private static SmsCouponParam formParam(String amount, String discount) {
        SmsCouponParam p = new SmsCouponParam();
        p.setName("后台券");
        p.setUseType(0);
        p.setPublishCount(10);
        p.setAmount(amount == null ? null : new BigDecimal(amount));
        p.setDiscount(discount == null ? null : new BigDecimal(discount));
        return p;
    }

    private static SmsCoupon row(long id, String discount) {
        SmsCoupon coupon = new SmsCoupon();
        coupon.setId(id);
        coupon.setDiscount(discount == null ? null : new BigDecimal(discount));
        return coupon;
    }

    @Test
    @DisplayName("批158 判据①：建券时自己就送「抵扣金额 + 折扣」两条腿 ⇒ 在 insert 之前拒，且连探列都不发生")
    void createWithBothLegsIsRejectedBeforeInsert() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.create(formParam("50", "8.50")));

        assertTrue(e.getMessage().contains("已经在按折扣算钱"), "要说清为什么抵扣金额不会生效，实得：" + e.getMessage());
        assertTrue(e.getMessage().contains("ai-marketing-discount-change-order"), "还要指到该看哪份件");
        verify(couponMapper, never()).insert(any());
        verify(discountDao, never()).countDiscountColumn();
        verify(discountDao, never()).updateDiscount(any(), any());
    }

    @Test
    @DisplayName("批158 判据②：库里现值是折扣券，这次填了抵扣金额 ⇒ 在 updateByPrimaryKey 之前拒（⛔ 不许留下两条腿）")
    void updatingADiscountCouponWithAnAmountIsRejectedBeforeWrite() {
        when(discountDao.countDiscountColumn()).thenReturn(1);
        when(discountDao.selectDiscounts(anyList()))
                .thenReturn(Collections.singletonList(row(66L, "8.50")));

        SmsCouponParam param = formParam("50", null);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> service.update(66L, param));

        assertTrue(e.getMessage().contains("已经在按折扣算钱"), e.getMessage());
        verify(couponMapper, never()).updateByPrimaryKeySelective(any());
        verify(discountDao, never()).updateDiscount(any(), any());
    }

    @Test
    @DisplayName("批158 判据③：只是改名字（amount 为空）⇒ 放行，且连探列都不发生、discount 一列都不动（改前行为逐字不变）")
    void renamingADiscountCouponCostsZeroExtraSql() {
        when(couponMapper.updateByPrimaryKeySelective(any())).thenReturn(1);

        assertEquals(1, service.update(66L, formParam(null, null)));

        verify(discountDao, never()).countDiscountColumn();
        verify(discountDao, never()).selectDiscounts(anyList());
        verify(discountDao, never()).updateDiscount(any(), any());
        verify(couponMapper).updateByPrimaryKeySelective(any());
    }

    @Test
    @DisplayName("批158 判据④：未迁移库（列不在）上给满减券填抵扣金额 ⇒ 放行，且⛔ 一次都不引用 discount 列")
    void unmigratedLibraryNeverReferencesTheDiscountColumn() {
        when(discountDao.countDiscountColumn()).thenReturn(0);
        when(couponMapper.updateByPrimaryKeySelective(any())).thenReturn(1);

        assertEquals(1, service.update(66L, formParam("50", null)));

        verify(discountDao, never()).selectDiscounts(anyList());
        verify(couponMapper).updateByPrimaryKeySelective(any());
    }

    @Test
    @DisplayName("批158 判据⑤：表单把空字段回传成 0 ⇒ 不算「声明满减」，不许把折扣券的改名编辑误拦掉")
    void zeroAmountIsNotADeclaredBenefit() {
        when(couponMapper.updateByPrimaryKeySelective(any())).thenReturn(1);

        assertEquals(1, service.update(66L, formParam("0", null)));

        verify(discountDao, never()).countDiscountColumn();
        verify(couponMapper).updateByPrimaryKeySelective(any());
    }

    @Test
    @DisplayName("批158 判据⑥：列在 ⇒ 后台列表把 discount 守卫式填回（改前这一列因不在 Base_Column_List 而恒 NULL）")
    void listEchoesTheDiscountWhenTheColumnExists() {
        List<SmsCoupon> coupons = new ArrayList<>(Arrays.asList(row(11L, null), row(12L, null)));
        when(couponMapper.selectByExample(any())).thenReturn(coupons);
        when(discountDao.countDiscountColumn()).thenReturn(1);
        when(discountDao.selectDiscounts(anyList()))
                .thenReturn(Collections.singletonList(row(12L, "8.50")));

        List<SmsCoupon> result = service.list("IT", 0, 10, 1);

        assertNotNull(result.get(1).getDiscount(), "🔴 后台必须看得见这张券是折扣券");
        assertEquals(new BigDecimal("8.50"), result.get(1).getDiscount());
        assertNull(result.get(0).getDiscount(), "满减券照旧没有这一格（阳性对照）");
    }

    @Test
    @DisplayName("批158 判据⑦：未迁移库上查详情 ⇒ 不填这一格，且⛔ 连 selectDiscounts 都不被调（没这条会 Unknown column）")
    void getItemOnUnmigratedLibraryDoesNotTouchTheColumn() {
        SmsCouponParam stored = new SmsCouponParam();
        stored.setId(12L);
        when(couponDao.getItem(12L)).thenReturn(stored);
        when(discountDao.countDiscountColumn()).thenReturn(0);

        SmsCouponParam result = service.getItem(12L);

        assertNull(result.getDiscount());
        verify(discountDao, never()).selectDiscounts(anyList());
    }
}
