package com.dev.mall.it;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.dto.AiTicketOperatorRequest;
import com.dev.mall.feign.PortalAiTicketClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MO-D104-{@code WO-2.5}：SSE 一次性票口 {@code POST /ops/diagnosis-tickets/{runId}}（04 §A3:66，卡 M7 步骤 4）。
 *
 * <p>🔴 判据钉的是「票是谁的、活多久、拿不到票时会不会假装拿到」，不是「回了个 200」：
 * <ol>
 *   <li>run 存在 ⇒ 200 + `{ticket, expires_in}`；转调 portal 的**身份只从 Sa-Token 会话取**，⛔ 请求体/路径；
 *       TTL 按契约 **60 s** 收窄（⛔ 静默沿用既有 300 s）；</li>
 *   <li>run 不存在 / runId 非数字 ⇒ 404 `OPS_RUN_NOT_FOUND`，且**一次都不许转调 portal**；</li>
 *   <li>portal 不可用（抛异常）或回非 200 / 缺 ticket ⇒ 结构化 503 `OPS_TICKET_UNAVAILABLE`，⛔ 把异常 500 抛给前端、
 *       ⛔ 返回一枚空票；</li>
 *   <li>本口**不写库**：run/incident 行数与状态在调用前后不变。</li>
 * </ol>
 *
 * <p>夹具走产品链：真报障口建事件 ⇒ 真 diagnose 口建 run（202）⇒ 拿 run_id 去签票。portal 只在 IT 里被
 * {@code @MockBean} 顶掉（admin 的一次性容器里没有 portal；换票的**签发侧**判据在 portal 自己的
 * {@code AiTicketServiceOperatorTest}）。号段 991_431；{@code @AfterEach} 删净 + 回读为零。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-wo25-placeholder-not-a-secret",
        "mall.ops.repair.precheck-secret=it-wo25-precheck-secret-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // /ops/** 在 admin 登录守卫内（同 OpsIncidentCloseIT 的 seam）
class OpsDiagnosisTicketIT {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long ORDER_A = 991_431L;
    private static final String SN_A = "IT-WO25-991431";
    private static final String SEG = String.valueOf(ORDER_A);

    private static final long IT_ADMIN_ID = AdminItAuthSeam.IT_ADMIN_ID;

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private PortalAiTicketClient portalAiTicketClient;

    private String incidentNo;
    private long runId;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
    }

    @BeforeEach
    void fixtures() throws Exception {
        removeFixtures();
        Mockito.reset(portalAiTicketClient);
        seedOrder(ORDER_A, SN_A);
        incidentNo = createIncident(SN_A, "SSE 票靶事件");
        runId = createRun(incidentNo);
        assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_run WHERE id = " + runId))
                .as("前置：run 行真实存在").isEqualTo(1L);
    }

    @AfterEach
    void tearDown() {
        removeFixtures();
        assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_run WHERE incident_id IN"
                + " (SELECT id FROM ops_incident WHERE order_id IN (" + SEG + "))")).as("run 残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE order_id IN (" + SEG + ")"))
                .as("ops_incident 残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM oms_order WHERE id IN (" + SEG + ")"))
                .as("oms_order 残留").isZero();
    }

    private static void removeFixtures() {
        update("DELETE FROM ops_audit_event WHERE incident_id IN"
                        + " (SELECT id FROM ops_incident WHERE order_id IN (" + SEG + "))",
                "DELETE FROM ops_diagnosis_run WHERE incident_id IN"
                        + " (SELECT id FROM ops_incident WHERE order_id IN (" + SEG + "))",
                "DELETE FROM ops_incident_evidence WHERE incident_id IN"
                        + " (SELECT id FROM ops_incident WHERE order_id IN (" + SEG + "))",
                "DELETE FROM ops_incident WHERE order_id IN (" + SEG + ")",
                "DELETE FROM oms_order WHERE id IN (" + SEG + ")");
    }

    private static void seedOrder(long id, String sn) {
        update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                + " source_type, total_amount, pay_amount, confirm_status, delete_status,"
                + " receiver_name, receiver_phone)"
                + " VALUES (" + id + ", 991430, '" + sn + "', NOW(), 1, 1, 0, 1,"
                + " 55.00, 55.00, 0, 0, 'IT wo25', '19900099130')");
    }

    private String createIncident(String orderSn, String title) throws Exception {
        String body = mockMvc.perform(post("/ops/incidents").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_sn\":\"" + orderSn + "\",\"title\":\"" + title + "\","
                                + "\"description\":\"IT SSE 票夹具\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();
        return JSON.readTree(body).get("data").get("incident_no").asText();
    }

    /** 真 diagnose 口建 run（202 受理）⇒ 返回 run_id（⛔ 手插：建 run 的身份与归并都走被测链路） */
    private long createRun(String incidentNo) throws Exception {
        String body = mockMvc.perform(post("/ops/incidents/" + incidentNo + "/diagnose"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();
        return JSON.readTree(body).get("data").get("run_id").asLong();
    }

    // ---------------- 判据 ----------------

    @Test
    @DisplayName("①a run 存在 ⇒ 200 + ticket + expires_in；转调身份只从 Sa-Token 会话取")
    void ticketIsIssuedWithSessionIdentity() throws Exception {
        stubTicket(60);

        mockMvc.perform(post("/ops/diagnosis-tickets/" + runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.ticket").value("tk-ops-wo25-1"))
                .andExpect(jsonPath("$.data.expires_in").value(60));

        ArgumentCaptor<AiTicketOperatorRequest> captor = ArgumentCaptor.forClass(AiTicketOperatorRequest.class);
        verify(portalAiTicketClient).operator(captor.capture());
        assertThat(captor.getValue().adminId())
                .as("身份只从 Sa-Token 会话取，⛔ 请求体/路径").isEqualTo(IT_ADMIN_ID);
    }

    @Test
    @DisplayName("①b TTL 按契约收窄到 60 s（⛔ 静默沿用运营票的 300 s）")
    void ticketTtlIsNarrowedToContractValue() throws Exception {
        stubTicket(60);

        mockMvc.perform(post("/ops/diagnosis-tickets/" + runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.expires_in").value(60));

        ArgumentCaptor<AiTicketOperatorRequest> captor = ArgumentCaptor.forClass(AiTicketOperatorRequest.class);
        verify(portalAiTicketClient).operator(captor.capture());
        assertThat(captor.getValue().ttlSeconds())
                .as("04 §A3 契约：SSE 票 60 s，⛔ 静默沿用 300 s").isEqualTo(60);
    }

    /** portal 换票口的成功回包（形状 = portal 的 AiTicket：ticket/expiresIn/sessionId/scope） */
    private void stubTicket(int ttlSeconds) {
        when(portalAiTicketClient.operator(any())).thenReturn(CommonResult.success(Map.of(
                "ticket", "tk-ops-wo25-1",
                "expiresIn", ttlSeconds,
                "sessionId", "s-1",
                "scope", List.of("chat", "ai:operations"))));
    }

    @Test
    @DisplayName("②run 不存在 / runId 非数字 ⇒ 404 OPS_RUN_NOT_FOUND，且一次都不转调 portal")
    void unknownRunIsRejectedWithoutCallingPortal() throws Exception {
        for (String bad : new String[]{"999999999", "not-a-number"}) {
            mockMvc.perform(post("/ops/diagnosis-tickets/" + bad))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value(404))
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString("OPS_RUN_NOT_FOUND")));
        }
        verifyNoInteractions(portalAiTicketClient);
    }

    @Test
    @DisplayName("③portal 不可用 ⇒ 503 OPS_TICKET_UNAVAILABLE（⛔ 500 抛给前端、⛔ 假票）")
    void portalFailureIsStructured503() throws Exception {
        when(portalAiTicketClient.operator(any())).thenThrow(new RuntimeException("portal down"));

        mockMvc.perform(post("/ops/diagnosis-tickets/" + runId))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(503))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("OPS_TICKET_UNAVAILABLE")))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    @DisplayName("④portal 回非 200 / 缺 ticket ⇒ 503，⛔ 把失败信封当票下发")
    void portalFailureEnvelopeIsNotTurnedIntoATicket() throws Exception {
        when(portalAiTicketClient.operator(any())).thenReturn(CommonResult.failed("portal says no"));
        mockMvc.perform(post("/ops/diagnosis-tickets/" + runId))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(503))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("OPS_TICKET_UNAVAILABLE")));

        Mockito.reset(portalAiTicketClient);
        when(portalAiTicketClient.operator(any()))
                .thenReturn(CommonResult.success(Map.of("sessionId", "s-1")));
        mockMvc.perform(post("/ops/diagnosis-tickets/" + runId))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(503))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("OPS_TICKET_UNAVAILABLE")));
    }

    // ---------------- 工装 ----------------

    private static void update(String... sqls) {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            for (String sql : sqls) {
                s.executeUpdate(sql);
            }
        } catch (Exception e) {
            throw new IllegalStateException("夹具写失败: " + e.getMessage(), e);
        }
    }

    private static long scalar(String sql) {
        try (Connection c = AdminItMiddleware.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : -1L;
        } catch (Exception e) {
            throw new IllegalStateException("探针查询失败: " + sql, e);
        }
    }
}
