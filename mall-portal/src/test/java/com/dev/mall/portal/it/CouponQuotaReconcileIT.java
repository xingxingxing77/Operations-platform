package com.dev.mall.portal.it;

import com.dev.mall.portal.service.OpsReconcileService;
import com.dev.mall.portal.service.impl.OpsReconcileServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 运维对账动作 {@code reconcile_coupon_quota}（券额度补发/回收）的行为验证。
 *
 * <p>两条核心性质：<b>重复调用 0 行</b>（幂等），以及<b>额度守恒</b>——每次修复前后
 * {@code quota_total_before == quota_total_after}。只断言 result 字段一个词不算验证了守恒，
 * 必须逐值比对修复前后的账面。
 *
 * <p>复算的依据是 {@code sms_coupon_history} 的实际行数，而不是账面的 {@code receive_count} 列 ——
 * 拿账面复算账面会恒等 0，永远测不出偏差。用例故意把账面两列与 history 行数写成不一致来构造偏差。
 *
 * <p>测试走 service 直调 + Testcontainers 一次性真 MySQL（不动本机现库），没有经过 HTTP 层，
 * 因此网关鉴权与内部令牌的拦截不在本类覆盖范围内。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-d104-3c-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
})
class CouponQuotaReconcileIT {

    private static final long COUPON_ID = 996_001L;
    private static final long HISTORY_BASE = 996_100L;
    /** 注解属性里不能拼运行期随机值，因此走 @DynamicPropertySource 动态提供 */
    private static final String TEST_ONLY_JWT_SECRET = "it-d104-3c-" + UUID.randomUUID();

    @Autowired
    private OpsReconcileService opsReconcileService;
    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.start();
        registry.add("sa-token.jwt-secret-key", () -> TEST_ONLY_JWT_SECRET);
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
    }

    /** 造一张券模板：账面两列（count、receive_count）由入参指定（故意允许不一致，用于构造偏差场景），history 插入 {@code rows} 条。 */
    private void seed(Integer count, Integer receive, int rows) {
        clear();
        jdbc.update("INSERT INTO sms_coupon (id, name, count, receive_count, enable_time, publish_count, use_count)"
                + " VALUES (?, ?, ?, ?, NULL, ?, 0)", COUPON_ID, "IT-3C 券", count, receive, rows);
        for (int i = 0; i < rows; i++) {
            jdbc.update("INSERT INTO sms_coupon_history (id, coupon_id, member_id, coupon_code, member_nickname,"
                    + " get_type, use_status, create_time) VALUES (?, ?, ?, ?, ?, 1, 0, NOW())",
                    HISTORY_BASE + i, COUPON_ID, 996_500L + i, "IT3CCODE" + i, "IT-3C");
        }
    }

    private void clear() {
        jdbc.update("DELETE FROM sms_coupon_history WHERE coupon_id = ?", COUPON_ID);
        jdbc.update("DELETE FROM sms_coupon WHERE id = ?", COUPON_ID);
    }

    /**
     * 这里的数值归一是<b>必需的</b>，不是美化：{@code COALESCE(count,0)} 这类表达式 MySQL 返回的是 Long，
     * 直接 {@code containsEntry("count", 4)} 会比成 {@code 4L != 4} 而误判失败。
     * 两侧都过同一个归一，比较「账面是否逐字不动」时用的才是同一把尺。
     */
    private Map<String, Object> book() {
        Map<String, Object> normalized = new java.util.LinkedHashMap<>();
        jdbc.queryForMap("SELECT COALESCE(count, -999) AS count,"
                        + " COALESCE(receive_count, -999) AS receive_count FROM sms_coupon WHERE id = ?", COUPON_ID)
                .forEach((k, v) -> normalized.put(k, v == null ? null : ((Number) v).intValue()));
        return normalized;
    }

    private OpsReconcileService.CouponQuotaOutcome run() {
        return opsReconcileService.reconcileCouponQuota(COUPON_ID);
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Test
    @DisplayName("① 补发方向（账面多记了 2 条领取 ⇒ 名额被白占）：count 补回 2、receive 落到真源，且总额逐值不变")
    void overCountedReceiveIsRefilled() {
        seed(3, 5, 3);   // 账面：剩 3 + 已领 5 = 8；真源 history 只有 3 条 ⇒ drift=+2

        OpsReconcileService.CouponQuotaOutcome out = run();

        assertThat(out.result).isEqualTo("RECONCILED");
        assertThat(out.historyRows).isEqualTo(3);
        assertThat(out.countAfter).as("被白占的 2 个名额该补回来").isEqualTo(5);
        assertThat(out.receiveAfter).as("已领取数该等于真源条数").isEqualTo(3);
        assertThat(out.updatedRows).isEqualTo(1);
        assertThat(out.quotaTotalAfter).as("额度守恒：8 → 8").isEqualTo(out.quotaTotalBefore);
        assertThat(book()).containsEntry("count", 5).containsEntry("receive_count", 3);
    }

    @Test
    @DisplayName("② 回收方向（绕过守卫多领了 2 条 ⇒ 名额漏扣）：count 收掉 2、receive 抬到真源，总额照旧不变")
    void underCountedReceiveIsReclaimed() {
        seed(6, 1, 3);   // 账面 6+1=7；真源 3 条 ⇒ drift=-2 ⇒ 补扣名额

        OpsReconcileService.CouponQuotaOutcome out = run();

        assertThat(out.result).isEqualTo("RECONCILED");
        assertThat(out.countAfter).isEqualTo(4);
        assertThat(out.receiveAfter).isEqualTo(3);
        assertThat(out.quotaTotalAfter).as("额度守恒：7 → 7").isEqualTo(out.quotaTotalBefore);
        assertThat(book()).containsEntry("count", 4).containsEntry("receive_count", 3);
    }

    @Test
    @DisplayName("③ 已一致 ⇒ 不写：ALREADY_CONSISTENT、0 行、账面逐字不动（阳性对照：没有这一半，①②的「写了」分不清是真修还是恒写）")
    void consistentQuotaIsNotTouched() {
        seed(4, 3, 3);

        OpsReconcileService.CouponQuotaOutcome out = run();

        assertThat(out.result).isEqualTo("ALREADY_CONSISTENT");
        assertThat(out.updatedRows).isEqualTo(0);
        assertThat(out.countAfter).isEqualTo(4);
        assertThat(out.receiveAfter).isEqualTo(3);
        assertThat(book()).containsEntry("count", 4).containsEntry("receive_count", 3);
    }

    @Test
    @DisplayName("④ 重复调用 0 行（流程件原判据原文）：连着跑两次 ⇒ 第二次 ALREADY_CONSISTENT 且账面与第一次逐字相同")
    void secondCallWritesNothing() {
        seed(3, 5, 3);

        OpsReconcileService.CouponQuotaOutcome first = run();
        Map<String, Object> afterFirst = book();
        OpsReconcileService.CouponQuotaOutcome second = run();

        assertThat(first.result).isEqualTo("RECONCILED");
        assertThat(first.updatedRows).isEqualTo(1);
        assertThat(second.result).as("第二次不该再写一笔").isEqualTo("ALREADY_CONSISTENT");
        assertThat(second.updatedRows).as("重复调用 0 行").isEqualTo(0);
        assertThat(book()).isEqualTo(afterFirst);
    }

    @Test
    @DisplayName("⑤ 回收不许把剩余打成负数 ⇒ 当场拒且账面一格都不动（负剩余=凭空多出一个发券口子）")
    void reclaimThatWouldGoNegativeIsRefused() {
        seed(1, 0, 4);   // drift = 0 - 4 = -4，而剩余只有 1 ⇒ nextCount = -3

        Map<String, Object> before = book();

        assertThatThrownBy(this::run)
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> {
                    OpsReconcileServiceImpl.Rejected r = (OpsReconcileServiceImpl.Rejected) e;
                    assertThat(r.httpStatus).isEqualTo(409);
                    assertThat(r.failed).contains("QUOTA_RECLAIM_EXCEEDS_REMAINING");
                });
        assertThat(book()).as("被挡下时账面必须逐字不动").isEqualTo(before);
    }

    @Test
    @DisplayName("⑥ NULL 账面不是偏差的来源：count/receive 两列为 NULL 且真源 0 条 ⇒ ALREADY_CONSISTENT（COALESCE 那半没接线就报得出假偏差）")
    void nullColumnsAreNotReadAsDeviation() {
        seed(null, null, 0);

        OpsReconcileService.CouponQuotaOutcome out = run();

        assertThat(out.countBefore).as("NULL 读成 0 参与复算").isEqualTo(0);
        assertThat(out.receiveBefore).isEqualTo(0);
        assertThat(out.result).as("真源 0 条 + 账面 NULL = 本来就一致").isEqualTo("ALREADY_CONSISTENT");
        assertThat(out.updatedRows).isEqualTo(0);
    }

    @Test
    @DisplayName("⑦ 入参形状：null ⇒ 409 COUPON_ID_REQUIRED；<1 ⇒ 409 COUPON_ID_INVALID；模板不存在 ⇒ 404 COUPON_NOT_FOUND")
    void missingOrUnknownCouponIsRejected() {
        assertThatThrownBy(() -> opsReconcileService.reconcileCouponQuota(null))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> assertThat(((OpsReconcileServiceImpl.Rejected) e).failed)
                        .contains("COUPON_ID_REQUIRED"));
        assertThatThrownBy(() -> opsReconcileService.reconcileCouponQuota(0L))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> assertThat(((OpsReconcileServiceImpl.Rejected) e).failed)
                        .contains("COUPON_ID_INVALID"));
        clear();
        assertThatThrownBy(this::run)
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> {
                    OpsReconcileServiceImpl.Rejected r = (OpsReconcileServiceImpl.Rejected) e;
                    assertThat(r.httpStatus).isEqualTo(404);
                    assertThat(r.failed).contains("COUPON_NOT_FOUND");
                });
    }
}
