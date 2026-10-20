package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.component.OpsRepairGateway;
import com.dev.mall.service.UmsAdminService;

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
 * R2 · `/ops` 修复计划面的**失败状态码**（B-03）+ 审批说明落审计（B-17）。
 *
 * <p>B-03 缺陷原形：登录态缺失与权限不足原先都走 {@code CommonResult.failed(String)} ⇒ body code=500
 * ⇒ 经 {@code OpsHttpStatusAdvice} 翻成 <b>HTTP 500</b>（前端只能念"服务端炸了"，看不到"该重新登录/该找谁开权限"）。
 * 现改为 401 / 403 / 400 三档显式码。
 *
 * <p>阳性对照写在每条的下一格：同一条链路放行后能走到下一步（否则"没走到 DB"可能只是工装没接上）。
 */
class OpsRepairPlanAuthStatusTest {

    private UmsAdminService umsAdminService;
    private OpsRepairGateway gateway;
    private DataSource dataSource;
    private OpsRepairPlanController controller;

    @BeforeEach
    void setUp() {
        umsAdminService = mock(UmsAdminService.class);
        gateway = mock(OpsRepairGateway.class);
        dataSource = mock(DataSource.class);
        controller = new OpsRepairPlanController();
        ReflectionTestUtils.setField(controller, "umsAdminService", umsAdminService);
        ReflectionTestUtils.setField(controller, "gateway", gateway);
        ReflectionTestUtils.setField(controller, "dataSource", dataSource);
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
        when(umsAdminService.getCurrentUserDto()).thenReturn(user("13:优惠券管理"));

        CommonResult<Map<String, Object>> result = controller.reject(11L, "idem-1", new HashMap<>());

        // 阳性对照：权限门放行后才会走到理由校验（否则这条只是"卡在 403"）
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

        ReflectionTestUtils.invokeMethod(controller, "persistApprovalComment", 11L, 3, plan, "op", "摘要与订单事实已核对一致");

        verify(ps).setString(3, "NOTE");
        verify(ps).setString(7, "plan:11:APPROVE_COMMENT:op:v3");
        verify(ps).executeUpdate();
    }

    @Test
    void blankApprovalCommentWritesNoAuditRow() throws Exception {
        Map<String, Object> plan = new HashMap<>();
        plan.put("incident_id", 7);

        ReflectionTestUtils.invokeMethod(controller, "persistApprovalComment", 11L, 3, plan, "op", "   ");

        verify(dataSource, never()).getConnection();
    }
}
