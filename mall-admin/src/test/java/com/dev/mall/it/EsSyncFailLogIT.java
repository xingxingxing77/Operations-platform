package com.dev.mall.it;

import com.dev.mall.common.security.InternalAuthInterceptor;
import com.dev.mall.dao.EsSyncFailLogDao;
import com.dev.mall.dto.EsSyncFailRow;
import com.jayway.jsonpath.JsonPath;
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

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 批24 · ES 单条同步的<b>失败账</b>（表 {@code pms_es_sync_fail_log}）。
 *
 * <p>🔴 为什么单测不够、必须有这一类：{@code ProductIndexSyncServiceTest} 用的失败账是<strong>内存替身</strong>，
 * 它验的是「什么时候该动笔」；而「动笔的这句话在真 MySQL 上跑不跑得通」全在 mapper XML 里 ——
 * 列名写错一个字母，MyBatis 只会把那个字段静默映射成 null，门禁 106 条一条都不会红。
 * 所以本类只做三件真表才量得到的事：<strong>列名↔字段对得上、"一商品一条 PENDING" 的语义真成立、守卫真的守着</strong>。
 *
 * <p>刻意<strong>不</strong>调带凭据的 {@code POST /replay}：重放是异步入队，本类上下文里 mall-search 不在场，
 * 一发就要吃 4 次退避共 21 秒的尾巴；重放的语义在单测里已由有状态替身钉住（含"开关关掉仍可重放"）。
 *
 * <p>夹具走 99.7 万段，与批22 的 99.8 万段、种子商品 27 互不相干；本表是旁账，不碰任何业务表。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b24-es-faillog-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // 批28 登录 seam：本类请求默认带已登录 token（业务判据不受鉴权改动影响）
class EsSyncFailLogIT {

    private static final String TOKEN = "it-b24-es-faillog-placeholder-not-a-secret";

    private static final long P_A = 997_001L;
    private static final long P_B = 997_002L;
    private static final long P_C = 997_003L;
    private static final long P_NONE = 997_900L;
    private static final String ALL_IDS = P_A + "," + P_B + "," + P_C + "," + P_NONE;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private EsSyncFailLogDao failLogDao;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
    }

    @BeforeEach
    void cleanLedger() {
        removeFixtures();
    }

    @AfterEach
    void removeFixtures() {
        update("DELETE FROM pms_es_sync_fail_log WHERE product_id IN (" + ALL_IDS + ")");
        assertThat(count("SELECT COUNT(*) FROM pms_es_sync_fail_log WHERE product_id IN (" + ALL_IDS + ")"))
                .as("本类不得留下欠账残留").isZero();
    }

    @Test
    @DisplayName("表在夹具里、九个业务列逐一写进读出（列名与 resultMap 的对应关系只有真表量得到）")
    void rowsRoundTripThroughTheRealTable() {
        assertThat(insert(P_A, "give_up", "index", "模拟：HTTP 200 + body code=500 模拟搜索侧失败", 4))
                .as("第一条 PENDING 走 INSERT 分支").isEqualTo(1);

        List<EsSyncFailRow> rows = failLogDao.selectRecent("PENDING", 10);
        assertThat(rows).hasSize(1);
        EsSyncFailRow row = rows.get(0);
        assertThat(row.getId()).as("自增主键回填得出来").isNotNull();
        assertThat(row.getProductId()).isEqualTo(P_A);
        assertThat(row.getFailReason()).isEqualTo("give_up");
        assertThat(row.getAttemptedAction()).isEqualTo("index");
        assertThat(row.getAttempts()).isEqualTo(4);
        assertThat(row.getLastError()).contains("code=500");
        assertThat(row.getStatus()).as("status 不显式传就走列默认值 PENDING").isEqualTo("PENDING");
        assertThat(row.getCreateTime()).as("create_time 靠 DEFAULT CURRENT_TIMESTAMP").isNotNull();
        assertThat(row.getReplayTime()).as("还没重放过，不许有时间戳").isNull();
    }

    @Test
    @DisplayName("同一商品反复失败：先 UPDATE 命中就累加、不新增行；已销账的行不再被累加（摘掉 status 条件这条就红）")
    void repeatedFailureAccumulatesOnThePendingRowOnly() {
        insert(P_A, "give_up", "index", "第一次放弃", 4);
        assertThat(failLogDao.bumpPending(P_A, "queue_full", null, "第二次被丢弃", 1))
                .as("有 PENDING 行 ⇒ UPDATE 命中").isEqualTo(1);
        assertThat(rowsOf(P_A)).as("反复失败只有一条账").isEqualTo(1);
        assertThat(attemptsOf(P_A)).isEqualTo(5);

        assertThat(failLogDao.bumpPending(P_NONE, "give_up", "remove", "没账可累加", 4))
                .as("没有 PENDING 行 ⇒ 返回 0，由调用方去 INSERT（先 UPDATE 后 INSERT 的那个 0）").isZero();
        insert(P_NONE, "give_up", "remove", "没账可累加", 4);
        assertThat(attemptsOf(P_NONE)).isEqualTo(4);

        failLogDao.resolveByProduct(P_A);
        assertThat(failLogDao.bumpPending(P_A, "give_up", "index", "销账后又来一次", 4))
                .as("RESOLVED 是历史，不许被复活成累加对象").isZero();
        assertThat(attemptsOf(P_A)).as("历史行原样留着（审计），只是不再累加").isEqualTo(5);
    }

    @Test
    @DisplayName("刷成功 ⇒ 只结清这个商品名下的 PENDING：兄弟商品不动、重复销账返回 0")
    void resolveIsScopedToOneProductAndIdempotent() {
        insert(P_A, "give_up", "index", "A 欠一次", 4);
        insert(P_A, "queue_full", null, "A 又被丢一次", 1);
        insert(P_B, "shutdown", null, "B 也欠着", 1);

        assertThat(failLogDao.resolveByProduct(P_A)).as("A 名下两条一起结清").isEqualTo(2);
        assertThat(pendingOf(P_A)).isZero();
        assertThat(pendingOf(P_B)).as("阳性对照：别人的欠账一分没少").isEqualTo(1);
        assertThat(failLogDao.resolveByProduct(P_A)).as("再销一次是空操作").isZero();

        EsSyncFailRow resolved = failLogDao.selectRecent("RESOLVED", 10).get(0);
        assertThat(resolved.getProductId()).isEqualTo(P_A);
        assertThat(resolved.getReplayTime()).as("销账要留下时刻").isNotNull();
        assertThat(failLogDao.countByStatus("PENDING") + failLogDao.countByStatus("RESOLVED"))
                .as("销账是改状态不是删行").isEqualTo(3);
    }

    @Test
    @DisplayName("重放取数：按商品去重、最近欠账在前、受 limit 截断（这三件事错了就等于重放漏商品）")
    void pendingProductsAreDedupedNewestFirstAndCapped() {
        insert(P_A, "give_up", "index", "A 最早欠", 4);
        insert(P_A, "task_error", null, "A 又错", 1);
        insert(P_B, "give_up", "remove", "B 中间", 4);
        insert(P_B, "queue_full", null, "B 又丢", 1);
        insert(P_C, "shutdown", null, "C 最新", 1);

        List<Long> two = failLogDao.selectPendingProductIds(2);
        assertThat(two).as("三个商品五种取法：只回两个，且最近欠账的 C 在前、其次 B").containsExactly(P_C, P_B);
        assertThat(failLogDao.selectPendingProductIds(50)).containsExactly(P_C, P_B, P_A);
        assertThat(failLogDao.countByStatus("PENDING")).as("行仍是 5 条（A 两条 + B 两条 + C 一条），去重只发生在取数这一步").isEqualTo(5);
    }

    @Test
    @DisplayName("两个内部端点都在 /internal/** 守卫后面：无凭据 401，带凭据读到真表里的行")
    void bothEndpointsSitBehindTheInternalTokenGuard() throws Exception {
        insert(P_A, "give_up", "index", "运维要看的就是这条", 4);

        mockMvc.perform(get("/internal/product/index-sync/failures"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/internal/product/index-sync/replay"))
                .andExpect(status().isUnauthorized());

        String body = mockMvc.perform(get("/internal/product/index-sync/failures")
                        .param("status", "PENDING").param("limit", "5")
                        .header(InternalAuthInterceptor.HEADER, TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();
        List<Integer> productIds = JsonPath.read(body, "$.data[?(@.productId == " + P_A + ")].productId");
        assertThat(productIds).as("守卫后面的读要真能落到表里那一行").hasSize(1);

        // status 拼错（既不是 PENDING 也不是 RESOLVED）⇒ 控制器归一化成"不限状态"，而不是拿它当条件查个空
        String typo = mockMvc.perform(get("/internal/product/index-sync/failures")
                        .param("status", "pending-not-a-real-status")
                        .header(InternalAuthInterceptor.HEADER, TOKEN))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        List<Object> typoData = JsonPath.read(typo, "$.data");
        assertThat(typoData).as("拼错不许静默查空").isNotEmpty();
    }

    // ==================== 夹具 ====================

    private int insert(long productId, String reason, String action, String error, int attempts) {
        return failLogDao.insertFailure(productId, reason, action, error, attempts);
    }

    private int rowsOf(long productId) {
        return (int) count("SELECT COUNT(*) FROM pms_es_sync_fail_log WHERE product_id = " + productId);
    }

    private int pendingOf(long productId) {
        return (int) count("SELECT COUNT(*) FROM pms_es_sync_fail_log WHERE product_id = " + productId
                + " AND status = 'PENDING'");
    }

    private long attemptsOf(long productId) {
        return count("SELECT attempts FROM pms_es_sync_fail_log WHERE product_id = " + productId
                + " ORDER BY id LIMIT 1");
    }

    private static void update(String... statements) {
        try (java.sql.Connection c = AdminItMiddleware.connect();
             java.sql.Statement s = c.createStatement()) {
            for (String sql : statements) {
                s.execute(sql);
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("夹具 SQL 失败: " + e.getMessage(), e);
        }
    }

    private static long count(String sql) {
        try (java.sql.Connection c = AdminItMiddleware.connect();
             java.sql.Statement s = c.createStatement();
             java.sql.ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("回读失败: " + e.getMessage(), e);
        }
    }
}
