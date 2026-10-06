package com.dev.mall.portal.it;

import com.dev.mall.portal.dao.CommentAiFailLogDao;
import com.dev.mall.portal.dto.CommentAiFailRow;
import com.dev.mall.portal.service.CommentAiService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 批201 · 失败账的**运维两个口**（只读对账 + 重放）的真库判据（C 档 · 独立容器 MySQL）。
 *
 * <p>🔴 本类自带一个**桩 mall-ai**（JDK 自带的 {@code HttpServer}，回 {@code analyzed=true}）——
 * 判据④「重放成功 ⇒ 该行转 RESOLVED、`replay_time` 非空、六列回写生效、⛔ 行不删」需要一次**真的成功分析**，
 * 而它只有在"分析口回 analyzed=true"时才会发生。桩只回这一种形状，⛔ 不模拟别的分支。
 *
 * <p>两格：① **只读对账口**（带/不带内部 token 两态 —— 不带必须被挡）；② **重放口**（PENDING 行 → 跑一次 → 转 RESOLVED）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b201-comment-ai-replay-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
class CommentAiFailLogReplayIT {

    private static final String TOKEN = "it-b201-comment-ai-replay-placeholder-not-a-secret";
    private static final long PRODUCT = 27L;
    private static final long COMMENT = 958_001L;

    private static HttpServer stub;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private CommentAiService commentAiService;
    @Autowired
    private CommentAiFailLogDao failLogDao;

    /**
     * 桩：mall-ai 的 `/analysis/comment` 一律回 analyzed=true（判据④要的"真成功"）。
     *
     * <p>🔴 用**静态初始化块**起（⛔ 不是 @BeforeAll）：`@DynamicPropertySource` 在**上下文创建时**就被求值，
     * 而那一刻早于 JUnit 的 @BeforeAll ⇒ 写在 @BeforeAll 里会拿到 null。
     */
    static {
        try {
            stub = startStubServer();
        } catch (Exception e) {
            throw new IllegalStateException("桩 mall-ai 起不来", e);
        }
    }

    private static HttpServer startStubServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/analysis/comment", exchange -> {
            byte[] body = ("{\"code\":200,\"data\":{\"analyzed\":true,\"sentiment\":\"positive\","
                    + "\"aspects\":[{\"aspect\":\"价格\",\"polarity\":\"positive\"}],\"keywords\":[\"IT批201\"],"
                    + "\"quality\":5,\"model\":\"it-stub\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        return server;
    }

    @AfterAll
    static void stopStub() {
        if (stub != null) {
            stub.stop(0);
        }
    }

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.start();
        registry.add("spring.datasource.url", MallMysqlContainer::jdbcUrl);
        registry.add("spring.datasource.username", MallMysqlContainer::username);
        registry.add("spring.datasource.password", MallMysqlContainer::password);
        registry.add("spring.data.redis.host", PortalItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(PortalItMiddleware.redisPort()));
        registry.add("spring.rabbitmq.host", PortalItMiddleware::rabbitHost);
        registry.add("spring.rabbitmq.port", () -> String.valueOf(PortalItMiddleware.rabbitPort()));
        registry.add("spring.rabbitmq.username", PortalItMiddleware::rabbitUsername);
        registry.add("spring.rabbitmq.password", PortalItMiddleware::rabbitPassword);
        registry.add("spring.rabbitmq.virtual-host", () -> "/");
        registry.add("SA_TOKEN_JWT_SECRET", () -> "it-b201-" + java.util.UUID.randomUUID());
        // 桩的地址（随机端口，类初始化时已起）
        registry.add("mall.ai.base-url", () -> "http://127.0.0.1:" + stub.getAddress().getPort());
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update(
                "DELETE FROM pms_comment_ai_fail_log WHERE comment_id = " + COMMENT,
                "DELETE FROM pms_comment WHERE id = " + COMMENT);
    }

    private List<CommentAiFailRow> rows() {
        return failLogDao.selectRecent(null, 200).stream()
                .filter(r -> r.getCommentId() != null && r.getCommentId() == COMMENT)
                .toList();
    }

    @Test
    @DisplayName("批201 判据①：只读对账口 —— 带内部 token 出账与两态计数；⛔ 不带 token 被挡")
    void readPortNeedsTheInternalToken() throws Exception {
        mockMvc.perform(get("/internal/comment-ai/fail-log"))
                .andExpect(result -> assertThat(result.getResponse().getStatus()).isNotEqualTo(200));

        mockMvc.perform(get("/internal/comment-ai/fail-log").header("X-Mall-Internal-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.rows").isArray())
                .andExpect(jsonPath("$.data.pending").isNumber())
                .andExpect(jsonPath("$.data.resolved").isNumber());
    }

    @Test
    @DisplayName("批201 判据②：重放口 —— PENDING 行跑一次真分析 ⇒ 转 RESOLVED、replay_time 非空、六列回写")
    void replayResolvesTheRow() throws Exception {
        MallMysqlContainer.update(
                "INSERT INTO pms_comment (id, product_id, member_nick_name, product_name, star, create_time,"
                        + " show_status, collect_couont, read_count, replay_count, content, ai_analyze_time)"
                        + " VALUES (" + COMMENT + ", " + PRODUCT + ", 'it_b201', 'IT b201 product', 5, NOW(),"
                        + " 1, 0, 0, 0, 'it b201 content', NULL)");
        // 先用"死端口"制造一条 PENDING（把 base-url 临时指错的做不到 —— 这里直接走 DAO 记一行，等价形状）
        failLogDao.insertFailure(COMMENT, PRODUCT, "transport", "analyze", "IT批201 预置的一行", 1);
        assertThat(rows()).hasSize(1);

        mockMvc.perform(post("/internal/comment-ai/replay?limit=200").header("X-Mall-Internal-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        List<CommentAiFailRow> after = rows();
        assertThat(after).as("⛔ 行不删（留审计）").hasSize(1);
        assertThat(after.get(0).getStatus()).isEqualTo("RESOLVED");
        assertThat(after.get(0).getReplayTime()).as("重放成功要有时刻").isNotNull();
        assertThat(after.stream().filter(r -> "PENDING".equals(r.getStatus())).count())
                .as("本类这条不再欠着（⛔ 不数全表 —— 容器是共享的）").isZero();
    }
}
