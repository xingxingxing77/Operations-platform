package com.dev.mall.portal.it;

import com.dev.mall.portal.dao.CommentAiFailLogDao;
import com.dev.mall.portal.dto.CommentAiFailRow;
import com.dev.mall.portal.service.CommentAiService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 评价 AI 分析失败账（表 {@code pms_comment_ai_fail_log}）的真库集成测试，连接独立启动的 MySQL 容器。
 *
 * <p>失败账的 DAO 与 XML 里六条语句全部直接针对 {@code pms_comment_ai_fail_log} 表。
 * mock 测试只能验证"什么时候该写库"，验证不了 SQL 在真实 MySQL 上能否跑通——
 * 列名错一个字母，MyBatis 只会把字段静默映射成 null 而不报错，所以必须有真库这一层。
 *
 * <p>本类只覆盖不需要 mall-ai 在场的两个场景：把 AI 服务地址指向死端口即可稳定复现连接失败。
 * 一是单次失败：恰好写入一行 PENDING 记录，fail_reason=transport、attempted_action=reanalyze，
 * 且调用本身不抛异常（分析失败不允许把异常抛回业务线程，评价提交流程必须照常完成）；
 * 二是同一评价再次失败：不新增行，只在原行上把 attempts 从 1 累加到 2（对应 bumpPending 的按评价去重语义，
 * 若去掉该逻辑就会多插一行）。成功销账（状态转 RESOLVED）需要能返回 analyzed=true 的桩服务，本类未覆盖。
 *
 * <p>夹具约束：评价 id 固定用 957 段（不占用 956 段与种子数据 1~4），@AfterEach 逐条删除
 * 本表与 {@code pms_comment} 的夹具数据，并回读确认清零，不给其他测试留残留。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b200-comment-ai-faillog-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
        // 指向不可连接的端口，稳定制造 transport 类失败；本类不依赖 mall-ai 真实存在
        "mall.ai.base-url=http://127.0.0.1:1",
        "mall.ai.comment-analysis.connect-timeout-ms=200",
        "mall.ai.comment-analysis.read-timeout-ms=500",
})
class CommentAiFailLogIT {

    private static final long PRODUCT = 27L;
    private static final long COMMENT_A = 957_001L;
    private static final long COMMENT_B = 957_002L;

    @Autowired
    private CommentAiService commentAiService;
    @Autowired
    private CommentAiFailLogDao failLogDao;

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
        registry.add("SA_TOKEN_JWT_SECRET", () -> "it-b200-" + java.util.UUID.randomUUID());
    }

    private static String insertComment(long id) {
        return "INSERT INTO pms_comment (id, product_id, member_nick_name, product_name, star, create_time,"
                + " show_status, collect_couont, read_count, replay_count, content, ai_analyze_time)"
                + " VALUES (" + id + ", " + PRODUCT + ", 'it_b200', 'IT b200 product', 5, NOW(),"
                + " 1, 0, 0, 0, 'it b200 content " + id + "', NULL)";
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update(
                "DELETE FROM pms_comment_ai_fail_log WHERE comment_id IN (" + COMMENT_A + "," + COMMENT_B + ")",
                "DELETE FROM pms_comment WHERE id IN (" + COMMENT_A + "," + COMMENT_B + ")");
        assertThat(countFor(COMMENT_A)).as("本类不得留下失败账残留").isZero();
        assertThat(countFor(COMMENT_B)).isZero();
    }

    private long countFor(long commentId) {
        return failLogDao.selectRecent(null, 200).stream()
                .filter(r -> commentId == r.getCommentId())
                .count();
    }

    private List<CommentAiFailRow> rowsOf(long commentId) {
        return failLogDao.selectRecent(null, 200).stream()
                .filter(r -> commentId == r.getCommentId())
                .toList();
    }

    @Test
    @DisplayName("批200 判据①：mall-ai 连不上 ⇒ 恰一行 PENDING（transport / reanalyze），且调用不抛")
    void transportFailureWritesExactlyOnePendingRow() {
        MallMysqlContainer.update(insertComment(COMMENT_A));
        assertThat(countFor(COMMENT_A)).as("夹具起点：账上还没有这条").isZero();

        // 分析失败必须只记录进失败账，不允许把异常抛回业务线程，评价提交流程照常
        assertThatCode(() -> commentAiService.reanalyze(COMMENT_A)).doesNotThrowAnyException();

        List<CommentAiFailRow> rows = rowsOf(COMMENT_A);
        assertThat(rows).as("一次失败恰一行").hasSize(1);
        CommentAiFailRow row = rows.get(0);
        assertThat(row.getStatus()).isEqualTo("PENDING");
        assertThat(row.getFailReason()).isEqualTo("transport");
        assertThat(row.getAttemptedAction()).as("这一发是运维重分析口要的").isEqualTo("reanalyze");
        assertThat(row.getAttempts()).isEqualTo(1);
        assertThat(row.getLastError()).isNotBlank();
        assertThat(row.getReplayTime()).as("还没重放成功 ⇒ 无时刻").isNull();
    }

    @Test
    @DisplayName("批200 判据②：同一评价二次失败 ⇒ 不新增行、attempts 1→2（这一格专打 bumpPending）")
    void secondFailureBumpsInsteadOfInserting() {
        MallMysqlContainer.update(insertComment(COMMENT_B));

        commentAiService.reanalyze(COMMENT_B);
        commentAiService.reanalyze(COMMENT_B);

        List<CommentAiFailRow> rows = rowsOf(COMMENT_B);
        assertThat(rows).as("🔴 仍是同一行（摘了 bumpPending 这里会变 2 行）").hasSize(1);
        assertThat(rows.get(0).getAttempts()).isEqualTo(2);
        assertThat(rows.get(0).getStatus()).isEqualTo("PENDING");
    }
}
