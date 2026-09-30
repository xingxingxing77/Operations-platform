package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.dto.AiMarketingConfirmRequest;
import com.dev.mall.dto.SmsCouponParam;
import com.dev.mall.service.SmsCouponService;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 批77-4 · 落库口（{@code POST /ai/marketing/confirm}）的三道门判据。
 *
 * <p>主角仍是**反证**：没权限 / 没会话 / 形状不支持时，**一次都不许调 {@code couponService.create}**
 * —— 那是真的会往券表写一行。每条反证都配阳性对照（{@code exchangesWhenEverythingChecksOut}）。
 */
class AiMarketingControllerTest {

    private UmsAdminService umsAdminService;
    private SmsCouponService couponService;
    private AiMarketingController controller;

    @BeforeEach
    void setUp() {
        umsAdminService = mock(UmsAdminService.class);
        couponService = mock(SmsCouponService.class);
        controller = new AiMarketingController();
        ReflectionTestUtils.setField(controller, "umsAdminService", umsAdminService);
        ReflectionTestUtils.setField(controller, "couponService", couponService);
    }

    private static UserDto user(Long id, String... permissions) {
        List<String> list = new ArrayList<>(List.of(permissions));
        return UserDto.builder().id(id).username("op").permissionList(list).build();
    }

    private static AiMarketingConfirmRequest request(Integer kind) {
        return new AiMarketingConfirmRequest("国庆满减券", kind, new BigDecimal("50"), null,
                new BigDecimal("500"), 3, null, 100);
    }

    @Test
    void withoutMarketingPermissionNothingIsWritten() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L, "1:商品品牌管理"));

        CommonResult<Map<String, Object>> result = controller.confirm(request(0));

        assertTrue(result.getCode() != 200);
        verify(couponService, never()).create(any());
    }

    @Test
    void withoutSessionNothingIsWritten() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(null);

        assertTrue(controller.confirm(request(0)).getCode() != 200);
        verify(couponService, never()).create(any());
    }

    @Test
    void unsupportedShapeIsRejectedBeforeAnyWrite() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L, "13:优惠券管理"));

        // 折扣券：券表没有折扣语义 ⇒ 明确拒，⛔ 不许错映射成 type=1（那会建出一张会员赠券）
        CommonResult<Map<String, Object>> result = controller.confirm(request(1));

        assertTrue(result.getCode() != 200);
        assertTrue(String.valueOf(result.getMessage()).contains("满减"), result.getMessage());
        verify(couponService, never()).create(any());
    }

    @Test
    void exchangesWhenEverythingChecksOutAndRebuildsThePayloadServerSide() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L, "13:优惠券管理"));
        when(couponService.create(any())).thenAnswer(invocation -> {
            ((SmsCouponParam) invocation.getArgument(0)).setId(42L);
            return 1;
        });

        CommonResult<Map<String, Object>> result = controller.confirm(request(0));

        assertEquals(200, result.getCode());
        assertEquals(42L, result.getData().get("couponId"));

        ArgumentCaptor<SmsCouponParam> captor = ArgumentCaptor.forClass(SmsCouponParam.class);
        verify(couponService).create(captor.capture());
        SmsCouponParam sent = captor.getValue();
        // 落库用的是**服务端重建**的那一份：`type` 是券的种类、useType 全场通用、防空填字段非空
        assertEquals(0, sent.getType());
        assertEquals(0, sent.getUseType());
        assertEquals(1, sent.getPerLimit());
        assertNotNull(sent.getPublishCount());
        assertNotNull(sent.getEnableTime());
        assertEquals(new BigDecimal("50"), sent.getAmount());
        assertEquals("AI 营销建议（运营确认后落库）", sent.getNote());
    }

    @Test
    void zeroAffectedRowsIsReportedAsFailure() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L, "15: 限时购活动管理"));
        when(couponService.create(any())).thenReturn(0);

        CommonResult<Map<String, Object>> result = controller.confirm(request(0));

        assertTrue(result.getCode() != 200);
    }
}
