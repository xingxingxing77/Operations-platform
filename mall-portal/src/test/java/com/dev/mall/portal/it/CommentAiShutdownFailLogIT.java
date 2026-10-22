package com.dev.mall.portal.it;

import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.dao.CommentAiFailLogDao;
import com.dev.mall.portal.dto.CommentAiFailRow;
import com.dev.mall.portal.service.CommentAiService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 停机丢弃分支的集成测试：{@link CommentAiService#shutdown()} 关闭线程池时，队列里还没开始跑的
 * 任务被 {@code shutdownNow()} 退回，每一条都必须写入失败记录表，{@code fail_reason=shutdown}，
 * 且 {@code attempted_action} 必须为 NULL（任务从未执行，不允许假装知道当时做到哪一步）。
 * 修复前 {@code shutdown()} 只做 shutdown/await/shutdownNow，被丢弃的排队任务一条记录都不留。
 *
 * <p>前置怎么造（池 = {@code core=1/max=2/ArrayBlockingQueue(queue-size)/AbortPolicy}）：
 * queue-size 压到 3，桩 mall-ai 在响应前睡 8 秒占住两枚 worker，按 id 升序提 7 条：
 * <pre>
 *   #1 → 起核心线程 A（睡住）
 *   #2 #3 #4 → 入队（容量 3，此刻全被占）
 *   #5 → 队列满且 worker &lt; max ⇒ 起线程 B（睡住）
 *   #6 #7 → 队列满且 worker = max ⇒ AbortPolicy ⇒ 记 queue_full
 * </pre>
 * 此刻队列里恰有 #2 #3 #4 三条还没开始跑。此时调 {@code shutdown()}：
 * {@code awaitTermination(5s)} 因为两枚 worker 都在睡 ⇒ 超时 ⇒ {@code shutdownNow()} 返回那三条 ⇒ 记 shutdown。
 *
 * <p>正在跑的 #1 / #5 是被打断的那两枚，它们走既有异常分支（可能记 task_error，也可能读 socket
 * 不受中断而最终成功）。本类不断言它们落到哪一条路径——断言只针对 shutdown 与 queue_full 两种记录。
 * 清理前多等一会儿让那两枚跑完，不许把失败记录留在共享容器里给别的 IT 类。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        // application.yml 里 mall.internal.token 是 ${MALL_INTERNAL_TOKEN}、无默认值（缺配置直接起不来），测试必须显式提供
        "mall.internal.token=it-b216-comment-ai-shutdown-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
        // 队列 3 + 桩睡 8 秒 ⇒ awaitTermination(5s) 必超时，队列里那三条才被 shutdownNow 退回来
        "mall.ai.comment-analysis.queue-size=3",
        "mall.ai.comment-analysis.read-timeout-ms=20000",
})
class CommentAiShutdownFailLogIT {

    private static final long PRODUCT = 27L;
    private static final long FIRST_ID = 960_001L;
    private static final int SUBMIT_COUNT = 7;

    private static HttpServer stub;

    @Autowired
    private CommentAiService commentAiService;
    @Autowired
    private CommentAiFailLogDao failLogDao;

    /** 桩：睡 8 秒占住 worker。必须睡在响应之前，否则队列被抽干、shutdownNow() 拿不到残留。 */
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
                Thread.sleep(8_000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            byte[] body = ("{\"code\":200,\"data\":{\"analyzed\":true,\"sentiment\":\"positive\","
                    + "\"aspects\":[{\"aspect\":\"价格\",\"polarity\":\"positive\"}],\"keywords\":[\"IT批216\"],"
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
        registry.add("SA_TOKEN_JWT_SECRET", () -> "it-b216-" + java.util.UUID.randomUUID());
        registry.add("mall.ai.base-url", () -> "http://127.0.0.1:" + stub.getAddress().getPort());
    }

    private static long idAt(int index) {
        return FIRST_ID + index;
    }

    private List<CommentAiFailRow> mine() {
        return failLogDao.selectRecent(null, 500).stream()
                .filter(r -> r.getCommentId() != null && r.getCommentId() >= FIRST_ID
                        && r.getCommentId() < FIRST_ID + SUBMIT_COUNT)
                .toList();
    }

    @Test
    @DisplayName("批216 判据⑤另一半：停机丢弃的那几条 ⇒ 落 fail_reason=shutdown 且 attempted_action 恒为 NULL")
    void shutdownDropsBookNullAttemptedAction() {
        String[] inserts = new String[SUBMIT_COUNT];
        for (int i = 0; i < SUBMIT_COUNT; i++) {
            inserts[i] = "INSERT INTO pms_comment (id, product_id, member_nick_name, product_name, star, create_time,"
                    + " show_status, collect_couont, read_count, replay_count, content, ai_analyze_time)"
                    + " VALUES (" + idAt(i) + ", " + PRODUCT + ", 'it_b216', 'IT b216 product', 5, NOW(),"
                    + " 1, 0, 0, 0, 'it b216 content " + idAt(i) + "', NULL)";
        }
        MallMysqlContainer.update(inserts);

        for (int i = 0; i < SUBMIT_COUNT; i++) {
            PmsComment c = new PmsComment();
            c.setId(idAt(i));
            commentAiService.analyzeAfterCommit(c);
        }

        // 前置成立的直接证据：队列满那一支此刻已经写入记录（#6 #7 被拒），说明池确实被占满
        List<CommentAiFailRow> beforeShutdown = mine();
        Set<Long> queueFullIds = beforeShutdown.stream()
                .filter(r -> "queue_full".equals(r.getFailReason()))
                .map(CommentAiFailRow::getCommentId)
                .collect(Collectors.toSet());
        assertThat(queueFullIds).as("第 6~7 条应当已被 AbortPolicy 拒掉").hasSizeGreaterThanOrEqualTo(2);

        // 停机：awaitTermination(5s) 超时 ⇒ shutdownNow() 退回队列里那三条 ⇒ 写入 shutdown 记录
        commentAiService.shutdown();

        List<CommentAiFailRow> after = mine();
        List<CommentAiFailRow> shutdownRows = after.stream()
                .filter(r -> "shutdown".equals(r.getFailReason()))
                .toList();
        // 本体：残留确实进了记录表（修复前的缺陷就是静默丢弃）
        assertThat(shutdownRows).as("停机丢弃的排队任务必须逐条落账").isNotEmpty();
        // 与 queue_full 分得开：两类的 comment_id 不许重叠（同一个 id 要么是"被拒"要么是"被丢"）
        Set<Long> shutdownIds = shutdownRows.stream().map(CommentAiFailRow::getCommentId).collect(Collectors.toSet());
        assertThat(shutdownIds).as("shutdown 与 queue_full 两桶不许混").doesNotContainAnyElementsOf(queueFullIds);
        // 执行之前就被丢 ⇒ attempted_action 恒为 NULL（不假装知道当时要做哪一步）
        assertThat(shutdownRows).filteredOn(r -> r.getAttemptedAction() != null)
                .as("⛔ 停机丢弃那一支不许写 attempted_action").isEmpty();
        // 形状：PENDING（待补扫/重放）+ attempts=1
        assertThat(shutdownRows).allSatisfy(r -> {
            assertThat(r.getStatus()).isEqualTo("PENDING");
            assertThat(r.getAttempts()).isEqualTo(1);
        });

        // 让被打断那两枚先落地，不然 @AfterEach 删完之后它们再补一行就留残留了
        sleepQuietly(11_000L);
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @AfterEach
    void removeFixtures() {
        // 桩睡 8 秒，两枚在跑的 worker 最迟在此刻附近才落地 ⇒ 先等一再删（共享容器里不许留本类的记录）
        sleepQuietly(4_000L);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < SUBMIT_COUNT; i++) {
            sb.append(i == 0 ? "" : ",").append(idAt(i));
        }
        MallMysqlContainer.update(
                "DELETE FROM pms_comment_ai_fail_log WHERE comment_id IN (" + sb + ")",
                "DELETE FROM pms_comment WHERE id IN (" + sb + ")");
        assertThat(mine()).as("本类不得留下失败账残留").isEmpty();
    }
}
