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
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * MO-M12wf-9（拍板件②）：M12 工作流的 **admin 网关代理口** `OpsWorkflowController` ——
 * 前端（Sa-Token）→ mall-admin `/ops/workflows` 四口 → mall-ai（服务轨转发）。
 *
 * <p>钉四发（mall-ai 用**真 HttpServer 桩**扮，端口注入 `mall.ai.base-url`）：
 * <ol>
 *   <li><b>建 run 透传</b>：202 + `Location` + 信封原样回；桩必须收到 `X-Mall-Internal-Token`
 *       与 `X-Mall-Actor: admin:{loginId}`（actor 取 Sa-Token 会话，⛔ 请求体自报）；</li>
 *   <li><b>匿名 401</b>：无 Sa-Token 会话 ⇒ 401（桩收不到请求——网关守卫先拦）；</li>
 *   <li><b>404/409 透传</b>：mall-ai 的拒绝原样透传（⛔ 不吞成 200）；</li>
 *   <li><b>tick/list/detail 形状</b>：GET 两口 + tick 口路径正确。</li>
 * </ol>
 * 🔴 零 mall-ai 进程：桩按路径回罐头 JSON，转发正确性只看"桩收到了什么"与"前端拿到了什么"。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",   // 🔴 R2(B-16)：OpsWorkflowController 加了 @ConditionalOnProperty(mall.ops.enabled=true)；
                                   //    本 IT 测的是代理口本体 ⇒ 必须把门控打开（关门那格由别的判据承重）
        "mall.ops.repair.precheck-secret=it-m12wf9-precheck-placeholder-not-a-secret",  // 打开 ops 面后 OpsRepairGateway 的 fail-loud 必填项
        "mall.internal.token=it-m12wf9-proxy-placeholder-not-a-secret",
        "mall.ai.base-url=http://127.0.0.1:0",   // 真端口由 DynamicPropertySource 回填
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // 代理口在 /ops/** 登录守卫之下：判据要带登录态
class OpsWorkflowProxyIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-m12wf9-" + UUID.randomUUID();
    private static final String INTERNAL_TOKEN = "it-m12wf9-proxy-placeholder-not-a-secret";
    private static final long RUN_ID = 42L;

    private static HttpServer aiStub;
    private static final ConcurrentLinkedQueue<String> seen = new ConcurrentLinkedQueue<>();
    private static volatile int stubMode = 0;   // 0=正常 1=404 2=409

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
            aiStub.createContext("/", OpsWorkflowProxyIT::handleStub);
            aiStub.start();
            registry.add("mall.ai.base-url",
                    () -> "http://127.0.0.1:" + aiStub.getAddress().getPort());
        } catch (IOException e) {
            throw new IllegalStateException("mall-ai 桩起不来：" + e.getMessage(), e);
        }
    }

    /** 桩：记录「METHOD path|token|actor|body」，按 mode 回罐头（建 run ⇒ 202+Location，其余 200/404/409）。 */
    private static void handleStub(HttpExchange ex) throws IOException {
        String token = ex.getRequestHeaders().getFirst("X-Mall-Internal-Token");
        String actor = ex.getRequestHeaders().getFirst("X-Mall-Actor");
        byte[] raw = ex.getRequestBody().readAllBytes();
        String body = raw == null ? "" : new String(raw, StandardCharsets.UTF_8);
        seen.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath()
                + "|" + token + "|" + actor + "|" + body);
        int mode = stubMode;
        String json;
        int status;
        if ("POST".equals(ex.getRequestMethod()) && ex.getRequestURI().getPath().endsWith("/ops/workflows")) {
            status = 202;
            ex.getResponseHeaders().add("Location", "/ops/workflows/" + RUN_ID);
            json = "{\"code\":200,\"message\":\"accepted\",\"data\":{\"run_id\":" + RUN_ID
                    + ",\"run_no\":\"WF-IT\",\"actor\":\"" + actor + "\"}}";
        } else if (mode == 1) {
            status = 404;
            json = "{\"code\":404,\"message\":\"run 不存在\",\"data\":null}";
        } else if (mode == 2) {
            status = 409;
            json = "{\"code\":409,\"message\":\"冲突\",\"data\":null}";
        } else {
            status = 200;
            json = "{\"code\":200,\"message\":\"success\",\"data\":{}}";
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
    @DisplayName("建 run 透传：202 + Location + 信封；桩收到内网令牌与 Sa-Token actor（⛔ 请求体自报不算）")
    void createProxiesStatusLocationAndActor() throws Exception {
        MvcResult r = mockMvc.perform(post("/ops/workflows")
                        .header("X-Mall-Actor", "self-reported")   // ⛔ 自报身份：必须被覆盖成会话 actor
                        .contentType("application/json")
                        .content("{\"incident_id\":88,\"order_id\":1024}"))
                .andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(202);
        assertThat(r.getResponse().getHeader("Location")).isEqualTo("/ops/workflows/" + RUN_ID);
        JsonNode body = objectMapper.readTree(r.getResponse().getContentAsString());
        assertThat(body.path("code").asInt()).isEqualTo(200);
        assertThat(body.path("data").path("actor").asText()).startsWith("admin:");
        assertThat(body.path("data").path("actor").asText()).isEqualTo("admin:" + AdminItAuthSeam.IT_ADMIN_ID);
        String line = seen.peek();
        assertThat(line).as("桩必须收到 Sa-Token 会话 actor").contains("|admin:" + AdminItAuthSeam.IT_ADMIN_ID + "|");
        assertThat(line).as("actor 头必须压过请求体自报").doesNotContain("self-reported");
    }

    @Test
    @DisplayName("匿名（坏 Authorization 头显式压过 seam）⇒ 401，mall-ai 桩收不到请求")
    void anonymousIsRejectedBeforeProxying() throws Exception {
        // seam 的 defaultRequest 只在头缺失时补；显式塞坏头 = 「未登录」那一侧（CommentAi 同款先例）
        MvcResult denied = mockMvc.perform(post("/ops/workflows")
                .header("Authorization", "Bearer not-a-real-admin-token")
                .contentType("application/json").content("{}")).andReturn();
        assertThat(denied.getResponse().getStatus()).isEqualTo(401);
        assertThat(seen).as("⛔ 网关守卫先拦，mall-ai 桩收不到请求").isEmpty();
    }

    @Test
    @DisplayName("404/409 原样透传（⛔ 不吞成 200）")
    void rejectionsPassThrough() throws Exception {
        stubMode = 1;
        MvcResult r404 = mockMvc.perform(get("/ops/workflows/" + RUN_ID)).andReturn();
        assertThat(r404.getResponse().getStatus()).isEqualTo(404);
        assertThat(objectMapper.readTree(r404.getResponse().getContentAsString()).path("code").asInt())
                .isEqualTo(404);

        stubMode = 2;
        MvcResult r409 = mockMvc.perform(post("/ops/workflows/" + RUN_ID + "/tick")
                        .contentType("application/json").content("{}")).andReturn();
        assertThat(r409.getResponse().getStatus()).isEqualTo(409);
        assertThat(objectMapper.readTree(r409.getResponse().getContentAsString()).path("code").asInt())
                .isEqualTo(409);
    }

    @Test
    @DisplayName("list / detail / tick：路径与方法正确，信封透传")
    void listDetailTickShapes() throws Exception {
        MvcResult list = mockMvc.perform(get("/ops/workflows")).andReturn();
        assertThat(list.getResponse().getStatus()).isEqualTo(200);
        MvcResult tick = mockMvc.perform(post("/ops/workflows/" + RUN_ID + "/tick")
                .contentType("application/json").content("{\"step_params\":{\"1\":{\"apply_id\":321}}}"))
                .andReturn();
        assertThat(tick.getResponse().getStatus()).isEqualTo(200);
        assertThat(tick.getResponse().getContentAsString()).contains("\"code\":200");
        String tickLine = seen.stream().filter(l -> l.contains("/tick")).findFirst().orElse("");
        assertThat(tickLine).as("tick 的 step_params 必须原样带给 mall-ai").contains("\"apply_id\":321");
    }
}
