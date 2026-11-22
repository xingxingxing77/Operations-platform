package com.dev.mall.portal.it;

import com.dev.mall.portal.constant.IntegrationChangeSource;
import com.dev.mall.portal.service.UmsMemberService;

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

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 积分明细账（P4-2b）的行为测试：唯一入口 {@code addIntegrationAndGrowth} 的每笔积分增量
 * 必须落一行 {@code ums_integration_change_history}（此前全仓零写入者，D5 测的正是这个病）。
 *
 * <p>覆盖：购物入账（正向行 change_type=0、来源/数量/备注逐列断言）；退款冲销（负向行
 * change_type=1、数量为绝对值）；纯成长值变动不记行（明细账只记积分维度）；余额与明细
 * 的数值一致性（两行正负相抵后余额等于增量）。
 *
 * <p>会员上下文用真实 {@link UmsMemberService} bean（明细写在本方法体内，mock 掉就测不到了）。
 * 测试数据使用 996_1xx 号段（避开 995_8xx 等既有 IT 段），每个用例结束后删净。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-p42b-ledger-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
})
class PointsLedgerIT {

    /** IT 专用 JWT 秘钥（随机生成，与 Nacos 配置无关）；接 PortalItMiddleware 的统一夹具接线。 */
    private static final String TEST_ONLY_JWT_SECRET = "it-p42b-ledger-" + UUID.randomUUID();

    private static final long MEMBER_ID = 996_102L;

    @Autowired
    private UmsMemberService memberService;

    @Autowired
    private JdbcTemplate jdbc;

    /**
     * 统一夹具接线（与其他 portal IT 同形）：MallMysqlContainer 起独立夹具库（表数由 SCHEMA_SCRIPTS
     * 决定，含 ums_integration_change_history），PortalItMiddleware 供 Redis/RabbitMQ，数据源逐项覆盖。
     */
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
        registry.add("sa-token.jwt-secret-key", () -> TEST_ONLY_JWT_SECRET);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM ums_integration_change_history WHERE member_id = ?", MEMBER_ID);
        jdbc.update("DELETE FROM ums_member WHERE id = ?", MEMBER_ID);
    }

    private void seedMember(int integration) {
        jdbc.update("INSERT INTO ums_member (id, username, password, nickname, phone, status,"
                        + " create_time, integration, growth, source_type)"
                        + " VALUES (?, 'p42b-it', 'it-not-a-real-login', 'P4-2b 明细账 IT',"
                        + " '1990009961', 1, NOW(), ?, 0, 1)",
                MEMBER_ID, integration);
    }

    private List<Map<String, Object>> historyRows() {
        return jdbc.queryForList("SELECT change_type, change_count, operate_man, operate_note,"
                + " source_type FROM ums_integration_change_history WHERE member_id = ?"
                + " ORDER BY id", MEMBER_ID);
    }

    private int balance() {
        Integer integration = jdbc.queryForObject(
                "SELECT integration FROM ums_member WHERE id = ?", Integer.class, MEMBER_ID);
        return integration == null ? 0 : integration;
    }

    @Test
    @DisplayName("购物入账落正向明细行，来源/数量/备注逐列正确")
    void shoppingCreditWritesPositiveRow() {
        seedMember(0);
        memberService.addIntegrationAndGrowth(MEMBER_ID, 10, 5,
                IntegrationChangeSource.SHOPPING, "订单 IT-P42B-001 支付入账");
        List<Map<String, Object>> rows = historyRows();
        assertThat(rows).hasSize(1);
        Map<String, Object> row = rows.get(0);
        assertThat(row.get("change_type")).isEqualTo(0);
        assertThat(row.get("change_count")).isEqualTo(10);
        assertThat(row.get("source_type")).isEqualTo(IntegrationChangeSource.SHOPPING);
        assertThat((String) row.get("operate_note")).contains("IT-P42B-001");
        assertThat((String) row.get("operate_man")).isEqualTo("mall-portal");
        assertThat(balance()).isEqualTo(10);
    }

    @Test
    @DisplayName("退款冲销落负向明细行（数量记绝对值，change_type=1），余额允许冲成负数")
    void refundReversalWritesNegativeRow() {
        seedMember(4);
        memberService.reverseIntegrationAndGrowth(MEMBER_ID, 10, 0,
                IntegrationChangeSource.REFUND_REVERSAL, "退款冲销 applyId=IT-P42B-002");
        List<Map<String, Object>> rows = historyRows();
        assertThat(rows).hasSize(1);
        Map<String, Object> row = rows.get(0);
        assertThat(row.get("change_type")).isEqualTo(1);
        assertThat(row.get("change_count")).isEqualTo(10); // 数量记绝对值，方向在 change_type
        assertThat(row.get("source_type")).isEqualTo(IntegrationChangeSource.REFUND_REVERSAL);
        assertThat((String) row.get("operate_note")).contains("IT-P42B-002");
        assertThat(balance()).isEqualTo(-6); // 4 - 10 = -6：冲销允许冲成负数（防套利语义）
    }

    @Test
    @DisplayName("纯成长值变动（积分 delta=0）不记明细行")
    void pureGrowthChangeWritesNoRow() {
        seedMember(0);
        memberService.addIntegrationAndGrowth(MEMBER_ID, 0, 8,
                IntegrationChangeSource.REVIEW_REWARD, "评价奖励");
        assertThat(historyRows()).isEmpty();
        assertThat(balance()).isEqualTo(0); // 积分没动
    }

    @Test
    @DisplayName("入账与冲销两行并存：明细账完整记录一单的完整生命周期")
    void creditThenReversalKeepsBothRows() {
        seedMember(0);
        memberService.addIntegrationAndGrowth(MEMBER_ID, 10, 0,
                IntegrationChangeSource.SHOPPING, "订单 IT-P42B-003 支付入账");
        memberService.reverseIntegrationAndGrowth(MEMBER_ID, 10, 0,
                IntegrationChangeSource.REFUND_REVERSAL, "退款冲销 applyId=IT-P42B-003");
        List<Map<String, Object>> rows = historyRows();
        assertThat(rows).hasSize(2);
        assertThat(balance()).isEqualTo(0); // 10 - 10 = 0，明细两行与余额对账一致
    }
}
