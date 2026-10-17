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
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MO-D104-{@code WO-2.4}：关单口 {@code POST /ops/incidents/{incidentNo}/close}（04 §A2，卡 M13 第三枚写口）。
 *
 * <p>🔴 口径裁决（本批落地依据，出处已登记进 {@code Plan1/AUTOPILOT_STATE.md} deviations）：
 * 04 §A2 的 body 只有 {@code {reason}} 一枚键 ⇒ 目标态<b>不能</b>由请求体选 ⇒ 关单唯一目标态 = <b>6 CLOSED</b>，
 * 合法来源 = <b>{4 RESOLVED, 7 FALSE_POSITIVE}</b>（04 §A2「仅 RESOLVED/FALSE_POSITIVE 可关」+ 03 §4.1 该行
 * 「incident →CLOSED / FALSE_POSITIVE 人工（close）」。⛔ 不自造第三种（例如 close 带 target）。
 *
 * <p>判据钉的是「该不该关、关了之后库里是什么、拒绝时有没有写脏」，不是「回了个 200」：
 * <ol>
 *   <li>可关态（4/7）⇒ 200 且 status 落库 6；<b>resolved_at 的既有值不被覆盖</b>（它是 MTTR 终点，close 不是新的解决时间）；</li>
 *   <li>不可关态（1/2/3/5/6）⇒ 结构化 409 + 稳定机器码 {@code INCIDENT_NOT_CLOSABLE}，message 里点名当前态，且零写入；</li>
 *   <li>reason 空白/缺失 ⇒ 400 + {@code INCIDENT_REASON_REQUIRED}；事件不存在 ⇒ 404 + {@code INCIDENT_NOT_FOUND}；两条都零写入；</li>
 *   <li>actor 只从 Sa-Token 会话取 ⇒ 请求体自报 {@code actor} 一律被忽略；</li>
 *   <li>🔴 <b>读写之间的并发窗口必须被 CAS 挡住</b>：读时是 RESOLVED、写前被别人改成 OPEN ⇒ 0 行更新 ⇒ 409，
 *       且那条被改的状态<b>不得</b>被覆盖成 CLOSED、审计不得落半行（本格用行锁把窗口做成确定性的，不靠睡等）。</li>
 * </ol>
 *
 * <p>夹具：先用 {@code WO-2.2} 那枚真报障口建事件（status=1 OPEN），再用夹具 SQL 把 source 态摆成被测档
 * （4/7 等）—— 被测的只有 close 这一口。号段 991_421~991_425；{@code @BeforeEach} 先断本号段之外零行，
 * {@code @AfterEach} 删净 + 回读为零。写库只发生在这枚一次性容器里，⛔ 不碰现库 {@code mall}。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-wo24-placeholder-not-a-secret",
        "mall.ops.repair.precheck-secret=it-wo24-precheck-secret-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // /ops/** 在 admin 登录守卫内（同 OpsIncidentNoteIT 的 seam）
class OpsIncidentCloseIT {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long ORDER_A = 991_421L;
    private static final long ORDER_B = 991_422L;
    private static final long ORDER_C = 991_423L;
    private static final long ORDER_D = 991_424L;
    private static final long ORDER_E = 991_425L;
    private static final String SEG = ORDER_A + "," + ORDER_B + "," + ORDER_C + "," + ORDER_D + "," + ORDER_E;

    private static final String SN_A = "IT-WO24-991421";
    private static final String SN_B = "IT-WO24-991422";
    private static final String SN_C = "IT-WO24-991423";
    private static final String SN_D = "IT-WO24-991424";
    private static final String SN_E = "IT-WO24-991425";

    private static final String EXPECTED_ACTOR = "admin:" + AdminItAuthSeam.IT_ADMIN_ID;

    /** 4 RESOLVED 时写进库的「解决时间」：关单不得把它改写成 NOW()（那是 MTTR 终点，不是关单时刻） */
    private static final String RESOLVED_AT = "2026-01-02 03:04:05";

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
        seedOrder(ORDER_C, SN_C);
        seedOrder(ORDER_D, SN_D);
        seedOrder(ORDER_E, SN_E);
        // 🔴 前置成立证明：「零写入」类断言只认「除我之外没有别人」
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE action = 'CLOSE'"))
                .as("ops_audit_event 里本夹具之外不得有 CLOSE").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE order_id IN (" + SEG + ")"))
                .as("ops_incident 里本号段不得有残留").isZero();
    }

    @AfterEach
    void tearDown() {
        removeFixtures();
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id IN"
                + " (SELECT id FROM ops_incident WHERE order_id IN (" + SEG + "))"
                + " OR (action = 'CLOSE' AND incident_id IS NULL)")).as("审计残留").isZero();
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
                + " VALUES (" + id + ", 991420, '" + sn + "', NOW(), 1, 1, 0, 1,"
                + " 77.00, 77.00, 0, 0, 'IT wo24', '19900099120')");
    }

    /** 用 WO-2.2 那枚真报障口建事件（status=1）⇒ 返回 incident_no（⛔ 手插：被测链路自己的落点要真） */
    private String createIncident(String orderSn, String title) throws Exception {
        String body = mockMvc.perform(post("/ops/incidents").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_sn\":\"" + orderSn + "\",\"title\":\"" + title + "\","
                                + "\"description\":\"IT 关单夹具\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();
        return JSON.readTree(body).get("data").get("incident_no").asText();
    }

    /** 把 source 态摆成被测档（4/7 等）；夹具侧写库，⛔ 走被测口 */
    private static void setStatus(String incidentNo, int status, String resolvedAtLiteral) {
        update("UPDATE ops_incident SET status = " + status + ", resolved_at = " + resolvedAtLiteral
                + " WHERE incident_no = '" + incidentNo + "'");
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder closeRequest(
            String incidentNo, String body) {
        return post("/ops/incidents/" + incidentNo + "/close")
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    // ---------------- 判据 ----------------

    @Test
    @DisplayName("①RESOLVED 可关：200 + status 落 6 + resolved_at 原值不被覆盖 + 审计 CLOSE（actor/before/after/reason 齐），GET 详情读得到")
    void resolvedIncidentClosesAndLands() throws Exception {
        String incidentNo = createIncident(SN_A, "关单靶事件");
        setStatus(incidentNo, 4, "'" + RESOLVED_AT + "'");

        mockMvc.perform(closeRequest(incidentNo, "{\"reason\":\"已线下退款并核对流水\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.incident_no").value(incidentNo))
                .andExpect(jsonPath("$.data.status").value(6));

        assertThat(scalar("SELECT status FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("可关态 ⇒ status 落库 6 CLOSED").isEqualTo(6L);
        assertThat(text("SELECT DATE_FORMAT(resolved_at, '%Y-%m-%d %H:%i:%s') FROM ops_incident"
                + " WHERE incident_no = '" + incidentNo + "'"))
                .as("resolved_at 是 MTTR 终点，关单⛔ 覆盖既有解决时间").isEqualTo(RESOLVED_AT);
        assertThat(text("SELECT title FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("本口只动 status/resolved_at，title 一字不动").isEqualTo("关单靶事件");

        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE action = 'CLOSE' AND incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .as("审计里恰有一条 CLOSE").isEqualTo(1L);
        assertThat(text("SELECT actor FROM ops_audit_event WHERE action = 'CLOSE' AND incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .as("署名是会话身份").isEqualTo(EXPECTED_ACTOR);
        assertThat(text("SELECT before_state FROM ops_audit_event WHERE action = 'CLOSE' AND incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .as("before_state 记来源态").isEqualTo("RESOLVED");
        assertThat(text("SELECT after_state FROM ops_audit_event WHERE action = 'CLOSE' AND incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .as("after_state 记目标态").isEqualTo("CLOSED");
        assertThat(text("SELECT detail FROM ops_audit_event WHERE action = 'CLOSE' AND incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .as("reason 原文要在 detail 里").contains("线下退款并核对流水");

        // 阳性对照：写进去的终态，读面念得出来（读不到就是没写进去，别拿 200 当交付）
        mockMvc.perform(get("/ops/incidents/" + incidentNo))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.incident.status").value(6));
    }

    @Test
    @DisplayName("②FALSE_POSITIVE 也可关（第二枚合法来源）：200 + status 落 6 + 空的 resolved_at 由 close 补上")
    void falsePositiveIncidentCloses() throws Exception {
        String incidentNo = createIncident(SN_B, "误报关单");
        setStatus(incidentNo, 7, "NULL");

        mockMvc.perform(closeRequest(incidentNo, "{\"reason\":\"确认是误报，关闭归档\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.status").value(6));

        assertThat(scalar("SELECT status FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("FALSE_POSITIVE 也是合法来源（04 §A2）").isEqualTo(6L);
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE incident_no = '" + incidentNo + "'"
                + " AND resolved_at IS NOT NULL")).as("终态时间由 close 补上").isEqualTo(1L);
        assertThat(text("SELECT before_state FROM ops_audit_event WHERE action = 'CLOSE' AND incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .isEqualTo("FALSE_POSITIVE");
    }

    @Test
    @DisplayName("③不可关态（OPEN/IN_PROGRESS/WAITING_REPAIR/ESCALATED/CLOSED）⇒ 409 + INCIDENT_NOT_CLOSABLE 并点名当前态，零写入")
    void nonClosableStatesAreRejectedWithStructured409() throws Exception {
        long[] orders = {ORDER_A, ORDER_B, ORDER_C, ORDER_D, ORDER_E};
        String[] sns = {SN_A, SN_B, SN_C, SN_D, SN_E};
        int[] statuses = {1, 2, 3, 5, 6};
        String[] names = {"OPEN", "IN_PROGRESS", "WAITING_REPAIR", "ESCALATED", "CLOSED"};

        for (int i = 0; i < statuses.length; i++) {
            String incidentNo = createIncident(sns[i], "不可关态-" + names[i]);
            setStatus(incidentNo, statuses[i], "NULL");

            mockMvc.perform(closeRequest(incidentNo, "{\"reason\":\"试关\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(409))
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString("INCIDENT_NOT_CLOSABLE")))
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString(names[i])));

            assertThat(scalar("SELECT status FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                    .as("拒绝路径不得改状态：" + names[i]).isEqualTo((long) statuses[i]);
        }
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE action = 'CLOSE'"))
                .as("不可关态的试关一条审计都不许留").isZero();
    }

    @Test
    @DisplayName("④reason 空白/缺失 ⇒ 400 + INCIDENT_REASON_REQUIRED，状态与审计零变化")
    void blankReasonIsRejected() throws Exception {
        String incidentNo = createIncident(SN_A, "没理由试枪");
        setStatus(incidentNo, 4, "NULL");
        long auditBefore = scalar("SELECT COUNT(*) FROM ops_audit_event WHERE action = 'CLOSE'");

        for (String body : new String[]{"{}", "{\"reason\":\"   \"}", "{\"note\":\"理由写错键了\"}"}) {
            mockMvc.perform(closeRequest(incidentNo, body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(400))
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString("INCIDENT_REASON_REQUIRED")));
        }
        assertThat(scalar("SELECT status FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("拒绝路径不得关单").isEqualTo(4L);
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE action = 'CLOSE'"))
                .as("拒绝路径不得留半行审计").isEqualTo(auditBefore);
    }

    @Test
    @DisplayName("⑤incidentNo 不存在 ⇒ 404 + INCIDENT_NOT_FOUND，零审计")
    void unknownIncidentNoIsRejected() throws Exception {
        mockMvc.perform(closeRequest("INC-19700101-NOSUCHIT", "{\"reason\":\"不存在的事件\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("INCIDENT_NOT_FOUND")));
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE action = 'CLOSE'"))
                .as("拒绝路径不得留半行审计").isZero();
    }

    @Test
    @DisplayName("⑥actor 只从 Sa-Token 会话取：请求体自报 actor/created_by 一律被忽略")
    void auditActorComesFromSessionNotFromBody() throws Exception {
        String incidentNo = createIncident(SN_A, "自报身份试枪");
        setStatus(incidentNo, 4, "NULL");

        mockMvc.perform(closeRequest(incidentNo, "{\"reason\":\"关掉\",\"actor\":\"attacker\","
                        + "\"closed_by\":\"attacker\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        String actor = text("SELECT actor FROM ops_audit_event WHERE action = 'CLOSE' AND incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')");
        assertThat(actor).as("署名必须是会话身份，⛔ 采信请求体").isEqualTo(EXPECTED_ACTOR);
        assertThat(actor).doesNotContain("attacker");
    }

    @Test
    @DisplayName("⑦读后写竞争：读时 RESOLVED、写前被别人改成 OPEN ⇒ CAS 0 行 ⇒ 409，别人的状态不被覆盖、零审计")
    void concurrentStatusChangeIsNotOverwritten() throws Exception {
        String incidentNo = createIncident(SN_A, "并发关单试枪");
        setStatus(incidentNo, 4, "NULL");

        // 抢在 close 读到 RESOLVED 之后、写之前改状态：用行锁把「读后写」窗口做成确定性的
        try (Connection holder = AdminItMiddleware.connect()) {
            holder.setAutoCommit(false);
            try (Statement s = holder.createStatement()) {
                s.executeUpdate("UPDATE ops_incident SET status = 1 WHERE incident_no = '" + incidentNo + "'");
            }
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<MvcResult> pending = pool.submit(() -> mockMvc
                        .perform(closeRequest(incidentNo, "{\"reason\":\"并发试枪\"}")).andReturn());
                awaitCloseBlockedOnRowLock();
                holder.commit(); // close 的 UPDATE 此刻才拿到行 ⇒ 条件已不成立
                String body = pending.get(60, TimeUnit.SECONDS).getResponse().getContentAsString();
                JsonNode json = JSON.readTree(body);
                assertThat(json.get("code").asLong())
                        .as("读后写竞争 ⇒ 结构化 409（⛔ 无守卫改回去）:" + body).isEqualTo(409);
                assertThat(json.get("message").asText())
                        .as("走的是 CAS 零行那一支").contains("INCIDENT_NOT_CLOSABLE").contains("并发");
            } finally {
                pool.shutdownNow();
            }
        }

        assertThat(scalar("SELECT status FROM ops_incident WHERE incident_no = '" + incidentNo + "'"))
                .as("别人读后写进去的 OPEN 不得被覆盖成 CLOSED").isEqualTo(1L);
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE action = 'CLOSE' AND incident_id ="
                + " (SELECT id FROM ops_incident WHERE incident_no = '" + incidentNo + "')"))
                .as("CAS 拒绝路径不得留半行审计").isZero();
    }

    /** 等 close 请求真的卡在行锁上（前置不成立就当场红，别用睡等把时序赌过去） */
    private static void awaitCloseBlockedOnRowLock() throws Exception {
        long deadline = System.currentTimeMillis() + 30_000L;
        while (System.currentTimeMillis() < deadline) {
            if (rootScalar("SELECT COUNT(*) FROM information_schema.innodb_trx"
                    + " WHERE trx_state = 'LOCK WAIT'") > 0) {
                return;
            }
            Thread.sleep(100L);
        }
        throw new IllegalStateException("前置不成立：关单请求未进入 LOCK WAIT，并发窗口没造出来");
    }

    /**
     * {@code information_schema.innodb_trx} 要 PROCESS 权限，容器业务账号 {@code mall_it} 没有 ⇒ 这条探针走 root。
     * （MySQLContainer 的 root 口令与 {@code withPassword} 同值；只在一次性容器里用。）
     */
    private static long rootScalar(String sql) {
        try (Connection c = java.sql.DriverManager.getConnection(
                AdminItMiddleware.jdbcUrl(), "root", AdminItMiddleware.password());
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : -1L;
        } catch (Exception e) {
            throw new IllegalStateException("root 探针查询失败: " + sql, e);
        }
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
