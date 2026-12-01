package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.component.OpsRepairGateway;
import com.dev.mall.service.UmsAdminService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * R2 审批/执行分档的运行时取证（纯 Mock，不起容器、不连库）。
 *
 * <p>四格：只有审批权 → 批准放行 / 执行 403；只有执行权 → 批准 403 / 执行放行；
 * 外加 approval-challenge（GET 写前置）与执行同档的反向格。
 */
class OpsRepairPermissionGateTest {

    private OpsRepairPlanController controller;
    private UmsAdminService umsAdminService;
    private OpsRepairGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        controller = new OpsRepairPlanController();
        umsAdminService = mock(UmsAdminService.class);
        gateway = mock(OpsRepairGateway.class);
        DataSource dataSource = mock(DataSource.class);
        // 正向格会进 readPlanRow：让连接失败即可，只为证明"没被权限拦"，不触达真实库
        when(dataSource.getConnection()).thenThrow(new SQLException("probe-no-db"));
        ReflectionTestUtils.setField(controller, "umsAdminService", umsAdminService);
        ReflectionTestUtils.setField(controller, "gateway", gateway);
        ReflectionTestUtils.setField(controller, "dataSource", dataSource);
    }

    private void login(String... permissions) {
        when(umsAdminService.getCurrentUserDto()).thenReturn(UserDto.builder()
                .id(9L).username("probe")
                .permissionList(new ArrayList<>(Arrays.asList(permissions))).build());
    }

    @Test
    @DisplayName("只有执行权：批准 403，且网关一次都不调")
    void approveIsForbiddenWithExecuteOnly() {
        login("99:运维执行");
        assertThat(controller.approve(1L, "k", "\"1\"", Map.of()).getCode()).isEqualTo(403);
        verify(gateway, never()).execute(anyLong(), anyInt(), any(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("只有审批权：执行 403，且网关一次都不调")
    void executeIsForbiddenWithApproveOnly() {
        login("99:运维审批");
        ResponseEntity<CommonResult<Map<String, Object>>> r =
                controller.execute(1L, "k", "\"1\"", "req", Map.of());
        assertThat(r.getBody().getCode()).isEqualTo(403);
        verify(gateway, never()).execute(anyLong(), anyInt(), any(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("只有审批权：批准不被权限拦（进入业务分支）")
    void approvePassesWithApproveResource() {
        login("99:运维审批");
        assertThat(controller.approve(1L, "k", "\"1\"", Map.of()).getCode()).isNotEqualTo(403);
    }

    @Test
    @DisplayName("只有执行权：执行不被权限拦（缺 If-Match ⇒ 409）")
    void executePassesWithExecuteResource() {
        login("99:运维执行");
        ResponseEntity<CommonResult<Map<String, Object>>> r =
                controller.execute(1L, "k", null, "req", Map.of());
        assertThat(r.getBody().getCode()).isEqualTo(409);
    }

    @Test
    @DisplayName("approval-challenge（GET 写前置）只有执行权 ⇒ 403")
    void approvalChallengeRequiresApproveResource() {
        login("99:运维执行");
        assertThat(controller.approvalChallenge(1L).getCode()).isEqualTo(403);
    }
}
