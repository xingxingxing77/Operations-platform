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
 * 评论 AI 分析队列打满（失败原因 {@code queue_full}）时，失败记录（{@code pms_comment_ai_fail_log}）的形状。
 *
 * <p>核心契约：提交在<b>执行之前</b>就被线程池拒绝的那笔，失败记录的 {@code attempted_action} 必须为 NULL——
 * 那时还没判断"该做分析还是重分析"，不能假装知道当时要执行哪一步（analyze 与 reanalyze 的语义不同）。
 * 提交点代码（{@code CommentAiService.submit()} 的调用处，第 4 个实参传 {@code null}）已保证这一点，
 * 本类用真实打满线程池的方式验证它。
 *
 * <p><b>怎么把池打满</b>：池是 {@code ThreadPoolExecutor(core=1, max=2, ArrayBlockingQueue(queue-size), AbortPolicy)}，
 * {@code queue-size} 是配置项，本类把它压到 <b>1</b>；桩 mall-ai <b>睡 5 秒</b>占住两个线程，
 * 然后按 id 升序连提 10 条：
 * <ul>
 *   <li>第 1 条 → 起核心线程 A；</li>
 *   <li>第 2 条 → 核心已满、入队（队列容量恰好 1，此刻被占住）；</li>
 *   <li>第 3 条 → 队列满、线程数 &lt; max ⇒ 起线程 B；</li>
 *   <li>第 4~10 条 → 队列满且线程数达 max ⇒ {@code AbortPolicy} 抛 {@code RejectedExecutionException} ⇒ 进失败记录。</li>
 * </ul>
 * ⇒ <b>恰有 7 条</b>被拒，且前三条<b>没有</b> queue_full 记录——它们被正常接下，证明拒因确实是"池满"而不是"链路没走通"。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        // mall.internal.token 在 application.yml 里是 ${MALL_INTERNAL_TOKEN}，无默认值（fail-loud），
        // 集成测试必须自己给一枚占位值，否则 Spring 上下文起不来。
        "mall.internal.token=it-b210-comment-queue-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
        // 队列压到 1：配合桩里的 5 秒睡眠，第 4 条起必被拒（线程池行为见类注释）
        "mall.ai.comment-analysis.queue-size=1",
        "mall.ai.comment-analysis.read-timeout-ms=20000",
})
@AutoConfigureMockMvc
class CommentAiQueueFullFailLogIT {

    private static final long PRODUCT = 27L;
    private static final long FIRST_ID = 959_001L;
    private static final int SUBMIT_COUNT = 10;
    /** 前 3 条按 ThreadPoolExecutor 的语义会被接住（核心线程 / 队列 / 扩容线程），其余 7 条必须被拒。 */
    private static final int ACCEPTED = 3;

    private static HttpServer stub;

    @Autowired
    private CommentAiService commentAiService;
    @Autowired
    private CommentAiFailLogDao failLogDao;

    /**
     * 桩 mall-ai：先睡 5 秒占住分析线程，再返回 {@code analyzed=true}。
     * 睡在响应<b>之前</b>是关键 —— 不睡则队列立刻被抽干，永远挤不出拒绝，
     * "没有 queue_full 记录"这条断言会变成恒真、测不到任何东西。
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

        // 测试代码没有事务上下文，analyzeAfterCommit 走"立即排队"分支（与 submit() 的调用路径一致）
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

        // 前置检查：池满确实发生了（排除"一条都没提交成功"造成的空匹配假象）
        assertThat(queueFull).as("10 提交 / 2 线程 / 队列 1 ⇒ 至少 6 条必须被拒").hasSizeGreaterThanOrEqualTo(6);
        // 正向对照：前三条按线程池语义被接住，它们名下不应有任何 queue_full 记录
        for (int i = 0; i < ACCEPTED; i++) {
            long id = idAt(i);
            assertThat(queueFull.stream().filter(r -> r.getCommentId() == id).count())
                    .as("id=%d 是第 %d 条，按池的语义应当被接（A/队列/B），它没有 queue_full 行才对", id, i + 1)
                    .isZero();
        }
        // 核心断言：执行前就被丢弃的那笔，attempted_action 必须为 NULL（不假装知道当时要做哪一步）
        assertThat(queueFull).filteredOn(r -> r.getAttemptedAction() != null)
                .as("⛔ 队列满那一支不许写 attempted_action（那时还没判过 analyze/reanalyze）")
                .isEmpty();
        // 同一批失败记录的其余字段：status 为 PENDING（待重试）、attempts=1、lastError 报的是拒绝异常本身
        assertThat(queueFull).allSatisfy(r -> {
            assertThat(r.getStatus()).isEqualTo("PENDING");
            assertThat(r.getAttempts()).isEqualTo(1);
            assertThat(r.getLastError()).contains("RejectedExecutionException");
        });

        // 让被接住的那两条先执行完再结束（不然 AfterEach 删行后，它们会往已删除的评论上补写失败记录）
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
