package com.dev.mall.portal.marketing.service.impl;

import com.dev.mall.portal.marketing.service.impl.UmsMemberCouponServiceImpl;

import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.SmsCouponMapper;
import com.dev.mall.mapper.SmsCouponProductCategoryRelationMapper;
import com.dev.mall.mapper.SmsCouponProductRelationMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.SmsCoupon;
import com.dev.mall.model.SmsCouponProductRelation;
import com.dev.mall.portal.marketing.dao.SmsCouponDiscountDao;
import com.dev.mall.portal.marketing.dao.SmsCouponHistoryDao;
import com.dev.mall.portal.marketing.dto.SmsCouponDiscountRow;
import com.dev.mall.portal.marketing.dto.SmsCouponHistoryDetail;
import com.dev.mall.portal.member.service.UmsMemberService;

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
 * C 端券读口对 {@code SmsCoupon.discount}（折扣字段）的回显行为（纯 Mockito 单元测试，不依赖容器）。
 *
 * <p>关键背景：「我的券」列表 {@code getCouponList} 的 SQL 是 {@code SELECT c.*}，MyBatis 默认的
 * {@code autoMappingBehavior=PARTIAL} 会把结果集中 resultMap 未显式声明的列自动映射进实体，
 * 所以这条路径本来就带得回折扣值——再补一次守卫式回显查询只会让每次查券多两条 SQL。
 * 因此第一条测试固定的是「这条路径不多查」。
 *
 * <p>真正缺折扣的是显式列出列清单的 SQL：{@code listByProduct} 走 {@code selectByExample}
 * （其 Base_Column_List 不含 discount 列）。修复前折扣券的 {@code amount} 恒为 NULL，
 * 商品详情页「可领券」会把一张八五折券显示成 0 元券；购物车详情路径 {@code getDetailList} 已同样修复。
 *
 * <p>另有一处历史遗留：{@code CollUtil.isEmpty} 那道早退分支是死代码（真正生效的是
 * {@code withId.isEmpty()}），已删除；对应测试固定的是仍生效的那道早退。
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

    /** 让 {@code listByProduct} 真正走到 {@code selectByExample}：商品关联表必须命中一张券，否则方法在查券之前就提前返回空表。 */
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
        // 券照旧回得来（这里给一张折扣券形状），但折扣值由 SQL 的 SELECT c.* 加 MyBatis 自动映射带回，不是靠本服务再查一遍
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
