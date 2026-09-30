package com.dev.mall.portal.it;

import com.dev.mall.portal.seckill.SeckillKeys;
import com.dev.mall.portal.seckill.SeckillProperties;
import com.dev.mall.portal.seckill.SeckillSessionService;
import com.dev.mall.portal.seckill.SeckillTradeService;
import com.dev.mall.portal.seckill.dto.SeckillGrabResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.sql.SQLException;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Q5 步骤 3 的最后一格：{@code seckill.enabled=false} ⇒ {@code SeckillTradeService.grab()} 的**第一行**就返回
 * （{@code SeckillTradeService.java:95-97}），不进 Lua、不建单、不写任何 Redis 键。
 *
 * 🔴 为什么不是 {@code @Nested} 嵌套类（本轮实测，别再重试一遍）：把
 * {@code @Nested + @TestPropertySource(properties = "seckill.enabled=false")} 挂在
 * {@code SeckillConcurrencyIT} 里，实测 Spring **只起了一个上下文**，嵌套用例拿到的仍是外层那枚
 * {@code SeckillProperties} 单例 —— 断言 {@code properties.isEnabled()} 直接拿到
 * {@code Expecting value to be false but was true}（12 条里 1 红，04:52:34）。
 * 也就是说嵌套类的 {@code @TestPropertySource} 没有参与该上下文的属性绑定 ⇒ 这条判据在
 * {@code @Nested} 形态下测不出任何东西。取证见
 * {@code error/2026-09-22-Q5h轮-嵌套TestPropertySource不落到ConfigurationProperties.md}。
 * 另两个选项都被排除：改外层属性会把 A/B/E 三条真并发一起打掉；{@code properties.setEnabled(false)} 是在测里改生产 bean 的状态。
 * ⇒ 独立顶层类 = 属性真走一遍绑定，代价只是多一个 Spring 上下文（三台中间件是 JVM 内单例，不重复起容器）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-trans-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        "seckill.preheat-scan-ms=3600000",
        "seckill.cancel-sweep-ms=3600000",
        "seckill.reconcile-scan-ms=3600000",
        "seckill.enabled=false",
})
class SeckillDisabledIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-transient-" + UUID.randomUUID();

    private static final long SESSION_ID = 996_001L;
    private static final long PRODUCT_ID = 996_101L;
    private static final long SKU_ID = 996_102L;
    private static final long SECKILL_GOODS_ID = 996_201L;
    private static final long PROMOTION_ID = 996_202L;
    private static final long MEMBER_A = 996_301L;
    private static final long ADDRESS_ID = 996_401L;

    @Autowired
    private SeckillTradeService tradeService;
    @Autowired
    private SeckillSessionService sessionService;
    @Autowired
    private SeckillProperties properties;
    @Autowired
    private SeckillKeys seckillKeys;
    @Autowired
    private StringRedisTemplate redisTemplate;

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

    @BeforeEach
    void fixture() throws SQLException {
        removeFixtures();
        MallMysqlContainer.update(
                "INSERT INTO pms_product (id, name, product_sn, price, stock, delete_status, publish_status, sub_title)"
                        + " VALUES (" + PRODUCT_ID + ", 'IT-disabled-probe', 'IT-SN-996101', 9.90, 50, 0, 1, 'it fixture')",
                "INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock)"
                        + " VALUES (" + SKU_ID + ", " + PRODUCT_ID + ", 'IT-SKU-996102', 9.90, 50, 0)",
                "INSERT INTO sms_flash_promotion_session (id, name, start_time, end_time, status, create_time)"
                        + " VALUES (" + SESSION_ID + ", 'IT-open-window', '00:00:00', '23:59:55', 1, NOW())",
                "INSERT INTO sms_flash_promotion_product_relation"
                        + " (id, flash_promotion_id, flash_promotion_session_id, product_id,"
                        + "  flash_promotion_price, flash_promotion_count, flash_promotion_limit, sort)"
                        + " VALUES (" + SECKILL_GOODS_ID + ", " + PROMOTION_ID + ", " + SESSION_ID + ", " + PRODUCT_ID
                        + ", 9.90, 3, 1, 1)",
                "INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time)"
                        + " VALUES (" + MEMBER_A + ", 'it_disabled_a', 'it-not-a-credential', 'IT disabled A',"
                        + " '19900099601', 1, NOW())");
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update(
                "DELETE FROM oms_seckill_purchase WHERE session_id = " + SESSION_ID,
                "DELETE FROM ums_member_receive_address WHERE id = " + ADDRESS_ID,
                "DELETE FROM ums_member WHERE id = " + MEMBER_A,
                "DELETE FROM sms_flash_promotion_product_relation WHERE id = " + SECKILL_GOODS_ID,
                "DELETE FROM sms_flash_promotion_session WHERE id = " + SESSION_ID,
                "DELETE FROM pms_sku_stock WHERE id = " + SKU_ID,
                "DELETE FROM pms_product WHERE id = " + PRODUCT_ID);
        redisTemplate.delete(List.of(
                seckillKeys.stock(SESSION_ID, PRODUCT_ID),
                seckillKeys.pass(SESSION_ID, PRODUCT_ID, MEMBER_A),
                seckillKeys.bought(SESSION_ID, PRODUCT_ID),
                seckillKeys.order(SESSION_ID, PRODUCT_ID, MEMBER_A)));
    }

    @Test
    @DisplayName("开关关掉：grab 返回「秒杀未开启」FAILED/-5；同夹具的场次仍在进行中（排除别的分支），四个秒杀键一个不建、零购买记录")
    void grabIsRejectedBeforeAnySideEffect() throws SQLException {
        assertThat(properties.isEnabled())
                .as("前置：属性必须真落到这个上下文，否则后面断的都不是「开关关掉」这条分支").isFalse();
        // 🔴 同上下文的阳性对照：夹具的场次此刻**正在进行中**、商品配置也齐 ⇒ 被拒的唯一原因就是开关。
        // 少了这一句，「场次没开」「商品没配」这类假绿同样会让下面的断言通过。
        var window = sessionService.window(SESSION_ID);
        assertThat(window).as("夹具场次必须查得到").isNotNull();
        assertThat(window.statusAt(new Date())).as("夹具必须落在进行中").isEqualTo("IN_PROGRESS");

        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);
        String passKey = seckillKeys.pass(SESSION_ID, PRODUCT_ID, MEMBER_A);
        String boughtKey = seckillKeys.bought(SESSION_ID, PRODUCT_ID);
        String orderKey = seckillKeys.order(SESSION_ID, PRODUCT_ID, MEMBER_A);

        SeckillGrabResult r = tradeService.grab(MEMBER_A, SECKILL_GOODS_ID, 1, ADDRESS_ID, 0,
                "it-disabled-" + UUID.randomUUID(), null);

        assertThat(r.getStatus()).isEqualTo("FAILED");
        assertThat(r.getErrorCode()).isEqualTo(-5);
        assertThat(r.getMessage()).isEqualTo("秒杀未开启");
        assertThat(r.getOrderId()).as("关掉时不该建出任何订单").isNull();
        assertThat(redisTemplate.hasKey(stockKey)).as("开关挡住后连预热都不该发生").isFalse();
        assertThat(redisTemplate.hasKey(passKey)).isFalse();
        assertThat(redisTemplate.hasKey(boughtKey)).isFalse();
        assertThat(redisTemplate.hasKey(orderKey)).isFalse();
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM oms_seckill_purchase WHERE session_id = " + SESSION_ID))
                .as("购买记录一条都不许有").isZero();
    }
}
