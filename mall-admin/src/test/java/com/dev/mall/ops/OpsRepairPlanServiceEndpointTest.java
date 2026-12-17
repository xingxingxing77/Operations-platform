package com.dev.mall.ops;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.component.MallAiOpsClient;
import com.dev.mall.component.OpsRepairGateway;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 修复计划驳回口与 6 个只读口的请求级契约（台账 F3-R14，不连库）。
 *
 * <p>缺口：计划列表、执行记录列表/详情、审计轨迹、策略回显和驳回的合法路径，原先没有「真调接口方法」的用例，
 * 响应形状被改坏时测试不一定红。本类用替身数据库类给每个口补一条最小用例，断言 code、关键字段和分页字段。
 *
 * <p>边界：这是业务层的请求级用例，不经过 HTTP/权限层；权限与 401/403 由
 * {@code OpsRepairPermissionGateTest} / {@code OpsRepairPlanAuthStatusTest} 覆盖。
 */
class OpsRepairPlanServiceEndpointTest {

    private Connection connection;
    private OpsRepairPlanRepository repository;
    private ActionRegistry actionRegistry;
    private OpsRepairGateway gateway;
    private OpsRepairPlanService service;

    @BeforeEach
    void setUp() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
        repository = mock(OpsRepairPlanRepository.class);
        actionRegistry = mock(ActionRegistry.class);
        gateway = mock(OpsRepairGateway.class);
        when(dataSource.getConnection()).thenReturn(connection);
        service = new OpsRepairPlanService(dataSource, repository,
                gateway, actionRegistry, mock(MallAiOpsClient.class),
                new ObjectMapper(), mock(StringRedisTemplate.class), 1, 30, 30, 300);
    }

    @Test
    @DisplayName("计划列表：分页字段与筛选参数原样回传")
    void listRepairPlansReturnsPage() throws Exception {
        when(repository.countRepairPlans(connection, 2, "INC-1", null, null, null)).thenReturn(3L);
        when(repository.listRepairPlans(connection, 2, "INC-1", null, null, null, 20, 0))
                .thenReturn(List.of(Map.of("id", 1L, "created_by", "agent")));

        CommonResult<CommonPage<Map<String, Object>>> r =
                service.listRepairPlans(2, "INC-1", null, null, null, 1, 20);

        assertThat(r.getCode()).isEqualTo(200);
        CommonPage<Map<String, Object>> page = r.getData();
        assertThat(page.getPageNum()).isEqualTo(1);
        assertThat(page.getPageSize()).isEqualTo(20);
        assertThat(page.getTotal()).isEqualTo(3L);
        assertThat(page.getTotalPage()).isEqualTo(1);
        assertThat(page.getList()).hasSize(1);
        assertThat(page.getList().get(0).get("created_by")).isEqualTo("agent");
    }

    @Test
    @DisplayName("计划详情：计划、前置条件、参数、审批标记与轨迹都回传")
    void repairPlanDetailReturnsParsedBlocks() throws Exception {
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("id", 7L);
        plan.put("action", "reconcile_order_payment");
        plan.put("risk_level", 2);
        plan.put("version", 3);
        plan.put("preconditions", "[{\"name\":\"paid\"}]");
        plan.put("params", "{\"order_id\":1}");
        when(repository.readPlanRow(connection, 7L)).thenReturn(plan);
        when(repository.planStatusHistory(connection, 7L))
                .thenReturn(List.of(Map.of("action", "CREATE")));
        when(actionRegistry.approvalRequired("reconcile_order_payment")).thenReturn(true);

        CommonResult<Map<String, Object>> r = service.repairPlanDetail(7L);

        assertThat(r.getCode()).isEqualTo(200);
        assertThat(r.getData()).containsEntry("plan", plan)
                .containsEntry("risk_level", 2)
                .containsEntry("version", 3)
                .containsEntry("approval_required", true);
        assertThat((List<?>) r.getData().get("preconditions")).hasSize(1);
        assertThat(r.getData().get("params")).isInstanceOf(JSONObject.class);
        assertThat((List<?>) r.getData().get("status_history")).hasSize(1);
    }

    @Test
    @DisplayName("执行记录列表：分页字段与筛选参数原样回传")
    void listExecutionsReturnsPage() throws Exception {
        when(repository.countExecutions(connection, 7L, 1)).thenReturn(2L);
        when(repository.listExecutions(connection, 7L, 1, 10, 10))
                .thenReturn(List.of(Map.of("id", 2L)));

        CommonResult<CommonPage<Map<String, Object>>> r =
                service.listExecutions(7L, 1, 2, 10);

        assertThat(r.getCode()).isEqualTo(200);
        assertThat(r.getData().getTotal()).isEqualTo(2L);
        assertThat(r.getData().getTotalPage()).isEqualTo(1);
        assertThat(r.getData().getList()).hasSize(1);
    }

    @Test
    @DisplayName("执行记录详情：verify_result 的字符串 pass 归一成布尔")
    void executionDetailNormalizesVerifyResult() throws Exception {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 9L);
        row.put("precheck_result", "[{\"name\":\"action_registered\",\"passed\":true}]");
        row.put("verify_result", "[{\"invariant_id\":\"V1\",\"pass\":\"fail\"}]");
        row.put("before_state", "{\"status\":1}");
        row.put("after_state", "{\"status\":2}");
        when(repository.executionRow(connection, 9L)).thenReturn(row);

        CommonResult<Map<String, Object>> r = service.executionDetail(9L);

        assertThat(r.getCode()).isEqualTo(200);
        JSONArray verify = (JSONArray) r.getData().get("verify_result_parsed");
        assertThat(verify.getJSONObject(0).getBool("pass"))
                .as("字符串 fail 必须读成 false，否则前端会渲染成通过").isFalse();
        assertThat(r.getData().get("precheck_result_parsed")).isInstanceOf(JSONArray.class);
        assertThat(r.getData().get("before_state_parsed")).isInstanceOf(JSONObject.class);
        assertThat(r.getData().get("after_state_parsed")).isInstanceOf(JSONObject.class);
    }

    @Test
    @DisplayName("审计轨迹：分页字段与筛选参数原样回传")
    void auditLogsReturnsPage() throws Exception {
        when(repository.countAuditLogs(connection, "op", "CLOSE", "2026-12-01", "2026-12-14"))
                .thenReturn(1L);
        when(repository.listAuditLogs(connection, "op", "CLOSE", "2026-12-01", "2026-12-14", 20, 0))
                .thenReturn(List.of(Map.of("action", "CLOSE")));

        CommonResult<CommonPage<Map<String, Object>>> r =
                service.auditLogs("op", "CLOSE", "2026-12-01", "2026-12-14", 1, 20);

        assertThat(r.getCode()).isEqualTo(200);
        assertThat(r.getData().getTotal()).isEqualTo(1L);
        assertThat(r.getData().getList()).hasSize(1);
    }

    @Test
    @DisplayName("策略回显：四档位、三个阈值与动作清单都回传")
    void policyReturnsLevelsAndActions() {
        when(actionRegistry.list()).thenReturn(List.of(Map.of("name", "reconcile_order_payment")));

        CommonResult<Map<String, Object>> r = service.policy();

        assertThat(r.getCode()).isEqualTo(200);
        assertThat((List<?>) r.getData().get("levels")).hasSize(4);
        assertThat(r.getData()).containsEntry("max_auto_level", 1)
                .containsEntry("stale_minutes", 30)
                .containsEntry("grace_minutes", 30);
        assertThat((List<?>) r.getData().get("actions")).hasSize(1);
    }

    @Test
    @DisplayName("预检成功：检查全过 ⇒ 签发令牌并推进到 AWAITING_APPROVAL")
    void precheckSuccessIssuesTokenAndAdvancesPlan() throws Exception {
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("id", 7L);
        plan.put("action", "reconcile_order_payment");
        plan.put("status", 1);
        plan.put("version", 1);
        plan.put("incident_status", 2);
        plan.put("preconditions", "[]");
        when(repository.readPlanRow(connection, 7L)).thenReturn(plan);
        when(actionRegistry.list()).thenReturn(List.of(
                Map.of("name", "reconcile_order_payment", "enabled", true, "status", "demo")));
        when(actionRegistry.approvalRequired("reconcile_order_payment")).thenReturn(true);
        when(gateway.commandDigest(7L, "reconcile_order_payment")).thenReturn("digest-0123456789");
        when(repository.transitionPlan(connection, 7L, 1, 2, "op", "预检通过：计划进入 PRECHECKED"))
                .thenReturn(Map.of("result_code", "TRANSITIONED"));
        when(repository.transitionPlan(connection, 7L, 2, 3, "op", "预检通过：提交审批（发资格位）"))
                .thenReturn(Map.of("result_code", "TRANSITIONED"));
        when(gateway.signPrecheck(eq(7L), eq(1), anyLong())).thenReturn("pc-1");

        CommonResult<Map<String, Object>> r = service.precheck(7L, "req-1", "op");

        assertThat(r.getCode()).isEqualTo(200);
        assertThat(r.getData())
                .containsEntry("precheck_id", "pc-1")
                .containsEntry("passed", true)
                .containsEntry("status_name", "AWAITING_APPROVAL")
                .containsEntry("version", 1);
    }

    @Test
    @DisplayName("驳回合法路径：3→11 迁移成功 ⇒ 200")
    void rejectTransitionsAwaitingPlan() throws Exception {
        when(repository.readPlanRow(connection, 7L)).thenReturn(new LinkedHashMap<>(Map.of("id", 7L)));
        when(repository.transitionPlan(connection, 7L, 3, 11, "op", "材料不全"))
                .thenReturn(Map.of("result_code", "TRANSITIONED"));

        CommonResult<Map<String, Object>> r =
                service.reject(7L, "idem-1", Map.of("reason", "材料不全"), "op");

        assertThat(r.getCode()).as("驳回成功必须是 200").isEqualTo(200);
        assertThat(r.getData()).containsEntry("result_code", "TRANSITIONED");
    }

    @Test
    @DisplayName("列表筛选：合法 domain/keyword/riskLevel 传参，非法值在开库前返回固定 400")
    void listRepairPlansValidatesFiltersBeforeDatabase() throws Exception {
        for (String[] bad : new String[][]{
                {"Z", null, null, "REPAIR_PLAN_DOMAIN_INVALID"},
                {"a", null, null, "REPAIR_PLAN_DOMAIN_INVALID"},
                {null, "x".repeat(65), null, "REPAIR_PLAN_KEYWORD_INVALID"},
                {null, null, "4", "REPAIR_PLAN_RISK_LEVEL_INVALID"},
                {null, null, "abc", "REPAIR_PLAN_RISK_LEVEL_INVALID"},
                {null, null, "", "REPAIR_PLAN_RISK_LEVEL_INVALID"}}) {
            CommonResult<CommonPage<Map<String, Object>>> badResult =
                    service.listRepairPlans(null, null, bad[0], bad[1], bad[2], 1, 20);
            assertThat(badResult.getCode()).as("非法筛选 400：" + bad[3]).isEqualTo(400);
            assertThat(String.valueOf(badResult.getMessage())).startsWith(bad[3]);
        }
        verifyNoInteractions(repository);

        when(repository.countRepairPlans(connection, null, null, "A", "pay", 2)).thenReturn(1L);
        when(repository.listRepairPlans(connection, null, null, "A", "pay", 2, 20, 0))
                .thenReturn(List.of(Map.of("id", 1L, "domain", "A", "latest_execution_id", 5L)));
        CommonResult<CommonPage<Map<String, Object>>> ok =
                service.listRepairPlans(null, null, " A ", "  pay  ", " 2 ", 1, 20);
        assertThat(ok.getCode()).isEqualTo(200);
        assertThat(ok.getData().getTotal()).isEqualTo(1L);
        assertThat(ok.getData().getList().get(0)).containsEntry("domain", "A");
    }

    @Test
    @DisplayName("详情中心字段：顶层补充上下文、命令摘要/摘要短值与 dry_run_supported；旧 plan 对象不变")
    void repairPlanDetailCarriesCenterContextAndSharedCommandSummary() throws Exception {
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("id", 8L);
        plan.put("incident_id", 3L);
        plan.put("incident_no", "INC-X1-8");
        plan.put("incident_status", 2);
        plan.put("action", "reconcile_order_payment");
        plan.put("risk_level", 2);
        plan.put("version", 1);
        plan.put("preconditions", "[{\"name\":\"paid\"}]");
        plan.put("params", "{\"order_id\":11,\"order_sn\":\"SN-11\",\"amount\":\"10.00\",\"currency\":\"CNY\"}");
        plan.put("order_id_raw", 11);
        plan.put("order_sn_raw", "SN-11");
        plan.put("amount_raw", "10.00");
        plan.put("currency_raw", "CNY");
        Map<String, Object> center = new LinkedHashMap<>();
        center.put("domain", "A");
        center.put("incident_title", "支付对账异常");
        center.put("incident_severity", 1);
        center.put("incident_status", 2);
        center.put("order_id", 11L);
        center.put("order_sn", "SN-11");
        center.put("approved_at", null);
        center.put("latest_execution_id", 9L);
        center.put("latest_execution_status", 4);
        center.put("latest_execution_outcome_code", "RECONCILED");
        center.put("latest_execution_finished_at", "2026-12-17 10:00:00");
        when(repository.readPlanRow(connection, 8L)).thenReturn(plan);
        when(repository.readPlanCenterRow(connection, 8L)).thenReturn(center);
        when(repository.planStatusHistory(connection, 8L)).thenReturn(List.of(Map.of("action", "CREATE")));
        when(actionRegistry.approvalRequired("reconcile_order_payment")).thenReturn(true);
        when(gateway.commandDigest(8L, "reconcile_order_payment")).thenReturn("0123456789abcdef");

        CommonResult<Map<String, Object>> r = service.repairPlanDetail(8L);

        assertThat(r.getCode()).isEqualTo(200);
        Map<String, Object> data = r.getData();
        assertThat(data.get("plan")).as("旧 plan 对象原样返回").isSameAs(plan);
        assertThat(data).containsEntry("domain", "A")
                .containsEntry("incident_title", "支付对账异常")
                .containsEntry("incident_severity", 1)
                .containsEntry("incident_status", 2)
                .containsEntry("order_id", 11L)
                .containsEntry("order_sn", "SN-11")
                .containsEntry("approved_at", null)
                .containsEntry("latest_execution_id", 9L)
                .containsEntry("latest_execution_status", 4)
                .containsEntry("latest_execution_outcome_code", "RECONCILED")
                .containsEntry("latest_execution_finished_at", "2026-12-17 10:00:00")
                .containsEntry("command_digest", "01234567")
                .containsEntry("dry_run_supported", true);
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) data.get("command_summary");
        assertThat(summary).containsEntry("action", "reconcile_order_payment")
                .containsEntry("order_id", 11)
                .containsEntry("order_sn", "SN-11")
                .containsEntry("amount", "10.00")
                .containsEntry("currency", "CNY");
        assertThat((List<?>) summary.get("preconditions")).hasSize(1);
    }
}
