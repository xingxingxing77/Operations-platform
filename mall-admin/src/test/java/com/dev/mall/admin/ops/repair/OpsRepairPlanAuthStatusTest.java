package com.dev.mall.admin.ops.repair;

import com.dev.mall.admin.ops.repair.OpsRepairPlanController;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.admin.ops.repair.OpsRepairGateway;
import com.dev.mall.admin.ops.repair.OpsRepairPlanService;
import com.dev.mall.admin.auth.service.UmsAdminService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code /ops} 修复计划接口的失败状态码契约与审批说明的审计落库。
 *
 * <p>缺陷原形：登录态缺失与权限不足原先都走 {@code CommonResult.failed(String)}，body code=500，
 * 经 {@code OpsHttpStatusAdvice} 翻成 HTTP 500（前端只能看到「服务端出错」，分不清该重新登录还是该找管理员开权限）。
 * 现改为 401（未登录）/ 403（无权限）/ 400（参数不合法）三类显式状态码。
 *
 * <p>每个拒绝场景都配有正向对照：同一条链路在守卫放行后能走到下一步（否则「没走到 DB」可能只是替身没接上）。
 */
class OpsRepairPlanAuthStatusTest {

    private UmsAdminService umsAdminService;
    private OpsRepairGateway gateway;
    private DataSource dataSource;
    private OpsRepairPlanService service;
    private OpsRepairPlanController controller;

    @BeforeEach
    void setUp() {
        umsAdminService = mock(UmsAdminService.class);
        gateway = mock(OpsRepairGateway.class);
        dataSource = mock(DataSource.class);
        service = OpsRepairPlanTestFixture.service(dataSource, gateway);
        controller = OpsRepairPlanTestFixture.controller(umsAdminService, service);
    }

    private static UserDto user(String... permissions) {
        return UserDto.builder().id(7L).username("op").permissionList(new ArrayList<>(Arrays.asList(permissions))).build();
    }

    @Test
    void noLoginIsUnauthorizedNotServerError() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(null);

        CommonResult<Map<String, Object>> result = controller.approvalChallenge(11L);

        assertEquals(401, result.getCode(), "未登录必须是 401（原先 500 ⇒ HTTP 500），实得 " + result.getCode());
        assertTrue(String.valueOf(result.getMessage()).startsWith("OPS_LOGIN_REQUIRED"), result.getMessage());
    }

    @Test
    void permissionDeniedIsForbiddenNotServerError() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user("8:订单管理"));

        CommonResult<Map<String, Object>> result = controller.approvalChallenge(11L);

        assertEquals(403, result.getCode(), "无营销权限必须是 403（原先 500），实得 " + result.getCode());
        assertTrue(String.valueOf(result.getMessage()).startsWith("OPS_PERMISSION_DENIED"), result.getMessage());
        verify(gateway, never()).commandDigest(11L, "");
    }

    @Test
    void blankRejectReasonIsBadRequestAndPermissionGateIsPassed() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user("99:运维审批"));

        CommonResult<Map<String, Object>> result = controller.reject(11L, "idem-1", new HashMap<>());

        // 正向对照：权限门放行后才会走到理由校验（否则这条只是卡在 403）
        assertEquals(400, result.getCode(), "驳回缺理由必须是 400，实得 " + result.getCode());
        assertTrue(String.valueOf(result.getMessage()).startsWith("OPS_REJECT_REASON_REQUIRED"), result.getMessage());
    }

    @Test
    void approvalCommentIsPersistedAsNoteAuditRow() throws Exception {
        Connection c = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(dataSource.getConnection()).thenReturn(c);
        when(c.prepareStatement(anyString())).thenReturn(ps);

        Map<String, Object> plan = new HashMap<>();
        plan.put("incident_id", 7);

        ReflectionTestUtils.invokeMethod(service, "persistApprovalComment", 11L, 3, plan, "op", "摘要与订单事实已核对一致");

        verify(ps).setString(3, "NOTE");
        verify(ps).setString(7, "plan:11:APPROVE_COMMENT:op:v3");
        verify(ps).executeUpdate();
    }

    @Test
    void blankApprovalCommentWritesNoAuditRow() throws Exception {
        Map<String, Object> plan = new HashMap<>();
        plan.put("incident_id", 7);

        ReflectionTestUtils.invokeMethod(service, "persistApprovalComment", 11L, 3, plan, "op", "   ");

        verify(dataSource, never()).getConnection();
    }
}
