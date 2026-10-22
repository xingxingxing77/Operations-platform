package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.dto.AiTicketOperatorRequest;
import com.dev.mall.feign.PortalAiTicketClient;
import com.dev.mall.service.UmsAdminService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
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
 * 运营换票接口（{@code POST /ai/ticket}）的权限校验测试。
 *
 * <p>核心是没有营销权限时必须拒绝，且一次都不转调 portal 的换票服务
 * （{@link PortalAiTicketClient#operator}）。另有 {@code withMarketingPermission...} 那条用例证明
 * 有权限时确实会转调，用来排除「一次都没转调只是因为 mock 没接上」。
 *
 * <p>权限串的形状是 {@code "13:优惠券管理"}（资源 id 与名称用冒号拼接，见 {@code UmsAdminServiceImpl}
 * 的拼法），所以名字里带冒号的串不会被误命中；权限名称两侧的空格要先 {@code trim}
 * 再比较（种子数据里存在带前导空格的权限名）。
 */
class AiTicketControllerPermissionTest {

    private UmsAdminService umsAdminService;
    private PortalAiTicketClient portalAiTicketClient;
    private AiTicketController controller;

    @BeforeEach
    void setUp() {
        umsAdminService = mock(UmsAdminService.class);
        portalAiTicketClient = mock(PortalAiTicketClient.class);
        controller = new AiTicketController();
        ReflectionTestUtils.setField(controller, "umsAdminService", umsAdminService);
        ReflectionTestUtils.setField(controller, "portalAiTicketClient", portalAiTicketClient);
    }

    private static UserDto user(Long id, String... permissions) {
        return UserDto.builder().id(id).username("op").permissionList(new ArrayList<>(Arrays.asList(permissions))).build();
    }

    @Test
    void withoutMarketingPermissionNothingIsExchangedAndPortalIsNeverCalled() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L, "1:商品品牌管理", "8:订单管理"));

        CommonResult<Map<String, Object>> result = controller.ticket();

        assertNotNull(result);
        assertTrue(result.getCode() != 200, "没有营销权限必须拒，实际 code=" + result.getCode());
        assertTrue(String.valueOf(result.getMessage()).contains("营销权限"), "话要说清缺什么：" + result.getMessage());
        // 拒因必须带稳定的机器可读码，前端按码归类展示，而不是匹配中文文案
        assertTrue(String.valueOf(result.getMessage()).startsWith("OPS_PERMISSION_DENIED"),
                "拒因缺稳定码：" + result.getMessage());
        verify(portalAiTicketClient, never()).operator(any());
    }

    @Test
    void withMarketingPermissionExchangesTheTicketWithTheSessionIdentity() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L, "1:商品品牌管理", "13:优惠券管理"));
        when(portalAiTicketClient.operator(any()))
                .thenReturn(CommonResult.success(Map.of("ticket", "tk-1", "expiresIn", 300, "sessionId", "s-1")));

        CommonResult<Map<String, Object>> result = controller.ticket();

        assertEquals(200, result.getCode());
        assertEquals("tk-1", result.getData().get("ticket"));
        // 管理员身份只从登录会话取，不从请求体或参数取 —— 该接口本身没有入参
        verify(portalAiTicketClient).operator(org.mockito.ArgumentMatchers.argThat(
                (AiTicketOperatorRequest r) -> r != null && Long.valueOf(7L).equals(r.adminId())));
    }

    @Test
    void noSessionAtAllIsRefusedFailClosed() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(null);

        CommonResult<Map<String, Object>> result = controller.ticket();

        assertTrue(result.getCode() != 200);
        verify(portalAiTicketClient, never()).operator(any());
    }

    @Test
    void emptyPermissionListIsRefusedFailClosed() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L));

        assertTrue(controller.ticket().getCode() != 200);
        verify(portalAiTicketClient, never()).operator(any());
    }

    @Test
    void permissionNameWithPaddedWhitespaceStillMatches() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L, "15: 限时购活动管理"));
        when(portalAiTicketClient.operator(any())).thenReturn(CommonResult.success(Map.of("ticket", "tk-2")));

        assertEquals(200, controller.ticket().getCode());
    }

    @Test
    void unrelatedPermissionThatMerelyLooksLikeTheScopeIsNotEnough() {
        // 权限校验比的是资源名（如 13:优惠券管理），不是作用域串：把作用域字面量 ai:operations 当成权限塞进列表也不放行
        when(umsAdminService.getCurrentUserDto()).thenReturn(user(7L, "ai:operations"));

        assertTrue(controller.ticket().getCode() != 200);
        verify(portalAiTicketClient, never()).operator(any());
    }

    @Test
    void nullEntriesInsideThePermissionListDoNotBlowUp() {
        List<String> perms = new ArrayList<>(Arrays.asList(null, "13:优惠券管理"));
        when(umsAdminService.getCurrentUserDto())
                .thenReturn(UserDto.builder().id(7L).permissionList(perms).build());
        when(portalAiTicketClient.operator(any())).thenReturn(CommonResult.success(Map.of("ticket", "tk-3")));

        assertEquals(200, controller.ticket().getCode());
    }
}
