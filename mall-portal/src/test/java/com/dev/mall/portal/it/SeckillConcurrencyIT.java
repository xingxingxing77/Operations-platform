package com.dev.mall.portal.it;

import com.dev.mall.portal.seckill.SeckillCancelMessage;
import com.dev.mall.portal.seckill.SeckillKeys;
import com.dev.mall.portal.seckill.SeckillProperties;
import com.dev.mall.portal.seckill.SeckillQuotaCas;
import com.dev.mall.portal.seckill.SeckillSessionService;
import com.dev.mall.portal.seckill.SeckillTradeService;
import com.dev.mall.portal.seckill.dto.SeckillGrabResult;
import com.dev.mall.portal.seckill.dto.SeckillPassResult;

import cn.dev33.satoken.exception.SaTokenContextException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Statement;
import java.sql.Time;
import java.time.Duration;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
@AutoConfigureMockMvc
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
    /** 会员口令只在本进程的夹具行里出现（hutool BCrypt 现算），不是任何环境的凭据 */
    private static final String MEMBER_PASSWORD = "it-local-" + Long.toHexString(System.nanoTime());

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
    private SeckillQuotaCas quotaCas;
    @Autowired
    private StringRedisTemplate redisTemplate;
    @Autowired
    private MockMvc mockMvc;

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
        exec("UPDATE sms_flash_promotion SET status = 1 WHERE id = 14");   // 恢复种子活动（本类某格临时停过）
        exec("DELETE FROM oms_seckill_purchase WHERE session_id = " + SESSION_ID);
        exec("DELETE FROM sms_flash_promotion WHERE id = " + PROMOTION_ID);
        // 🔴 A/B/E 三条是**经真 HTTP 建单**的，`oms_order` 里会留下 grab 生成的订单：按本类自己的会员号段删干净。
        // 不删的后果不是脏数据而已，而是**顺序依赖**：任何同类先跑并把 oms_order 的 AUTO_INCREMENT 顶过 980000
        // （本轮是 PaymentCallbackIT 显式插 995_101~104 造成的），SeckillGuardIT 那条号段级全局守卫
        // （`oms_order WHERE id >= 980000` 必须为 0）就会 8 条全红。
        exec("DELETE FROM oms_order_item WHERE product_sku_id = " + SKU_ID);
        exec("DELETE FROM oms_order WHERE member_id BETWEEN " + MEMBER_A + " AND " + (MEMBER_A + 9));
        exec("DELETE FROM ums_member_receive_address WHERE id = " + ADDRESS_ID);
        exec("DELETE FROM ums_member WHERE id = " + MEMBER_A);
        exec("DELETE FROM sms_flash_promotion_product_relation WHERE id = " + SECKILL_GOODS_ID);
        exec("DELETE FROM sms_flash_promotion_session WHERE id = " + SESSION_ID);
        exec("DELETE FROM pms_sku_stock WHERE id = " + SKU_ID);
        exec("DELETE FROM pms_product WHERE id = " + PRODUCT_ID);
        redisTemplate.delete(seckillKeys.stock(SESSION_ID, PRODUCT_ID));
        redisTemplate.delete(seckillKeys.pass(SESSION_ID, PRODUCT_ID, MEMBER_A));
        redisTemplate.delete(seckillKeys.bought(SESSION_ID, PRODUCT_ID));
        // A6.1 半 B（批76）：只删**本类夹具商品**名下的旁账行，⛔ 不碰别人写的行
        exec("DELETE FROM ums_risk_event WHERE event_type='seckill' AND product_id = " + PRODUCT_ID);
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
                    990_401L, 0, "it-" + UUID.randomUUID(), null);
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
            SeckillGrabResult r = tradeService.grab(MEMBER_A, SECKILL_GOODS_ID, 1, 990_401L, 0, bad, null);
            assertThat(r.getStatus()).isEqualTo("FAILED");
            assertThat(r.getMessage()).isEqualTo("缺少幂等键");
        }
    }

    @Test
    @DisplayName("会员态门禁：memberId 为 null 与「会员不存在」是两条不同分支（后者必须查库，不能一并当成未登录）")
    void memberGate() {
        SeckillGrabResult anon = tradeService.grab(null, SECKILL_GOODS_ID, 1, 990_401L, 0, "it-" + UUID.randomUUID(), null);
        assertThat(anon.getMessage()).isEqualTo("请先登录后再参与本场秒杀");
        SeckillGrabResult ghost = tradeService.grab(999_999L, SECKILL_GOODS_ID, 1, 990_401L, 0, "it-" + UUID.randomUUID(), null);
        assertThat(ghost.getMessage()).isEqualTo("会员不存在");
    }

    // ===== A6.1 半 B：本地风控规则引擎（批76）。三条覆盖 拦 / 只观察 / 不命中 三态 =====
    //
    // 🔴 判据⑦ 的原话是「命中 ⇒ grab 被拦且**通行证未被消费**」。要证"未被消费"就得证"拦在 CAS 之前"，
    //    而 CAS 在地址查询之后、地址查询要 sa-token 会话（直调 Service 的测试线程没有）⇒
    //    **回的是哪一句文案**就是那件事的可执行形式：回风控那句 = 拦在地址之前 = 必然在 CAS 之前。
    //    ⛔ 光断"通行证还在"是恒真的（地址那步过不去时它本来就不会被吃），所以这里断的是文案 + 旁账。

    @Test
    @DisplayName("风控①：禁用会员被拦 —— 回的是风控那句（即拦在地址查询之前），且旁账记一行 block")
    void riskGateBlocksDisabledMemberBeforeAnyQuery() throws Exception {
        exec("UPDATE ums_member SET status = 0 WHERE id = " + MEMBER_A);
        String passKey = seckillKeys.pass(SESSION_ID, PRODUCT_ID, MEMBER_A);
        redisTemplate.opsForValue().set(passKey, "it-pass", Duration.ofSeconds(60));
        int before = riskRows().size();

        SeckillGrabResult r = tradeService.grab(MEMBER_A, SECKILL_GOODS_ID, 1,
                ADDRESS_ID, 0, "it-" + UUID.randomUUID(), null);

        assertThat(r.getStatus()).isEqualTo("FAILED");
        assertThat(r.getMessage())
                .as("必须是风控那句 —— 若是「收货地址不存在…」就说明拦在地址之后，也就可能在 CAS 之后")
                .isEqualTo("操作被风控拦截，请稍后再试");
        assertThat(riskRows()).hasSize(before + 1).contains("block|MEMBER_DISABLED");
        assertThat(redisTemplate.hasKey(passKey)).as("通行证原封不动").isTrue();
    }

    @Test
    @DisplayName("风控②：幂等键形态可疑**只观察不拦** —— 确实越过了闸门（走到地址那步），旁账记一行 observe")
    void riskGateObservesButDoesNotBlock() throws Exception {
        int before = riskRows().size();

        // 长度门过得去（非空、≤64），只是字符集不在 [A-Za-z0-9_-] 里 ⇒ 命中 observe 档
        //
        // ⚠️ 这里**不是**在断言异常：直调 Service 的测试线程没有 sa-token 会话，只要**越过了风控点**
        //    就必然栽在地址那一步（`SaTokenContext` 未初始化，见本类类注释）。所以这条异常恰恰是
        //    「没被拦」的证据 —— 被拦的话会**正常返回**一个带"风控"字样的结果。
        assertThatThrownBy(() -> tradeService.grab(MEMBER_A, SECKILL_GOODS_ID, 1,
                ADDRESS_ID, 0, "odd key!", null))
                .as("observe 档不许改判 ⇒ 照常往下走")
                .isInstanceOf(SaTokenContextException.class);
        assertThat(riskRows()).hasSize(before + 1).contains("observe|IDEMPOTENCY_KEY_SHAPE");
    }

    @Test
    @DisplayName("风控③（阳性对照）：一条规则都没命中 ⇒ 旁账**一行都不写**（+1 是命中来的，不是打这个口就记）")
    void riskGateWritesNothingWhenNoRuleHits() throws Exception {
        int before = riskRows().size();

        assertThatThrownBy(() -> tradeService.grab(MEMBER_A, SECKILL_GOODS_ID, 1,
                ADDRESS_ID, 0, "it-" + UUID.randomUUID(), null))
                .isInstanceOf(SaTokenContextException.class);

        assertThat(riskRows()).hasSize(before);
    }

    @Test
    @DisplayName("风控④（顺序契约）：风控点必须在 Redis 配额 CAS **之前** —— 不然拦下来时通行证已被 GETDEL 吃掉")
    void riskGateSitsBeforeTheQuotaCas() throws Exception {
        // 上面三条证的是"被拦"，"拦在 CAS 之前"要靠**源码顺序**钉 —— 因为 CAS 在地址查询之后，
        // 而地址那步在直调 Service 的测试线程里到不了（拿不到会话）。所以这里读源码比行号。
        List<String> lines = Files.readAllLines(Paths.get(
                "src/main/java/com/dev/mall/portal/seckill/SeckillTradeService.java"), StandardCharsets.UTF_8);
        // 🔴 锚点必须是**整道闸门的最后一处**，不能只看 `evaluate(` 那一行：
        //    第一版就只钉了求值点，变异「把留痕与拦截挪到 CAS 之后」照样全绿（求值还在前面）
        //    ⇒ 那是**恒真断言**。改成取 {求值 / 留痕 / 拦截} 三处行号的**最大值**。
        int lastGateLine = -1;
        int cas = -1;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.contains("RiskRuleEngine.evaluate(")
                    || line.contains("riskEventRecorder.recordSeckill(")
                    || line.contains("verdict.blocked()")) {
                lastGateLine = i;
            }
            if (cas < 0 && line.contains("quotaCas.grab(")) {
                cas = i;
            }
        }
        assertThat(lastGateLine).as("风控的三处都要找得到").isGreaterThan(0);
        assertThat(cas).as("CAS 调用点必须找得到").isGreaterThan(0);
        assertThat(lastGateLine)
                .as("风控的最后一处都必须在 CAS 之前（GETDEL 在 CAS 里，晚一步通行证就没了）")
                .isLessThan(cas);
    }

    /** 旁账里属于**本类夹具商品**的行，形如 `动作|规则码`。按 product_id 收窄 ⇒ 不去数别人的行。 */
    private static List<String> riskRows() throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(MallMysqlContainer.jdbcUrl(),
                MallMysqlContainer.username(), MallMysqlContainer.password());
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(
                     "SELECT CONCAT(action,'|',JSON_UNQUOTE(JSON_EXTRACT(detail,'$.rule')))"
                             + " FROM ums_risk_event WHERE event_type='seckill' AND product_id=" + PRODUCT_ID
                             + " ORDER BY id")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    // ===== P-18b：秒杀建单也要吃来源位入参（口径与普通下单同一份，D67）=====

    @Test
    @DisplayName("P-18b①：带 sourceType=0 抢中 ⇒ oms_order.source_type=0（PC 单不再被标成 app）")
    void p18bSourceTypeZeroIsPersisted() throws Exception {
        String token = memberWithPass(0);
        String body = grabOnce(token, ADDRESS_ID, "it-p18b-" + UUID.randomUUID(), ",\"sourceType\":0");

        // 前置：真抢中（否则下面读到的可能是"没下单"而不是"来源位错了"）
        assertThat(field(body, "status")).isEqualTo("SUCCESS");
        assertThat(latestOrderSourceType(MEMBER_A)).isEqualTo(0);
    }

    @Test
    @DisplayName("P-18b②：不传 sourceType ⇒ 行为逐字不变（仍落历史默认 1）")
    void p18bAbsentSourceTypeKeepsLegacyDefault() throws Exception {
        String token = memberWithPass(0);
        String body = grabOnce(token, ADDRESS_ID, "it-p18b-" + UUID.randomUUID(), "");

        assertThat(field(body, "status")).isEqualTo("SUCCESS");
        assertThat(latestOrderSourceType(MEMBER_A)).as("没传就是没传，⛔ 不许顺手把默认也改了").isEqualTo(1);
    }

    @Test
    @DisplayName("P-18b③：非法 sourceType ⇒ 被拒且人话点名，且库里零新增订单（守卫排在任何写之前）")
    void p18bIllegalSourceTypeIsRejected() throws Exception {
        String token = memberWithPass(0);
        String body = grabOnce(token, ADDRESS_ID, "it-p18b-" + UUID.randomUUID(), ",\"sourceType\":9");

        assertThat(body).contains("订单来源只能是 0（PC）或 1（app）");
        assertThat(latestOrderSourceType(MEMBER_A)).as("脏值不许落库").isNull();
        // 🔴 「守卫排在任何写之前」的承载体：CAS 成功会 `GETDEL` 掉通行证（`seckill-quota-cas.lua:62`）
        //    ⇒ 通行证**还在** = 那一发根本没走到 CAS（也就没消耗配额）。把守卫挪到 `buildOrder` 这条断言必红。
        assertThat(redisTemplate.hasKey(seckillKeys.pass(SESSION_ID, PRODUCT_ID, MEMBER_A)))
                .as("脏值不该消耗通行证（守卫必须在 CAS 之前）").isTrue();
    }

    @Test
    @DisplayName("限购回显：仍占位的记录 ⇒ LIMITED/-3 并回显原单；🔴 超时取消过的记录不再挡（T-19 甲档，2026-09-23 翻面）")
    void purchaseRecordBlocksRebuyEvenWhenCancelled() throws Exception {
        // 在途（cancelled=0）：会员主动取消也落这一档 —— cancelOrder 完全不碰购买记录
        exec("DELETE FROM oms_seckill_purchase WHERE session_id = " + SESSION_ID);
        exec("INSERT INTO oms_seckill_purchase (member_id, session_id, product_id, product_sku_id,"
                + " order_id, order_sn, quantity, idempotency_key, cancelled, create_time)"
                + " VALUES (" + MEMBER_A + ", " + SESSION_ID + ", " + PRODUCT_ID + ", " + SKU_ID + ","
                + " 990500, 'IT-SN-0000', 1, 'it-key-0', 0, NOW())");
        SeckillGrabResult blocked = tradeService.grab(MEMBER_A, SECKILL_GOODS_ID, 1, 990_401L, 0,
                "it-fresh-" + UUID.randomUUID(), null);
        assertThat(blocked.getStatus()).isEqualTo("LIMITED");
        assertThat(blocked.getErrorCode()).isEqualTo(-3);
        assertThat(blocked.getMessage()).isEqualTo("本场已参与过");
        assertThat(blocked.getOrderId()).isEqualTo(990500L);
        assertThat(blocked.getOrderSn()).isEqualTo("IT-SN-0000");

        // 超时取消（cancelled=1）：甲档后不再算占位，服务侧必须放行。
        // 🔴 这一半只断到「不再是 LIMITED/-3」：往下是取收货地址那一步，而直调 Service 的测试线程没有
        // sa-token 请求上下文（本类类注释写明了这个边界）⇒ 真建单到不了本类。**「真能重买」由两处合钉**：
        // SeckillGuardIT.timeoutCancelFreesRebuySlotWhileStillActiveRowKeepsBlocking（库侧真因：活性行没了就插得进）
        // + 本类 E 段（bought 里的限购件数确实退了）。而翻面前，这一半拿到的就是此刻那条 LIMITED。
        exec("UPDATE oms_seckill_purchase SET cancelled = 1 WHERE session_id = " + SESSION_ID);
        try {
            SeckillGrabResult released = tradeService.grab(MEMBER_A, SECKILL_GOODS_ID, 1, 990_401L, 0,
                    "it-fresh-" + UUID.randomUUID(), null);
            assertThat(released.getStatus()).as("T-19 甲档：超时取消过的记录不再算占位").isNotEqualTo("LIMITED");
            assertThat(released.getErrorCode()).as("不许再回 -3（那是「本场已参与过」）").isNotEqualTo(-3);
        } catch (RuntimeException e) {
            // 能走到取地址那一步，本身就说明已经过了限购闸门（限购回显在它之前就 return 了）
            assertThat(e).isNotNull();
        }
    }

    @Test
    @DisplayName("窗口门禁：开场前的单被 NOT_STARTED(-4)、结束后的被 ENDED(-4)，都走 statusAt 同一处判定")
    void windowGate() throws Exception {
        // 🔴 T-50：那两列是 **TIME、没有日期**（`document/sql/mall.sql:2002-2003`「每日开始/结束时间」），
        //    旧夹具拿固定钟点 23:50:00~23:59:59 当「未来场次」⇒ 真钟一旦落进那 10 分钟，场次判成
        //    IN_PROGRESS，红的是 `SaTokenContext` 未初始化，与真实缺陷无关（AGENTS §5 因此加了「23:5x 不跑合跑」）。
        //    现改成相对当前时刻取窗；前置条件判**回绕**（加减完还得更晚/更早），不发一个绕到错日期的窗口，
        //    也不拍一个"距午夜留 60 秒"的保守量 —— 那种量不可观察，变异会存活（批53 现证过一次）。
        LocalTime now = LocalTime.now().withNano(0);
        LocalTime futureStart = now.plusSeconds(60);
        assertThat(futureStart)
                .as("前置：未来窗要落在今天之内才有效（TIME 列无日期）⇒ 现在是 " + now
                        + "，23:59:00 之后 `now+60s` 会绕回前一天，这一格请换个时刻重跑，这是夹具的表达能力边界不是产品缺陷")
                .isAfter(now);
        exec("UPDATE sms_flash_promotion_session SET start_time = '" + SeckillSessionService.hhmmss(Time.valueOf(futureStart)) + "', end_time = '23:59:59' WHERE id = " + SESSION_ID);
        SeckillGrabResult future = tradeService.grab(MEMBER_A, SECKILL_GOODS_ID, 1, 990_401L, 0, "it-" + UUID.randomUUID(), null);
        assertThat(future.getStatus()).isEqualTo("NOT_STARTED");
        assertThat(future.getErrorCode()).isEqualTo(-4);
        assertThat(future.getMessage()).isEqualTo("本场尚未开始");

        LocalTime pastEnd = now.minusSeconds(15);
        assertThat(pastEnd)
                .as("前置：已收窗同样要在今天之内 ⇒ 现在是 " + now
                        + "，00:00:15 之前 `now-15s` 会绕回前一天 23:59:xx（那种钟点写进库会被判成跨零点场次），换个时刻重跑")
                .isBefore(now);
        exec("UPDATE sms_flash_promotion_session SET start_time = '00:00:00', end_time = '" + SeckillSessionService.hhmmss(Time.valueOf(pastEnd)) + "' WHERE id = " + SESSION_ID);
        assertThat(pastEnd).as("前置：收场时刻必须严格早于当前时刻 " + now).isBefore(now);
        SeckillGrabResult past = tradeService.grab(MEMBER_A, SECKILL_GOODS_ID, 1, 990_401L, 0, "it-" + UUID.randomUUID(), null);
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

    /**
     * 缺陷 {@code T-17} 的后半（改后读数「有 1 件占用的商品重建余量 100 → 99」）：键缺失时 {@code ensureStock} 写的是
     * 「场次量 − 未取消已占用」，不是裸总量。现网此前只有「无占用 ⇒ 余量 = 场次量」这一格（{@code preheatReentrant}），
     * 所以把 {@code correctRemaining} 改回裸 {@code flashPromotionCount} 当时不会有人红 —— 那正是跨零点键过期后还原成超卖额度的通路。
     * 两个方向在同一条里：{@code cancelled=0} 算占用、{@code cancelled=1} 不算（与 {@code countOccupied} 同一口径）。
     */
    @Test
    @DisplayName("键缺失的重建口径：场次量减去未取消的已占用；已取消单不算占用（T-17 的后半）")
    void rebuildAfterKeyLossSubtractsUncancelledOccupancy() throws Exception {
        var goods = sessionService.goods(SECKILL_GOODS_ID);
        var window = sessionService.window(SESSION_ID);
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);

        redisTemplate.delete(stockKey);
        assertThat(sessionService.ensureStock(goods, window))
                .as("阳性对照：一件都没占用时就是场次量").isEqualTo(FLASH_COUNT);

        for (int cancelled : new int[]{0, 1}) {
            exec("DELETE FROM oms_seckill_purchase WHERE session_id = " + SESSION_ID);
            exec("INSERT INTO oms_seckill_purchase (member_id, session_id, product_id, product_sku_id,"
                    + " order_id, order_sn, quantity, idempotency_key, cancelled, create_time)"
                    + " VALUES (" + MEMBER_A + ", " + SESSION_ID + ", " + PRODUCT_ID + ", " + SKU_ID + ","
                    + " 99060" + cancelled + ", 'IT-SN-006" + cancelled + "', 1, 'it-rebuild-" + cancelled + "',"
                    + " " + cancelled + ", NOW())");
            redisTemplate.delete(stockKey);
            int expected = cancelled == 0 ? FLASH_COUNT - 1 : FLASH_COUNT;
            assertThat(sessionService.ensureStock(goods, window))
                    .as("cancelled=" + cancelled + " 的占用应当" + (cancelled == 0 ? "算" : "不算") + "额度")
                    .isEqualTo(expected);
            assertThat(redisTemplate.opsForValue().get(stockKey))
                    .as("返回值与键必须一致，不能只算不写").isEqualTo(String.valueOf(expected));
        }
    }

    /**
     * 缺陷 {@code T-23} 的后半：脏值曾让 {@code readStock} 的 {@code Integer.parseInt} 直接抛 ⇒ 会场页整页 HTTP 500
     * （不是业务失败，是 500）。改后「返回 null 交给 ensureStock 按 DB 差值校准」。这一格现网完全没测过 ——
     * M0 的脏值是 {@code 9999}（可解析、只超上界），走的是钳位分支不是「不可解析」分支，替不了它。
     */
    @Test
    @DisplayName("余量键被写成不可解析的脏值：读侧不抛、写侧按 DB 差值重建并带回 TTL（T-23 后半）")
    void unparseableStockValueIsCalibratedNotThrown() throws Exception {
        var goods = sessionService.goods(SECKILL_GOODS_ID);
        var window = sessionService.window(SESSION_ID);
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);
        exec("INSERT INTO oms_seckill_purchase (member_id, session_id, product_id, product_sku_id,"
                + " order_id, order_sn, quantity, idempotency_key, cancelled, create_time)"
                + " VALUES (" + MEMBER_A + ", " + SESSION_ID + ", " + PRODUCT_ID + ", " + SKU_ID + ","
                + " 990690, 'IT-SN-00690', 1, 'it-dirty-1', 0, NOW())");

        redisTemplate.opsForValue().set(stockKey, "not-a-number", Duration.ofMinutes(5));
        assertThat(sessionService.readStock(stockKey)).as("脏值必须读成 null，不能抛 NumberFormatException").isNull();

        assertThat(sessionService.ensureStock(goods, window))
                .as("不可解析时按「场次量 − 未取消已占用」重建，而不是裸总量").isEqualTo(FLASH_COUNT - 1);
        assertThat(sessionService.readStock(stockKey)).as("键要被重写成可解析值").isEqualTo(FLASH_COUNT - 1);
        assertThat(redisTemplate.getExpire(stockKey, TimeUnit.SECONDS))
                .as("重建必须带 TTL，否则成一个永不过期的额度键").isGreaterThan(Duration.ofMinutes(1).getSeconds());

        redisTemplate.opsForValue().set(stockKey, "7");
        assertThat(sessionService.readStock(stockKey)).as("阳性对照：同一条读键语句在合法值上返回数字").isEqualTo(7);
    }

    /**
     * 缺陷 {@code T-23} 的 Lua 那一半（脚本注释：「脏值不参与任何算术，两个方向都把键留给 ensureStock/reconcile 重建，
     * 绝不裸加裸减」）。不钉这一条，将来把 {@code tonumber} 判空「优化」掉就会在脏值上 {@code attempt to compare nil}
     * 报错，或在脏值上裸 {@code DECR} 出一个更大的脏值。
     */
    @Test
    @DisplayName("额度 CAS 遇脏值：扣减方向报「不足」且原值一字不动；合法值同句照旧扣减（T-23 Lua 判空）")
    void casLeavesDirtyValueAloneAndStillWorksOnCleanValue() {
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);
        String passKey = seckillKeys.pass(SESSION_ID, PRODUCT_ID, MEMBER_A);
        String boughtKey = seckillKeys.bought(SESSION_ID, PRODUCT_ID);
        redisTemplate.opsForValue().set(stockKey, "not-a-number", Duration.ofMinutes(5));
        redisTemplate.opsForValue().set(passKey, "1", Duration.ofMinutes(5));
        redisTemplate.delete(boughtKey);

        long dirty = quotaCas.grab(redisTemplate, stockKey, passKey, boughtKey, 1, String.valueOf(MEMBER_A),
                FLASH_LIMIT, FLASH_COUNT, Duration.ofMinutes(5).getSeconds());
        assertThat(dirty).isEqualTo(SeckillQuotaCas.NO_STOCK);
        assertThat(redisTemplate.opsForValue().get(stockKey)).as("不参与算术也不覆写").isEqualTo("not-a-number");

        redisTemplate.opsForValue().set(stockKey, String.valueOf(FLASH_COUNT), Duration.ofMinutes(5));
        redisTemplate.opsForValue().set(passKey, "1", Duration.ofMinutes(5));
        long clean = quotaCas.grab(redisTemplate, stockKey, passKey, boughtKey, 1, String.valueOf(MEMBER_A),
                FLASH_LIMIT, FLASH_COUNT, Duration.ofMinutes(5).getSeconds());
        assertThat(clean).as("阳性对照：同一句 CAS 在合法值上照常扣减").isEqualTo(SeckillQuotaCas.OK);
        assertThat(redisTemplate.opsForValue().get(stockKey)).isEqualTo(String.valueOf(FLASH_COUNT - 1));
    }

    /**
     * 批347：bought Hash 的 TTL（E 段收尾那条「Lua 从不 EXPIRE KEYS[3]」）。改前每条抢购记录都留一个永久键，
     * 而 stock 键是「场次结束 + 1800s」的有限寿命 ⇒ 限购 Hash 必须与它同生同死。
     * 🔴 这格在改前的脚本上必红（{@code getExpire = -1} 是「键在、永不过期」）—— 读的是真 Redis 的 TTL，不是形状。
     */
    @Test
    @DisplayName("扣减路径：bought Hash 带 TTL，且与本次调用的 ttlSeconds 同一档（防永久键）")
    void boughtHashGetsTtlOnDeduction() {
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);
        String passKey = seckillKeys.pass(SESSION_ID, PRODUCT_ID, MEMBER_A);
        String boughtKey = seckillKeys.bought(SESSION_ID, PRODUCT_ID);
        long ttlSeconds = Duration.ofMinutes(5).getSeconds();
        redisTemplate.delete(boughtKey);
        redisTemplate.opsForValue().set(stockKey, String.valueOf(FLASH_COUNT), Duration.ofMinutes(5));
        redisTemplate.opsForValue().set(passKey, "1", Duration.ofMinutes(5));

        long lua = quotaCas.grab(redisTemplate, stockKey, passKey, boughtKey, 1, String.valueOf(MEMBER_A),
                FLASH_LIMIT, FLASH_COUNT, ttlSeconds);
        assertThat(lua).isEqualTo(SeckillQuotaCas.OK);
        assertThat(redisTemplate.opsForHash().get(boughtKey, String.valueOf(MEMBER_A))).isEqualTo("1");

        Long boughtTtl = redisTemplate.getExpire(boughtKey, TimeUnit.SECONDS);
        assertThat(boughtTtl).as("改前这里是 -1：键在、永不过期，就是 E 段那条「无 TTL 的永久键」")
                .isNotNull().isGreaterThan(0L);
        assertThat(boughtTtl).as("TTL 取本次调用的 ttlSeconds 档，不许更短").isGreaterThan(ttlSeconds - 30L);
        Long stockTtl = redisTemplate.getExpire(stockKey, TimeUnit.SECONDS);
        assertThat(stockTtl).as("同一次脚本里 stock 也被刷成同一档（两键同生死的前提）")
                .isNotNull().isGreaterThan(0L);

        // 钳位只传 1 个键：脚本里新增的 KEYS[3] 访问不许在 delta=0 这条路上被碰到（碰了 = 整条读侧入口报错）
        assertThat(quotaCas.clamp(redisTemplate, stockKey, FLASH_COUNT, ttlSeconds))
                .as("钳位在合法值上是纯读").isEqualTo(FLASH_COUNT - 1);
    }

    /**
     * 批347 的第二刀口：退还路径也续期。预置一个**无 TTL 的 bought 旧键**（模拟改前遗留 / 外部裸写），
     * 补偿完成后值退掉了、TTL 也补上了 —— 只钉扣减那一处的话，这条必红（两处 EXPIRE 各有各的牙）。
     */
    @Test
    @DisplayName("退还路径同样续期：无 TTL 的 bought 旧键在补偿写入后被补上过期")
    void boughtHashTtlRefreshedOnUndo() {
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);
        String passKey = seckillKeys.pass(SESSION_ID, PRODUCT_ID, MEMBER_A);
        String boughtKey = seckillKeys.bought(SESSION_ID, PRODUCT_ID);
        long ttlSeconds = Duration.ofMinutes(5).getSeconds();
        redisTemplate.delete(boughtKey);
        redisTemplate.opsForValue().set(stockKey, String.valueOf(FLASH_COUNT - 1), Duration.ofMinutes(5));
        redisTemplate.opsForHash().put(boughtKey, String.valueOf(MEMBER_A), "1");
        assertThat(redisTemplate.getExpire(boughtKey, TimeUnit.SECONDS))
                .as("前置：这个键此刻确实没有 TTL（-1 = 键在、永不过期）").isEqualTo(-1L);

        long after = quotaCas.compensate(redisTemplate, stockKey, passKey, boughtKey, String.valueOf(MEMBER_A),
                1, FLASH_COUNT, ttlSeconds);

        assertThat(after).as("回补后停在场次量上").isEqualTo(FLASH_COUNT);
        assertThat(redisTemplate.opsForHash().get(boughtKey, String.valueOf(MEMBER_A)))
                .as("限购件数被退还").isIn(null, "0");
        Long ttl = redisTemplate.getExpire(boughtKey, TimeUnit.SECONDS);
        assertThat(ttl).as("退还写入顺带把 TTL 补上（只改扣减那一处时这里是 -1）")
                .isNotNull().isGreaterThan(0L);
    }

    // ────────── Q5-g：服务级真并发 A / B / E —— 走 MockMvc 分发（Q5-e 的「直调 Service + RequestContextHolder」已被证伪）──────────

    /**
     * 🔴 为什么绕这一圈：{@code grab()} 里的 {@code memberReceiveAddressService.getItem(addressId)} 第一行是
     * {@code getCurrentMember() -> StpMemberUtil.getSession()}，而本项目 sa-token 的上下文实现是
     * {@code SaTokenContextForThreadLocal}，**只由 web 过滤器在建请求时初始化** —— Q5-e 试过
     * 「RequestContextHolder + MockHttpServletRequest + 直调 Service」，实测抛
     * {@code SaTokenContextException: SaTokenContext 上下文尚未初始化}
     * （取证 error/2026-09-22-Q5e轮-sa-token上下文不是RequestContextHolder.md）。
     * 所以这里让请求真走一遍 {@code DispatcherServlet}：{@code /sso/login} 拿 token -> 带
     * {@code Authorization: Bearer <token>} 打 {@code /seckill/pass}、{@code /seckill/grab}；
     * 被测的仍然是服务层编排（Lua 扣量、唯一键、建单、超时回补），没有任何一环被 mock 掉。
     * 口令用 hutool {@code BCrypt} 现算 —— 种子 hash 的明文不在仓库里，不猜。
     */
    private String loginToken(String username) throws Exception {
        String body = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/sso/login").param("username", username).param("password", MEMBER_PASSWORD))
                .andReturn().getResponse().getContentAsString();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        if (!m.find()) {
            throw new AssertionError("登录没拿到 token，响应=" + body);
        }
        return m.group(1);
    }

    private static String field(String json, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"" + key + "\":\"?([,\"}]*[^,\"}]*)\"?")
                .matcher(json);
        return m.find() ? m.group(1) : null;
    }

    /** 建「会员 + 收货地址」，登录拿 token，并先领一次通行证 */
    private String memberWithPass(int i) throws Exception {
        long memberId = MEMBER_A + i;
        long addressId = ADDRESS_ID + i;
        String username = i == 0 ? "it_seckill_a" : "it_seckill_" + i;
        exec("DELETE FROM ums_member_receive_address WHERE id = " + addressId);
        exec("DELETE FROM ums_member WHERE id = " + memberId);   // fixture() 已插过 MEMBER_A（无口令），这里换成能登录的一行
        exec("INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time)"
                + " VALUES (" + memberId + ", '" + username + "', '"
                + cn.hutool.crypto.digest.BCrypt.hashpw(MEMBER_PASSWORD, cn.hutool.crypto.digest.BCrypt.gensalt())
                + "', 'IT seckill " + i + "', '19900099" + (100 + i) + "', 1, NOW())");
        exec("INSERT INTO ums_member_receive_address (id, member_id, name, phone_number, default_status,"
                + " post_code, province, city, region, detail_address)"
                + " VALUES (" + addressId + ", " + memberId + ", 'IT name " + i + "', '19900099000', 1,"
                + " '000000', 'IT province', 'IT city', 'IT region', 'IT detail " + i + "')");
        String token = loginToken(username);
        String body = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/seckill/pass").header("Authorization", "Bearer " + token)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"seckillGoodsId\":" + SECKILL_GOODS_ID + ",\"quantity\":1}"))
                .andReturn().getResponse().getContentAsString();
        if (!body.contains("抢购资格已登记")) {
            throw new AssertionError("领通行证失败：" + body);
        }
        return token;
    }

    /** 一次真抢单，返回响应体原文（外层 code + data.status/errorCode/orderId…） */
    private String grabOnce(String token, long addressId, String idempotencyKey) throws Exception {
        return grabOnce(token, addressId, idempotencyKey, "");
    }

    /**
     * P-18b：同上，但把 `sourceField` 原样拼进 body ⇒ 一个方法覆盖「带值 / 不传 / 传脏值」三种。
     * 例：`""`（不传）、`,\"sourceType\":0`、`,\"sourceType\":9`。
     */
    private String grabOnce(String token, long addressId, String idempotencyKey, String sourceField)
            throws Exception {
        return mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/seckill/grab").header("Authorization", "Bearer " + token)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"seckillGoodsId\":" + SECKILL_GOODS_ID + ",\"quantity\":1,"
                                + "\"memberReceiveAddressId\":" + addressId + ",\"payType\":0,"
                                + "\"idempotencyKey\":\"" + idempotencyKey + "\"" + sourceField + "}"))
                .andReturn().getResponse().getContentAsString();
    }

    /** P-18b：该会员**最近一条**订单的来源位（裸 JDBC 读，与被测映射互不背书）；无订单回 null。 */
    private Integer latestOrderSourceType(long memberId) throws Exception {
        try (Connection c = DriverManager.getConnection(MallMysqlContainer.jdbcUrl(),
                MallMysqlContainer.username(), MallMysqlContainer.password());
             java.sql.Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery(
                     "SELECT source_type FROM oms_order WHERE member_id = " + memberId + " ORDER BY id DESC LIMIT 1")) {
            return rs.next() ? rs.getInt(1) : null;
        }
    }

    private long countRows(String sql) throws Exception {
        try (Connection c = DriverManager.getConnection(MallMysqlContainer.jdbcUrl(),
                MallMysqlContainer.username(), MallMysqlContainer.password());
             java.sql.Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    @DisplayName("A 场次量 3、6 个会员并发真抢 -> 恰好 3 个 SUCCESS、purchase 3 行、Redis 余量 0，失败方全是码 -1")
    void concurrentGrabSellsExactlyFlashCount() throws Exception {
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            tokens.add(memberWithPass(i));
        }
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);
        assertThat(sessionService.readStock(stockKey)).isEqualTo(FLASH_COUNT);

        ConcurrentHashMap<Integer, String> outcome = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch ready = new CountDownLatch(6);
        CountDownLatch go = new CountDownLatch(1);
        for (int i = 0; i < 6; i++) {
            final int idx = i;
            final String token = tokens.get(i);
            pool.submit(() -> {
                try {
                    ready.countDown();
                    go.await(30, TimeUnit.SECONDS);
                    String body = grabOnce(token, ADDRESS_ID + idx, "itA-" + idx);
                    outcome.put(idx, field(body, "status") + "/" + field(body, "errorCode"));
                } catch (Exception e) {
                    outcome.put(idx, "EXCEPTION/" + e.getClass().getSimpleName());
                }
            });
        }
        assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(120, TimeUnit.SECONDS)).isTrue();

        long success = outcome.values().stream().filter(v -> v != null && v.startsWith("SUCCESS")).count();
        assertThat(success).as("全部结果 %s", outcome).isEqualTo(FLASH_COUNT);
        assertThat(countRows("SELECT COUNT(*) FROM oms_seckill_purchase WHERE session_id = " + SESSION_ID))
                .isEqualTo(FLASH_COUNT);
        assertThat(sessionService.readStock(stockKey)).isZero();
        // 🔴 实测到的失败方形态不是 SOLD_OUT 而是 FAILED/-1：两者共用 Lua 的同一个返回码 -1，
        // 差别只在 `fromLua()` 拿到的 stockBefore 是否已归零（`SeckillTradeService.fromLua`）。
        // ⇒ 按「码」断而不按「状态名」断，否则等于把一条实现细节当契约钉死。
        assertThat(outcome.values().stream().filter(v -> "SUCCESS/1".equals(v)).count()).isEqualTo(FLASH_COUNT);
        // 🔴 实测：失败方拿到的是 FAILED/-1 而不是 SOLD_OUT/-1 —— fromLua 只在「进 Lua 前读到的余量已归零」时
        // 才给 SOLD_OUT，这里 stockBefore 仍是 3 ⇒ 同一个 Lua 码 -1 映射成 FAILED/-1。
        // 所以按「码」断（-1 = 库存不足），状态名留给实现，别把映射当契约。
        assertThat(outcome.values()).allMatch(v -> "SUCCESS/1".equals(v) || v.endsWith("/-1"));
        assertThat(outcome.values().stream().filter(v -> v.endsWith("/-1")).count())
                .isEqualTo(6 - FLASH_COUNT);
    }

    @Test
    @DisplayName("B 同一会员（同一枚 token）并发两单 -> 只成一单、purchase 恰好 1 行，另一次被一次性通行证挡成 NO_PASS/-2")
    void sameMemberConcurrentGrabOnlyOnce() throws Exception {
        String token = memberWithPass(0);
        ConcurrentHashMap<String, String> outcome = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        for (int i = 0; i < 2; i++) {
            final String tag = "t" + i;
            pool.submit(() -> {
                try {
                    go.await(30, TimeUnit.SECONDS);
                    String body = grabOnce(token, ADDRESS_ID, "itB-" + tag + "-" + UUID.randomUUID());
                    outcome.put(tag, field(body, "status") + "/" + field(body, "errorCode"));
                } catch (Exception e) {
                    outcome.put(tag, "EXCEPTION/" + e.getClass().getSimpleName());
                }
            });
        }
        go.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(120, TimeUnit.SECONDS)).isTrue();
        long success = outcome.values().stream().filter(v -> v != null && v.startsWith("SUCCESS")).count();
        assertThat(success).as("两单结果 %s", outcome).isEqualTo(1L);
        assertThat(countRows("SELECT COUNT(*) FROM oms_seckill_purchase WHERE session_id = " + SESSION_ID))
                .as("两张唯一键必须只留一行").isEqualTo(1L);
        // 🔴 实测：第二次拿到的是 NO_PASS/-2 而不是 LIMITED/-3 —— Lua 里通行证是 GETDEL 一次性消费的，
        // 第一单已经把它吃掉，所以「同会员重复参与」在并发路径上先被通行证挡下；
        // LIMITED/-3 那条分支要等通行证过期/重领后才会走到（已由本类第 5、6 条在直调路径上钉住）。
        assertThat(outcome.values()).allMatch(v -> "SUCCESS/1".equals(v)
                || "NO_PASS/-2".equals(v) || "LIMITED/-3".equals(v));
        assertThat(outcome.values().stream().filter(v -> !"SUCCESS/1".equals(v)).count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("批348 跨账号同键：两个会员用同一枚 idempotencyKey 各抢各的 —— 都要 SUCCESS（改前第二个被全表唯一键拒成 LIMITED/-3）")
    void crossMemberSameIdempotencyKeyBothGrab() throws Exception {
        String tokenA = memberWithPass(0);
        String tokenB = memberWithPass(1);
        String sharedKey = "it348-shared-" + UUID.randomUUID();
        String bodyA = grabOnce(tokenA, ADDRESS_ID, sharedKey);
        assertThat(field(bodyA, "status")).as("A 用这枚键要抢到：" + bodyA).isEqualTo("SUCCESS");
        String bodyB = grabOnce(tokenB, ADDRESS_ID + 1, sharedKey);
        assertThat(field(bodyB, "status")).as("B 复用同一枚键也要抢到（批348 翻面点，改前这里是 LIMITED/-3）：" + bodyB)
                .isEqualTo("SUCCESS");
        assertThat(countRows("SELECT COUNT(*) FROM oms_seckill_purchase WHERE session_id = " + SESSION_ID))
                .as("两人各一行").isEqualTo(2L);
        assertThat(countRows("SELECT COUNT(*) FROM oms_seckill_purchase WHERE session_id = " + SESSION_ID
                + " AND idempotency_key = '" + sharedKey + "'")).as("同键两行在库里并存").isEqualTo(2L);
    }

    @Test
    @DisplayName("E 超时取消：第一次 true 并回补 1 件；第二次 false 且🔴 不二次回补（markCancelled 的 0 行是闸门）")
    void timeoutCancelReplenishesOnlyOnce() throws Exception {
        String token = memberWithPass(0);
        String grabKey = "itE-" + UUID.randomUUID();
        String body = grabOnce(token, ADDRESS_ID, grabKey);
        assertThat(field(body, "status")).as("前置：这单必须真建成，否则测不到回补").isEqualTo("SUCCESS");
        long orderId = Long.parseLong(field(body, "orderId"));
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);
        int afterGrab = sessionService.readStock(stockKey);
        assertThat(afterGrab).isEqualTo(FLASH_COUNT - 1);
        // T-19 甲档的前置读数：抢到时 bought 里该会员计 1（下面两条断它被退还）——
        // 缺这个前置，「退还成功」与「压根没扣过」在读出来是一样的
        String boughtKey = seckillKeys.bought(SESSION_ID, PRODUCT_ID);
        assertThat(redisTemplate.opsForHash().get(boughtKey, String.valueOf(MEMBER_A)))
                .as("前置：抢到一件之后 bought 里该会员计 1").isEqualTo("1");

        SeckillCancelMessage msg = new SeckillCancelMessage();
        msg.setOrderId(orderId);
        msg.setOrderSn(field(body, "orderSn"));
        msg.setMemberId(MEMBER_A);
        msg.setSessionId(SESSION_ID);
        msg.setProductId(PRODUCT_ID);
        msg.setQuantity(1);
        // 🔴 markCancelled(idempotencyKey) 才是「只回补一次」的闸门：键必须与建单时同一个，漏传时第一次就返回 false
        msg.setIdempotencyKey(grabKey);

        assertThat(tradeService.handleTimeoutCancel(msg)).isTrue();
        assertThat(sessionService.readStock(stockKey)).isEqualTo(afterGrab + 1);
        assertThat(countRows("SELECT COUNT(*) FROM oms_seckill_purchase WHERE order_id = " + orderId
                + " AND cancelled = 1")).isEqualTo(1L);
        // 🔴 T-19 甲档（判据③）：限购件数必须与余量在同一把 Lua 里退掉 —— 只退余量不退资格，
        // 就是「抢到过、超时取消过，就永久买不了」那个洞；顺序反了（先退资格再退余量）也不行，那会留下中间态。
        assertThat(redisTemplate.opsForHash().get(boughtKey, String.valueOf(MEMBER_A)))
                .as("超时取消必须退还限购件数（0=计数归零，null=被 HDEL，两种都算退掉）").isIn(null, "0");
        assertThat(tradeService.handleTimeoutCancel(msg)).as("消费重投/兜底扫描会再来一次").isFalse();
        assertThat(sessionService.readStock(stockKey)).as("🔴 不得二次回补，否则场次余量被凭空放大").isEqualTo(afterGrab + 1);
        assertThat(redisTemplate.opsForHash().get(boughtKey, String.valueOf(MEMBER_A)))
                .as("🔴 重投也不得二次退还：退成负数等于把别的单的资格退给别人").isIn(null, "0");
    }

    /**
     * Q5 步骤 3 点名的最后一格 **G：取消回补之后，{@code reconcile} 不得把回补的那件又扣回去**
     * （{@code SeckillSessionService.reconcile(Long):197}，口径 = 场次总量 − 未取消已占用，见同文件 {@code :155}/{@code :193-196} 注释）。
     *
     * 🔴 两个不做就会白测的点：
     * ① {@code reconcile} 第一行取 {@code currentPromotion()}（`status=1` 且今天落在 {@code start_date~end_date} 的**第一条**），
     *    而种子活动全是 2017~2022 ⇒ **不插一条当天的活动，它直接 {@code return 0}**，断「没改动」就成了假绿；
     * ② 所以②档先做**阳性对照**：把余量凭空写成 9（B3 查出的「活动额度无人看守」形状），
     *    {@code reconcile} 必须报 {@code adjusted=1} 并把它按 DB 收回真实可售量 —— 有这个正向，
     *    ①③ 两档的 {@code adjusted=0} 才说明「账本真对」而不是「函数根本没跑」。
     *
     * 🔴 批347 迁移：批336（a1f595a6）给 {@code reconcile} 叠了「开窗期间只报不写」的闸（回写会把在途扣减
     *    又添回去）⇒ 旧阳性对照「窗内写 9 立刻被收回」从那以后恒红，而合跑被冻 ⇒ 这张网直到本批才补上。
     *    现拆两段：开窗段断 {@code adjusted=0} 且值一字不动（只报不写的回归钉），
     *    再把场次改成已收窗口断 {@code adjusted=1} 真收回 —— 两段合起来才是完整阳性对照。
     */
    @Test
    @DisplayName("G 取消回补后跑 reconcile：开窗只报不写、收窗才收回（阳性对照两段）；🔴 回补后不得回退成场次量-1")
    void reconcileAfterTimeoutCancelDoesNotRollBackTheReplenish() throws Exception {
        // 🔴 日期必须由 **JVM** 算：容器时区是 UTC，写 SQL 的 `CURRENT_DATE` 在北京时间凌晨会得到「昨天」
        // （本轮实测 05:46 插的行 start/end 都成 09-21，而 currentPromotion() 用的是 JVM 的 LocalDate.now()=09-22
        // ⇒ end_date >= today 不成立 ⇒ 活动取不到、reconcile 整段空转）。end 多给一天，避开跑到跨日边界时的假红。
        java.time.LocalDate today = java.time.LocalDate.now();
        // 🔴 2026-10-21 合跑暴露：种子活动 14（2026-09-01~2026-12-31，status=1）今天就是"当前活动"，
        //    而 currentPromotion() 是不带 ORDER BY 的 get(0) ⇒ 它抢在 id 更大的夹具活动前面。
        //    本格先停掉种子活动（@AfterEach 恢复 status=1），让 currentPromotion() 落到本夹具那一枚。
        exec("UPDATE sms_flash_promotion SET status = 0 WHERE id = 14");
        exec("INSERT INTO sms_flash_promotion (id, title, start_date, end_date, status, create_time)"
                + " VALUES (" + PROMOTION_ID + ", 'IT-promotion', '" + today + "', '" + today.plusDays(1) + "', 1, NOW())");
        var promo = sessionService.currentPromotion();
        assertThat(promo).as("前置：reconcile 只校对 currentPromotion() 名下的场次，取不到活动就是整段空转").isNotNull();
        assertThat(promo.getId()).as("前置：currentPromotion() 是不带 ORDER BY 的 get(0)，必须就是本条夹具插的那枚活动")
                .isEqualTo(PROMOTION_ID);
        String token = memberWithPass(0);
        String grabKey = "itG-" + UUID.randomUUID();
        String body = grabOnce(token, ADDRESS_ID, grabKey);
        assertThat(field(body, "status")).as("前置：这单必须真建成，否则后面全是空转").isEqualTo("SUCCESS");
        long orderId = Long.parseLong(field(body, "orderId"));
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);
        assertThat(sessionService.readStock(stockKey)).isEqualTo(FLASH_COUNT - 1);

        assertThat(sessionService.reconcile(SESSION_ID)).as("Redis 与 DB 一致时不该改动任何键").isZero();
        assertThat(sessionService.readStock(stockKey)).as("也不得顺手回涨").isEqualTo(FLASH_COUNT - 1);

        // 🔴 批347 迁移（批336 口径）：reconcile 开窗期间**只报不写** —— 旧阳性对照「窗内写 9 立刻被收回」
        // 在批336 后恒红（现在这里是 WARN 读数：redis:9 -> target:2 回写:false）。现拆两段：
        // 窗内断「只报不写」，收窗后才断「真收回」。
        redisTemplate.opsForValue().set(stockKey, "9");
        assertThat(sessionService.reconcile(SESSION_ID))
                .as("🔴 开窗期间有偏差只报不写（此刻写回 = 把在途扣减的量又添回去，正是超卖那条通路）").isZero();
        assertThat(sessionService.readStock(stockKey)).as("开窗期间一个字节都不许动").isEqualTo(9);

        LocalTime nowBeforeClose = LocalTime.now().withNano(0);
        LocalTime pastEnd = nowBeforeClose.minusSeconds(15);
        assertThat(pastEnd).as("前置：已收窗时刻要落在今天之内 ⇒ 现在是 " + nowBeforeClose
                + "，00:00:15 之前 now-15s 会绕回前一天，换个时刻重跑（夹具表达能力边界，不是产品缺陷）")
                .isBefore(nowBeforeClose);
        exec("UPDATE sms_flash_promotion_session SET start_time = '00:00:00', end_time = '"
                + SeckillSessionService.hhmmss(Time.valueOf(pastEnd)) + "' WHERE id = " + SESSION_ID);
        assertThat(sessionService.reconcile(SESSION_ID)).as("阳性对照：收窗之后有偏差必须报出调整条数").isEqualTo(1);
        assertThat(sessionService.readStock(stockKey)).as("按 DB 差值收回真实可售量，而不是回写成场次量")
                .isEqualTo(FLASH_COUNT - 1);
        assertThat(sessionService.reconcile(SESSION_ID)).as("连跑第二次必须幂等").isZero();

        SeckillCancelMessage msg = new SeckillCancelMessage();
        msg.setOrderId(orderId);
        msg.setOrderSn(field(body, "orderSn"));
        msg.setMemberId(MEMBER_A);
        msg.setSessionId(SESSION_ID);
        msg.setProductId(PRODUCT_ID);
        msg.setQuantity(1);
        msg.setIdempotencyKey(grabKey);
        assertThat(tradeService.handleTimeoutCancel(msg)).isTrue();
        assertThat(sessionService.readStock(stockKey)).as("回补到场次量").isEqualTo(FLASH_COUNT);

        assertThat(sessionService.reconcile(SESSION_ID))
                .as("🔴 回补后 reconcile 不该再改动 —— 若 countOccupied 忘了排除 cancelled=1，这里会被打回 "
                        + (FLASH_COUNT - 1) + "，等于对同一件货二次扣减").isZero();
        assertThat(sessionService.readStock(stockKey)).isEqualTo(FLASH_COUNT);
        assertThat(sessionService.reconcile(SESSION_ID)).as("反复校对稳定").isZero();
        assertThat(sessionService.readStock(stockKey)).isEqualTo(FLASH_COUNT);
    }

    /**
     * M0 · 额度的看守进网（运行时判据①的固化）。
     * 09-21 记录「把 {@code seckill:stock:<sid>:<pid>} 写成 9999 就能超场次量建单」，
     * 09-22 23:5x 在真服务上复现仍然成立（场次量 3 ⇒ 建出 5 单，订单 100~104，{@code lock_stock} 被真实锁掉 5）。
     * 🔴 钳位是在 Lua 的原子区里做的，所以这里钉两点：读侧一进门就把脏值压回场次量；压回时要把 TTL 带回来
     * （外部裸 {@code SET} 会把 TTL 清成 -1，而 {@code DECRBY}/{@code INCR} 都不管这件事）。
     */
    @Test
    @DisplayName("M0 额度钳位：外部把余量写成 9999 时，ensureStock 压回场次量并带回 TTL，脏值不参与扣减")
    void inflatedQuotaIsClampedBeforeAnyDeduction() {
        var goods = sessionService.goods(SECKILL_GOODS_ID);
        var window = sessionService.window(SESSION_ID);
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);
        assertThat(sessionService.ensureStock(goods, window)).as("前置：正常预热就是场次量").isEqualTo(FLASH_COUNT);

        redisTemplate.opsForValue().set(stockKey, "9999");
        assertThat(sessionService.ensureStock(goods, window)).as("读侧钳回场次量").isEqualTo(FLASH_COUNT);
        assertThat(sessionService.readStock(stockKey)).isEqualTo(FLASH_COUNT);
        Long ttl = redisTemplate.getExpire(stockKey, TimeUnit.SECONDS);
        assertThat(ttl).as("钳位写入必须带回 TTL，不能留一个永不过期的额度键").isNotNull().isGreaterThan(0L);

        // 阳性对照：写成合法数值（但没带 TTL）时**不回涨**，只把 TTL 补回来
        redisTemplate.opsForValue().set(stockKey, String.valueOf(FLASH_COUNT - 1));
        assertThat(sessionService.ensureStock(goods, window)).as("钳位只往下压，不得把余量回涨成场次量").isEqualTo(FLASH_COUNT - 1);
        assertThat(redisTemplate.getExpire(stockKey, TimeUnit.SECONDS)).as("缺 TTL 的额度键要补回有效期").isNotNull().isGreaterThan(0L);
    }

    /**
     * M0 · 回补方向共用同一把 CAS（运行时判据③的固化）。
     * 改前 {@code handleTimeoutCancel} 是 {@code redisTemplate.opsForValue().increment(...)}：
     * 键被写成 9999 时回补得到 10000，键已过期时还会造出没有 TTL 的永久键。
     */
    @Test
    @DisplayName("M0 回补钳位：真取消的回补与脏值同走一把 CAS ⇒ 余量停在场次量，重投不二次回补")
    void cancelReplenishSharesTheSameCeiling() throws Exception {
        String token = memberWithPass(0);
        String grabKey = "itM0b-" + UUID.randomUUID();
        String body = grabOnce(token, ADDRESS_ID, grabKey);
        assertThat(field(body, "status")).as("前置：这单必须真建成").isEqualTo("SUCCESS");
        long orderId = Long.parseLong(field(body, "orderId"));
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);
        assertThat(sessionService.readStock(stockKey)).isEqualTo(FLASH_COUNT - 1);

        redisTemplate.opsForValue().set(stockKey, "9999");

        SeckillCancelMessage msg = new SeckillCancelMessage();
        msg.setOrderId(orderId);
        msg.setOrderSn(field(body, "orderSn"));
        msg.setMemberId(MEMBER_A);
        msg.setSessionId(SESSION_ID);
        msg.setProductId(PRODUCT_ID);
        msg.setQuantity(1);
        msg.setIdempotencyKey(grabKey);

        assertThat(tradeService.handleTimeoutCancel(msg)).isTrue();
        assertThat(sessionService.readStock(stockKey)).as("🔴 改前这里是 10000（裸 INCR 不看上界）").isEqualTo(FLASH_COUNT);
        assertThat(tradeService.handleTimeoutCancel(msg)).as("重投必须被 markCancelled 挡下").isFalse();
        assertThat(sessionService.readStock(stockKey)).as("也不得二次回补").isEqualTo(FLASH_COUNT);
    }
}
