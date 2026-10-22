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
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcBuilderCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 运维修复计划「审批挑战」守卫的集成测试：四个「未通过审批挑战就批准」的拒绝路径，
 * 加一条「客户端自报布尔不能替代服务端二次确认」的守卫用例。
 *
 * <p>背景：这些守卫在 {@code OpsRepairPlanController}（{@code approvalChallenge} + {@code approve}）已实现，
 * 但此前测试代码里没有任何用例覆盖它们，本类把每条守卫补成可验证的断言。
 *
 * <p>本类刻意不做「签发挑战 → 批准成功」的正向全链：那条路要 {@code ops_compute_command_digest} /
 * {@code ops_approve_plan} 两个存储过程，而 {@code AdminItMiddleware} 的夹具库 {@code mall_admin_it}
 * 不安装 ops 存储过程脚本，正向全链由使用专属 {@code mall} 库的测试补齐。
 * 本类的正向用例只有两个：① {@code GET /repair-plans/{id}} 返回 200（证明种子数据、鉴权、路由接线都真的成立）；
 * ② 六个负向分别落在<b>不同的</b> result_code 上（MISSING / INVALID / SUBJECT_MISMATCH / EXPIRED /
 * VERSION_MISMATCH），逐条证明「该守卫单独因该缺陷而触发」，而不是一刀切失败。
 *
 * <p>守卫与用例的对应关系：摘掉 {@code approve} 里的「令牌必填」守卫
 * （{@code OpsRepairPlanController.java} 的 {@code if (token == null || token.isBlank())} 整段），
 * {@code approveWithoutTokenIs409Missing} 与 {@code selfReportedBooleanIsNotSecondConfirmation} 两条必须失败。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-m7d-ops-placeholder-not-a-secret",
        "mall.ops.repair.precheck-secret=it-m7d-precheck-secret-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(OpsApprovalChallengeIT.OpsApprovalAuthSeam.class)
class OpsApprovalChallengeIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 挑战令牌 Redis 键前缀（与 `OpsRepairPlanController.CHALLENGE_KEY_PREFIX` 逐字一致）。 */
    private static final String CHALLENGE_PREFIX = "mall:ops:approval-challenge:";

    /** 本类专用的「已登录 + 有营销权限」管理员（998_999_xxx 段是本项目 IT 夹具的保留号段）。 */
    static final long IT_OPS_ADMIN_ID = 998_999_002L;
    static final String IT_OPS_ADMIN_NAME = "it-ops-approver";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private StringRedisTemplate redis;

    private long planId;
    private long incidentId;
    private final List<String> seededTokens = new ArrayList<>();

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
    }

    /**
     * 审批接口的「已登录」测试配置，比 {@link AdminItAuthSeam} 多一步：把带<b>营销权限</b>的 {@link UserDto}
     * 写进会话的 {@link AuthConstant#STP_ADMIN_INFO}。
     *
     * <p>为什么必须多这一步：{@code /ops/repair-plans/**} 的写口要过 {@code AiOperationsPermission} 校验
     * （{@code granted(user)} 读 {@code user.getPermissionList()}），而 {@code AdminItAuthSeam} 只准备了
     * 「登录有效」这一半、会话里没有 adminInfo，写口会先返回「未取到后台登录态」而不是要验证的 409。
     */
    @TestConfiguration
    static class OpsApprovalAuthSeam {

        @Bean
        MockMvcBuilderCustomizer opsApprovalAuthCustomizer() {
            return builder -> {
                String token = StpUtil.createLoginSession(IT_OPS_ADMIN_ID);
                UserDto dto = new UserDto();
                dto.setId(IT_OPS_ADMIN_ID);
                dto.setUsername(IT_OPS_ADMIN_NAME);
                // 权限串形如 "13:优惠券管理"（与 UmsAdminServiceImpl 的拼法一致）；权限校验按冒号后的名字判断。
                dto.setPermissionList(List.of("13:优惠券管理"));
                StpUtil.getSessionByLoginId(IT_OPS_ADMIN_ID).set(AuthConstant.STP_ADMIN_INFO, dto);
                builder.defaultRequest(
                        MockMvcRequestBuilders.get("/").header("Authorization", "Bearer " + token));
            };
        }
    }

    @BeforeEach
    void seedPlan() throws Exception {
        try (Connection c = AdminItMiddleware.connect()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO ops_incident (incident_no, fingerprint, type, title, detected_at)"
                            + " VALUES (?, ?, 'PAY_ORDER_MISMATCH', 'IT-approval-challenge', NOW())",
                    Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, "INC-IT-" + UUID.randomUUID().toString().substring(0, 12));
                ps.setString(2, "it-approval:" + UUID.randomUUID());
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    rs.next();
                    incidentId = rs.getLong(1);
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO ops_repair_plan (incident_id, version, action, preconditions, params,"
                            + " risk_level, status) VALUES (?, 1, 'reconcile_order_payment', JSON_ARRAY(),"
                            + " JSON_OBJECT('order_id', 1, 'order_sn', 'IT-1', 'amount', 1.00, 'currency', 'CNY'), 2, 3)",
                    Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, incidentId);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    rs.next();
                    planId = rs.getLong(1);
                }
            }
        }
    }

    @AfterEach
    void cleanUp() throws Exception {
        for (String key : seededTokens) {
            redis.delete(key);
        }
        seededTokens.clear();
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("DELETE FROM ops_repair_plan WHERE id = " + planId);
            s.execute("DELETE FROM ops_incident WHERE id = " + incidentId);
        }
    }

    // ------------------------------------------------------------------
    // 测试夹具与工具方法
    // ------------------------------------------------------------------

    /** 按 {@code OpsRepairPlanController} 的签发格式（{@code subject|plan_id|version|digest|expiresAt}）直接写入一枚挑战令牌。 */
    private String seedChallenge(String subject, int version, String digest, long expiresAt) {
        String token = "AC-" + UUID.randomUUID().toString().replace("-", "");
        String key = CHALLENGE_PREFIX + token;
        redis.opsForValue().set(key, subject + "|" + planId + "|" + version + "|" + digest + "|" + expiresAt,
                300, TimeUnit.SECONDS);
        seededTokens.add(key);
        return token;
    }

    private MvcResult approve(String body) throws Exception {
        return mockMvc.perform(post("/ops/repair-plans/" + planId + "/approve")
                        .header("If-Match", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
    }

    private static JsonNode json(MvcResult r) throws Exception {
        return MAPPER.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static void assertCode(JsonNode body, long code, String message, String scene) {
        assertThat(body.path("code").asLong()).as(scene + " ⇒ 信封 code").isEqualTo(code);
        assertThat(body.path("message").asText()).as(scene + " ⇒ result_code").isEqualTo(message);
    }

    // ------------------------------------------------------------------
    // 正向用例：种子数据 + 鉴权 + 路由接线都真的成立
    // ------------------------------------------------------------------

    @Test
    @DisplayName("阳性对照：种子计划可经 GET /repair-plans/{id} 读到（HTTP 链路 + 会话 + 库接线都成立）")
    void seededPlanIsReadableViaDetail() throws Exception {
        MvcResult r = mockMvc.perform(get("/ops/repair-plans/" + planId)).andReturn();
        JsonNode body = json(r);
        assertThat(r.getResponse().getStatus()).as("HTTP").isEqualTo(200);
        assertThat(body.path("code").asLong()).as("CommonResult.code").isEqualTo(200);
        assertThat(body.path("data").path("plan").path("id").asLong()).as("读到的正是刚种的那条计划")
                .isEqualTo(planId);
    }

    // ------------------------------------------------------------------
    // 负向用例 1：未取审批挑战直接 approve
    // ------------------------------------------------------------------

    @Test
    @DisplayName("⑳-1：没先取 approval-challenge、body 无令牌 ⇒ 409 OPS_APPROVAL_CHALLENGE_MISSING（⛔ 不落待批）")
    void approveWithoutTokenIs409Missing() throws Exception {
        JsonNode body = json(approve("{}"));
        assertCode(body, 409L, "OPS_APPROVAL_CHALLENGE_MISSING", "无令牌");
    }

    // ------------------------------------------------------------------
    // 负向用例 2：confirmed:true 这类客户端自报布尔不作任何通过条件
    // ------------------------------------------------------------------

    @Test
    @DisplayName("㉑：body 自报 {confirmed:true}（无服务端令牌）⇒ 仍 409 MISSING —— 布尔不是二次确认")
    void selfReportedBooleanIsNotSecondConfirmation() throws Exception {
        JsonNode body = json(approve("{\"confirmed\":true}"));
        assertCode(body, 409L, "OPS_APPROVAL_CHALLENGE_MISSING", "自报布尔");
    }

    // ------------------------------------------------------------------
    // 负向用例 3：伪造/不存在的令牌（读取即删，取不到就拒绝）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("⑳-2：令牌不存在（伪造串）⇒ 409 OPS_APPROVAL_CHALLENGE_INVALID（GETDEL 取不到 ⇒ 失败关闭）")
    void unknownTokenIs409Invalid() throws Exception {
        JsonNode body = json(approve("{\"confirmation_token\":\"AC-does-not-exist\"}"));
        assertCode(body, 409L, "OPS_APPROVAL_CHALLENGE_INVALID", "伪造令牌");
    }

    // ------------------------------------------------------------------
    // 负向用例 4：签发后 plan.version 变化，旧挑战不再可用
    // ------------------------------------------------------------------

    @Test
    @DisplayName("⑳-3：令牌绑定的 version ≠ 当前 plan.version ⇒ 409 OPS_PLAN_VERSION_MISMATCH")
    void versionDriftIs409VersionMismatch() throws Exception {
        String token = seedChallenge(IT_OPS_ADMIN_NAME, 2, "deadbeef", System.currentTimeMillis() + 60_000L);
        JsonNode body = json(approve("{\"confirmation_token\":\"" + token + "\"}"));
        assertCode(body, 409L, "OPS_PLAN_VERSION_MISMATCH", "版本漂移");
    }

    // ------------------------------------------------------------------
    // 负向用例 5a：跨主体（拿别人的令牌）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("⑳-4a：令牌主体不是当前登录者 ⇒ 409 OPS_APPROVAL_CHALLENGE_SUBJECT_MISMATCH")
    void crossSubjectIs409SubjectMismatch() throws Exception {
        String token = seedChallenge("someone-else", 1, "deadbeef", System.currentTimeMillis() + 60_000L);
        JsonNode body = json(approve("{\"confirmation_token\":\"" + token + "\"}"));
        assertCode(body, 409L, "OPS_APPROVAL_CHALLENGE_SUBJECT_MISMATCH", "跨主体");
    }

    // ------------------------------------------------------------------
    // 负向用例 5b：令牌已过期
    // ------------------------------------------------------------------

    @Test
    @DisplayName("⑳-4b：令牌绑定的 TTL 已过 ⇒ 409 OPS_APPROVAL_CHALLENGE_EXPIRED")
    void expiredTokenIs409Expired() throws Exception {
        String token = seedChallenge(IT_OPS_ADMIN_NAME, 1, "deadbeef", System.currentTimeMillis() - 1_000L);
        JsonNode body = json(approve("{\"confirmation_token\":\"" + token + "\"}"));
        assertCode(body, 409L, "OPS_APPROVAL_CHALLENGE_EXPIRED", "过期");
    }

    // ------------------------------------------------------------------
    // 补充用例：一次性 —— 同一令牌二次提交必须拒绝（GETDEL 读取后已删除）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("⑳-5：同令牌二次提交 ⇒ 409 INVALID（GETDEL 消费后即删，⛔ 不可重放）")
    void replayedTokenIs409Invalid() throws Exception {
        String token = seedChallenge(IT_OPS_ADMIN_NAME, 1, "deadbeef", System.currentTimeMillis() + 60_000L);
        String payload = "{\"confirmation_token\":\"" + token + "\"}";

        // 首次：令牌正常消费（令牌绑定信息全对；夹具库没有 ops 存储过程，摘要重算取不到，
        // 所以首次请求最终会落在 STALE 以外的某个结果上，本用例均不作断言）
        json(approve(payload));

        // 二次：同一令牌已被消费、取不到，按失败关闭处理
        JsonNode second = json(approve(payload));
        assertCode(second, 409L, "OPS_APPROVAL_CHALLENGE_INVALID", "重放");
    }
}
