package com.dev.mall.portal.service.impl;

import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.SmsCouponMapper;
import com.dev.mall.mapper.SmsCouponProductCategoryRelationMapper;
import com.dev.mall.mapper.SmsCouponProductRelationMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.SmsCoupon;
import com.dev.mall.model.SmsCouponProductRelation;
import com.dev.mall.portal.dao.SmsCouponDiscountDao;
import com.dev.mall.portal.dao.SmsCouponHistoryDao;
import com.dev.mall.portal.domain.SmsCouponDiscountRow;
import com.dev.mall.portal.domain.SmsCouponHistoryDetail;
import com.dev.mall.portal.service.UmsMemberService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 批161 · C 端券读口的折扣回显判据（A 档零服务、纯 Mockito）。
 *
 * <p>🔴 这批的结论是被**自家变异台改写的**，不是想通的：原计划给「我的券」也加上守卫式回显，
 * 但把 {@code list()} 里那道调用摘掉之后 **IT 仍 2/2 绿**（变异 M1 在 IT 层存活）⇒ 现证
 * {@code getCouponList} 是 {@code SELECT c.*}，而 MyBatis 默认 {@code autoMappingBehavior=PARTIAL}
 * 会把 resultMap 没显式映射的列**自动映射**进 {@code SmsCoupon.discount} ⇒ 那一格本来就带得回来，
 * 加回显等于**每次查我的券白多两条 SQL**。⇒ 判据① 因此反过来钉「这条不多查」。
 *
 * <p>真缺折扣的只有两条：**显式列清单**的 SQL —— ② {@code listByProduct} 走
 * {@code selectByExample ⇒ Base_Column_List}（批152 刻意不含该列），③ {@code getDetailList}（批154 已修）。
 * 而②改前的后果是实打实的：折扣券的 {@code amount} 恒为 NULL（批153 的不变量）⇒ 商品详情页「可领券」
 * 把一张八五折券显示成"0 元券"。
 *
 * <p>另一发存活变异（M4）也进了台账：{@code CollUtil.isEmpty} 那道早退是**死代码**（承重的是
 * {@code withId.isEmpty()}）⇒ 已删，判据④ 现在钉的是真承重那一格。
 */
class MemberCouponDiscountReadTest {

    private SmsCouponMapper couponMapper;
    private SmsCouponProductRelationMapper relationMapper;
    private SmsCouponProductCategoryRelationMapper categoryMapper;
    private PmsProductMapper productMapper;
    private SmsCouponDiscountDao discountDao;
    private UmsMemberCouponServiceImpl service;

    @BeforeEach
    void setUp() {
        couponMapper = mock(SmsCouponMapper.class);
        relationMapper = mock(SmsCouponProductRelationMapper.class);
        categoryMapper = mock(SmsCouponProductCategoryRelationMapper.class);
        productMapper = mock(PmsProductMapper.class);
        discountDao = mock(SmsCouponDiscountDao.class);
        service = new UmsMemberCouponServiceImpl();
        ReflectionTestUtils.setField(service, "memberService", mock(UmsMemberService.class));
        ReflectionTestUtils.setField(service, "couponHistoryDao", mock(SmsCouponHistoryDao.class));
        ReflectionTestUtils.setField(service, "couponMapper", couponMapper);
        ReflectionTestUtils.setField(service, "couponProductRelationMapper", relationMapper);
        ReflectionTestUtils.setField(service, "couponProductCategoryRelationMapper", categoryMapper);
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        ReflectionTestUtils.setField(service, "smsCouponDiscountDao", discountDao);
    }

    private static SmsCoupon coupon(long id, String amount) {
        SmsCoupon c = new SmsCoupon();
        c.setId(id);
        c.setAmount(amount == null ? null : new BigDecimal(amount));
        c.setUseType(0);
        c.setMinPoint(BigDecimal.ZERO);
        c.setStartTime(new Date(System.currentTimeMillis() - 3600_000L));
        c.setEndTime(new Date(System.currentTimeMillis() + 3 * 86400_000L));
        return c;
    }

    private static SmsCouponDiscountRow row(long couponId, String discount) {
        SmsCouponDiscountRow r = new SmsCouponDiscountRow();
        r.setCouponId(couponId);
        r.setDiscount(discount == null ? null : new BigDecimal(discount));
        return r;
    }

    /** 让 {@code listByProduct} 真走到 {@code selectByExample}：关联表必须命中一张券（否则 :252 提前 return 空表）。 */
    private void productWithCoupon(long productId, long couponId) {
        PmsProduct product = new PmsProduct();
        product.setId(productId);
        product.setProductCategoryId(19L);
        when(productMapper.selectByPrimaryKey(productId)).thenReturn(product);
        SmsCouponProductRelation rel = new SmsCouponProductRelation();
        rel.setCouponId(couponId);
        when(relationMapper.selectByExample(any())).thenReturn(List.of(rel));
        when(categoryMapper.selectByExample(any())).thenReturn(List.of());
    }

    @Test
    @DisplayName("批161 判据①：「我的券」这条⛔ 不许走守卫式回显（M1 存活现证它靠 auto-mapping 就有值，加上去就是每次多两条 SQL）")
    void memberCouponListMustNotPayForARedundantProbe() {
        com.dev.mall.model.UmsMember member = new com.dev.mall.model.UmsMember();
        member.setId(7L);
        UmsMemberService memberService = (UmsMemberService) ReflectionTestUtils.getField(service, "memberService");
        SmsCouponHistoryDao historyDao = (SmsCouponHistoryDao) ReflectionTestUtils.getField(service, "couponHistoryDao");
        when(memberService.getCurrentMember()).thenReturn(member);
        // 券照旧回得来（这里给一张折扣券形状），但值由 SQL 的 `SELECT c.*` + PARTIAL 自动映射负责，不是靠本仓再查一遍
        when(historyDao.getCouponList(7L, 0)).thenReturn(new ArrayList<>(List.of(coupon(11L, null))));

        List<SmsCoupon> out = service.list(0);

        assertEquals(1, out.size(), "前置：这张券得回得来（否则下面的『不多查』是恒真）");
        verify(discountDao, never()).countDiscountColumn();
        verify(discountDao, never()).selectDiscounts(anyList());
    }

    @Test
    @DisplayName("批161 判据②：列在 ⇒ 商品详情「可领券」把折扣按 id 填回（改前 Base_Column_List 没这列 ⇒ 恒 NULL，顾客看到 0 元券）")
    void listByProductEchoesDiscountWhenColumnExists() {
        productWithCoupon(36L, 21L);
        when(couponMapper.selectByExample(any()))
                .thenReturn(new ArrayList<>(List.of(coupon(21L, null), coupon(22L, "50"))));
        when(discountDao.countDiscountColumn()).thenReturn(1);
        when(discountDao.selectDiscounts(anyList())).thenReturn(List.of(row(21L, "8.50")));

        List<SmsCoupon> out = service.listByProduct(36L);

        assertEquals(2, out.size(), "前置：这一页得真拿到两张券（否则下面的断言恒真）");
        assertEquals(new BigDecimal("8.50"), out.get(0).getDiscount(), "🔴 折扣券必须带出折扣");
        assertNull(out.get(1).getDiscount(), "满减券照旧没有这一格（阳性对照）");
        assertEquals(new BigDecimal("50"), out.get(1).getAmount(), "回显不许把满减券的 amount 挤掉");
    }

    @Test
    @DisplayName("批161 判据③：未迁移库（探列=0）⇒ 值仍 NULL 且⛔ 连 selectDiscounts 都不被调（否则每次查这页都 Unknown column）")
    void unmigratedLibraryNeverReferencesTheColumn() {
        productWithCoupon(36L, 21L);
        when(couponMapper.selectByExample(any())).thenReturn(new ArrayList<>(List.of(coupon(21L, "20"))));
        when(discountDao.countDiscountColumn()).thenReturn(0);

        List<SmsCoupon> out = service.listByProduct(36L);

        assertNull(out.get(0).getDiscount());
        assertEquals(new BigDecimal("20"), out.get(0).getAmount(), "改前行为逐字不变");
        verify(discountDao, never()).selectDiscounts(anyList());
    }

    @Test
    @DisplayName("批161 判据④：空表 ⇒ 连探列都不发生（承重的是 withId.isEmpty() 那一格 —— M4 现证另一道早退是死代码）")
    void emptyCouponListCostsZeroExtraSql() {
        productWithCoupon(36L, 21L);
        when(couponMapper.selectByExample(any())).thenReturn(new ArrayList<>());

        assertEquals(0, service.listByProduct(36L).size());

        verify(discountDao, never()).countDiscountColumn();
        verify(discountDao, never()).selectDiscounts(anyList());
    }

    @Test
    @DisplayName("批161 判据⑤：重构没弄坏批154 那条购物车路径（fillDiscounts 现在只是委托，仍把折扣填进 detail.coupon）")
    void cartPathStillGetsTheDiscountAfterTheRefactor() {
        SmsCouponHistoryDetail detail = new SmsCouponHistoryDetail();
        detail.setCouponId(31L);
        detail.setCoupon(coupon(31L, null));
        detail.setProductRelationList(new ArrayList<>());
        detail.setCategoryRelationList(new ArrayList<>());
        SmsCouponHistoryDao historyDao = (SmsCouponHistoryDao) ReflectionTestUtils.getField(service, "couponHistoryDao");
        when(historyDao.getDetailList(any())).thenReturn(new ArrayList<>(List.of(detail)));
        when(discountDao.countDiscountColumn()).thenReturn(1);
        when(discountDao.selectDiscounts(anyList())).thenReturn(List.of(row(31L, "7.70")));
        com.dev.mall.model.UmsMember member = new com.dev.mall.model.UmsMember();
        member.setId(7L);
        UmsMemberService memberService = (UmsMemberService) ReflectionTestUtils.getField(service, "memberService");
        when(memberService.getCurrentMember()).thenReturn(member);

        List<SmsCouponHistoryDetail> out = service.listCart(new ArrayList<>(), 1);

        assertEquals(new BigDecimal("7.70"), out.get(0).getCoupon().getDiscount(),
                "🔴 钱路那条读口不能因为抽公共方法而丢掉折扣（批154 的判据在 IT 里，这里守重构）");
    }
}
