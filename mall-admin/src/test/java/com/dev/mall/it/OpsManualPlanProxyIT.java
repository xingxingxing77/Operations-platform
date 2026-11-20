package com.dev.mall.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * P1-1 人工建计划代理口 {@code POST /ops/incidents/{incidentNo}/repair-plans}：
 * 前端（Sa-Token）→ mall-admin 代理 → mall-ai 起草服务。admin 不直插计划表。
 *
 * <p>覆盖五格：成功透传（路径 incidentNo 压过请求体、actor 取会话、Idempotency-Key 原样带）、
 * 匿名 401、缺幂等键 400（两格桩都收不到请求）、下游 409 透传、下游不可达 503 降级信封。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.ops.repair.precheck-secret=it-p11-precheck-placeholder-not-a-secret",
        "mall.internal.token=it-p11-proxy-placeholder-not-a-secret",
        "mall.ai.base-url=http://127.0.0.1:0",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class)
class OpsManualPlanProxyIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-p11-" + UUID.randomUUID();
    private static final String INTERNAL_TOKEN = "it-p11-proxy-placeholder-not-a-secret";
    private static final long PLAN_ID = 88L;

    private static HttpServer aiStub;
    private static final ConcurrentLinkedQueue<String> seen = new ConcurrentLinkedQueue<>();
    private static volatile int stubMode = 0;   // 0=正常 1=409 3=断连

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
        startStub(registry);
    }

    private static void startStub(DynamicPropertyRegistry registry) {
        try {
            aiStub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            aiStub.createContext("/", OpsManualPlanProxyIT::handleStub);
            aiStub.start();
            registry.add("mall.ai.base-url",
                    () -> "http://127.0.0.1:" + aiStub.getAddress().getPort());
        } catch (IOException e) {
            throw new IllegalStateException("mall-ai 桩起不来：" + e.getMessage(), e);
        }
    }

    /** 桩：记录 METHOD path|token|actor|idem|body；起草口按 stubMode 返回 200/409/断连。 */
    private static void handleStub(HttpExchange ex) throws IOException {
        String token = ex.getRequestHeaders().getFirst("X-Mall-Internal-Token");
        String actor = ex.getRequestHeaders().getFirst("X-Mall-Actor");
        String idem = ex.getRequestHeaders().getFirst("Idempotency-Key");
        byte[] raw = ex.getRequestBody().readAllBytes();
        String body = raw == null ? "" : new String(raw, StandardCharsets.UTF_8);
        seen.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath()
                + "|" + token + "|" + actor + "|" + idem + "|" + body);
        int mode = stubMode;
        if (mode == 3) {
            ex.close();
            return;
        }
        int status;
        String json;
        if (mode == 1) {
            status = 409;
            json = "{\"code\":409,\"message\":\"已有活动计划\",\"data\":null}";
        } else {
            status = 200;
            json = "{\"code\":200,\"message\":\"success\",\"data\":{\"plan_id\":" + PLAN_ID
                    + ",\"version\":1,\"action\":\"reconcile_order_payment\",\"risk_level\":2,"
                    + "\"status\":1,\"created_by\":\"manual:admin:it\",\"replayed\":false,"
                    + "\"audit_written\":true}}";
        }
        byte[] out = json.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, out.length);
        try (var os = ex.getResponseBody()) {
            os.write(out);
        }
    }

    @BeforeEach
    void resetStub() {
        seen.clear();
        stubMode = 0;
    }

    @AfterEach
    void verifyInternalTokenAlwaysPresent() {
        assertThat(seen).as("每一发都必须带内网令牌（服务轨）")
                .allSatisfy(line -> assertThat(line.split("\\|")[1]).isEqualTo(INTERNAL_TOKEN));
    }

    @Test
    @DisplayName("成功透传：路径 incidentNo 压过请求体；actor 取会话；Idempotency-Key 原样带")
    void createProxiesBodyActorAndIdempotencyKey() throws Exception {
        MvcResult r = mockMvc.perform(post("/ops/incidents/INC-IT-1/repair-plans")
                        .header("X-Mall-Actor", "self-reported")
                        .header("Idempotency-Key", "idem-1")
                        .contentType("application/json")
                        .content("{\"action\":\"reconcile_order_payment\","
                                + "\"params\":{\"order_id\":11,\"amount\":\"198.00\"},"
                                + "\"reason\":\"人工补记\",\"incident_no\":\"INC-EVIL\","
                                + "\"actor\":\"attacker\"}"))
                .andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(r.getResponse().getContentAsString());
        assertThat(body.path("code").asInt()).isEqualTo(200);
        assertThat(body.path("data").path("plan_id").asLong()).isEqualTo(PLAN_ID);

        String line = seen.peek();
        assertThat(line).as("桩必须收到 admin 会话 actor").contains("|admin:" + AdminItAuthSeam.IT_ADMIN_ID + "|");
        assertThat(line).as("actor 头必须压过请求体自报").doesNotContain("|self-reported|");
        assertThat(line).as("幂等键必须原样带给 mall-ai").contains("|idem-1|");
        assertThat(line).as("路径 incidentNo 必须压过请求体").contains("\"incident_no\":\"INC-IT-1\"");
        assertThat(line).as("请求体里的 incident_no 不得生效").doesNotContain("INC-EVIL");
    }

    @Test
    @DisplayName("匿名（坏 Authorization）⇒ 401，mall-ai 桩收不到请求")
    void anonymousIsRejectedBeforeProxying() throws Exception {
        MvcResult denied = mockMvc.perform(post("/ops/incidents/INC-IT-1/repair-plans")
                        .header("Authorization", "Bearer not-a-real-admin-token")
                        .header("Idempotency-Key", "idem-1")
                        .contentType("application/json")
                        .content("{\"action\":\"reconcile_order_payment\",\"reason\":\"x\"}"))
                .andReturn();
        assertThat(denied.getResponse().getStatus()).isEqualTo(401);
        assertThat(seen).as("登录守卫先拦，mall-ai 桩收不到请求").isEmpty();
    }

    @Test
    @DisplayName("缺 Idempotency-Key ⇒ 400，mall-ai 桩收不到请求")
    void missingIdempotencyKeyIsRejectedBeforeProxying() throws Exception {
        MvcResult r = mockMvc.perform(post("/ops/incidents/INC-IT-1/repair-plans")
                        .contentType("application/json")
                        .content("{\"action\":\"reconcile_order_payment\",\"reason\":\"x\"}"))
                .andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        assertThat(objectMapper.readTree(r.getResponse().getContentAsString()).path("code").asInt())
                .isEqualTo(400);
        assertThat(seen).as("本地前置先拦，mall-ai 桩收不到请求").isEmpty();
    }

    @Test
    @DisplayName("下游 409 原样透传（不吞成 200）")
    void downstreamConflictPassesThrough() throws Exception {
        stubMode = 1;
        MvcResult r = mockMvc.perform(post("/ops/incidents/INC-IT-1/repair-plans")
                        .header("Idempotency-Key", "idem-1")
                        .contentType("application/json")
                        .content("{\"action\":\"reconcile_order_payment\",\"reason\":\"x\"}"))
                .andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        assertThat(objectMapper.readTree(r.getResponse().getContentAsString()).path("code").asInt())
                .isEqualTo(409);
    }

    @Test
    @DisplayName("下游不可达（桩断连）⇒ 503 降级信封")
    void downstreamUnreachableDegradesTo503Envelope() throws Exception {
        stubMode = 3;
        MvcResult r = mockMvc.perform(post("/ops/incidents/INC-IT-1/repair-plans")
                        .header("Idempotency-Key", "idem-1")
                        .contentType("application/json")
                        .content("{\"action\":\"reconcile_order_payment\",\"reason\":\"x\"}"))
                .andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(503);
        JsonNode body = objectMapper.readTree(r.getResponse().getContentAsString());
        assertThat(body.path("code").asInt()).isEqualTo(503);
        assertThat(body.path("data").path("reason").asText())
                .isEqualTo("plan-draft-proxy-unavailable");
    }
}
