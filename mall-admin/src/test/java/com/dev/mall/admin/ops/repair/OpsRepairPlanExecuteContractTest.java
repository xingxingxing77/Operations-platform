package com.dev.mall.admin.ops.repair;

import com.dev.mall.admin.ops.repair.OpsRepairPlanController;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.admin.ops.repair.OpsRepairGateway;
import com.dev.mall.admin.auth.service.UmsAdminService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import javax.sql.DataSource;
import java.lang.reflect.Constructor;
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
 * 执行口 {@code POST /ops/repair-plans/{planId}/execute} 的不连库契约测试。
 *
 * <p>为什么单独补：执行口原先只有「无权限 403」「缺 If-Match 409」两格（{@code OpsRepairPermissionGateTest}），
 * 202/200 外壳与 If-Match 三种合法写法都没有测试盯着。F-P3-6 拆分前先把这个缺口补上，
 * 拆前拆后同一组用例各跑一次，才能证明响应形状与解析行为没变。
 *
 * <p>边界：网关用替身，只证明接口类的「解析 → 委托 → 包 202/Location」这一段；
 * 真实执行链路由 {@code OpsRepairGatewayIT} 覆盖（它直接调网关，不经过本类）。
 */
class OpsRepairPlanExecuteContractTest {

    private OpsRepairPlanController controller;
    private OpsRepairGateway gateway;

    @BeforeEach
    void setUp() {
        UmsAdminService umsAdminService = mock(UmsAdminService.class);
        gateway = mock(OpsRepairGateway.class);
        controller = OpsRepairPlanTestFixture.controller(umsAdminService,
                OpsRepairPlanTestFixture.service(mock(DataSource.class), gateway));
        when(umsAdminService.getCurrentUserDto()).thenReturn(UserDto.builder()
                .id(9L).username("probe")
                .permissionList(new ArrayList<>(Arrays.asList("99:运维执行"))).build());
    }

    @Test
    @DisplayName("网关返回 202 ⇒ HTTP 202 + Location /ops/executions/{id}，body code 仍是 202")
    void acceptedOutcomeBecomes202WithLocation() {
        when(gateway.execute(anyLong(), anyInt(), any(), anyString(), anyString(), anyString()))
                .thenReturn(outcome(202L, "OPS_EXECUTION_ACCEPTED", 77L));

        ResponseEntity<CommonResult<Map<String, Object>>> r =
                controller.execute(7L, "idem", "\"1\"", "req", Map.of("precheck_id", "pc-1"));

        assertThat(r.getStatusCode().value()).as("受理必须是 HTTP 202").isEqualTo(202);
        assertThat(r.getHeaders().getFirst("Location")).as("Location 指向执行记录").isEqualTo("/ops/executions/77");
        assertThat(r.getBody().getCode()).as("body code 仍是契约值").isEqualTo(202L);
        assertThat(r.getBody().getData()).containsEntry("execution_id", 77L);
    }

    @Test
    @DisplayName("网关返回其他码 ⇒ HTTP 200 外壳，body code 保留网关结果")
    void non202OutcomeKeepsHttp200Envelope() {
        when(gateway.execute(anyLong(), anyInt(), any(), anyString(), anyString(), anyString()))
                .thenReturn(outcome(409L, "OPS_EXECUTION_CONFLICT", null));

        ResponseEntity<CommonResult<Map<String, Object>>> r =
                controller.execute(7L, "idem", "\"1\"", "req", Map.of());

        assertThat(r.getStatusCode().value()).as("非 202 走统一 200 外壳").isEqualTo(200);
        assertThat(r.getBody().getCode()).as("body code = 网关结果码").isEqualTo(409L);
        assertThat(r.getBody().getMessage()).isEqualTo("OPS_EXECUTION_CONFLICT");
        assertThat(r.getHeaders().getFirst("Location")).as("非受理不带 Location").isNull();
    }

    @Test
    @DisplayName("If-Match 普通数字 ⇒ 版本号原样传给网关")
    void bareIfMatchIsParsed() {
        when(gateway.execute(anyLong(), anyInt(), any(), anyString(), anyString(), anyString()))
                .thenReturn(outcome(202L, "OPS_EXECUTION_ACCEPTED", 1L));

        controller.execute(7L, "idem", "3", "req", Map.of("precheck_id", "pc-1"));

        verify(gateway).execute(7L, 3, "pc-1", "probe", "idem", "req");
    }

    @Test
    @DisplayName("If-Match 带 W/ 前缀与引号 ⇒ 仍能解析")
    void weakQuotedIfMatchIsParsed() {
        when(gateway.execute(anyLong(), anyInt(), any(), anyString(), anyString(), anyString()))
                .thenReturn(outcome(202L, "OPS_EXECUTION_ACCEPTED", 1L));

        controller.execute(7L, "idem", "W/\"3\"", "req", Map.of("precheck_id", "pc-1"));

        verify(gateway).execute(7L, 3, "pc-1", "probe", "idem", "req");
    }

    @Test
    @DisplayName("If-Match 仅带引号 ⇒ 仍能解析")
    void quotedIfMatchIsParsed() {
        when(gateway.execute(anyLong(), anyInt(), any(), anyString(), anyString(), anyString()))
                .thenReturn(outcome(202L, "OPS_EXECUTION_ACCEPTED", 1L));

        controller.execute(7L, "idem", "\"3\"", "req", Map.of("precheck_id", "pc-1"));

        verify(gateway).execute(7L, 3, "pc-1", "probe", "idem", "req");
    }

    @Test
    @DisplayName("缺 If-Match ⇒ 409 OPS_IF_MATCH_REQUIRED，网关一次都不调")
    void missingIfMatchIs409AndGatewayNotCalled() {
        ResponseEntity<CommonResult<Map<String, Object>>> r =
                controller.execute(7L, "idem", null, "req", Map.of("precheck_id", "pc-1"));

        assertThat(r.getBody().getCode()).as("缺版本头必须 409").isEqualTo(409L);
        assertThat(r.getBody().getMessage()).isEqualTo("OPS_IF_MATCH_REQUIRED");
        verify(gateway, never()).execute(anyLong(), anyInt(), any(), anyString(), anyString(), anyString());
    }

    /** 网关 {@code Outcome} 的构造器是私有的；测试按同一形状反射造一枚，不改生产可见性。 */
    private static OpsRepairGateway.Outcome outcome(long code, String resultCode, Long executionId) {
        try {
            Constructor<OpsRepairGateway.Outcome> ctor = OpsRepairGateway.Outcome.class.getDeclaredConstructor(
                    long.class, String.class, String.class, Long.class, Integer.class, String.class);
            ctor.setAccessible(true);
            return ctor.newInstance(code, resultCode, null, executionId,
                    executionId == null ? null : 5, null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("构造 Outcome 失败：" + e.getMessage(), e);
        }
    }
}
