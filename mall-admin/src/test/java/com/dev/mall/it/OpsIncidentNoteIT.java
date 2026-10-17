package com.dev.mall.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MO-D104-{@code WO-2.3}：处理备注口 {@code POST /ops/incidents/{incidentNo}/notes}（04 §A2 v1.3，卡 M13 第二枚写口）。
 *
 * <p>🔴 判据钉的是「这句话落在哪、由谁署名、有没有顺手改业务表」，不是「回了个 200」：
 * <ol>
 *   <li>备注只写 {@code ops_audit_event(action=NOTE)}，{@code GET …/audit} 读得到那一行（阳性对照）；</li>
 *   <li>{@code actor} 只从 Sa-Token 会话取 ⇒ 请求体自报 {@code "actor":"attacker"} 一律被忽略；</li>
 *   <li><b>⛔ 不写业务表</b>：事件的 status/title 一字不动，证据行数不变（本口不是 close、不是报障）；</li>
 *   <li>{@code event_key} 的判别项取<b>备注文本摘要</b> ⇒ 同一条重放只有一行（审计幂等），
 *       换一句话就多一行（幂等门⛔ 过宽到把第二句吞掉）；</li>
 *   <li>note 空 / incidentNo 不存在 ⇒ 结构化拒绝 + 稳定机器码，且<b>零行入审计</b>。</li>
 * </ol>
 *
 * <p>夹具：先用 {@code WO-2.2} 那枚真报障口建事件（⇒ 天然带一条 CREATE 审计 + 一条证据，正好当
 * 「本口不多写业务表」的对照基线），号段 991_411~991_413；{@code @BeforeEach} 先断「本号段之外零行」，
 * {@code @AfterEach} 删净 + 回读为零。写库只发生在这枚一次性容器里，⛔ 不碰现库 {@code mall}。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-wo23-placeholder-not-a-secret",
        "mall.ops.repair.precheck-secret=it-wo23-precheck-secret-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // /ops/** 在 admin 登录守卫内（同 OpsIncidentWriteIT 的 seam）
class OpsIncidentNoteIT {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long ORDER_A = 991_411L;
    private static final long ORDER_B = 991_412L;
    private static final String SEG = ORDER_A + "," + ORDER_B;
    private static final String SN_A = "IT-WO23-991411";
    private static final String SN_B = "IT-WO23-991412";

    private static final String EXPECTED_ACTOR = "admin:" + AdminItAuthSeam.IT_ADMIN_ID;

    @Autowired
    private MockMvc mockMvc;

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
    void fixtures() {
        removeFixtures();
        seedOrder(ORDER_A, SN_A);
        seedOrder(ORDER_B, SN_B);
        // 🔴 前置成立证明：审计计数只认「除我之外没有别人」
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE action = 'NOTE'"))
                .as("ops_audit_event 里本夹具之外不得有 NOTE").isZero();
    }

    @AfterEach
    void tearDown() {
        removeFixtures();
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id IN"
                + " (SELECT id FROM ops_incident WHERE order_id IN (" + SEG + "))")).as("审计残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE order_id IN (" + SEG + ")"))
                .as("ops_incident 残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM oms_order WHERE id IN (" + SEG + ")"))
                .as("oms_order 残留").isZero();
    }

    private static void removeFixtures() {
        update("DELETE FROM ops_audit_event WHERE incident_id IN"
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
                + " VALUES (" + id + ", 991409, '" + sn + "', NOW(), 1, 1, 0, 1,"
                + " 66.00, 66.00, 0, 0, 'IT wo23', '19900099110')");
    }

    /** 用 WO-2.2 那枚真报障口建事件 ⇒ 返回 incident_no（⛔ 手插 ops_incident：那会绕开被测链路自己的落点） */
    private String createIncident(String orderSn, String title) throws Exception {
        String body = mockMvc.perform(post("/ops/incidents").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_sn\":\"" + orderSn + "\",\"title\":\"" + title + "\","
                                + "\"description\":\"IT 备注夹具\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();
        return JSON.readTree(body).get("data").get("incident_no").asText();
    }

    // ---------------- 判据 ----------------

    @Test
    @DisplayName("①备注落审计：POST 回 200 + action=NOTE + actor=会话身份，且 GET …/audit 读到那一行")
    void noteLandsInAuditTrailAndIsReadable() throws Exception {
        String incidentNo = createIncident(SN_A, "备注靶事件");
        mockMvc.perform(post("/ops/incidents/" + incidentNo + "/notes")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"已联系供应商核对退款流水\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.action").value("NOTE"))
                .andExpect(jsonPath("$.data.actor").value(EXPECTED_ACTOR))
                .andExpect(jsonPath("$.data.duplicate").value(false));

        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE action = 'NOTE' AND incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .as("审计里恰有一条 NOTE").isEqualTo(1L);
        assertThat(text("SELECT detail FROM ops_audit_event WHERE action = 'NOTE' AND incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .as("备注原文要在 detail 里").contains("核对退款流水");

        // 阳性对照：写进去的那一行，读面念得出来（读不到就是没写进去，别拿 200 当交付）
        String audit = mockMvc.perform(get("/ops/incidents/" + incidentNo + "/audit"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode rows = JSON.readTree(audit).get("data");
        boolean readable = false;
        for (JsonNode row : rows) {
            readable |= "NOTE".equals(row.get("action").asText())
                    && EXPECTED_ACTOR.equals(row.get("actor").asText())
                    && row.get("detail").toString().contains("核对退款流水");
        }
        assertThat(readable).as("GET /ops/incidents/{no}/audit 必须读得到那条备注：" + rows).isTrue();
    }

    @Test
    @DisplayName("②actor 只从 Sa-Token 会话取：请求体里自报 actor/created_by 一律被忽略")
    void auditActorComesFromSessionNotFromBody() throws Exception {
        String incidentNo = createIncident(SN_A, "自报身份试枪");
        mockMvc.perform(post("/ops/incidents/" + incidentNo + "/notes")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"试试能不能伪造署名\",\"actor\":\"attacker\","
                                + "\"created_by\":\"attacker\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        String actor = text("SELECT actor FROM ops_audit_event WHERE action = 'NOTE' AND incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')");
        assertThat(actor).as("署名必须是会话身份，⛔ 采信请求体").isEqualTo(EXPECTED_ACTOR);
        assertThat(actor).doesNotContain("attacker");
    }

    @Test
    @DisplayName("③⛔ 不写业务表：事件 status/title 一字不动、证据行数不变（本口不是 close、不是报障）")
    void noteTouchesNoBusinessColumns() throws Exception {
        String incidentNo = createIncident(SN_A, "备注不许改状态");
        long statusBefore = scalar("SELECT status FROM ops_incident WHERE incident_no = '" + incidentNo + "'");
        long evidenceBefore = scalar("SELECT COUNT(*) FROM ops_incident_evidence WHERE incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')");

        mockMvc.perform(post("/ops/incidents/" + incidentNo + "/notes")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"只是记一句处理进展\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        assertThat(scalar("SELECT status FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("status 不得被备注改动").isEqualTo(statusBefore);
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident_evidence WHERE incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .as("备注⛔ 另开一条证据（落点只有 ops_audit_event）").isEqualTo(evidenceBefore);
        assertThat(text("SELECT title FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("title 一字不动").isEqualTo("备注不许改状态");
    }

    @Test
    @DisplayName("④同一条备注重放 ⇒ event_key 撞唯一键，表里仍一行且 duplicate=true（审计幂等）")
    void sameNoteReplayStaysOneAuditRow() throws Exception {
        String incidentNo = createIncident(SN_A, "重放试枪");
        String note = "{\"note\":\"已催风控复核\"}";
        mockMvc.perform(post("/ops/incidents/" + incidentNo + "/notes")
                        .contentType(MediaType.APPLICATION_JSON).content(note))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.duplicate").value(false));
        mockMvc.perform(post("/ops/incidents/" + incidentNo + "/notes")
                        .contentType(MediaType.APPLICATION_JSON).content(note))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.duplicate").value(true))
                .andExpect(jsonPath("$.data.actor").value(EXPECTED_ACTOR));

        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE action = 'NOTE' AND incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .as("同一 actor 的同一条备注重放不得重复入账").isEqualTo(1L);
    }

    @Test
    @DisplayName("⑤两条不同备注 ⇒ 两行、event_key 各异（幂等门⛔ 过宽到吞掉第二句话）")
    void twoDifferentNotesCreateTwoAuditRows() throws Exception {
        String incidentNo = createIncident(SN_A, "两句都要留下");
        for (String note : new String[]{"第一句-ALPHA", "第二句-BRAVO"}) {
            mockMvc.perform(post("/ops/incidents/" + incidentNo + "/notes")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"note\":\"" + note + "\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(200));
        }
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE action = 'NOTE' AND incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .as("两句不同文本 ⇒ 两条审计").isEqualTo(2L);
        assertThat(scalar("SELECT COUNT(DISTINCT event_key) FROM ops_audit_event WHERE action = 'NOTE'"
                + " AND incident_id = (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .as("event_key 逐条各异").isEqualTo(2L);
        assertThat(text("SELECT GROUP_CONCAT(detail ORDER BY id) FROM ops_audit_event WHERE action = 'NOTE'"
                + " AND incident_id = (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .as("两句原文都在").contains("ALPHA").contains("BRAVO");
    }

    @Test
    @DisplayName("⑥note 空白/缺失 ⇒ 结构化拒绝 + 机器码 INCIDENT_NOTE_REQUIRED，零行入审计")
    void blankNoteIsRejectedWithMachineCodeAndWritesNothing() throws Exception {
        String incidentNo = createIncident(SN_A, "没内容试枪");
        long before = scalar("SELECT COUNT(*) FROM ops_audit_event WHERE action = 'NOTE'");
        for (String body : new String[]{"{\"note\":\"   \"}", "{}", "{\"order_sn\":\"" + SN_B + "\"}"}) {
            mockMvc.perform(post("/ops/incidents/" + incidentNo + "/notes")
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(400))
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString("INCIDENT_NOTE_REQUIRED")));
        }
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE action = 'NOTE'"))
                .as("拒绝路径不得留下半行").isEqualTo(before);
    }

    @Test
    @DisplayName("⑦incidentNo 不存在 ⇒ INCIDENT_NOT_FOUND（⛔ 给不存在的事件写备注），零行入审计")
    void unknownIncidentNoIsRejectedAndWritesNothing() throws Exception {
        createIncident(SN_A, "对照事件");
        long before = scalar("SELECT COUNT(*) FROM ops_audit_event WHERE action = 'NOTE'");
        mockMvc.perform(post("/ops/incidents/INC-19700101-NOSUCHIT/notes")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"不存在的事件\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("INCIDENT_NOT_FOUND")));
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE action = 'NOTE'"))
                .as("拒绝路径不得留下半行").isEqualTo(before);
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

    private static String text(String sql) {
        try (Connection c = AdminItMiddleware.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (Exception e) {
            throw new IllegalStateException("探针查询失败: " + sql, e);
        }
    }
}
