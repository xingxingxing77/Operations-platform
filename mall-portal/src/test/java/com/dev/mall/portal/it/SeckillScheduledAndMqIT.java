package com.dev.mall.portal.it;

import com.dev.mall.portal.seckill.SeckillCancelMessage;
import com.dev.mall.portal.seckill.SeckillKeys;
import com.dev.mall.portal.seckill.SeckillSessionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpTemplate;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.dev.mall.portal.seckill.SeckillCancelSender;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-REG 网外块① 与 ②（总纲 §4.5）：把「RabbitMQ 真投递 → 消费端回补」和「三个 {@code @Scheduled} 扫描真的被触发」
 * 从黑盒读数固化成断言。
 *
 * <p>🔴 与 {@code SeckillConcurrencyIT} 的口径差只有两处，而这两处正是那两块网外的成因：
 * <ul>
 *   <li>{@code spring.rabbitmq.listener.simple.auto-startup=<b>true</b>}（其余 IT 一律 false ⇒
 *       {@code SeckillCancelReceiver} 从没被消息唤起过，E/G 两条都是「直调 {@code handleTimeoutCancel}」）；</li>
 *   <li>三个 {@code *-scan-ms} 收到 200 毫秒（其余 IT 推到 3600000 ⇒ {@code preheatUpcoming()} /
 *       {@code sweepUnpaidExpired()} / {@code reconcileActive()} 这三个入口本身从没跑过）。</li>
 * </ul>
 * 因为监听器真在跑，超时取消那条投的是消费队列本身（{@code mall.seckill.cancel}），消费端走
 * {@code SeckillCancelReceiver} → {@code handleTimeoutCancel} 的钳位回补。
 * 🔴 「生产发送器 → TTL 队列 → 到期死信」那一跳<b>已在网里</b>（{@code ttlDelayMessageReachesConsumerOnceItIsHeadOfQueue}）：
 * 批7 报「不通、原因未定位」，批10 用 {@code AmqpAdmin.getQueueInfo} 判掉了「没声明」那条分叉，
 * 真因是每次建单都往同一枚 TTL 队列投 15 分钟的延迟消息、而 per-message TTL 只在队首生效 ⇒ 夹具要先 purge。
 *
 * <p>夹具一律 994 万段（场次 994001 全天进行中 / 994002 开场前两分钟，商品 994101，SKU 994102，
 * 关联行 994201·994202，活动 994203，会员 994301~994310，地址 994401~994410）。
 * ⚠️ 故意错开 {@code SeckillConcurrencyIT} 的 990_0xx~990_4xx 与 {@code PaymentCallbackIT} 的 995/996 段。
 * 🔴 {@code @BeforeEach}/{@code @AfterEach} 各按 {@code name LIKE 'IT-%'} 清一次残留场次：
 * 跑不到收尾也不能把 {@code SeckillGuardIT} 的号段级全局守卫搅红。
 */
@Tag("integration")
@ActiveProfiles("it")
@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "mall.internal.token=it-trans-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=true",
        "management.tracing.enabled=false",
        "seckill.preheat-scan-ms=200",
        "seckill.cancel-sweep-ms=200",
        "seckill.reconcile-scan-ms=200",
})
class SeckillScheduledAndMqIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-transient-" + UUID.randomUUID();
    private static final String MEMBER_PASSWORD = "it-local-" + Long.toHexString(System.nanoTime());

    private static final long SESSION_ID = 994_001L;
    private static final long PREHEAT_SESSION_ID = 994_002L;
    private static final long PRODUCT_ID = 994_101L;
    private static final long SKU_ID = 994_102L;
    private static final long GOODS_ID = 994_201L;
    private static final long PREHEAT_GOODS_ID = 994_202L;
    private static final long PROMOTION_ID = 994_203L;
    private static final long MEMBER_BASE = 994_301L;
    private static final long ADDRESS_BASE = 994_401L;
    private static final int FLASH_COUNT = 3;
    private static final int PREHEAT_COUNT = 5;
    private static final long AWAIT_MS = 15_000L;
    private static final String CANCEL_QUEUE = "mall.seckill.cancel";
    private static final String TTL_QUEUE = "mall.seckill.cancel.ttl";

    @Autowired
    private SeckillKeys seckillKeys;
    @Autowired
    private SeckillSessionService sessionService;
    @Autowired
    private AmqpTemplate amqpTemplate;
    @Autowired
    private RabbitAdmin rabbitAdmin;
    @Autowired
    private SeckillCancelSender cancelSender;
    @Autowired
    private ObjectMapper objectMapper;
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

    @BeforeEach
    void fixture() throws Exception {
        removeFixtures();
        exec("INSERT INTO pms_product (id, name, product_sn, price, stock, delete_status, publish_status, sub_title)"
                + " VALUES (" + PRODUCT_ID + ", 'IT-sched-probe', 'IT-SN-994101', 1999.00, 50, 0, 1, 'it fixture')");
        exec("INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock)"
                + " VALUES (" + SKU_ID + ", " + PRODUCT_ID + ", 'IT-SKU-994102', 1999.00, 50, 0)");
        // 🔴 当天活动（列名是 title 不是 name）：种子活动全是 2017~2022，currentPromotion() 取不到就整体
        //    return，预热/校对两档会「静默假绿」
        // 🔴 2026-10-21 合跑暴露：种子活动 14 已改成 2026-09-01~2026-12-31（今天在窗内）⇒ get(0) 会取到它，
        //    本夹具活动反而取不到。先停种子活动（@AfterEach 恢复 status=1），再插本夹具那一枚。
        exec("UPDATE sms_flash_promotion SET status = 0 WHERE id = 14");
        exec("INSERT INTO sms_flash_promotion (id, title, start_date, end_date, status, create_time)"
                + " VALUES (" + PROMOTION_ID + ", 'IT-sched-promotion', '" + LocalDate.now() + "', '"
                + LocalDate.now() + "', 1, NOW())");
        insertSession(SESSION_ID, "IT-sched-allday", LocalTime.MIN, LocalTime.MAX);
        insertGoods(GOODS_ID, SESSION_ID, FLASH_COUNT);
    }

    @AfterEach
    void removeFixtures() throws Exception {
        exec("UPDATE sms_flash_promotion SET status = 1 WHERE id = 14");   // 恢复种子活动
        exec("DELETE FROM oms_seckill_purchase WHERE session_id IN (" + SESSION_ID + ", " + PREHEAT_SESSION_ID + ")");
        exec("DELETE FROM oms_order_item WHERE product_sku_id = " + SKU_ID);
        // 真 HTTP 建单产生的订单按本批会员号段删（不自造主键，AUTO_INCREMENT 归容器自己）
        exec("DELETE FROM oms_order WHERE member_id BETWEEN " + MEMBER_BASE + " AND " + (MEMBER_BASE + 9));
        exec("DELETE FROM ums_member_receive_address WHERE id BETWEEN " + ADDRESS_BASE + " AND " + (ADDRESS_BASE + 9));
        exec("DELETE FROM ums_member WHERE id BETWEEN " + MEMBER_BASE + " AND " + (MEMBER_BASE + 9));
        exec("DELETE FROM sms_flash_promotion_product_relation WHERE flash_promotion_session_id IN ("
                + SESSION_ID + ", " + PREHEAT_SESSION_ID + ")");
        exec("DELETE FROM sms_flash_promotion_session WHERE id IN (" + SESSION_ID + ", " + PREHEAT_SESSION_ID + ")");
        // 🔴 兜住任何号段外的残留场次，别把 SeckillGuardIT 的全表守卫搅红
        exec("DELETE FROM sms_flash_promotion_session WHERE name LIKE 'IT-%'");
        exec("DELETE FROM sms_flash_promotion WHERE id = " + PROMOTION_ID);
        exec("DELETE FROM pms_sku_stock WHERE id = " + SKU_ID);
        exec("DELETE FROM pms_product WHERE id = " + PRODUCT_ID);
        for (long session : new long[]{SESSION_ID, PREHEAT_SESSION_ID}) {
            redisTemplate.delete(seckillKeys.stock(session, PRODUCT_ID));
            redisTemplate.delete(seckillKeys.bought(session, PRODUCT_ID));
            for (long i = 0; i < 10; i++) {
                redisTemplate.delete(seckillKeys.pass(session, PRODUCT_ID, MEMBER_BASE + i));
                redisTemplate.delete(seckillKeys.order(session, PRODUCT_ID, MEMBER_BASE + i));
            }
        }
    }

    /**
     * 网外①：真投递 → 消费端回补（M0 之前只有黑盒 curl 读数）。消费用<b>真监听容器</b>
     * （{@code auto-startup=true}），回补走生产编排 {@code handleTimeoutCancel} 的钳位路径。
     *
     * <p>🔴 投的是消费队列本身，**不经 TTL→死信那一跳** —— 那一跳另有独立判据
     * （{@code ttlDelayMessageReachesConsumerOnceItIsHeadOfQueue}，批10 进网并已定性批7 的「不通」＝队首被
     * 15 分钟的在途延迟消息挡住，取证 {@code error/2026-09-23-批7-IT里TTL死信不通与本批两处臆造读数.md}
     * 与 {@code docs/testing.md} §4 网外表①行）。
     *
     * <p>🔴 三处会假绿的点：a) 建单必须真成功，否则消息打在空单上，{@code applyTimeoutCancel} 第一行就返回
     * null，「余量没变」看起来像缺陷而不是像没测；b) 消息里的 {@code idempotencyKey} 必须是建单那一枚，
     * 漏传时 {@code markCancelled} 直接 0 行，回补永远不来；c) 期望值必须是<b>场次量</b>而不是「比 2 大」，
     * 钳位（M0/D44）就测不到了。
     */
    @Test
    @DisplayName("M-REG① 真投递进消费端：直投 mall.seckill.cancel 由真监听容器回补 1 件并置 cancelled=1、订单 status=4")
    void realDeliveryReplenishesQuotaThroughConsumer() throws Exception {
        Grabbed order = grab(0);
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);
        // 等收敛而不是抓某一瞬：本 profile 下 reconcile 每 200ms 覆盖一次键，抢在 grab 提交前跑的那次会按 DB 真值写回 3
        assertThat(awaitStock(stockKey, FLASH_COUNT - 1))
                .as("前置：建单后应扣到 场次量-1（一直等不到即扣减没落地）").isTrue();

        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        amqpTemplate.send(com.dev.mall.portal.domain.QueueEnum.QUEUE_SECKILL_CANCEL.getExchange(),
                com.dev.mall.portal.domain.QueueEnum.QUEUE_SECKILL_CANCEL.getRouteKey(),
                new Message(objectMapper.writeValueAsBytes(order.message()), props));

        assertThat(awaitStock(stockKey, FLASH_COUNT)).as("监听容器没消费则余量停在 " + (FLASH_COUNT - 1)).isTrue();
        assertThat(count("SELECT COUNT(*) FROM oms_seckill_purchase WHERE order_id = " + order.orderId()
                + " AND cancelled = 1")).isEqualTo(1L);
        assertThat(count("SELECT COUNT(*) FROM oms_order WHERE id = " + order.orderId() + " AND status = 4"))
                .as("cancelSeckillOrder 的守卫是 status=0 AND delete_status=0").isEqualTo(1L);
    }

    /**
     * 网外②-预热：{@code preheatUpcoming()} 入口真被调度，才会把「键不存在」写成场次量。
     *
     * <p>🔴 键的初始不存在由前置断言钉住（否则「键=5」可能只是上一轮残留）；开场窗口靠
     * {@code seckill.preheat-ahead-minutes}（默认 5 分钟），所以开始时间取「现在 + 2 分钟」。
     * 校对口径是「场次量 − 未取消已占用」= 5，<b>断具体数值而不只是「键出现了」</b>，
     * 否则别处写个空键也算过。
     */
    @Test
    @DisplayName("M-REG② 预热扫描真被触发：开场前 2 分钟的场次，余量键由 @Scheduled 从「不存在」写成场次量")
    void scheduledPreheatSeedsStockKeyBeforeSessionStarts() throws Exception {
        insertSession(PREHEAT_SESSION_ID, "IT-sched-preheat", LocalTime.now().plusMinutes(2),
                LocalTime.now().plusMinutes(30));
        insertGoods(PREHEAT_GOODS_ID, PREHEAT_SESSION_ID, PREHEAT_COUNT);
        String stockKey = seckillKeys.stock(PREHEAT_SESSION_ID, PRODUCT_ID);
        redisTemplate.delete(stockKey);
        assertThat(sessionService.readStock(stockKey)).as("前置：键必须不存在").isNull();

        assertThat(awaitStock(stockKey, PREHEAT_COUNT)).as("预热扫描没跑则键一直不存在").isTrue();
    }

    /**
     * 网外②-校对：调度侧的「校正」入口真被触发，才会把凭空写高的余量按 DB 差值收回。
     *
     * <p>反证形状 ⇒ 同趟带<b>阳性对照</b>：先证「写进去的 9 真的在键里」（写没落地就谈不上被扫回），
     * 再证它被扫回场次量。只做后一半，「键一直是 N」也可能是根本没写成功。
     *
     * 🔴 批348 迁移：批336（a1f595a6）给 {@code reconcile} 叠了「开窗期间只报不写」的闸，而
     * {@code reconcileActive()} 只挑**在窗**场次调它 ⇒ 调度在窗轮已成纯观察者（实测日志逐字：
     * `redis:9 -> target:3 回写:false` +「开窗期间只报不写」，mall-task-1/3/4/5 每轮都在跑 —— 入口没哑）。
     * 调度侧仍有回写资格的是**开场前预热**那一轮（{@code preheatUpcoming}：场次未开窗 ⇒ mayRewrite=true），
     * 本格据此迁移：用「即将开场」的场次 + 脏值 9，等预热轮按 DB 差值把它收回场次量。
     * 「在窗只报不写」的回归钉 = {@code SeckillConcurrencyIT#reconcileAfterTimeoutCancelDoesNotRollBackTheReplenish}（批347 迁移的那格）。
     */
    @Test
    @DisplayName("M-REG② 调度校正真被触发：预热轮（未开窗 ⇒ 有回写资格）把脏写的余量按 DB 差值收回场次量")
    void scheduledReconcileCalibratesBogusQuota() throws Exception {
        insertSession(PREHEAT_SESSION_ID, "IT-sched-preheat", LocalTime.now().plusMinutes(2),
                LocalTime.now().plusMinutes(30));
        insertGoods(PREHEAT_GOODS_ID, PREHEAT_SESSION_ID, PREHEAT_COUNT);
        String stockKey = seckillKeys.stock(PREHEAT_SESSION_ID, PRODUCT_ID);
        redisTemplate.opsForValue().set(stockKey, "9");
        assertThat(sessionService.readStock(stockKey)).as("阳性对照：脏值确实写进去了").isEqualTo(9);

        assertThat(awaitStock(stockKey, PREHEAT_COUNT)).as("预热轮没被调度则一直是 9").isTrue();
    }

    /**
     * 网外②-取消扫描（{@code T-49} 定性轮）：🔴 <b>只断终态，一个中间态都不读</b>。
     *
     * <p>批7 那一版把前置写成「建单后立刻 {@code readStock} 必须等于 场次量-1」，third/fourth 两跑读出 3
     * 而 first/second 两跑读出 2 ⇒ 本轮把那一句降级成<b>每 20 毫秒采样、只打印不断言</b>的探针，
     * 改成断两件事：① 钳位上界（采样窗口内余量从不超过场次量，M0/D44 的保证）；
     * ② 校对<b>收敛</b>到 DB 真值 场次量-1（用 {@code awaitStock} 等，而不是抓某一瞬）。
     * 然后回拨 {@code create_time} 50 分钟（&gt; {@code seckill.order-overtime-ms} 默认 900000 毫秒 = 15 分钟），
     * 让 {@code sweepUnpaidExpired()} 自己挑到它，只等 {@code cancelled=1} / {@code status=4} / 余量回场次量。
     */
    @Test
    @DisplayName("M-REG② 取消扫描真被触发：回拨 create_time 后只断终态（cancelled=1 / status=4 / 余量回场次量）")
    void scheduledCancelSweepCancelsExpiredOrderByTerminalStateOnly() throws Exception {
        Grabbed order = grab(0);
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);

        int maxSeen = Integer.MIN_VALUE;
        StringBuilder samples = new StringBuilder();
        long sampleUntil = System.currentTimeMillis() + 600L;
        while (System.currentTimeMillis() < sampleUntil) {
            Integer sampled = sessionService.readStock(stockKey);
            maxSeen = Math.max(maxSeen, sampled == null ? -1 : sampled);
            samples.append(sampled).append(' ');
            Thread.sleep(20L);
        }
        System.out.println("T-49-PROBE grab 后 20ms×600ms 余量采样 max=" + maxSeen + " 序列=" + samples);
        assertThat(maxSeen).as("钳位上界：余量在采样窗口内不许超过场次量").isLessThanOrEqualTo(FLASH_COUNT);
        assertThat(awaitStock(stockKey, FLASH_COUNT - 1)).as("校对应收敛到 DB 真值 场次量-1").isTrue();

        exec("UPDATE oms_order SET create_time = NOW() - INTERVAL 50 MINUTE WHERE id = " + order.orderId());
        assertThat(awaitPurchaseCancelled(order.orderId(), AWAIT_MS))
                .as("sweepUnpaidExpired() 没被调度则 cancelled 一直是 0").isTrue();
        assertThat(count("SELECT COUNT(*) FROM oms_order WHERE id = " + order.orderId() + " AND status = 4"))
                .as("cancelSeckillOrder 的守卫是 status=0 AND delete_status=0").isEqualTo(1L);
        assertThat(awaitStock(stockKey, FLASH_COUNT)).as("取消回补后余量应回到场次量").isTrue();
    }

    /**
     * 网外① 的 TTL→死信那一跳（批10 定性轮）：🔴 批7 那句「不通、原因未定位」的两条分叉已被读数判掉 ——
     * {@code AmqpAdmin.getQueueInfo}（队列不存在时返回 null，见 {@code RabbitAdmin} 源码
     * {@code catch (Exception e) { return null; }}）实测 TTL 队列<b>已声明</b>，所以<b>不是</b>
     * 「消息打到没队列的 exchange 被静默丢弃」。真因是 <b>per-message TTL 只在队首生效</b>：
     * 每一次真建单都会往同一枚 TTL 队列投一条 {@code seckill.order-overtime-ms}（默认 900000 毫秒 = 15 分钟）
     * 的延迟消息，本类前几条判据的那几条就是队首，300 毫秒那条排在它们后面 ⇒ 15 秒窗口内到期不了。
     * 一手读数（首跑 {@code .qoder-tmp/it-b10-first.log}）：投递前 {@code messages=3 consumers=0}、
     * 投递后 {@code messages=4}，同一趟消费队列 {@code consumers=1}。
     *
     * <p>所以判据的形状是：<b>先 {@code purgeQueue} 把队首让出来，再投 300 毫秒那条</b> ⇒ 它就在队首，
     * 到期即经 {@code x-dead-letter-exchange=mall.seckill.direct} 转到消费端。TTL 队列
     * {@code consumers=0} ⇒ 消息离开它的唯一途径就是到期转死信，这条断言不是恒真。
     * ⚠️ purge 只作用于本轮 Testcontainers 自起的空实例，不改拓扑、不动别人的容器。
     */
    @Test
    @DisplayName("M-REG① TTL→死信那一跳进网：先 purge 让出队首，300ms 延迟消息到期后由消费端回补")
    void ttlDelayMessageReachesConsumerOnceItIsHeadOfQueue() throws Exception {
        Grabbed order = grab(0);
        String stockKey = seckillKeys.stock(SESSION_ID, PRODUCT_ID);
        QueueInformation beforePurge = rabbitAdmin.getQueueInfo(TTL_QUEUE);
        assertThat(beforePurge).as("分支①「TTL 队列没被声明」排除：它由 RabbitAdmin 声明出来了").isNotNull();
        System.out.println("TTL-PROBE 未 purge 时 " + TTL_QUEUE + " => " + describe(beforePurge)
                + " | " + CANCEL_QUEUE + " => " + describe(rabbitAdmin.getQueueInfo(CANCEL_QUEUE)));

        rabbitAdmin.purgeQueue(TTL_QUEUE, false);
        assertThat(rabbitAdmin.getQueueInfo(TTL_QUEUE).getMessageCount())
                .as("purge 之后队首要空，否则 300 毫秒那条仍排在长 TTL 后面").isZero();

        cancelSender.sendDelayCancel(order.message(), 300L);
        assertThat(awaitPurchaseCancelled(order.orderId(), AWAIT_MS))
                .as("队首 300ms 到期后没经死信到达消费端（TTL 队列读数 "
                        + describe(rabbitAdmin.getQueueInfo(TTL_QUEUE)) + "）").isTrue();
        assertThat(awaitStock(stockKey, FLASH_COUNT)).as("死信那一跳的回补应把余量抬回场次量").isTrue();
    }

    // ────────── 夹具与探针 ──────────

    private static String describe(QueueInformation info) {
        return info == null ? "null(未声明)"
                : "messages=" + info.getMessageCount() + " consumers=" + info.getConsumerCount();
    }

    /** 轮询等取消终态：扫描与消费都在别的线程上，没有同步点可等 */
    private boolean awaitPurchaseCancelled(long orderId, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (count("SELECT COUNT(*) FROM oms_seckill_purchase WHERE order_id = " + orderId
                    + " AND cancelled = 1") == 1L) {
                return true;
            }
            Thread.sleep(100L);
        }
        return false;
    }

    private record Grabbed(long orderId, String orderSn, SeckillCancelMessage message) {
    }

    /**
     * 真登录 + 真领通行证 + 真抢单（口径同 {@code SeckillConcurrencyIT} 的 Q5-g 段：
     * sa-token 上下文只能由 web 过滤器建立，直调 Service 会抛「上下文尚未初始化」）。
     * 返回的消息体里 {@code idempotencyKey} 就是建单那一枚。
     */
    private Grabbed grab(int memberOffset) throws Exception {
        long memberId = MEMBER_BASE + memberOffset;
        long addressId = ADDRESS_BASE + memberOffset;
        String username = "it_sched_" + memberOffset;
        exec("INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time)"
                + " VALUES (" + memberId + ", '" + username + "', '"
                + cn.hutool.crypto.digest.BCrypt.hashpw(MEMBER_PASSWORD, cn.hutool.crypto.digest.BCrypt.gensalt())
                + "', 'IT sched " + memberOffset + "', '199000993" + (10 + memberOffset) + "', 1, NOW())");
        exec("INSERT INTO ums_member_receive_address (id, member_id, name, phone_number, default_status,"
                + " post_code, province, city, region, detail_address)"
                + " VALUES (" + addressId + ", " + memberId + ", 'IT name', '19900099000', 1,"
                + " '000000', 'IT province', 'IT city', 'IT region', 'IT detail')");
        String token = loginToken(username);
        String pass = mockMvc.perform(MockMvcRequestBuilders.post("/seckill/pass")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"seckillGoodsId\":" + GOODS_ID + ",\"quantity\":1}"))
                .andReturn().getResponse().getContentAsString();
        assertThat(pass).as("领通行证失败").contains("抢购资格已登记");

        String idempotencyKey = "it-sched-" + UUID.randomUUID();
        String body = mockMvc.perform(MockMvcRequestBuilders.post("/seckill/grab")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"seckillGoodsId\":" + GOODS_ID + ",\"quantity\":1,"
                                + "\"memberReceiveAddressId\":" + addressId + ",\"payType\":0,"
                                + "\"idempotencyKey\":\"" + idempotencyKey + "\"}"))
                .andReturn().getResponse().getContentAsString();
        assertThat(field(body, "status")).as("前置：这单必须真建成，否则测不到回补：" + body).isEqualTo("SUCCESS");

        SeckillCancelMessage message = new SeckillCancelMessage();
        message.setOrderId(Long.parseLong(field(body, "orderId")));
        message.setOrderSn(field(body, "orderSn"));
        message.setMemberId(memberId);
        message.setSessionId(SESSION_ID);
        message.setProductId(PRODUCT_ID);
        message.setQuantity(1);
        // 🔴 markCancelled(idempotencyKey) 才是「只回补一次」的闸门，键必须与建单同一枚
        message.setIdempotencyKey(idempotencyKey);
        return new Grabbed(Long.parseLong(field(body, "orderId")), field(body, "orderSn"), message);
    }

    private String loginToken(String username) throws Exception {
        String body = mockMvc.perform(MockMvcRequestBuilders.post("/sso/login")
                        .param("username", username).param("password", MEMBER_PASSWORD))
                .andReturn().getResponse().getContentAsString();
        String token = field(body, "token");
        assertThat(token).as("登录没拿到 token，响应=" + body).isNotNull();
        return token;
    }

    private static String field(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\":\"?([,\"}]*[^,\"}]*)\"?").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    /** 轮询等 Redis 余量到期望值（监听器与调度器都在别的线程上，没有同步点可等） */
    private boolean awaitStock(String stockKey, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + AWAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            Integer current = sessionService.readStock(stockKey);
            if (current != null && current == expected) {
                return true;
            }
            Thread.sleep(100L);
        }
        return false;
    }

    private void insertSession(long id, String name, LocalTime start, LocalTime end) throws Exception {
        DateTimeFormatter f = DateTimeFormatter.ofPattern("HH:mm:ss");
        exec("INSERT INTO sms_flash_promotion_session (id, name, start_time, end_time, status, create_time)"
                + " VALUES (" + id + ", '" + name + "', '" + start.format(f) + "', '" + end.format(f) + "', 1, NOW())");
    }

    private void insertGoods(long id, long sessionId, int count) throws Exception {
        exec("INSERT INTO sms_flash_promotion_product_relation"
                + " (id, flash_promotion_id, flash_promotion_session_id, product_id,"
                + "  flash_promotion_price, flash_promotion_count, flash_promotion_limit, sort)"
                + " VALUES (" + id + ", " + PROMOTION_ID + ", " + sessionId + ", " + PRODUCT_ID + ","
                + " 9.90, " + count + ", 1, 1)");
    }

    private static void exec(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(MallMysqlContainer.jdbcUrl(),
                MallMysqlContainer.username(), MallMysqlContainer.password());
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.execute();
        }
    }

    private static long count(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(MallMysqlContainer.jdbcUrl(),
                MallMysqlContainer.username(), MallMysqlContainer.password());
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
