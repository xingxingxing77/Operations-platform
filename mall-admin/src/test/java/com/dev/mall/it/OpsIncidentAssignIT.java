package com.dev.mall.it;

import cn.dev33.satoken.stp.StpUtil;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.common.dto.UserDto;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 事件负责人指派口 {@code POST /ops/incidents/{incidentNo}/assign} 的行为契约（集成测试）。
 *
 * <p>验证负责人字段读写、权限门、幂等与审计，而不是只看是否返回 200：
 * <ol>
 *   <li>未登录（坏 token）⇒ 401、无 EXECUTE 资源位 ⇒ 403，两条拒绝路径均零写入、零审计；</li>
 *   <li>指派给存在的 ums_admin.id：回读行/列表/详情三处 owner 三字段正确，库里只改 owner_admin_id，
 *       title/status/resolved_at 一字不动，ops_audit_event 多一行 ASSIGN（detail 含新旧 owner，actor 来自会话）；</li>
 *   <li>同目标重复指派 ⇒ changed=false、零新增审计；同一 transition 重放（先改 B 再改回 A 再改 B）
 *       命中 uk_ops_audit_event_key ⇒ duplicate=true 且不重复入账；</li>
 *   <li>owner_admin_id=null 取消指派 ⇒ 三字段 null、ASSIGN 审计记录旧值→null；</li>
 *   <li>缺键/非整数/负数/类型不对 ⇒ 400 INCIDENT_OWNER_INVALID；不存在的 owner ⇒ 400 INCIDENT_OWNER_NOT_FOUND；
 *       不存在的事件 ⇒ 404 INCIDENT_NOT_FOUND；全部零写入、零审计。</li>
 * </ol>
 *
 * <p>夹具号段 992_201（事件 id）/ 992_301（order_id），避开既有 991_xxx / 993_xxx 与 992_001~099 段；
 * 负责人账号直接用 mall.sql 种子 ums_admin（3=admin/系统管理员、4=macro/macro），不额外建账号。
 * 列级授权探针（ops_writer_admin 能改 owner_admin_id、不能改 title；读 ums_admin 三列）在
 * {@link OpsWriterAdminColumnGrantIT} 与 portal 的 {@code OpsAccountGuardIT} 中。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-incident-assign-token",
        "mall.ops.repair.precheck-secret=it-incident-assign-precheck",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // /ops/** 位于 admin 登录守卫内，默认请求带测试会话 token
class OpsIncidentAssignIT {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long INCIDENT_ID = 992_201L;
    private static final long ORDER_ID = 992_301L;
    private static final String INCIDENT_NO = "INC-ITASSIGN-001";
    private static final String ORDER_SN = "ITASSIGN-992301";
    private static final String TITLE = "ITASSIGN-负责人指派靶";
    private static final String FIXED_RESOLVED_AT = "2026-01-03 04:05:06";

    /** 种子 ums_admin：id=3 username=admin nick_name=系统管理员。 */
    private static final long OWNER_A = 3L;
    private static final String OWNER_A_USERNAME = "admin";
    private static final String OWNER_A_NICK = "系统管理员";
    /** 种子 ums_admin：id=4 username=macro nick_name=macro。 */
    private static final long OWNER_B = 4L;
    private static final String OWNER_B_USERNAME = "macro";
    private static final String OWNER_B_NICK = "macro";

    /** 无 EXECUTE 资源位的测试管理员会话 id（998_999_xxx 为本项目 IT 保留段）。 */
    private static final long NO_EXEC_ADMIN_ID = 998_999_301L;
    private static final String EXPECTED_ACTOR = "admin:" + AdminItAuthSeam.IT_ADMIN_ID;

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
    }

    @BeforeEach
    void fixtures() {
        removeFixtures();
        update("INSERT INTO ops_incident (id, incident_no, fingerprint, type, severity, status, order_id,"
                + " order_sn, title, detected_at, last_seen_at, detect_count, resolved_at, source)"
                + " VALUES (" + INCIDENT_ID + ", '" + INCIDENT_NO + "', 'A1:" + ORDER_ID + ":oms_order',"
                + " 'ITASSIGN', 2, 4, " + ORDER_ID + ", '" + ORDER_SN + "', '" + TITLE + "', NOW(), NOW(), 1,"
                + " '" + FIXED_RESOLVED_AT + "', 1)");
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE id BETWEEN " + INCIDENT_ID
                + " AND " + (INCIDENT_ID + 99)))
                .as("事件夹具只应有本类的一行").isEqualTo(1L);
        assertThat(scalar("SELECT COUNT(*) FROM ums_admin WHERE id IN (" + OWNER_A + "," + OWNER_B + ")"))
                .as("种子负责人账号必须存在").isEqualTo(2L);
    }

    @AfterEach
    void tearDown() {
        removeFixtures();
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE id BETWEEN " + INCIDENT_ID
                + " AND " + (INCIDENT_ID + 99))).as("ops_incident 残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id BETWEEN " + INCIDENT_ID
                + " AND " + (INCIDENT_ID + 99))).as("审计残留").isZero();
    }

    private static void removeFixtures() {
        update("DELETE FROM ops_audit_event WHERE incident_id BETWEEN " + INCIDENT_ID
                        + " AND " + (INCIDENT_ID + 99),
                "DELETE FROM ops_incident_evidence WHERE incident_id BETWEEN " + INCIDENT_ID
                        + " AND " + (INCIDENT_ID + 99),
                "DELETE FROM ops_incident WHERE id BETWEEN " + INCIDENT_ID + " AND " + (INCIDENT_ID + 99)
                        + " OR order_id = " + ORDER_ID);
    }

    @Test
    @DisplayName("①未登录 401 / 无 EXECUTE 403：拒绝路径零写入、零审计")
    void loginAndExecutePermissionAreRequired() throws Exception {
        long auditBefore = auditCount();
        MvcResult anonymous = mockMvc.perform(post("/ops/incidents/" + INCIDENT_NO + "/assign")
                        .header("Authorization", "Bearer not-a-real-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"owner_admin_id\":" + OWNER_A + "}"))
                .andReturn();
        assertThat(anonymous.getResponse().getStatus()).as("无登录态 ⇒ HTTP 401").isEqualTo(401);
        assertThat(JSON.readTree(anonymous.getResponse().getContentAsString()).get("code").asLong())
                .as("body code 401").isEqualTo(401L);
        assertNoWrite(auditBefore);

        String noExecToken = createNoExecuteToken();
        MvcResult denied = mockMvc.perform(post("/ops/incidents/" + INCIDENT_NO + "/assign")
                        .header("Authorization", "Bearer " + noExecToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"owner_admin_id\":" + OWNER_A + "}"))
                .andReturn();
        assertThat(denied.getResponse().getStatus()).as("无 EXECUTE 资源位 ⇒ HTTP 403").isEqualTo(403);
        JsonNode deniedJson = JSON.readTree(denied.getResponse().getContentAsString());
        assertThat(deniedJson.get("code").asLong()).isEqualTo(403L);
        assertThat(deniedJson.get("message").asText()).contains("OPS_PERMISSION_DENIED");
        assertNoWrite(auditBefore);
    }

    @Test
    @DisplayName("②指派给存在的 ums_admin：列表/详情/回读三字段正确，只改 owner_admin_id，写 ASSIGN 审计")
    void assignUpdatesOwnerAndWritesAuditWithoutTouchingOtherColumns() throws Exception {
        MvcResult result = postAssign(INCIDENT_NO, "{\"owner_admin_id\":" + OWNER_A
                + ",\"actor\":\"attacker\",\"created_by\":\"attacker\"}");
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = JSON.readTree(result.getResponse().getContentAsString()).get("data");
        assertThat(data.get("incident_no").asText()).isEqualTo(INCIDENT_NO);
        assertThat(data.get("status").asInt()).as("指派不改状态").isEqualTo(4);
        assertThat(data.get("title").asText()).as("指派不改标题").isEqualTo(TITLE);
        assertThat(data.get("resolved_at").asText()).as("指派不改终态时间").startsWith("2026-01-03T04:05:06");
        assertThat(data.get("owner_admin_id").asLong()).isEqualTo(OWNER_A);
        assertThat(data.get("owner_username").asText()).isEqualTo(OWNER_A_USERNAME);
        assertThat(data.get("owner_nick_name").asText()).isEqualTo(OWNER_A_NICK);
        assertThat(data.get("changed").asBoolean()).isTrue();
        assertThat(data.get("duplicate").asBoolean()).isFalse();

        assertThat(ownerInDb()).isEqualTo(OWNER_A);
        assertThat(text("SELECT CONCAT(title, '|', status, '|', DATE_FORMAT(resolved_at, '%Y-%m-%d %H:%i:%s'))"
                + " FROM ops_incident WHERE incident_no = '" + INCIDENT_NO + "'"))
                .as("业务表其他列一字未动").isEqualTo(TITLE + "|4|" + FIXED_RESOLVED_AT);

        assertThat(auditCount()).as("恰好一条 ASSIGN 审计").isEqualTo(1L);
        assertThat(text("SELECT actor FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID
                + " AND action = 'ASSIGN'")).as("actor 只取会话身份，⛔ 采信请求体")
                .isEqualTo(EXPECTED_ACTOR);
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID
                + " AND action = 'ASSIGN' AND before_state IS NULL AND after_state IS NULL"))
                .as("ASSIGN 审计 before_state/after_state 为 NULL").isEqualTo(1L);
        JsonNode detail = JSON.readTree(text("SELECT detail FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID
                + " AND action = 'ASSIGN'"));
        assertThat(detail.get("incident_no").asText()).isEqualTo(INCIDENT_NO);
        assertThat(detail.get("owner_admin_id").asLong()).isEqualTo(OWNER_A);
        assertThat(detail.get("previous_owner_admin_id").isNull()).as("首次指派旧值为 null").isTrue();
        assertThat(detail.get("trigger").asText()).contains("/assign");

        String listBody = mockMvc.perform(get("/ops/incidents").param("keyword", INCIDENT_NO))
                .andReturn().getResponse().getContentAsString();
        JsonNode listRow = JSON.readTree(listBody).get("data").get("list").get(0);
        assertThat(listRow.get("owner_admin_id").asLong()).as("列表回读负责人 id").isEqualTo(OWNER_A);
        assertThat(listRow.get("owner_username").asText()).isEqualTo(OWNER_A_USERNAME);
        assertThat(listRow.get("owner_nick_name").asText()).isEqualTo(OWNER_A_NICK);

        String detailBody = mockMvc.perform(get("/ops/incidents/" + INCIDENT_NO))
                .andReturn().getResponse().getContentAsString();
        JsonNode detailIncident = JSON.readTree(detailBody).get("data").get("incident");
        assertThat(detailIncident.get("owner_admin_id").asLong()).as("详情回读负责人 id").isEqualTo(OWNER_A);
        assertThat(detailIncident.get("owner_username").asText()).isEqualTo(OWNER_A_USERNAME);
        assertThat(detailIncident.get("owner_nick_name").asText()).isEqualTo(OWNER_A_NICK);
    }

    @Test
    @DisplayName("③同目标 no-op 与同 transition 重放：changed/duplicate 正确且不重复写审计")
    void sameTargetIsNoOpAndRepeatedTransitionIsAuditIdempotent() throws Exception {
        JsonNode first = assignData(INCIDENT_NO, OWNER_A);
        assertThat(first.get("changed").asBoolean()).isTrue();
        assertThat(first.get("duplicate").asBoolean()).isFalse();
        assertThat(auditCount()).isEqualTo(1L);

        JsonNode sameAgain = assignData(INCIDENT_NO, OWNER_A);
        assertThat(sameAgain.get("changed").asBoolean()).as("同目标 ⇒ changed=false").isFalse();
        assertThat(sameAgain.get("duplicate").asBoolean()).isFalse();
        assertThat(sameAgain.get("owner_admin_id").asLong()).isEqualTo(OWNER_A);
        assertThat(auditCount()).as("no-op 不新增审计").isEqualTo(1L);

        JsonNode toB = assignData(INCIDENT_NO, OWNER_B);
        assertThat(toB.get("changed").asBoolean()).isTrue();
        assertThat(toB.get("owner_username").asText()).isEqualTo(OWNER_B_USERNAME);
        assertThat(toB.get("owner_nick_name").asText()).isEqualTo(OWNER_B_NICK);
        assertThat(auditCount()).isEqualTo(2L);

        JsonNode backToA = assignData(INCIDENT_NO, OWNER_A);
        assertThat(backToA.get("changed").asBoolean()).isTrue();
        assertThat(backToA.get("duplicate").asBoolean()).isFalse();
        assertThat(auditCount()).isEqualTo(3L);

        JsonNode replayToB = assignData(INCIDENT_NO, OWNER_B);
        assertThat(replayToB.get("changed").asBoolean()).as("状态确实变到 B").isTrue();
        assertThat(replayToB.get("duplicate").asBoolean()).as("同一 transition（3->4）重放命中唯一键").isTrue();
        assertThat(replayToB.get("owner_admin_id").asLong()).isEqualTo(OWNER_B);
        assertThat(auditCount()).as("重放不重复入账").isEqualTo(3L);
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID
                + " AND action = 'ASSIGN' AND JSON_UNQUOTE(JSON_EXTRACT(detail, '$.previous_owner_admin_id')) = '3'"
                + " AND JSON_UNQUOTE(JSON_EXTRACT(detail, '$.owner_admin_id')) = '4'"))
                .as("3->4 transition 的审计恰一行").isEqualTo(1L);
    }

    @Test
    @DisplayName("④owner_admin_id=null 取消指派：三字段回 null，审计记录旧值→null")
    void cancelAssignmentClearsOwnerAndAuditsPreviousValue() throws Exception {
        assignData(INCIDENT_NO, OWNER_A);
        assertThat(auditCount()).isEqualTo(1L);

        JsonNode cleared = assignData(INCIDENT_NO, null);
        assertThat(cleared.get("changed").asBoolean()).isTrue();
        assertThat(cleared.get("duplicate").asBoolean()).isFalse();
        assertThat(cleared.has("owner_admin_id")).isTrue();
        assertThat(cleared.get("owner_admin_id").isNull()).as("取消指派 ⇒ owner_admin_id=null").isTrue();
        assertThat(cleared.get("owner_username").isNull()).isTrue();
        assertThat(cleared.get("owner_nick_name").isNull()).isTrue();
        assertThat(cleared.get("status").asInt()).isEqualTo(4);
        assertThat(cleared.get("title").asText()).isEqualTo(TITLE);
        assertThat(ownerInDb()).isNull();
        assertThat(auditCount()).as("取消指派新增一条 ASSIGN 审计").isEqualTo(2L);

        JsonNode detail = JSON.readTree(text("SELECT detail FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID
                + " AND action = 'ASSIGN' ORDER BY id DESC LIMIT 1"));
        assertThat(detail.get("owner_admin_id").isNull()).as("新值为 null").isTrue();
        assertThat(detail.get("previous_owner_admin_id").asLong()).as("旧值记录为 A").isEqualTo(OWNER_A);
        assertThat(text("SELECT actor FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID
                + " AND action = 'ASSIGN' ORDER BY id DESC LIMIT 1")).isEqualTo(EXPECTED_ACTOR);
    }

    @Test
    @DisplayName("⑤非法请求体/不存在的 owner/不存在的事件：固定错码且零写入零审计")
    void invalidRequestsAreRejectedWithoutWrites() throws Exception {
        long auditBefore = auditCount();
        for (String badBody : List.of("{}", "{\"owner_admin_id\":\"3\"}", "{\"owner_admin_id\":-1}",
                "{\"owner_admin_id\":1.5}", "{\"owner_admin_id\":true}", "{\"owner_admin_id\":[]}")) {
            MvcResult bad = postAssign(INCIDENT_NO, badBody);
            assertThat(bad.getResponse().getStatus()).as("body=" + badBody).isEqualTo(400);
            JsonNode badJson = JSON.readTree(bad.getResponse().getContentAsString());
            assertThat(badJson.get("code").asLong()).isEqualTo(400L);
            assertThat(badJson.get("message").asText()).as("body=" + badBody).contains("INCIDENT_OWNER_INVALID");
        }
        assertNoWrite(auditBefore);

        MvcResult unknownOwner = postAssign(INCIDENT_NO, "{\"owner_admin_id\":999999999}");
        assertThat(unknownOwner.getResponse().getStatus()).isEqualTo(400);
        JsonNode unknownOwnerJson = JSON.readTree(unknownOwner.getResponse().getContentAsString());
        assertThat(unknownOwnerJson.get("code").asLong()).isEqualTo(400L);
        assertThat(unknownOwnerJson.get("message").asText()).contains("INCIDENT_OWNER_NOT_FOUND");
        assertNoWrite(auditBefore);

        MvcResult noIncident = postAssign("INC-ITASSIGN-NOSUCH", "{\"owner_admin_id\":" + OWNER_A + "}");
        assertThat(noIncident.getResponse().getStatus()).isEqualTo(404);
        JsonNode noIncidentJson = JSON.readTree(noIncident.getResponse().getContentAsString());
        assertThat(noIncidentJson.get("code").asLong()).isEqualTo(404L);
        assertThat(noIncidentJson.get("message").asText()).contains("INCIDENT_NOT_FOUND");
        assertNoWrite(auditBefore);
    }

    // ---------------- 辅助方法 ----------------

    private MvcResult postAssign(String incidentNo, String json) throws Exception {
        return mockMvc.perform(post("/ops/incidents/" + incidentNo + "/assign")
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andReturn();
    }

    private JsonNode assignData(String incidentNo, Long ownerAdminId) throws Exception {
        String json = ownerAdminId == null
                ? "{\"owner_admin_id\":null}"
                : "{\"owner_admin_id\":" + ownerAdminId + "}";
        MvcResult result = postAssign(incidentNo, json);
        assertThat(result.getResponse().getStatus()).as("指派响应 HTTP 状态").isEqualTo(200);
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
        assertThat(body.get("code").asLong()).isEqualTo(200L);
        return body.get("data");
    }

    private static String createNoExecuteToken() {
        String token = StpUtil.createLoginSession(NO_EXEC_ADMIN_ID);
        UserDto user = new UserDto();
        user.setId(NO_EXEC_ADMIN_ID);
        user.setUsername("it-assign-no-exec");
        user.setPermissionList(List.of("13:优惠券管理"));
        StpUtil.getSessionByLoginId(NO_EXEC_ADMIN_ID).set(AuthConstant.STP_ADMIN_INFO, user);
        return token;
    }

    private static void assertNoWrite(long auditBefore) {
        assertThat(ownerInDb()).as("拒绝路径不得改 owner_admin_id").isNull();
        assertThat(auditCount()).as("拒绝路径不得新增 ASSIGN 审计").isEqualTo(auditBefore);
        assertThat(text("SELECT CONCAT(title, '|', status, '|', DATE_FORMAT(resolved_at, '%Y-%m-%d %H:%i:%s'))"
                + " FROM ops_incident WHERE incident_no = '" + INCIDENT_NO + "'"))
                .as("拒绝路径不得改业务列").isEqualTo(TITLE + "|4|" + FIXED_RESOLVED_AT);
    }

    private static Long ownerInDb() {
        String value = text("SELECT owner_admin_id FROM ops_incident WHERE incident_no = '" + INCIDENT_NO + "'");
        return value == null ? null : Long.valueOf(value);
    }

    private static long auditCount() {
        return scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID
                + " AND action = 'ASSIGN'");
    }

    private static void update(String... sqls) {
        ItSql.update(sqls);
    }

    private static long scalar(String sql) {
        return ItSql.scalarLongOrMinusOne(sql);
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
