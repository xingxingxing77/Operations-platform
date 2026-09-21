package com.dev.mall.portal.it;

import com.dev.mall.portal.seckill.SeckillKeys;
import com.dev.mall.portal.seckill.SeckillProperties;
import com.dev.mall.portal.seckill.SeckillSessionService;
import com.dev.mall.portal.seckill.SeckillTradeService;
import com.dev.mall.portal.seckill.dto.SeckillGrabResult;
import com.dev.mall.portal.seckill.dto.SeckillPassResult;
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

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Q5 步骤 3「服务级并发用例」的**第一段**：只覆盖 {@code SeckillTradeService} 里**在取收货地址之前**就能到达的编排分支
 * （通行证门禁、数量/幂等键/会员态门禁、窗口状态、限购回显与被取消单的 -3）。
 *
 * 🔴 为什么这一轮只做这一段（下一轮别再重新发现一遍）：
 * {@code grab()} 的第 133 行 {@code memberReceiveAddressService.getItem(addressId)} 内部走
 * {@code memberService.getCurrentMember()} → {@code StpMemberUtil.getSession()}，而 **sa-token 的会话要从请求上下文里取 token**。
 * 直调 Service 的测试线程没有请求上下文 ⇒ 地址这一步必然过不去，所以「Lua 抢库存 + 写单 + 发延时消息」那条真并发链路
 * （A/B/E/F/G 的核心）**必须先解决测试线程内的会员态**：要么用 {@code MockHttpServletRequest} + {@code RequestContextHolder}
 * 把一次真 {@code /sso/login} 拿到的 token 注进去，要么给「当前会员」留一个测试替身接缝（{@code GuardSqlTestConfig} 已经替过一次）。
 *
 * 上下文口径与 {@code PortalHttpChainIT} 一致（profile 用 {@code it} 绕开 {@code application-dev.yml:12} 那条无 {@code optional:} 前缀的
 * nacos import；监听容器不起；三个 {@code @Scheduled} 推到 1 小时；不给 {@code @AutoConfigureTestDatabase}）。
 * 夹具一律 **99 万段**（95 万=券 / 96 万=SKU·订单 / 97 万=场次 / 98 万=秒杀 已被占用）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        "seckill.preheat-scan-ms=3600000",
        "seckill.cancel-sweep-ms=3600000",
        "seckill.reconcile-scan-ms=3600000",
})
class SeckillConcurrencyIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-transient-" + UUID.randomUUID();

    private static final long SESSION_ID = 990_001L;
    private static final long PRODUCT_ID = 990_101L;
    private static final long SKU_ID = 990_102L;
    private static final long SECKILL_GOODS_ID = 990_201L;
    private static final long PROMOTION_ID = 990_202L;
    private static final long MEMBER_A = 990_301L;
    private static final long ADDRESS_ID = 990_401L;

    private static final int FLASH_COUNT = 3;
    private static final int FLASH_LIMIT = 1;

    @Autowired
    private SeckillTradeService tradeService;
    @Autowired
    private SeckillSessionService sessionService;
    @Autowired
    private SeckillKeys seckillKeys;
    @Autowired
    private SeckillProperties properties;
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

    /**
     * 🔴 必须 @AfterEach 也清一遍：{@code SeckillGuardIT} 的收尾断言是**号段级全局**的
     * （{@code SELECT COUNT(*) FROM pms_sku_stock WHERE id >= 980000} 必须为 0），而 99 万段本身就在它管辖的区间里
     * ⇒ 「换个号段」不等于隔离，只有用完即删才不互相打红（实测：只在前置删的话，同一趟 mvn 里 {@code SeckillGuardIT} 8 条会因
     * **本类的** SKU 夹具残留全红）。
     */
    @AfterEach
    void removeFixtures() throws Exception {
        exec("DELETE FROM oms_seckill_purchase WHERE session_id = " + SESSION_ID);
        exec("DELETE FROM ums_member_receive_address WHERE id = " + ADDRESS_ID);
        exec("DELETE FROM ums_member WHERE id = " + MEMBER_A);
        exec("DELETE FROM sms_flash_promotion_product_relation WHERE id = " + SECKILL_GOODS_ID);
        exec("DELETE FROM sms_flash_promotion_session WHERE id = " + SESSION_ID);
        exec("DELETE FROM pms_sku_stock WHERE id = " + SKU_ID);
        exec("DELETE FROM pms_product WHERE id = " + PRODUCT_ID);
        redisTemplate.delete(seckillKeys.stock(SESSION_ID, PRODUCT_ID));
        redisTemplate.delete(seckillKeys.pass(SESSION_ID, PRODUCT_ID, MEMBER_A));
        redisTemplate.delete(seckillKeys.bought(SESSION_ID, PRODUCT_ID));
    }

    @BeforeEach
    void fixture() throws Exception {
        removeFixtures();
        exec("INSERT INTO pms_product (id, name, product_sn, price, stock, delete_status, publish_status, sub_title)"
                + " VALUES (" + PRODUCT_ID + ", 'IT-seckill-probe', 'IT-SN-990101', 1999.00, 50, 0, 1, 'it fixture')");
        exec("INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock)"
                + " VALUES (" + SKU_ID + ", " + PRODUCT_ID + ", 'IT-SKU-990102', 1999.00, 50, 0)");
        exec("INSERT INTO sms_flash_promotion_session (id, name, start_time, end_time, status, create_time)"
                + " VALUES (" + SESSION_ID + ", 'IT-window', '00:00:00', '23:59:59', 1, NOW())");
        exec("INSERT INTO sms_flash_promotion_product_relation"
                + " (id, flash_promotion_id, flash_promotion_session_id, product_id,"
                + "  flash_promotion_price, flash_promotion_count, flash_promotion_limit, sort)"
                + " VALUES (" + SECKILL_GOODS_ID + ", " + PROMOTION_ID + ", " + SESSION_ID + ", " + PRODUCT_ID + ","
                + " 9.90, " + FLASH_COUNT + ", " + FLASH_LIMIT + ", 1)");
        exec("INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time)"
                + " VALUES (" + MEMBER_A + ", 'it_seckill_a', 'it-not-a-credential', 'IT seckill A',"
                + " '19900099001', 1, NOW())");
    }

    private static void exec(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(MallMysqlContainer.jdbcUrl(),
                MallMysqlContainer.username(), MallMysqlContainer.password());
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.execute();
        }
    }

    @Test
    @DisplayName("通行证门禁：memberId 为 null 时既不给资格也不建键；给 memberId 才建 pass 键并预热 stock 键")
    void issuePassGateKeepsNullMemberOutOfRedis() {
        String passKey = seckillKeys.pass(SESSION_ID, PRODUCT_ID, MEMBER_A);
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);
        redisTemplate.delete(passKey);
        redisTemplate.delete(stockKey);

        SeckillPassResult anon = tradeService.issuePass(null, SECKILL_GOODS_ID);
        assertThat(anon.getExpireSeconds()).isNull();
        assertThat(anon.getMessage()).isEqualTo("请先登录后再领取抢购资格");
        assertThat(redisTemplate.hasKey(passKey)).isFalse();
        assertThat(redisTemplate.hasKey(stockKey)).isFalse();

        SeckillPassResult ok = tradeService.issuePass(MEMBER_A, SECKILL_GOODS_ID);
        assertThat(ok.getMessage()).isEqualTo("抢购资格已登记");
        assertThat(ok.getExpireSeconds()).isEqualTo(properties.getPassTtlSeconds());
        assertThat(redisTemplate.hasKey(passKey)).isTrue();
        Long passTtl = redisTemplate.getExpire(passKey, TimeUnit.SECONDS);
        assertThat(passTtl).isNotNull().isBetween(1L, (long) properties.getPassTtlSeconds());
        assertThat(redisTemplate.opsForValue().get(stockKey)).isEqualTo(String.valueOf(FLASH_COUNT));
    }

    @Test
    @DisplayName("数量门禁：null/0/2 件都被拒（单次上界 1 与每人限购 1 两条文案都在），且不写任何 Redis 键")
    void quantityGate() {
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);
        for (Integer q : new Integer[]{null, 0, 2}) {
            SeckillGrabResult r = tradeService.grab(MEMBER_A, SECKILL_GOODS_ID, q,
                    990_401L, 0, "it-" + UUID.randomUUID());
            assertThat(r.getStatus()).isEqualTo("FAILED");
            assertThat(r.getErrorCode()).isEqualTo(-5);
            assertThat(r.getMessage()).contains("购买数量非法").contains("限购 " + FLASH_LIMIT + " 件");
        }
        assertThat(redisTemplate.hasKey(stockKey)).isFalse();
    }

    @Test
    @DisplayName("幂等键门禁：null/空白/超 64 字符三种形态都被拒（长度是列宽，不是风格问题）")
    void idempotencyKeyGate() {
        for (String bad : new String[]{null, "   ", "x".repeat(65)}) {
            SeckillGrabResult r = tradeService.grab(MEMBER_A, SECKILL_GOODS_ID, 1, 990_401L, 0, bad);
            assertThat(r.getStatus()).isEqualTo("FAILED");
            assertThat(r.getMessage()).isEqualTo("缺少幂等键");
        }
    }

    @Test
    @DisplayName("会员态门禁：memberId 为 null 与「会员不存在」是两条不同分支（后者必须查库，不能一并当成未登录）")
    void memberGate() {
        SeckillGrabResult anon = tradeService.grab(null, SECKILL_GOODS_ID, 1, 990_401L, 0, "it-" + UUID.randomUUID());
        assertThat(anon.getMessage()).isEqualTo("请先登录后再参与本场秒杀");
        SeckillGrabResult ghost = tradeService.grab(999_999L, SECKILL_GOODS_ID, 1, 990_401L, 0, "it-" + UUID.randomUUID());
        assertThat(ghost.getMessage()).isEqualTo("会员不存在");
    }

    @Test
    @DisplayName("限购回显：已有购买记录即 LIMITED/-3 并回显原单；🔴 记录被标记取消后重抢仍是 -3（T-19 的服务侧现状）")
    void purchaseRecordBlocksRebuyEvenWhenCancelled() throws Exception {
        for (int cancelled : new int[]{0, 1}) {
            exec("DELETE FROM oms_seckill_purchase WHERE session_id = " + SESSION_ID);
            exec("INSERT INTO oms_seckill_purchase (member_id, session_id, product_id, product_sku_id,"
                    + " order_id, order_sn, quantity, idempotency_key, cancelled, create_time)"
                    + " VALUES (" + MEMBER_A + ", " + SESSION_ID + ", " + PRODUCT_ID + ", " + SKU_ID + ","
                    + " 99050" + cancelled + ", 'IT-SN-000" + cancelled + "', 1, 'it-key-" + cancelled + "',"
                    + " " + cancelled + ", NOW())");
            SeckillGrabResult r = tradeService.grab(MEMBER_A, SECKILL_GOODS_ID, 1, 990_401L, 0,
                    "it-fresh-" + UUID.randomUUID());
            assertThat(r.getStatus()).as("cancelled=" + cancelled).isEqualTo("LIMITED");
            assertThat(r.getErrorCode()).as("cancelled=" + cancelled).isEqualTo(-3);
            assertThat(r.getMessage()).isEqualTo("本场已参与过");
            assertThat(r.getOrderId()).isEqualTo(990500L + cancelled);
            assertThat(r.getOrderSn()).isEqualTo("IT-SN-000" + cancelled);
        }
    }

    @Test
    @DisplayName("窗口门禁：开场前的单被 NOT_STARTED(-4)、结束后的被 ENDED(-4)，都走 statusAt 同一处判定")
    void windowGate() throws Exception {
        exec("UPDATE sms_flash_promotion_session SET start_time = '23:50:00', end_time = '23:59:59' WHERE id = " + SESSION_ID);
        SeckillGrabResult future = tradeService.grab(MEMBER_A, SECKILL_GOODS_ID, 1, 990_401L, 0, "it-" + UUID.randomUUID());
        assertThat(future.getStatus()).isEqualTo("NOT_STARTED");
        assertThat(future.getErrorCode()).isEqualTo(-4);
        assertThat(future.getMessage()).isEqualTo("本场尚未开始");

        exec("UPDATE sms_flash_promotion_session SET start_time = '00:00:00', end_time = '00:00:01' WHERE id = " + SESSION_ID);
        SeckillGrabResult past = tradeService.grab(MEMBER_A, SECKILL_GOODS_ID, 1, 990_401L, 0, "it-" + UUID.randomUUID());
        assertThat(past.getStatus()).isEqualTo("ENDED");
        assertThat(past.getErrorCode()).isEqualTo(-4);
        assertThat(past.getMessage()).isEqualTo("本场秒杀已结束");
    }

    /**
     * 跨零点场次（22:00~02:00）两边都要在进行中：当晚 23:30 是 B3 修的那半，**次日 01:30 是 T-45 修的那半**。
     * 🔴 本条断言在 03:3x 由「钉住缺陷现状（{@code NOT_STARTED}）」**翻成验收** —— 修法在
     * {@code SeckillWindow.startAt}：跨零点场次若 {@code now} 的时分落在 {@code [00:00, end]} 内，开场时刻回退一天。
     * 同一个判定的纯函数版已进 JVM 单测（{@code SeckillContractTest.crossMidnightTailStaysInProgress}），不依赖容器。
     */
    @Test
    @DisplayName("跨零点场次：当晚 23:30 与次日 01:30 都在进行中（B3 + T-45 两边的回归闸门）")
    void windowAcrossMidnight() throws Exception {
        exec("UPDATE sms_flash_promotion_session SET start_time = '22:00:00', end_time = '02:00:00' WHERE id = " + SESSION_ID);
        var window = sessionService.window(SESSION_ID);
        assertThat(window).isNotNull();

        java.util.Calendar sameNight = java.util.Calendar.getInstance();
        sameNight.set(java.util.Calendar.HOUR_OF_DAY, 23);
        sameNight.set(java.util.Calendar.MINUTE, 30);
        sameNight.set(java.util.Calendar.SECOND, 0);
        assertThat(sessionService.sessionStatus(window, sameNight.getTime(), false))
                .as("当晚 23:30 必须在进行中（B3 的 ENDED→IN_PROGRESS 修正）")
                .isEqualTo("IN_PROGRESS");
        assertThat(window.statusAt(sameNight.getTime())).isEqualTo("IN_PROGRESS");

        java.util.Calendar nextMorning = java.util.Calendar.getInstance();
        nextMorning.set(java.util.Calendar.HOUR_OF_DAY, 1);
        nextMorning.set(java.util.Calendar.MINUTE, 30);
        nextMorning.set(java.util.Calendar.SECOND, 0);
        assertThat(sessionService.sessionStatus(window, nextMorning.getTime(), false))
                .as("次日 01:30 属于前一天开的那一场 ⇒ 进行中（T-45 已修，修之前这里拿到 NOT_STARTED）")
                .isEqualTo("IN_PROGRESS");
        assertThat(window.inWindow(nextMorning.getTime())).isTrue();
        assertThat(window.secondsToEnd(nextMorning.getTime())).isBetween(1L, 3600L);
    }


    @Test
    @DisplayName("预热是幂等的：ensureStock 连调三次，Redis 余量始终是场次量，且 TTL 不会退化成秒级")
    void preheatReentrant() {
        var goods = sessionService.goods(SECKILL_GOODS_ID);
        var window = sessionService.window(SESSION_ID);
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);
        redisTemplate.delete(stockKey);
        for (int i = 0; i < 3; i++) {
            assertThat(sessionService.ensureStock(goods, window)).isEqualTo(FLASH_COUNT);
        }
        assertThat(sessionService.readStock(stockKey)).isEqualTo(FLASH_COUNT);
        Long ttl = redisTemplate.getExpire(stockKey, TimeUnit.SECONDS);
        assertThat(ttl).isNotNull().isGreaterThan(Duration.ofMinutes(1).getSeconds());
    }
}
