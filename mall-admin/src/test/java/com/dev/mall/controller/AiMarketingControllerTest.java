package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.component.AiMarketingCouponWriter;
import com.dev.mall.dto.AiMarketingConfirmRequest;
import com.dev.mall.dto.SmsCouponParam;
import com.dev.mall.service.UmsAdminService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AI 营销确认接口（{@code POST /ai/marketing/confirm}）的准入与写库行为：
 * 营销权限、登录会话、券形状三道校验全部通过后，才允许通过守卫式写口 {@link AiMarketingCouponWriter}
 * 落库（由它内部再调用券的创建逻辑）。
 *
 * <p>重点是反向验证：任一校验不通过时，{@code couponWriter.write} 一次都不能被调用——
 * 那会真的往券表写一行。正向路径由
 * {@code exchangesWhenEverythingChecksOutAndRebuildsThePayloadServerSide} 作为对照。
 */
class AiMarketingControllerTest {

    private UmsAdminService umsAdminService;
    private AiMarketingCouponWriter couponWriter;
    private AiMarketingController controller;

    @BeforeEach
    void setUp() {
        umsAdminService = mock(UmsAdminService.class);
        couponWriter = mock(AiMarketingCouponWriter.class);
        controller = new AiMarketingController();
        ReflectionTestUtils.setField(controller, "umsAdminService", umsAdminService);
        ReflectionTestUtils.setField(controller, "couponWriter", couponWriter);
    }

    private static UserDto user(Long id, String... permissions) {
        List<String> list = new ArrayList<>(List.of(permissions));
        return UserDto.builder().id(id).username("op").permissionList(list).build();
    }

    private static AiMarketingConfirmRequest request(Integer kind) {
        return new AiMarketingConfirmRequest("国庆满减券", kind, new BigDecimal("50"), null,
                new BigDecimal("500"), 3, null, 100);
    }

    /** 折扣券形状：用 {@code percent}（单位「折」），{@code amount} 留空。 */
    private static AiMarketingConfirmRequest discountRequest(BigDecimal percent) {
        return new AiMarketingConfirmRequest("国庆折扣券", 1, null, percent,
                new BigDecimal("500"), 3, null, 100);
    }

    @Test
    void withoutMarketingPermissionNothingIsWritten() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L, "1:商品品牌管理"));

        CommonResult<Map<String, Object>> result = controller.confirm(request(0));

        assertTrue(result.getCode() != 200);
        verify(couponWriter, never()).write(any());
    }

    @Test
    void withoutSessionNothingIsWritten() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(null);

        assertTrue(controller.confirm(request(0)).getCode() != 200);
        verify(couponWriter, never()).write(any());
    }

    @Test
    void unsupportedShapeIsRejectedBeforeAnyWrite() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L, "13:优惠券管理"));

        // 限定商品的券需要写 sms_coupon_product_relation 关联表，本版未支持：明确拒绝，不能错映射成全场通用
        AiMarketingConfirmRequest scoped = new AiMarketingConfirmRequest("限定商品券", 0, new BigDecimal("50"),
                null, new BigDecimal("500"), 3, 26L, 100);

        CommonResult<Map<String, Object>> result = controller.confirm(scoped);

        assertTrue(result.getCode() != 200);
        assertTrue(String.valueOf(result.getMessage()).contains("全场通用"), result.getMessage());
        verify(couponWriter, never()).write(any());
    }

    @Test
    void discountPercentOutsideBoundsIsRejectedBeforeAnyWrite() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L, "13:优惠券管理"));

        // 折扣券已支持，反向验证改为数值边界检查：低于下限（0.99）与高于上限（9.91）都要拒
        assertTrue(controller.confirm(discountRequest(new BigDecimal("0.99"))).getCode() != 200);
        assertTrue(controller.confirm(discountRequest(new BigDecimal("9.91"))).getCode() != 200);
        verify(couponWriter, never()).write(any());
    }

    @Test
    void exchangesWhenEverythingChecksOutAndRebuildsThePayloadServerSide() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L, "13:优惠券管理"));
        doAnswer(invocation -> {
            ((SmsCouponParam) invocation.getArgument(0)).setId(42L);
            return null;
        }).when(couponWriter).write(any());

        CommonResult<Map<String, Object>> result = controller.confirm(request(0));

        assertEquals(200, result.getCode());
        assertEquals(42L, result.getData().get("couponId"));

        ArgumentCaptor<SmsCouponParam> captor = ArgumentCaptor.forClass(SmsCouponParam.class);
        verify(couponWriter).write(captor.capture());
        SmsCouponParam sent = captor.getValue();
        // 写口收到的是服务端重建后的参数：type 表示券种类、useType 固定为全场通用，必填字段不得为空
        assertEquals(0, sent.getType());
        assertEquals(0, sent.getUseType());
        assertEquals(1, sent.getPerLimit());
        assertNotNull(sent.getPublishCount());
        assertNotNull(sent.getEnableTime());
        assertEquals(new BigDecimal("50"), sent.getAmount());
        assertEquals("AI 营销建议（运营确认后落库）", sent.getNote());
        assertNull(sent.getDiscount(), "满减券的 discount 必须是 NULL（两列各占一半，⛔ 不许两列都写）");
    }

    @Test
    void discountCouponCarriesPercentIntoTheDiscountColumnOnly() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L, "13:优惠券管理"));
        doAnswer(invocation -> {
            ((SmsCouponParam) invocation.getArgument(0)).setId(77L);
            return null;
        }).when(couponWriter).write(any());

        CommonResult<Map<String, Object>> result = controller.confirm(discountRequest(new BigDecimal("8.50")));

        assertEquals(200, result.getCode());
        assertEquals(77L, result.getData().get("couponId"));

        ArgumentCaptor<SmsCouponParam> captor = ArgumentCaptor.forClass(SmsCouponParam.class);
        verify(couponWriter).write(captor.capture());
        SmsCouponParam sent = captor.getValue();
        assertEquals(0, new BigDecimal("8.50").compareTo(sent.getDiscount()), "percent 原样进 discount（单位：折）");
        assertNull(sent.getAmount(), "🔴 折扣券的 amount 必须是 NULL（NULL 才是「非满减券」的判据）");
        assertEquals(0, sent.getType(), "⛔ 折扣不许写成 type=1（那是「会员赠券」）");
    }

    @Test
    void zeroAffectedRowsIsReportedAsFailure() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L, "15: 限时购活动管理"));
        doThrow(new IllegalStateException("优惠券没落库成功（影响行数为 0）")).when(couponWriter).write(any());

        CommonResult<Map<String, Object>> result = controller.confirm(request(0));

        assertTrue(result.getCode() != 200);
    }

    @Test
    void missingDiscountColumnIsSurfacedVerbatim() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L, "13:优惠券管理"));
        doThrow(new IllegalStateException("券表还没有 discount 列（sms_coupon.discount）⇒ 折扣券先别落库，"
                + "请先执行 docs/backend/ai-marketing-discount-change-order.md §2 的 DDL"))
                .when(couponWriter).write(any());

        CommonResult<Map<String, Object>> result = controller.confirm(discountRequest(new BigDecimal("8.50")));

        assertTrue(result.getCode() != 200);
        assertTrue(String.valueOf(result.getMessage()).contains("discount 列"), result.getMessage());
    }
}
