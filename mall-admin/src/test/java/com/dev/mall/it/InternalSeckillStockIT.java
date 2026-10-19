package com.dev.mall.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * MO-M2d（08 C-2 检测面）：`GET /internal/seckill/stock/mismatches` 的**真表真 Redis**读数。
 *
 * <p>钉三发：
 * <ol>
 *   <li><b>漂移</b>：活动场次 + Redis 余量 ≠ DB 目标余量 ⇒ 该关联在结果里、reason=REDIS_DRIFT；</li>
 *   <li><b>阳性对照（零漂移）</b>：余量对齐 ⇒ 不出现（否则上一条可以是"把所有行都吐出来"的恒真）；</li>
 *   <li><b>缺键</b>：键被删（未预热/过期）⇒ reason=KEY_MISSING（活动窗内缺键 = 抢购 CAS 会失败）。</li>
 * </ol>
 * 对账口**只读**：本 IT 前后各数一次业务指纹，证明端点没有顺手重推（重推归 reconcile）。
 *
 * <p>夹具号段 997_6xx（本仓 IT 保留段）。Redis 键走 {@code SeckillKeyUtil} 的 "0" 命名空间
 * （与应用 {@code redis.database: 0} 同值 = 同一批键）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-m2d-seckill-mismatch-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        "seckill.preheat-scan-ms=3600000",
        "seckill.cancel-sweep-ms=3600000",
        "seckill.reconcile-scan-ms=3600000",
})
@AutoConfigureMockMvc
class InternalSeckillStockIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-m2d-" + UUID.randomUUID();
    private static final String INTERNAL_TOKEN = "it-m2d-seckill-mismatch-placeholder-not-a-secret";
    private static final long PROMO_ID = 997_601L;
    private static final long SESSION_ID = 997_602L;
    private static final long RELATION_ID = 997_603L;
    private static final long PRODUCT_ID = 997_604L;
    private static final int TOTAL_STOCK = 10;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    /** 与服务同源的名字空间（${redis.database}）—— 两边必须同值 = 同一批键。 */
    @org.springframework.beans.factory.annotation.Value("${redis.database}")
    private String seckillNamespace;

    private String stockKey() {
        return com.dev.mall.common.constant.SeckillKeyUtil.stock(seckillNamespace, SESSION_ID, PRODUCT_ID);
    }

    @BeforeEach
    void fixture() throws Exception {
        removeFixtures();
        update("INSERT INTO sms_flash_promotion (id, title, start_date, end_date, status, create_time)"
                + " VALUES (" + PROMO_ID + ", 'IT-M2D-活动', CURDATE() - INTERVAL 1 DAY,"
                + " CURDATE() + INTERVAL 1 DAY, 1, NOW())",
                "INSERT INTO sms_flash_promotion_session (id, name, start_time, end_time, status, create_time)"
                + " VALUES (" + SESSION_ID + ", 'IT-M2D-场次', '00:00:01', '23:59:59', 1, NOW())",
                "INSERT INTO sms_flash_promotion_product_relation (id, flash_promotion_id,"
                + " flash_promotion_session_id, product_id, flash_promotion_price, flash_promotion_count,"
                + " flash_promotion_limit, sort) VALUES (" + RELATION_ID + ", " + PROMO_ID + ", "
                + SESSION_ID + ", " + PRODUCT_ID + ", 9.90, " + TOTAL_STOCK + ", 1, 0)");
    }

    @AfterEach
    void cleanup() throws Exception {
        removeFixtures();
        redisTemplate.delete(stockKey());
    }

    @Test
    @DisplayName("漂移：Redis 余量 ≠ DB 目标 ⇒ 行在结果里、reason=REDIS_DRIFT、dbRemaining 正确")
    void driftedRemainingIsReported() throws Exception {
        redisTemplate.opsForValue().set(stockKey(), "7", Duration.ofMinutes(5));
        JsonNode row = findMismatchRow();
        assertThat(row.path("reason").asText()).isEqualTo("REDIS_DRIFT");
        assertThat(row.path("seckillGoodsId").asLong()).isEqualTo(RELATION_ID);
        assertThat(row.path("dbRemaining").asInt())
                .as("DB 目标余量 = 总量10 - 已占用0").isEqualTo(10);
        assertThat(row.path("redisRemaining").asInt()).isEqualTo(7);
    }

    @Test
    @DisplayName("阳性对照（零漂移）：余量对齐 ⇒ 不出现在结果里")
    void alignedRemainingIsNotReported() throws Exception {
        redisTemplate.opsForValue().set(stockKey(), String.valueOf(TOTAL_STOCK), Duration.ofMinutes(5));
        assertThat(findMismatchRow()).as("对齐的关联不许出现在对账结果里").isNull();
    }

    @Test
    @DisplayName("缺键：活动窗内键丢失 ⇒ reason=KEY_MISSING（抢购 CAS 会失败的那一档）")
    void missingKeyIsReported() throws Exception {
        redisTemplate.delete(stockKey());
        JsonNode row = findMismatchRow();
        assertThat(row.path("reason").asText()).isEqualTo("KEY_MISSING");
        assertThat(row.path("redisRemaining").isNull()).isTrue();
    }

    @Test
    @DisplayName("对账口只读：前后业务指纹逐字相等（重推归 reconcile，⛔ 端点不许顺手 CAS）")
    void endpointIsReadOnly() throws Exception {
        redisTemplate.opsForValue().set(stockKey(), "7", Duration.ofMinutes(5));
        String before = businessFingerprint();
        findMismatchRow();
        assertThat(businessFingerprint()).as("零写").isEqualTo(before);
        assertThat(redisTemplate.opsForValue().get(stockKey()))
                .as("Redis 也不许被端点改写").isEqualTo("7");
    }

    // ===== 夹具 =====

    private JsonNode findMismatchRow() throws Exception {
        MvcResult result = mockMvc.perform(get("/internal/seckill/stock/mismatches")
                        .header("X-Mall-Internal-Token", INTERNAL_TOKEN))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return findRow(objectMapper.readTree(result.getResponse().getContentAsString()));
    }

    private JsonNode findRow(JsonNode body) {
        for (JsonNode row : body.path("data")) {
            if (row.path("seckillGoodsId").asLong() == RELATION_ID) {
                return row;
            }
        }
        return null;
    }

    /** 业务表指纹（重推必然推动其中之一）：关联行 + 审计行 + Redis 余量。 */
    /** root 连接（mall_it 应用账号对该表无 SELECT ⇒ 指纹走 root；候选口令照 OpsAccountGuardIT.root()）。 */
    private Connection root() throws SQLException {
        SQLException last = null;
        for (String pw : java.util.List.of("test", "mall_it")) {
            try {
                return java.sql.DriverManager.getConnection(
                        com.dev.mall.it.AdminItMiddleware.jdbcUrl(), "root", pw);
            } catch (SQLException e) {
                last = e;
            }
        }
        throw last;
    }

    private String businessFingerprint() throws Exception {
        try (Connection c = root(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT CONCAT_WS('#',"
                     + "(SELECT COUNT(*) FROM sms_flash_promotion_product_relation),"
                     + "(SELECT COUNT(*) FROM oms_seckill_stock_audit))")) {
            rs.next();
            return rs.getString(1) + "#" + redisTemplate.opsForValue().get(stockKey());
        }
    }

    private void update(String... sqls) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            for (String sql : sqls) {
                s.execute(sql);
            }
        }
    }

    private void removeFixtures() throws Exception {
        update("DELETE FROM sms_flash_promotion_product_relation WHERE id = " + RELATION_ID,
                "DELETE FROM sms_flash_promotion_session WHERE id = " + SESSION_ID,
                "DELETE FROM sms_flash_promotion WHERE id = " + PROMO_ID);
    }
}
