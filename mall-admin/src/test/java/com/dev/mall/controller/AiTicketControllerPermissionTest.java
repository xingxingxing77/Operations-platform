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
 * 批77-3 · 运营换票口（{@code POST /ai/ticket}）的**权限门**判据。
 *
 * <p>🔴 主角是那条**反证**：没有营销权限 ⇒ 拒、**且一次都不许转调 portal**。
 * 反证必须配阳性对照（下面 {@code withMarketingPermission...} 那条），否则"没调"可能只是工装没接上。
 *
 * <p>⚠️ 权限串的形状是 {@code "13:优惠券管理"}（{@code UmsAdminServiceImpl:109} 的拼法）——
 * 所以"名字里带冒号"这种串不会被误命中；名字两侧的空格要 {@code trim}（种子里 id 9 那条就带前导空格）。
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
        // WO-9：拒因必须带稳定机器码（前端按码归类，⛔ 匹配中文）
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
        // 🔴 身份只从**会话**取，⛔ 不从请求体/参数取（本口压根没有入参）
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
        // 阳性对照的另一面：把 scope 字面量当成"权限"塞进列表也不放行 —— 门比的是**资源名**，不是 scope 串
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
