package com.dev.mall.portal.service.impl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.model.OmsCartItem;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.portal.dao.PortalProductDao;
import com.dev.mall.portal.domain.CartPromotionItem;
import com.dev.mall.portal.domain.PromotionProduct;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 批338 · 三个 NULL 拆箱的 500 家族 + 一条匿名口裸 500（台账 `plan/09` §6 A 段 7/8/9/10 行）。
 *
 * <p>四条同族：列在 DDL 里可空、写侧不保证填它，读侧却用**拆箱**比较或 {@code compareTo(null)}：
 * <ul>
 *   <li>{@code pms_product.promotion_type int(1) NULL}（mall.sql:1125）⇒ {@code promotionType == 1} NPE ⇒ 购物车整页红；</li>
 *   <li>{@code ums_member.integration int NULL}（:2728）+ register 不写它 ⇒ {@code compareTo(null)} NPE ⇒ 勾积分就 500；</li>
 *   <li>{@code sms_coupon.end_time datetime NULL}（:1789）⇒ {@code now.before(null)} NPE ⇒ 结算券列表红；</li>
 *   <li>{@code /product/detail/{坏 id}} 查完不判空就 {@code getBrandId()} ⇒ 匿名可打的裸 500。</li>
 * </ul>
 *
 * <p>🔴 现库读数（2026-10-13 18:0x，本机 {@code cm-mysql} 的 mall 库，口令不出容器）：
 * {@code promotion_type IS NULL} = <b>0</b> 行、{@code sms_coupon.end_time IS NULL} = <b>0</b> 行（潜在形状），
 * 而 {@code ums_member.integration IS NULL} = <b>34 / 46</b> 会员 ⇒ 第二条是**活体故障**，不是假想。
 */
class NullColumnGuardFamilyTest {

    // ── ① promotion_type ────────────────────────────────────────────────

    @Test
    @DisplayName("判据①a：promotionIs 对 NULL 恒假，对正确档恒真（阳性对照）")
    void promotionIsToleratesNull() {
        for (int kind : new int[]{1, 3, 4}) {
            assertFalse(OmsPromotionServiceImpl.promotionIs(null, kind), "NULL 不该命中 " + kind);
        }
        assertTrue(OmsPromotionServiceImpl.promotionIs(3, 3));
        assertFalse(OmsPromotionServiceImpl.promotionIs(3, 4), "命中别的档也算错");
        assertTrue(OmsPromotionServiceImpl.promotionIs(132, 132), "超出 Integer 缓存区间也要成立（helper 内部是拆箱比较，⛔ 不许改成 == 引用比较）");
    }

    @Test
    @DisplayName("判据①b：真链路促销计算遇到 promotion_type=NULL 的商品不再 500（改前是整页红）")
    void cartCalcSurvivesNullPromotionType() {
        OmsPromotionServiceImpl service = new OmsPromotionServiceImpl();
        PortalProductDao dao = mock(PortalProductDao.class);
        ReflectionTestUtils.setField(service, "portalProductDao", dao);

        PromotionProduct product = new PromotionProduct();
        product.setId(30L);
        product.setPromotionType(null);
        product.setGiftPoint(0);
        product.setGiftGrowth(0);
        product.setSkuStockList(new ArrayList<>());
        product.setProductLadderList(new ArrayList<>());
        product.setProductFullReductionList(new ArrayList<>());
        when(dao.getPromotionProductList(any())).thenReturn(List.of(product));

        OmsCartItem item = new OmsCartItem();
        item.setProductId(30L);
        item.setProductSkuId(1L);
        item.setQuantity(2);
        item.setPrice(new BigDecimal("99.00"));

        List<CartPromotionItem> result = assertDoesNotThrow(() -> service.calcCartPromotion(List.of(item)));
        assertEquals(1, result.size(), "摘不出去也不能丢行（P-22-b 的口径：降级行仍要出现在结果里）");
        assertEquals(0, result.get(0).getReduceAmount().signum(), "没有促销类型就是零优惠，⛔ 不许是负数或整价");
        assertEquals("无优惠", result.get(0).getPromotionMessage());
    }

    // ── ② ums_member.integration ────────────────────────────────────────

    @Test
    @DisplayName("判据②a：持有列为 NULL ⇒ 按 0 计（⛔ 不许 NPE），勾了积分就是「不可用」")
    void nullIntegrationCountsAsZero() {
        assertFalse(OmsPortalOrderServiceImpl.hasEnoughIntegration(5, null));
        assertFalse(OmsPortalOrderServiceImpl.hasEnoughIntegration(null, 100), "入参缺失同样算不可用");
        assertTrue(OmsPortalOrderServiceImpl.hasEnoughIntegration(0, null), "用 0 分不越界");
        assertTrue(OmsPortalOrderServiceImpl.hasEnoughIntegration(5, 5), "边界：刚好够");
    }

    // ── ③ sms_coupon.end_time ───────────────────────────────────────────

    @Test
    @DisplayName("判据③：无截止日的券按「不过期」处理；过期与未到期的方向不许漂")
    void nullEndTimeMeansNeverExpires() {
        Date now = new Date();
        assertTrue(UmsMemberCouponServiceImpl.notExpired(null, now), "end_time 为 NULL = 不过期");
        assertTrue(UmsMemberCouponServiceImpl.notExpired(new Date(now.getTime() + 60_000L), now));
        assertFalse(UmsMemberCouponServiceImpl.notExpired(new Date(now.getTime() - 60_000L), now));
    }

    // ── ④ /product/detail/{坏 id} ───────────────────────────────────────

    @Test
    @DisplayName("判据④a：查不到商品 ⇒ 业务失败「商品不存在或已删除」，⛔ 不许是 NPE/裸 500")
    void missingProductFailsAsBusinessError() {
        PmsPortalProductServiceImpl service = new PmsPortalProductServiceImpl();
        PmsProductMapper productMapper = mock(PmsProductMapper.class);
        when(productMapper.selectByPrimaryKey(99999999L)).thenReturn(null);
        ReflectionTestUtils.setField(service, "productMapper", productMapper);

        ApiException e = assertThrows(ApiException.class, () -> service.detail(99999999L));
        assertTrue(e.getMessage().contains("商品不存在"), "实得：" + e.getMessage());
    }

    @Test
    @DisplayName("判据④b：软删商品（delete_status=1）也归同一句，而不是继续往下取品牌")
    void deletedProductFailsToo() {
        PmsPortalProductServiceImpl service = new PmsPortalProductServiceImpl();
        PmsProductMapper productMapper = mock(PmsProductMapper.class);
        PmsProduct deleted = new PmsProduct();
        deleted.setId(8L);
        deleted.setDeleteStatus(1);
        when(productMapper.selectByPrimaryKey(8L)).thenReturn(deleted);
        ReflectionTestUtils.setField(service, "productMapper", productMapper);

        assertThrows(ApiException.class, () -> service.detail(8L));
    }

    @Test
    @DisplayName("判据④c（反向格）：在册商品不许被这道新守卫误挡（后续 mapper 没桩也不能报「商品不存在」）")
    void liveProductIsNotBlockedByTheNewGuard() {
        PmsPortalProductServiceImpl service = new PmsPortalProductServiceImpl();
        PmsProductMapper productMapper = mock(PmsProductMapper.class);
        PmsProduct live = new PmsProduct();
        live.setId(9L);
        live.setDeleteStatus(0);
        live.setBrandId(1L);
        live.setPromotionType(null);
        when(productMapper.selectByPrimaryKey(9L)).thenReturn(live);
        ReflectionTestUtils.setField(service, "productMapper", productMapper);

        // 后续 mapper 全没桩 ⇒ 这一句大概率在别处炸，但**绝不能**是我这道守卫的「商品不存在或已删除」
        RuntimeException ex = assertThrows(RuntimeException.class, () -> service.detail(9L));
        assertFalse(String.valueOf(ex.getMessage()).contains("商品不存在"),
                "在册商品被新守卫误挡 ⇒ " + ex);
    }
}
