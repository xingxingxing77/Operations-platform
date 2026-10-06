package com.dev.mall.portal.it;

import com.dev.mall.portal.dao.CommentAiFailLogDao;
import com.dev.mall.portal.dto.CommentAiFailRow;
import com.dev.mall.model.PmsComment;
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

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批210 · 判据⑤：分析队列满（{@code queue_full}）那一支的失败账形状。
 *
 * <p>纸面判据是「执行<b>之前</b>就被丢的那笔 ⇒ {@code attempted_action} 必须为 NULL」——
 * 因为那时还<b>没判过</b>"该分析还是该跳过"，⛔ 不许假装知道当时要做哪一步（analyze 与 reanalyze 的语义不同）。
 * 这一支从代码面已由 {@code CommentAiService.submit()} 的调用点钉住（第 4 个实参传 {@code null}），
 * 批201 收口时欠的是<b>读数</b>：要真的把线程池灌满才触发得到。
 *
 * <p><b>怎么把池灌满</b>：池是 {@code ThreadPoolExecutor(core=1, max=2, ArrayBlockingQueue(queue-size), AbortPolicy)}，
 * 而 {@code queue-size} 是配置项 ⇒ 本类把它压到 <b>1</b>，桩 mall-ai <b>睡 5 秒</b>占住两枚线程，
 * 然后按 id 升序连提 10 条：
 * <ul>
 *   <li>第 1 条 → 起核心线程 A；</li>
 *   <li>第 2 条 → 核心已满、入队（队列容量恰好 1，此刻被占住）；</li>
 *   <li>第 3 条 → 队列满、线程数 &lt; max ⇒ 起线程 B；</li>
 *   <li>第 4~10 条 → 队列满且 worker=max ⇒ {@code AbortPolicy} 抛 {@code RejectedExecutionException} ⇒ 进失败账。</li>
 * </ul>
 * ⇒ <b>恰有 7 条</b>被拒，且前三条<b>没有</b> queue_full 行（这一格就是阳性对照：证明拒因是"池满"，不是"这条链压根没走"）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        // 同批200/201：`mall.internal.token` 在 application.yml 是 `${MALL_INTERNAL_TOKEN}` 无默认值（fail-loud），
        // IT 里必须自己给一枚占位值，否则上下文起不来。
        "mall.internal.token=it-b210-comment-queue-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
        // 🔴 队列压到 1：配合桩里那 5 秒，第 4 条起必被拒（池的口径见类注释）
        "mall.ai.comment-analysis.queue-size=1",
        "mall.ai.comment-analysis.read-timeout-ms=20000",
})
@AutoConfigureMockMvc
class CommentAiQueueFullFailLogIT {

    private static final long PRODUCT = 27L;
    private static final long FIRST_ID = 959_001L;
    private static final int SUBMIT_COUNT = 10;
    /** 前 3 条按 TPE 语义会被接（A / 队列 / B），其余 7 条必须被拒。 */
    private static final int ACCEPTED = 3;

    private static HttpServer stub;

    @Autowired
    private CommentAiService commentAiService;
    @Autowired
    private CommentAiFailLogDao failLogDao;

    /**
     * 桩：先睡 5 秒占住分析线程，再回 {@code analyzed=true}。
     * 睡在响应<b>之前</b>是关键 —— 不睡则队列立刻被抽干，永远挤不出拒绝（判据会恒真地"没有 queue_full 行"）。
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
            try {
                Thread.sleep(5_000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            byte[] body = ("{\"code\":200,\"data\":{\"analyzed\":true,\"sentiment\":\"positive\","
                    + "\"aspects\":[{\"aspect\":\"价格\",\"polarity\":\"positive\"}],\"keywords\":[\"IT批210\"],"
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
        registry.add("SA_TOKEN_JWT_SECRET", () -> "it-b210-" + java.util.UUID.randomUUID());
        registry.add("mall.ai.base-url", () -> "http://127.0.0.1:" + stub.getAddress().getPort());
    }

    private static long idAt(int index) {
        return FIRST_ID + index;
    }

    @Test
    @DisplayName("批210 判据⑤：队列满 ⇒ 被拒的那几笔直写 queue_full，且 attempted_action 恒为 NULL（前三条被接是阳性对照）")
    void queueRejectionBooksNullAttemptedAction() throws Exception {
        String[] inserts = new String[SUBMIT_COUNT];
        for (int i = 0; i < SUBMIT_COUNT; i++) {
            inserts[i] = "INSERT INTO pms_comment (id, product_id, member_nick_name, product_name, star, create_time,"
                    + " show_status, collect_couont, read_count, replay_count, content, ai_analyze_time)"
                    + " VALUES (" + idAt(i) + ", " + PRODUCT + ", 'it_b210', 'IT b210 product', 5, NOW(),"
                    + " 1, 0, 0, 0, 'it b210 content " + idAt(i) + "', NULL)";
        }
        MallMysqlContainer.update(inserts);

        // 无事务上下文 ⇒ analyzeAfterCommit 走"立即排队"那支（正是 submit() 的路径）
        for (int i = 0; i < SUBMIT_COUNT; i++) {
            PmsComment c = new PmsComment();
            c.setId(idAt(i));
            commentAiService.analyzeAfterCommit(c);
        }

        List<CommentAiFailRow> mine = failLogDao.selectRecent(null, 500).stream()
                .filter(r -> r.getCommentId() != null && r.getCommentId() >= FIRST_ID
                        && r.getCommentId() < FIRST_ID + SUBMIT_COUNT)
                .toList();
        List<CommentAiFailRow> queueFull = mine.stream()
                .filter(r -> "queue_full".equals(r.getFailReason()))
                .toList();

        // ① 前置真成立：池满确实发生（⛔ 不是"一条都没提交"造成的空匹配）
        assertThat(queueFull).as("10 提交 / 2 线程 / 队列 1 ⇒ 至少 6 条必须被拒").hasSizeGreaterThanOrEqualTo(6);
        // ② 阳性对照：前三条按 TPE 语义被接 ⇒ 它们名下⛔ 不许有 queue_full 行
        for (int i = 0; i < ACCEPTED; i++) {
            long id = idAt(i);
            assertThat(queueFull.stream().filter(r -> r.getCommentId() == id).count())
                    .as("id=%d 是第 %d 条，按池的语义应当被接（A/队列/B），它没有 queue_full 行才对", id, i + 1)
                    .isZero();
        }
        // ③ 🔴 判据本体：执行前就被丢的 ⇒ attempted_action 必须 NULL（不假装知道当时要做哪一步）
        assertThat(queueFull).filteredOn(r -> r.getAttemptedAction() != null)
                .as("⛔ 队列满那一支不许写 attempted_action（那时还没判过 analyze/reanalyze）")
                .isEmpty();
        // ④ 同一笔账的其余形状：PENDING（还欠着）、attempts=1、lastError 报的是拒绝本身
        assertThat(queueFull).allSatisfy(r -> {
            assertThat(r.getStatus()).isEqualTo("PENDING");
            assertThat(r.getAttempts()).isEqualTo(1);
            assertThat(r.getLastError()).contains("RejectedExecutionException");
        });

        // 让被接的那两条先跑完再收（⛔ 不然 AfterEach 删行后它们会往已删的 comment 上补写）
        Thread.sleep(7_000L);
    }

    @AfterEach
    void removeFixtures() {
        String ids = idsCsv();
        MallMysqlContainer.update(
                "DELETE FROM pms_comment_ai_fail_log WHERE comment_id IN (" + ids + ")",
                "DELETE FROM pms_comment WHERE id IN (" + ids + ")");
        long left = failLogDao.selectRecent(null, 500).stream()
                .filter(r -> r.getCommentId() != null && r.getCommentId() >= FIRST_ID
                        && r.getCommentId() < FIRST_ID + SUBMIT_COUNT)
                .count();
        assertThat(left).as("本类不得留下失败账残留").isZero();
    }

    private static String idsCsv() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < SUBMIT_COUNT; i++) {
            sb.append(i == 0 ? "" : ",").append(idAt(i));
        }
        return sb.toString();
    }
}
