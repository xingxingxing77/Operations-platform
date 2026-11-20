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
 * 运维工作流的 admin 网关代理口 {@code OpsWorkflowController}：
 * 前端（Sa-Token 登录态）→ mall-admin {@code /ops/workflows} 四个接口 → mall-ai（服务间转发）。
 *
 * <p>覆盖四个场景（mall-ai 用真实 HttpServer 桩扮演，随机端口注入 {@code mall.ai.base-url}）：
 * <ol>
 *   <li><b>建 run 透传</b>：202 + {@code Location} 响应头 + 响应信封原样返回；桩必须收到
 *       {@code X-Mall-Internal-Token} 与 {@code X-Mall-Actor: admin:{loginId}}（actor 取自 Sa-Token 会话，
 *       请求体自报的身份无效）；</li>
 *   <li><b>匿名 401</b>：无 Sa-Token 会话 ⇒ 401（桩收不到请求——登录守卫先拦）；</li>
 *   <li><b>404/409 透传</b>：mall-ai 的拒绝原样透传，不吞成 200；</li>
 *   <li><b>tick/list/detail 形状</b>：GET 两口 + tick 口路径与参数正确。</li>
 * </ol>
 * 全程不启动真实 mall-ai 进程：桩按路径返回固定的 JSON，转发正确性只看"桩收到了什么"与"前端拿到了什么"。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",   // OpsWorkflowController 带 @ConditionalOnProperty(mall.ops.enabled=true)；
                                   //    本类测的是代理口本体，必须把开关打开（关闭态的行为由其他用例覆盖）
        "mall.ops.repair.precheck-secret=it-m12wf9-precheck-placeholder-not-a-secret",  // 打开 ops 功能后 OpsRepairGateway 的必填配置（缺失则启动失败）
        "mall.internal.token=it-m12wf9-proxy-placeholder-not-a-secret",
        "mall.ai.base-url=http://127.0.0.1:0",   // 真端口由 DynamicPropertySource 回填
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // 代理口在 /ops/** 登录守卫之下：请求需要登录态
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

    /** 桩：把每次请求记成"METHOD path|token|actor|body"存入 seen；建 run 返回 202+Location，其余按 stubMode 返回 200/404/409。 */
    private static void handleStub(HttpExchange ex) throws IOException {
        String token = ex.getRequestHeaders().getFirst("X-Mall-Internal-Token");
        String actor = ex.getRequestHeaders().getFirst("X-Mall-Actor");
        String idem = ex.getRequestHeaders().getFirst("Idempotency-Key");
        byte[] raw = ex.getRequestBody().readAllBytes();
        String body = raw == null ? "" : new String(raw, StandardCharsets.UTF_8);
        seen.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath()
                + "|" + token + "|" + actor + "|" + idem + "|" + body);
        int mode = stubMode;
        String json;
        int status;
        if ("POST".equals(ex.getRequestMethod()) && ex.getRequestURI().getPath().endsWith("/ops/workflows")) {
            status = 202;
            ex.getResponseHeaders().add("Location", "/ops/workflows/" + RUN_ID);
            json = "{\"code\":200,\"message\":\"accepted\",\"data\":{\"run_id\":" + RUN_ID
                    + ",\"run_no\":\"WF-IT\",\"actor\":\"" + actor + "\"}}";
        } else if (mode == 3) {
            // 下游不可达模拟：收到请求但断连不回包 ⇒ 客户端 http.send 抛 IOException（不是 HTTP 500 响应），
            // 考的是控制器对"连不上"的兜底，不是对"下游回 500"的透传（那条由 mode==1/2 的透传语义覆盖）。
            ex.close();
            return;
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
                        .header("X-Mall-Actor", "self-reported")   // 自报身份：必须被覆盖成会话里的 actor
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
    @DisplayName("人工跳过透传：路径 / actor / Idempotency-Key / reason 原样到 mall-ai")
    void skipStepProxiesActorAndIdempotencyKey() throws Exception {
        MvcResult r = mockMvc.perform(post("/ops/workflows/" + RUN_ID + "/steps/3/skip")
                        .header("X-Mall-Actor", "self-reported")
                        .header("Idempotency-Key", "skip-1")
                        .contentType("application/json")
                        .content("{\"reason\":\"L3 step skipped by human\"}"))
                .andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        String line = seen.peek();
        assertThat(line).contains("POST /ops/workflows/" + RUN_ID + "/steps/3/skip|");
        assertThat(line).contains("|admin:" + AdminItAuthSeam.IT_ADMIN_ID + "|");
        assertThat(line).contains("|skip-1|");
        assertThat(line).contains("L3 step skipped by human");
    }

    @Test
    @DisplayName("匿名（坏 Authorization 头显式压过 seam）⇒ 401，mall-ai 桩收不到请求")
    void anonymousIsRejectedBeforeProxying() throws Exception {
        // AdminItAuthSeam 的 defaultRequest 只在 Authorization 头缺失时补；显式塞一个坏头模拟的是"未登录"这一侧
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

    @Test
    @DisplayName("下游不可达（桩断连）⇒ 503 降级信封（⛔ 不裸冒成容器 500；对齐 runbook 家族形状）")
    void downstreamUnreachableDegradesTo503Envelope() throws Exception {
        stubMode = 3;
        MvcResult r = mockMvc.perform(get("/ops/workflows")).andReturn();
        assertThat(r.getResponse().getStatus()).as("body=%s", r.getResponse().getContentAsString())
                .isEqualTo(503);
        JsonNode body = objectMapper.readTree(r.getResponse().getContentAsString());
        assertThat(body.path("code").asInt()).isEqualTo(503);
        assertThat(body.path("data").path("reason").asText()).isEqualTo("workflow-proxy-unavailable");
        assertThat(body.path("message").asText()).isEqualTo("工作流代理不可用");
    }
}
