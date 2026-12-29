package com.dev.mall.admin.ops.workflow;

import com.dev.mall.admin.ops.diagnosis.OpsDiagnosisController;
import com.dev.mall.admin.ops.incident.OpsIncidentController;
import com.dev.mall.admin.ops.workflow.OpsWorkflowController;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.admin.shared.client.MallAiOpsClient;
import com.dev.mall.admin.shared.security.AiOperationsPermission;
import com.dev.mall.admin.shared.client.PortalAiTicketClient;
import com.dev.mall.admin.ops.diagnosis.OpsDiagnosisRepository;
import com.dev.mall.admin.ops.diagnosis.OpsDiagnosisService;
import com.dev.mall.admin.ops.incident.OpsIncidentRepository;
import com.dev.mall.admin.ops.incident.OpsIncidentService;
import com.dev.mall.admin.auth.service.UmsAdminService;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ops 写口资源位守卫的运行时取证（2026-10-26 K 批，纯 MockMvc-free：不起容器、不连库）。
 *
 * <p>缺陷账：`diagnose` / `cancel` / `diagnosis-tickets` / 报障 / 备注 / 关闭 / 工作流建与 tick 这 8 个写口
 * 改前只要求登录，任何后台账号都能触发模型运行与推进工作流；审批家族早有
 * {@link AiOperationsPermission} 校验。本类钉三件事，缺一条就是假绿：
 * <ol>
 *   <li><b>拒绝路径</b>：无营销权限时必须 403（或信封 code 403），且<b>一次副作用都不发</b>——
 *       DB 连接、portal 换票、mall-ai 编排都验 {@code never()}（守卫必须在动作之前，不是之后补一句）；</li>
 *   <li><b>阳性对照</b>：同一方法换成"有权限"的账号后必须走进行政为（返回码变成业务码、或下游被调用一次），
 *       ⛔ 让 (1) 变成"mock 没接上所以什么都没发生"的恒真断言；</li>
 *   <li><b>登录态缺失</b>：{@code getCurrentUserDto()} 回 null 时必须是 401 档，⛔ 空指针冒到 500。</li>
 * </ol>
 *
 * <p>权限串形状 {@code "13:优惠券管理"}（见 {@code UmsAdminServiceImpl} 的拼法）。静态侧另有一闸
 * {@code OpsWriteEndpointPermissionGateTest} 扫源码，保证下一处新增写口不会漏成"仅登录"。
 */
class OpsWriteEndpointGuardTest {

    private static final int FORBIDDEN = 403;
    private static final int UNAUTHORIZED = 401;

    private UmsAdminService umsAdminService;
    private DataSource dataSource;
    private PortalAiTicketClient portalAiTicketClient;
    private MallAiOpsClient aiOpsClient;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        umsAdminService = mock(UmsAdminService.class);
        dataSource = mock(DataSource.class);
        portalAiTicketClient = mock(PortalAiTicketClient.class);
        aiOpsClient = mock(MallAiOpsClient.class);
    }

    private static UserDto user(String... permissions) {
        return UserDto.builder().id(9L).username("probe")
                .permissionList(new ArrayList<>(Arrays.asList(permissions))).build();
    }

    private OpsDiagnosisController diagnosisController() {
        OpsDiagnosisService service = new OpsDiagnosisService(
                dataSource, new OpsDiagnosisRepository(), portalAiTicketClient, null);
        return new OpsDiagnosisController(umsAdminService, service);
    }

    private OpsIncidentController incidentController() {
        OpsIncidentService service = new OpsIncidentService(dataSource, new OpsIncidentRepository());
        return new OpsIncidentController(umsAdminService, service);
    }

    private OpsWorkflowController workflowController() {
        OpsWorkflowController c = new OpsWorkflowController();
        ReflectionTestUtils.setField(c, "aiOpsClient", aiOpsClient);
        ReflectionTestUtils.setField(c, "objectMapper", json);
        ReflectionTestUtils.setField(c, "umsAdminService", umsAdminService);
        return c;
    }

    /** 有权限的账号（R2 执行资源位命中），用于阳性对照 */
    private void loginWithPermission() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user("1:商品品牌管理", "99:运维执行"));
    }

    /** 只有登录、没有营销权限的账号 */
    private void loginWithoutPermission() {
        when(umsAdminService.getCurrentUserDto()).thenReturn(user("1:商品品牌管理", "8:订单管理"));
    }

    @Test
    void diagnoseIsRefusedAndTouchesNoDatabase() throws Exception {
        loginWithoutPermission();
        ResponseEntity<CommonResult<Map<String, Object>>> r = diagnosisController().diagnose("INC-20261026-NOPE");
        assertEquals(HttpStatus.FORBIDDEN, r.getStatusCode(), "无营销权限必须 403，实际 " + r.getStatusCode());
        assertTrue(String.valueOf(r.getBody().getMessage()).startsWith("OPS_PERMISSION_DENIED"),
                "拒因要带稳定机器码，前端按码归类：" + r.getBody().getMessage());
        assertNeverConnected();
    }

    @Test
    void cancelAndTicketAreRefusedWithoutSideEffects() throws Exception {
        loginWithoutPermission();
        assertEquals(HttpStatus.FORBIDDEN, diagnosisController().cancel(1L).getStatusCode(), "cancel 必须 403");
        CommonResult<Map<String, Object>> ticket = diagnosisController().diagnosisTicket("7");
        assertEquals(FORBIDDEN, ticket.getCode(), "签票口必须 403，实际 " + ticket.getCode());
        assertTrue(String.valueOf(ticket.getMessage()).startsWith("OPS_PERMISSION_DENIED"));
        assertNeverConnected();
        verify(portalAiTicketClient, never()).operator(any());
    }

    @Test
    void ticketWithPermissionProceedsToBusinessBranch() throws Exception {
        // 阳性对照：同一方法换成有权限的账号后必须走到业务分支（这里 runId 非数字 ⇒ RUN_NOT_FOUND 档），
        // ⛔ 让上面那条 403 成为"守卫恒真"的假绿
        loginWithPermission();
        CommonResult<Map<String, Object>> r = diagnosisController().diagnosisTicket("not-a-number");
        assertNotEquals(FORBIDDEN, r.getCode(), "有权限时不该再被资源位拦下");
    }

    @Test
    void reportNoteAndCloseAreRefusedWithoutDatabaseAccess() throws Exception {
        loginWithoutPermission();
        OpsIncidentController c = incidentController();
        assertEquals(FORBIDDEN, c.report(new LinkedHashMap<>()).getCode(), "人工报障必须 403");
        assertEquals(FORBIDDEN, c.note("INC-20261026-NOPE", body("note", "x")).getCode(), "加备注必须 403");
        assertEquals(FORBIDDEN, c.close("INC-20261026-NOPE", body("reason", "x")).getCode(), "关闭事件必须 403");
        assertEquals(FORBIDDEN, c.investigate("INC-20261026-NOPE", body("domain", "A")).getBody().getCode(),
                "定向调查必须 403");
        assertEquals(FORBIDDEN, c.falsePositive("INC-20261026-NOPE", body("reason_code", "other")).getCode(),
                "标记误报必须 403");
        assertNeverConnected();
    }

    @Test
    void reportWithPermissionReachesTheTitleValidation() throws Exception {
        loginWithPermission();
        // 有权限时报障空 body 要落到"标题必填"那一档（同一个方法体里的下一道校验），不是 403
        assertNotEquals(FORBIDDEN, incidentController().report(new LinkedHashMap<>()).getCode());
        // 阳性对照：有权限 + domain 缺失 ⇒ 进业务层返回 400 INVESTIGATE_DOMAIN_INVALID，不是 403
        ResponseEntity<CommonResult<Map<String, Object>>> inv =
                incidentController().investigate("INC-NOPE", new LinkedHashMap<>());
        assertNotEquals(HttpStatus.FORBIDDEN, inv.getStatusCode());
        assertNotEquals(FORBIDDEN, inv.getBody().getCode());
        assertTrue(String.valueOf(inv.getBody().getMessage()).contains("INVESTIGATE_DOMAIN_INVALID"));
    }

    @Test
    void workflowCreateAndTickAreRefusedAndNeverReachMallAi() throws Exception {
        loginWithoutPermission();
        OpsWorkflowController c = workflowController();
        ResponseEntity<Map<String, Object>> create = c.create(new LinkedHashMap<>());
        assertEquals(HttpStatus.FORBIDDEN, create.getStatusCode(), "建 run 必须 403");
        assertEquals(403, create.getBody().get("code"), "拒绝体要与 mall-ai 信封同形（前端按 code 读）");
        assertEquals(HttpStatus.FORBIDDEN, c.tick(1L, new LinkedHashMap<>()).getStatusCode(), "tick 必须 403");
        verify(aiOpsClient, never()).create(any(), any());
        verify(aiOpsClient, never()).tick(any(), anyLong(), any());
    }

    @Test
    void workflowCreateWithPermissionPassesTheGuardAndReachesTheOrchestrationStep() throws Exception {
        // 阳性对照要证明的是「守卫放行」。本类不起 Sa-Token 上下文，放行后下一步就是 `actor()`
        // 里的 StpUtil.getLoginIdAsString() ⇒ 观测到的应当是 sa-token 的"上下文尚未初始化"，
        // ⛔ 拿 403 返回。两种形状都算通过守卫，但必须不是 403（否则上面那格拒绝断言是恒真的）。
        loginWithPermission();
        OpsWorkflowController c = workflowController();
        when(aiOpsClient.create(any(), any()))
                .thenReturn(new MallAiOpsClient.AiResponse(202, Map.of("Location", "/ops/workflows/1"), json.createObjectNode()));
        try {
            ResponseEntity<Map<String, Object>> r = c.create(new LinkedHashMap<>());
            assertEquals(HttpStatus.ACCEPTED, r.getStatusCode(),
                    "有权限且不缺上下文时应真转调 mall-ai；实际码 " + r.getStatusCode());
            verify(aiOpsClient).create(any(), any());
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage()) + e.getClass().getName();
            assertTrue(msg.contains("SaToken") || msg.contains("sa-token"),
                    "守卫之后只可能撞 sa-token 上下文，撞别的说明路径不对：" + msg);
        }
    }

    @Test
    void missingLoginSessionIsUnauthorizedNotNullPointer() throws Exception {
        when(umsAdminService.getCurrentUserDto()).thenReturn(null);
        assertEquals(UNAUTHORIZED, diagnosisController().diagnosisTicket("7").getCode(),
                "取不到会话要落 401 档，⛔ 空指针冒成 500");
        assertEquals(HttpStatus.UNAUTHORIZED, workflowController().create(new LinkedHashMap<>()).getStatusCode());
        assertNeverConnected();
    }

    @Test
    void missingUserIdIsUnauthorizedNotNullPointer() throws Exception {
        // 会话里有用户对象但没有 id：继续拼 actor 会写出 admin:null，签票长参数拆箱会 NPE ⇒ 必须 401
        when(umsAdminService.getCurrentUserDto()).thenReturn(
                UserDto.builder().username("probe")
                        .permissionList(new ArrayList<>(Arrays.asList("99:运维执行"))).build());
        assertEquals(UNAUTHORIZED, diagnosisController().diagnosisTicket("7").getCode());
        assertEquals(HttpStatus.UNAUTHORIZED, diagnosisController().diagnose("INC-NO-ID").getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, diagnosisController().cancel(1L).getStatusCode());
        OpsIncidentController incident = incidentController();
        assertEquals(UNAUTHORIZED, incident.report(new LinkedHashMap<>()).getCode());
        assertEquals(UNAUTHORIZED, incident.note("INC-NO-ID", body("note", "x")).getCode());
        assertEquals(UNAUTHORIZED, incident.close("INC-NO-ID", body("reason", "x")).getCode());
        assertEquals(HttpStatus.UNAUTHORIZED,
                incident.investigate("INC-NO-ID", body("domain", "A")).getStatusCode());
        assertNeverConnected();
    }

    private static Map<String, Object> body(String k, String v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(k, v);
        return m;
    }

    /** 守卫必须在动作之前：整批断言里数据库连接一次都不该被取走。 */
    private void assertNeverConnected() {
        try {
            verify(dataSource, never()).getConnection();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** ArgumentCaptor 留给后续按需扩展（保证 import 在本类里是有主的，⛔ 死 import） */
    @Test
    void denyMessageIsSingleSourcedFromTheComponent() throws Exception {
        loginWithoutPermission();
        String expected = AiOperationsPermission.denyMessage();
        assertTrue(expected.startsWith("OPS_PERMISSION_DENIED"), "字典措辞自带稳定码：" + expected);
        assertTrue(diagnosisController().cancel(1L).getBody().getMessage().toString().contains("OPS_PERMISSION_DENIED"),
                "页面读到的必须就是字典那一处措辞，⛔ 各控制器再抄一份中文");
    }
}
